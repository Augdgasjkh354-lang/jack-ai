package com.jack.ai.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections

/** 常连接只共享传输，每次都发送本地完整上下文。 */
class ResponsesSocketTest {
    private fun o(s: String) = Json.parseToJsonElement(s).jsonObject
    private val dev = o("""{"type":"message","role":"developer","content":[{"type":"input_text","text":"你是 Kavi"}]}""")
    private val u1 = o("""{"type":"message","role":"user","content":[{"type":"input_text","text":"查天气"}]}""")
    private val call = o("""{"type":"function_call","call_id":"c1","name":"web_search","arguments":"{}"}""")
    private val slowSocket = CompletableDeferred<WebSocket>()
    private val out = o("""{"type":"function_call_output","call_id":"c1","output":"晴"}""")
    private lateinit var server: MockWebServer
    private val client = OkHttpClient()
    private val got: MutableList<JsonObject> = Collections.synchronizedList(mutableListOf())

    @Before fun setUp() {
        ResponsesSocket.reset(); ResponsesSocket.enabled = true
        server = MockWebServer()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            var n = 0
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = o(text); got += m
                n++
                if ("慢" in text) { slowSocket.complete(webSocket); return }
                if ("用工具" in text && m["input"]!!.jsonArray.last().jsonObject["type"]?.jsonPrimitive?.content != "function_call_output") {
                    webSocket.send("""{"type":"response.output_item.added","output_index":0,"item":$call}""")
                    webSocket.send("""{"type":"response.completed","response":{"id":"r$n","usage":{"input_tokens":100,"output_tokens":5,"input_tokens_details":{"cached_tokens":90}}}}""")
                    return
                }
                webSocket.send("""{"type":"response.created","response":{"id":"r$n"}}""")
                webSocket.send("""{"type":"response.output_text.delta","output_index":0,"delta":"好$n"}""")
                webSocket.send("""{"type":"response.completed","response":{"id":"r$n","usage":{"input_tokens":100,"output_tokens":5,"input_tokens_details":{"cached_tokens":90}}}}""")
            }
        }))
        server.start()
    }

    @After fun tearDown() { ResponsesSocket.reset(); server.shutdown() }

    private fun req(vararg input: JsonElement) = NativeRequest(
        server.url("/v1/responses").toString(), mapOf("Authorization" to "Bearer t"),
        buildJsonObject { put("model", "gpt"); put("store", false); put("stream", true); put("input", JsonArray(input.toList())) }.toString(),
    )

    private fun send(r: NativeRequest): List<StreamEvent> = runBlocking {
        val evs = mutableListOf<StreamEvent>()
        ResponsesSocket.send(client, r, 5_000) { evs += it }
        evs
    }

    @Test fun followUpKeepsTheEntireLocalHistory() {
        val first = send(req(dev, u1))
        assertEquals(StreamEvent.Text("", "好1"), first[0])
        assertEquals(90, first.filterIsInstance<StreamEvent.Usage>().single().cacheHit)
        val assistant = o("""{"type":"message","role":"assistant","content":[{"type":"output_text","text":"好1"}]}""")
        val followUp = o("""{"type":"message","role":"user","content":[{"type":"input_text","text":"明天呢"}]}""")
        send(req(dev, u1, assistant, followUp))
        assertEquals(1, server.requestCount)
        assertEquals(2, got.size)
        assertEquals("response.create", got[1]["type"]!!.jsonPrimitive.content)
        assertFalse("stream" in got[1])
        assertNull(got[1]["previous_response_id"])
        assertEquals(listOf(dev, u1, assistant, followUp), got[1]["input"]!!.jsonArray.toList())
    }

    @Test fun toolResultKeepsItsCallAndOriginalPrompt() {
        val task = o("""{"type":"message","role":"user","content":[{"type":"input_text","text":"用工具"}]}""")
        val first = send(req(dev, task))
        assertEquals(StreamEvent.ToolCall(0, "c1", "web_search", "{}"), first.filterIsInstance<StreamEvent.ToolCall>().single())
        assertEquals(StreamEvent.Finish("tool_calls"), first.last())
        val final = send(req(dev, task, call, out))
        assertEquals(StreamEvent.Text("", "好2"), final.first())
        assertEquals(listOf(dev, task, call, out), got[1]["input"]!!.jsonArray.toList())
        assertNull(got[1]["previous_response_id"])
        assertEquals(1, server.requestCount)
    }

    @Test fun failureAfterDispatchIsNotFallback() {
        val isolated = MockWebServer().apply {
            enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) { webSocket.close(1011, "stopped") }
            }))
            start()
        }
        try {
            val failure = runCatching { send(req(dev, u1).copy(url = isolated.url("/v1/responses").toString())) }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertEquals(1, isolated.requestCount)
            assertEquals(0, ResponsesSocket.size())
        } finally { isolated.shutdown() }
    }

    @Test fun refusedHandshakeFallsBackToHttp() {
        val s = MockWebServer().apply { enqueue(MockResponse().setResponseCode(404)); start() }
        val r = NativeRequest(s.url("/v1/responses").toString(), mapOf("Authorization" to "Bearer t2"), """{"input":[]}""")
        var unavailable = false
        runBlocking {
            try { ResponsesSocket.send(OkHttpClient(), r, 5_000) {} } catch (e: ResponsesSocket.Unavailable) { unavailable = true }
        }
        assertTrue(unavailable)
        assertFalse(ResponsesSocket.enabled)
        s.shutdown()
    }

    @Test fun newTokenUsesASeparateSocket() {
        send(req(dev, u1))
        // 令牌换了，绝不复用先前授权的连接。
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                got += o(text)
                webSocket.send("""{"type":"response.completed","response":{"id":"z1","usage":{"input_tokens":10,"output_tokens":1}}}""")
            }
        }))
        val r = NativeRequest(server.url("/v1/responses").toString(), mapOf("Authorization" to "Bearer NEW"),
            buildJsonObject { put("model", "gpt"); put("store", false); put("stream", true); put("input", JsonArray(listOf(dev, u1, call, out))) }.toString())
        send(r)
        assertEquals(4, got.last()["input"]!!.jsonArray.size)
        assertEquals(2, server.requestCount)
        assertNull(got.last()["previous_response_id"])
        assertEquals(1, ResponsesSocket.size())
    }

    @Test fun parallelRequestsEachGetTheirOwnConnection() {
        // 第一个生成未结束时，第二个请求用另一条连接。
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                got += o(text)
                webSocket.send("""{"type":"response.completed","response":{"id":"b1","usage":{"input_tokens":10,"output_tokens":1}}}""")
            }
        }))
        val slow = o("""{"type":"message","role":"user","content":[{"type":"input_text","text":"慢"}]}""")
        val u2 = o("""{"type":"message","role":"user","content":[{"type":"input_text","text":"写周报"}]}""")
        send(req(dev, u2))
        runBlocking {
            val a = async(kotlinx.coroutines.Dispatchers.IO) { ResponsesSocket.send(client, req(dev, slow), 5_000) {} }
            val held = withTimeout(5_000) { slowSocket.await() }
            ResponsesSocket.send(client, req(dev, u1), 5_000) {}
            held.send("""{"type":"response.completed","response":{"id":"slow","usage":{"input_tokens":1,"output_tokens":1}}}""")
            a.await()
        }
        assertEquals(2, ResponsesSocket.size())
        assertEquals(3, got.size)
    }
}
