package com.jack.ai.data

import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteMessage
import com.jack.ai.data.integrations.RemoteModels
import com.jack.ai.data.integrations.RemoteModes
import com.jack.ai.data.integrations.RemoteModeLease
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class RemoteModesTest {
    @Test fun originAndModeSurviveReloadAndCannotBeReinterpreted() {
        val msg = RemoteMessage(1L, "x", "你好", emptyList())
        val chat = RemoteModes.conversation(null, msg.copy(mode = "chat"))!!
        val work = RemoteModes.conversation(null, msg.copy(mode = "work"))!!
        val legacy = Json.decodeFromString(Conversation.serializer(), """{"id":"remote-x"}""")
        assertEquals("remote-x", chat.id)
        assertTrue(Settings().lightChat(chat, null))
        assertFalse(chat.work)
        assertTrue(work.work)
        assertFalse(work.isChat())
        assertFalse(legacy.isChat())
        assertFalse(legacy.work)
        assertTrue(Conversation(id = "local").isChat())
        assertFalse(Conversation(id = "local", work = true).isChat())
        assertFalse(Conversation(id = INBOX_ID).isChat())
        // 固定写入前的时间戳：默认值会读墙钟，默认 Json 可能恰好省略同毫秒的 updatedAt。
        val fixtures = listOf(chat, work, legacy).mapIndexed { index, c -> c.copy(updatedAt = index + 1L) }
        for (c in fixtures) {
            val saved = Json.decodeFromString(Conversation.serializer(), Json.encodeToString(Conversation.serializer(), c))
            for (mode in listOf("chat", "work", null, "unknown")) {
                val next = RemoteModes.conversation(saved, msg.copy(mode = mode))
                if (mode == c.remoteMode) assertEquals(c, next) else assertNull(next)
            }
        }
        assertNull(RemoteModes.conversation(null, msg.copy(mode = "unknown")))
    }

    @Test fun runtimeChecksMatchAdvertisedTools() {
        val names = listOf("web_search", "read_webpage", "phone", "phone_data", "phone_files", "settings",
            "run_code", "use_skill", "write_file", "start_work", "create_goal", "ask_user")
        val all = JsonArray(names.map { Json.parseToJsonElement("""{"function":{"name":"$it"}}""") })
        val chat = RemoteModes.tools("chat", true, all)
        assertEquals(names.take(2), names.filter { RemoteModes.canExecute("chat", chat, it) })
        assertFalse(RemoteModes.canExecute("chat", null, "web_search"))
        val work = RemoteModes.tools("work", false, all)
        assertTrue(RemoteModes.canExecute("work", work, "write_file"))
        for (name in listOf("phone", "start_work", "create_goal", "ask_user", "not_offered"))
            assertFalse(RemoteModes.canExecute("work", work, name))
        assertTrue(RemoteModes.canExecute("work", RemoteModes.tools("work", true, all), "phone"))
        assertSame(all, RemoteModes.tools(null, true, all))
    }

    @Test fun activeWorkKeepsControlsDuringRefreshFailureButNotAfterRevocation() {
        val lease = RemoteModeLease()
        assertFalse(lease.enabled(0))
        lease.advertised(true, 1)
        lease.started()
        assertTrue(lease.enabled(180_000))
        assertFalse(RemoteModeLease().enabled(180_000))
        lease.finished()
        assertFalse(lease.enabled(180_000))
        lease.advertised(true, 180_001)
        lease.started()
        lease.advertised(false, 180_002)
        assertFalse(lease.enabled(180_003))
        lease.finished()
    }

    @Test fun pollOnlyOptsInAfterPositiveNegotiation() {
        MockWebServer().use { site ->
            val client = RemoteClient(site.url("/").toString(), "local-only", OkHttpClient())
            val caps = RemoteModels(Settings(), false).capabilities()
            assertEquals(Json.parseToJsonElement("""["chat","work"]"""), caps["modes"])
            for (enabled in listOf(false, true)) {
                site.enqueue(MockResponse().setBody(if (enabled) """{"ok":true,"features":["conversationModes"]}""" else """{"ok":true}"""))
                site.enqueue(MockResponse().setBody("""{"messages":[{"id":1,"mode":"work","modelRef":"selected"},{"id":2}]}"""))
                val result = client.poll(client.capabilities(caps)).messages
                assertEquals("selected", result.first().modelRef)
                assertNull(result.last().mode)
                if (enabled) assertEquals("work", result.first().mode)
                else assertNull(RemoteModes.conversation(null, result.first()))
                assertEquals("/api/device/capabilities", site.takeRequest().path)
                assertEquals("/api/device/poll?protocol=" + if (enabled) "5" else "4", site.takeRequest().path)
            }
        }
    }
}
