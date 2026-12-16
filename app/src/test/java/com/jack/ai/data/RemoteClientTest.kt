package com.jack.ai.data

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import com.jack.ai.data.integrations.ClaimResult
import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteOutbox
import com.jack.ai.data.integrations.RemoteSignal
import com.jack.ai.data.integrations.RemoteFile
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.nio.file.Files

/**
 * 和真的站点（remote-site/，本地用 `npx wrangler dev` 跑起来、不设 KAVI_KEY）走一遍：Kavi 认领站点 → 网页扫码配对 → 网页发消息带文件 → Kavi 取到、下载文件 → 问确认、网页回答 →
 * Kavi 写回答、传文件 → 网页看到。设了 REMOTE_SITE_URL 和 REMOTE_SITE_KEY 才测。
 */
class RemoteClientTest {
    private val base = System.getenv("REMOTE_SITE_URL").orEmpty()
    private val key = System.getenv("REMOTE_SITE_KEY").orEmpty()

    @Test fun heartbeatWorksOnOldSitesAndStalePollCannotDeliverAnything() {
        MockWebServer().use { site ->
            val c = RemoteClient(site.url("/").toString(), "fixture-key", OkHttpClient())
            site.enqueue(MockResponse().setBody("""{"messages":[{"id":1}]}"""))
            val old = c.poll(false, 40)
            assertEquals(null, old.presenceAccepted)
            assertEquals(1L, old.messages.single().id)
            assertEquals("/api/device/poll?protocol=4&presenceSeq=40", site.takeRequest().path)
            site.enqueue(MockResponse().setBody("""{"presenceV1":true,"presenceSeq":55,"presenceAccepted":false,"messages":[{"id":1}],"answers":[{"id":"x","ok":true}],"stops":[7]}"""))
            val stale = c.poll(true, 41)
            assertEquals(false, stale.presenceAccepted)
            assertEquals(55L, stale.presenceSeq)
            assertTrue(stale.messages.isEmpty() && stale.answers.isEmpty() && stale.stops.isEmpty())
            assertEquals("/api/device/poll?protocol=5&presenceSeq=41", site.takeRequest().path)
            site.enqueue(MockResponse().setBody("""{"presenceV1":true,"presenceSeq":56,"presenceAccepted":true,"messages":[]}"""))
            assertEquals(true, c.poll(true, 56).presenceAccepted)
            site.takeRequest()
            site.enqueue(MockResponse().setBody("""{"ok":true}"""))
            c.signal(57, RemoteSignal.STOPPED)
            val notice = site.takeRequest()
            assertEquals("/api/device/presence", notice.path)
            assertEquals("Bearer fixture-key", notice.getHeader("Authorization"))
            assertEquals("""{"seq":57,"state":"stopped"}""", notice.body.readUtf8())
            for (body in listOf("{}", """{"messages":[],"presenceV1":true,"presenceAccepted":true,"presenceSeq":57}""")) {
                site.enqueue(MockResponse().setBody(body))
                assertTrue(runCatching { c.poll(true, 58) }.exceptionOrNull() is IOException)
            }
            assertEquals(6, site.requestCount)
        }
    }

    @Test fun backgroundPolicyDefersOnlyTheFinalReplyWithoutSendingAnything() {
        val root = Files.createTempDirectory("deferred-outbox").toFile()
        try {
            MockWebServer().use { site ->
                val url = site.url("/").toString()
                fun queue() = RemoteOutbox(root, url, "synthetic-key", { true }) {}
                val client = RemoteClient(url, "synthetic-key", OkHttpClient()).apply { outbox = queue() }
                client.reply(7, "部分进度", emptyList(), emptyList(), "running", deferDelivery = true)
                assertEquals(0, client.outbox!!.count)
                client.reply(7, "已停止新步骤", emptyList(), emptyList(), "error", deferDelivery = true)
                assertEquals(0, site.requestCount)
                client.outbox = queue()
                assertEquals(1, client.outbox!!.count)
                site.enqueue(MockResponse().setBody("""{"ok":true}"""))
                client.resendReplies()
                client.resendReplies()
                assertEquals(1, site.requestCount)
                assertTrue(site.takeRequest().body.readUtf8().contains("已停止新步骤"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun onlyTheFinalPacketIsResentAfterReconnectingWithTheSameIdentity() {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            MockWebServer().use { site ->
                val url = site.url("/").toString()
                var connected = true
                fun queue() = RemoteOutbox(root, url, "local-key", { connected }) {}
                val client = RemoteClient(url, "local-key", OkHttpClient()).apply { outbox = queue() }
                site.enqueue(MockResponse().setResponseCode(503))
                runCatching { client.reply(7, "进度", emptyList(), emptyList(), "running") }
                assertEquals(0, client.outbox!!.count)
                site.takeRequest()
                site.enqueue(MockResponse().setResponseCode(503))
                client.reply(7, "最后的回答", listOf("步骤"), listOf(RemoteFile("k", "报告")), "done", "ref" to "模型")
                val body = site.takeRequest().body.readUtf8()
                client.outbox = queue()
                assertEquals(1, client.outbox!!.count)
                connected = false
                client.resendReplies()
                assertEquals(2, site.requestCount)
                connected = true
                site.enqueue(MockResponse().setBody("""{"ok":true}"""))
                client.resendReplies()
                client.resendReplies()
                assertEquals(3, site.requestCount)
                assertEquals(body, site.takeRequest().body.readUtf8())
                assertEquals(0, queue().count)
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun terminalPacketSurvivesAProcessExitDuringItsFirstPost() {
        val root = Files.createTempDirectory("in-flight-outbox").toFile()
        try {
            fun queue() = RemoteOutbox(root, "https://fixture.invalid", "offline", { true }) {}
            val payload = kotlinx.serialization.json.Json.parseToJsonElement("""{"reply_to":43,"state":"done","text":"合成结果"}""") as kotlinx.serialization.json.JsonObject
            val abandoned = runCatching {
                queue().finish(43, payload) { throw IllegalStateException("合成中断：刚开始发送") }
            }.exceptionOrNull()
            assertTrue(abandoned is IllegalStateException)

            val reopened = queue()
            val sent = mutableListOf<kotlinx.serialization.json.JsonObject>()
            reopened.flush { sent += it }
            reopened.flush { sent += it }
            assertEquals(listOf(payload), sent)
            assertEquals(0, queue().count)
        } finally { root.deleteRecursively() }
    }

    @Test fun deletedMessagesAndSwitchedAccountsDoNotReceiveOldFinalPackets() {
        val root = Files.createTempDirectory("outbox").toFile()
        try {
            fun queue(key: String) = RemoteOutbox(root, "https://fixture.invalid", key, { true }) {}
            val first = queue("a")
            val payload = kotlinx.serialization.json.buildJsonObject {}
            first.finish(1, payload) { throw RemoteOutbox.Rejected(404) }
            assertEquals(0, first.count)
            first.finish(2, payload) { throw IOException("断网") }
            assertEquals(1, first.count)
            val second = queue("b")
            assertEquals(0, second.count)
            second.flush { error("不应给新连接发送旧回答") }
            val file = root.walkTopDown().single { it.isFile }
            assertTrue(file.setLastModified(System.currentTimeMillis() - 25 * 60 * 60_000L))
            assertEquals(0, queue("a").count)
        } finally { root.deleteRecursively() }
    }

    @Test
    fun roundTrip() {
        assumeTrue("没设 REMOTE_SITE_URL，跳过", base.isNotEmpty())
        val http = OkHttpClient()
        val kavi = RemoteClient(base, key, http)
        assertTrue(kavi.claim() != ClaimResult.TAKEN)
        assertEquals(ClaimResult.ALREADY_MINE, kavi.claim())
        assertTrue(kavi.info().admin)
        assertTrue(kavi.ping() >= 3)

        // 朋友的手机：没邀请码、错的邀请码进不来；站长给的码能进，用过就作废；朋友不是站长
        val friend = RemoteClient(base, key + "-friend", http)
        assertEquals(ClaimResult.NEED_INVITE, friend.claim())
        assertEquals(ClaimResult.BAD_INVITE, friend.claim("AAAA-BBBB"))
        val inv = kavi.invite()
        assertEquals(ClaimResult.CLAIMED, friend.claim(inv.code.lowercase(), "小明"))
        assertEquals(ClaimResult.BAD_INVITE, RemoteClient(base, key + "-other", http).claim(inv.code))
        assertEquals(false, friend.info().admin)
        val buddy = kavi.members().single { it.name == "小明" }
        try { RemoteClient(base, "wrong", http).ping(); error("错的密钥不该连上") } catch (e: IOException) { assertTrue(e.message!!.contains("密钥")) }

        // 网页那边：扫码配对、传文件、发消息
        val jsonType = "application/json".toMediaType()
        val pairing = kavi.startPairing()
        assertEquals(6, pairing.code.length)
        val token = kavi.pairUrl(pairing.token).substringAfter("#t=")
        val login = http.newCall(Request.Builder().url("$base/api/pair").post("""{"token":"$token","name":"测试机"}""".toRequestBody(jsonType)).build()).execute()
        val cookie = login.header("set-cookie")!!.substringBefore(';'); login.close()
        val device = kavi.devices().first { it.name == "测试机" }
        fun web(path: String, body: String? = null, raw: ByteArray? = null) = http.newCall(Request.Builder().url("$base$path").header("cookie", cookie)
            .apply { if (body != null) post(body.toRequestBody(jsonType)) else if (raw != null) post(raw.toRequestBody("text/plain".toMediaType())) }.build()).execute().use { it.body!!.string() }
        while (kavi.poll().messages.isNotEmpty()) Unit
        val up = web("/api/upload?name=note.txt&type=text/plain", raw = "文件内容".toByteArray())
        web("/api/send", """{"text":"远程你好","files":[$up]}""")

        val p = kavi.poll()
        val m = p.messages.single()
        assertEquals("远程你好", m.text)
        val got = kavi.download(m.files.single(), File.createTempFile("remote", ".txt"))
        assertEquals("文件内容", got.readText())

        val ask = kavi.ask(m.id, "发邮件？", "给张三", "发送")
        val state = web("/api/state?conv=${m.conv}")
        assertTrue(state, state.contains("发邮件？"))
        web("/api/confirm", """{"id":"$ask","ok":true}""")
        assertEquals(mapOf(ask to true), kavi.poll().answers)

        val f = File.createTempFile("report", ".md").apply { writeText("# 报告") }
        val rf = kavi.upload(f, "text/markdown")
        kavi.reply(m.id, "答完了", listOf("查资料"), listOf(rf), "done")
        val after = web("/api/state?conv=${m.conv}")
        assertTrue(after, after.contains("答完了") && after.contains(rf.key) && after.contains("查资料"))

        // 朋友看不到站长的消息，也回不了；站长移出朋友后，朋友的密钥作废
        assertTrue(friend.poll().messages.isEmpty())
        try { friend.reply(m.id, "偷答", emptyList(), emptyList(), "done"); error("别人的消息不该能回") } catch (e: IOException) { assertTrue(e.message!!.contains("404")) }
        kavi.removeMember(buddy.id)
        try { friend.ping(); error("移出后不该连上") } catch (e: IOException) { assertTrue(e.message!!.contains("密钥")) }

        // 踢掉以后网页就用不了
        kavi.revoke(device.id)
        val kicked = http.newCall(Request.Builder().url("$base/api/state").header("cookie", cookie).build()).execute().use { it.code }
        assertEquals(401, kicked)
    }
}
