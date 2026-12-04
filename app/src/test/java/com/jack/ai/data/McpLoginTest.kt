package com.jack.ai.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread
import com.jack.ai.data.integrations.McpLogin
import com.jack.ai.data.integrations.McpServer

class McpLoginTest {
    /** 只回一次的本机小服务：记下收到的请求正文。 */
    private fun oneShot(body: String, got: StringBuilder): ServerSocket {
        val server = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            server.accept().use { s ->
                val input = s.getInputStream().bufferedReader()
                var len = 0
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", true)) len = line.substringAfter(':').trim().toInt()
                }
                got.append(CharArray(len).also { input.read(it, 0, len) })
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
            }
        }
        return server
    }

    @Test fun refreshesStaleTokenAndSavesIt() = runBlocking {
        val got = StringBuilder()
        val server = oneShot("""{"access_token":"new","expires_in":3600}""", got)
        val stale = """{"accessToken":"old","refreshToken":"r1","expiresAtMs":1,"clientId":"c","tokenEndpoint":"http://localhost:${server.localPort}/token"}"""
        var saved: McpServer? = null
        McpLogin.save = { saved = it }
        try {
            val s = McpLogin.fresh(McpServer(name = "n", url = "http://localhost/mcp", oauth = stale, route = "direct"))
            val t = McpLogin.tokens(s)!!
            assertEquals("new", t.accessToken)
            assertEquals("r1", t.refreshToken)  // 服务没给新的就沿用旧的
            assertEquals(s, saved)
            assertTrue(got.toString(), got.contains("grant_type=refresh_token"))
        } finally { McpLogin.save = null; server.close() }
    }

    @Test fun runningReplyHoldingTheOldTokenUsesTheRenewedOne() = runBlocking {
        val got = StringBuilder()
        val server = oneShot("""{"access_token":"new","refresh_token":"r2","expires_in":3600}""", got)
        val stale = """{"accessToken":"old","refreshToken":"r1","expiresAtMs":1,"clientId":"c","tokenEndpoint":"http://localhost:${server.localPort}/token"}"""
        val held = McpServer(id = "held", name = "n", url = "http://localhost/mcp", oauth = stale, route = "direct")
        try {
            McpLogin.fresh(held)
            // 回答开头拿的设置还是旧令牌：再用时直接拿续过的，不拿用过的 r1 再去续（这个小服务也只接一次）
            val again = McpLogin.tokens(McpLogin.fresh(held))!!
            assertEquals("new", again.accessToken)
            assertEquals("r2", again.refreshToken)
            // 之后重新登录过（设置里那份过期更晚）：照用设置里的
            val login = held.copy(oauth = """{"accessToken":"login","refreshToken":"r9","expiresAtMs":${Long.MAX_VALUE / 2},"clientId":"c","tokenEndpoint":"x"}""")
            assertEquals("login", McpLogin.tokens(McpLogin.fresh(login))!!.accessToken)
        } finally { McpLogin.renewed.remove("held"); server.close() }
    }
}
