package com.jack.ai

import com.jack.ai.data.background.ExitKind
import com.jack.ai.data.integrations.ClaimResult
import com.jack.ai.data.integrations.HostDelivery
import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteFile
import com.jack.ai.data.integrations.RemoteOutbox
import com.jack.ai.data.integrations.RemotePermit
import com.jack.ai.data.integrations.RemoteStandby
import com.jack.ai.data.integrations.remoteMayRestart
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HostRuntimeTest {
    @Test fun onlyAnExplicitClaimOrAVerifiedVersionedPingCanReplaceTheCurrentSite() {
        MockWebServer().use { site ->
            val client = RemoteClient(site.url("/").toString(), "synthetic", OkHttpClient())
            for (invalid in listOf("<html>gateway</html>", "{}", """{"ok":"true"}""", """{"ok":true,"error":"denied"}""")) {
                site.enqueue(MockResponse().setBody(invalid))
                assertTrue(runCatching { client.claim() }.exceptionOrNull() is IOException)
            }
            site.enqueue(MockResponse().setBody("""{"ok":true,"claimed":true}"""))
            assertEquals(ClaimResult.CLAIMED, client.claim())
            site.enqueue(MockResponse().setBody("""{"ok":true}"""))
            assertEquals(ClaimResult.ALREADY_MINE, client.claim())
            for (version in listOf("{}", """{"ok":true}""", """{"ok":false,"version":3}""", """{"ok":true,"version":3}""")) {
                site.enqueue(MockResponse().setResponseCode(409))
                site.enqueue(MockResponse().setBody(version))
                assertEquals(if (version == """{"ok":true,"version":3}""") ClaimResult.ALREADY_MINE else ClaimResult.TAKEN,
                    client.claim())
            }
        }
    }

    @Test fun stalledReplayCannotBlockFreshJournalOrClearNewerTerminal() {
        val root = Files.createTempDirectory("host-outbox-race").toFile()
        val workers = Executors.newFixedThreadPool(2)
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            fun queue() = RemoteOutbox(root, "https://fixture.invalid", "synthetic", { true }) {}
            fun packet(id: Int, text: String) = buildJsonObject { put("reply_to", id); put("text", text) }
            val outbox = queue()
            val old = packet(10, "previous")
            val replacement = packet(10, "replacement")
            val fresh = packet(11, "new result")
            outbox.defer(10, old)
            val replay = workers.submit {
                outbox.flush {
                    assertEquals(old, it)
                    blocked.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
            }
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            val newTurn = workers.submit {
                outbox.finishHost(11, fresh) {
                    // 独立重开模拟此刻被杀，旧请求未返回，新终稿也必须已落盘。
                    assertEquals(2, queue().count)
                    outbox.flush { fail("正在发送的两条终稿不得并发重发") }
                    throw IOException("synthetic network loss")
                }
                outbox.defer(10, replacement)
            }
            newTurn.get(5, TimeUnit.SECONDS)
            release.countDown()
            replay.get(5, TimeUnit.SECONDS)
            val durable = queue()
            assertEquals(2, durable.count)
            val restored = mutableListOf<kotlinx.serialization.json.JsonObject>()
            durable.flush { restored.add(it) }
            assertEquals(setOf(replacement, fresh), restored.toSet())
            assertEquals(0, queue().count)
        } finally {
            release.countDown()
            workers.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test fun onlyHealthyActivePeerIsFastAndPausedConsentNeverRestarts() {
        val root = Files.createTempDirectory("host-policy").toFile()
        try {
            val grant = RemoteStandby(root)
            assertTrue(grant.write(RemotePermit.HOST, "site", "secret"))
            val permit = grant.read("site", "secret").permit
            assertTrue(remoteMayRestart(permit, true, ExitKind.SYSTEM))
            assertFalse(remoteMayRestart(permit, true, ExitKind.USER))
            assertEquals(RemotePermit.OFF, grant.read("other", "secret").permit)
            assertTrue(grant.write(RemotePermit.HOST_PAUSED, "site", "secret"))
            val paused = RemoteStandby(root).read("site", "secret").permit
            assertFalse(paused.allowed)
            assertFalse(remoteMayRestart(paused, true, ExitKind.SYSTEM))
            fun delay(active: Boolean = true, charging: Boolean? = true, wifi: Boolean = true,
                      heat: Int? = 0, saver: Boolean = false) =
                hostPollDelay(15_000, 100, active, charging, wifi, heat, saver)
            assertEquals(1400L, delay())
            for (slow in listOf(delay(false), delay(charging = null), delay(wifi = false),
                delay(heat = 2), delay(heat = null), delay(saver = true))) assertEquals(15_000L, slow)
        } finally { root.deleteRecursively() }
    }

    @Test fun offersRequireFreshPresenceAndFirstReceiptAndCannotStartTwiceAfterRestart() {
        val root = Files.createTempDirectory("host-delivery").toFile()
        try {
            MockWebServer().use { site ->
                val token = "test_receipt_123456"
                val url = site.url("/").toString()
                val client = RemoteClient(url, "synthetic", OkHttpClient())
                fun ledger() = HostDelivery(root, url, "synthetic")
                fun response(body: String) = site.enqueue(MockResponse().setBody(body))
                response("""{"messages":[{"id":1}]}""")
                assertFalse(client.poll(true, 1, true).hostV1)
                assertEquals("/api/device/poll?protocol=5&presenceSeq=1&hostV1=1", site.takeRequest().path)
                response("""{"hostV1":true,"messages":[]}""")
                assertTrue(runCatching { client.poll(true, 2, true) }.exceptionOrNull() is IOException)
                response("""{"hostV1":true,"presenceV1":true,"presenceSeq":3,"presenceAccepted":true,"peerActive":true,"messages":[{"id":7,"receipt":"$token","mode":"work","conv":"remote"}]}""")
                val pickup = client.poll(true, 3, true)
                assertTrue(pickup.hostV1 && pickup.peerActive)
                assertEquals(token, pickup.messages.single().receipt)
                assertTrue(ledger().prepare(7, "earlier_pending_token"))
                assertTrue(ledger().prepare(7, token))
                assertFalse(ledger().begin(7, "earlier_pending_token"))
                response("""{"accepted":true,"first":false}""")
                assertFalse(client.receive(7, token))
                response("""{"accepted":true,"first":true}""")
                assertTrue(client.receive(7, token))
                assertTrue(ledger().begin(7, token))
                assertFalse(ledger().begin(7, token))
                assertFalse(ledger().prepare(7, "changed_after_start"))
                assertEquals(1, ledger().unresolved())
                assertFalse(root.walk().filter { it.isFile }.any { it.readText().contains(token) })
                ledger().complete(7)
                assertEquals(1, ledger().unresolved())
                assertFalse(ledger().prepare(7, "late_redelivery"))
                ledger().received(7)
                assertEquals(0, ledger().unresolved())
                assertTrue(ledger().prepare(8, token))
                ledger().received(8) // 尚未开工时的旧终态不能越过启动栅栏。
                assertTrue(ledger().begin(8, token))
                ledger().received(8)
                ledger().received(8)
                assertEquals(1, ledger().unresolved())
                ledger().complete(8)
                assertEquals(0, ledger().unresolved())
                File(root, "host-receipts").listFiles()!!.single().writeText("corrupt")
                assertTrue(runCatching { ledger().prepare(8, token) }.isFailure)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun terminalReplyIsDurableBeforeNetworkAndUnreadableReplyIsNotDiscarded() {
        val root = Files.createTempDirectory("host-reply").toFile()
        try {
            fun queue() = RemoteOutbox(root, "https://example.invalid", "synthetic", { true }) {}
            val payload = buildJsonObject { put("reply_to", 9); put("state", "done") }
            queue().finishHost(9, payload) {
                assertEquals(1, queue().count)
                throw IOException("lost")
            }
            val file = root.walk().single { it.isFile }
            file.writeText("incomplete")
            queue().flush { fail() }
            assertTrue(file.exists())
            file.writeText(payload.toString())
            var sent = 0
            queue().flush { assertEquals(payload, it); sent++ }
            queue().flush { fail() }
            assertEquals(1, sent)
        } finally { root.deleteRecursively() }
    }

    @Test fun hostDoesNotAcceptPartialAttachmentsAndStillProcessesStops() {
        val root = Files.createTempDirectory("host-attachment").toFile()
        try {
            MockWebServer().use { site ->
                val client = RemoteClient(site.url("/").toString(), "synthetic", OkHttpClient())
                client.hostTurn = true
                site.enqueue(MockResponse().setBody("""{"hostV1":true,"presenceV1":true,"presenceSeq":42,
                    "presenceAccepted":true,"messages":[{"id":7,"conv":"test","receipt":"test_receipt_123456",
                    "files":[{"key":"a","name":"a"},{"key":"b"}]}],"stops":[99]}"""))
                val p = client.poll(true, 42, true)
                assertEquals(listOf(99L), p.stops)
                assertFalse(p.messages.single().filesComplete)
                val f = RemoteFile("a", "sample.txt", 4)
                for (data in listOf("abc", "abcde")) {
                    site.enqueue(MockResponse().setChunkedBody(data, 2))
                    assertTrue(runCatching { client.download(f, File(root, "copy")) }.exceptionOrNull() is IOException)
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun genericHttpSuccessAndProgressAreNotTerminalProofAndLostReplyIsRetriedWithoutExecuting() {
        val root = Files.createTempDirectory("host-terminal").toFile()
        try {
            MockWebServer().use { site ->
                val url = site.url("/").toString()
                val ledger = HostDelivery(root, url, "synthetic")
                val client = RemoteClient(url, "synthetic", OkHttpClient())
                client.hostTurn = true
                client.outbox = RemoteOutbox(root, url, "synthetic", { true }) {}
                client.terminalReceived = ledger::received
                site.enqueue(MockResponse().setBody("""{"hostV1":true,"presenceV1":true,"presenceSeq":7,
                    "presenceAccepted":true,"messages":[]}"""))
                assertTrue(client.poll(true, 7, true).hostV1)
                assertTrue(ledger.prepare(7, "local_synthetic_token"))
                assertTrue(ledger.begin(7, "local_synthetic_token"))
                ledger.complete(7)
                fun send(response: String, state: String) {
                    site.enqueue(MockResponse().setBody(response))
                    client.reply(7, "synthetic", emptyList(), emptyList(), state)
                    assertEquals(1, ledger.unresolved())
                }
                send("""{"ok":true,"terminalReceived":true}""", "running")
                send("""{"ok":true}""", "done")
                assertEquals(1, client.outbox!!.count)
                send("", "done")
                assertEquals(1, client.outbox!!.count)
                send("""{"ok":true,"terminalReceived":false}""", "done")
                client.resendReplies()
                assertEquals(1, client.outbox!!.count)
                send("not JSON", "done")
                assertEquals(1, client.outbox!!.count)
                // 进程重启且站点版本未知：仍按入队时协商的协议核对终稿。
                val restarted = RemoteClient(url, "synthetic", OkHttpClient())
                restarted.outbox = RemoteOutbox(root, url, "synthetic", { true }) {}
                restarted.terminalReceived = ledger::received
                site.enqueue(MockResponse().setBody("{}"))
                restarted.resendReplies()
                assertEquals(1, restarted.outbox!!.count)
                site.enqueue(MockResponse().setBody("""{"ok":true,"terminalReceived":true}"""))
                restarted.resendReplies()
                assertEquals(0, ledger.unresolved())
                assertEquals(0, restarted.outbox!!.count)
                assertEquals(8, site.requestCount)
                repeat(8) { assertFalse(site.takeRequest().body.readUtf8().contains("_kavi_local")) }
            }
        } finally { root.deleteRecursively() }
    }
}
