package com.jack.ai.api

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * SIWC 常连接只复用传输。每一步发送完整的本地上下文，不从服务端借用上一次回答。
 * 连接不可用时只在尚未发送生成请求的阶段退回 HTTP。
 */
internal object ResponsesSocket {
    /** 关掉就全走 HTTP（服务明确不支持时自动关；测试里也关）。 */
    @Volatile var enabled = true

    /** 这次没走常连接（连不上、正忙），调用方改走 HTTP。还没发出任何内容。 */
    class Unavailable(msg: String) : Exception(msg)

    private const val MAX_AGE_MS = 55 * 60_000L
    private val json = Json { ignoreUnknownKeys = true }

    private const val MAX_CONNS = 6

    private class Conn(
        val ws: WebSocket,
        val client: OkHttpClient,
        val url: String,
        val headers: Map<String, String>,
        val opened: Long,
        val inbox: Channel<String>,
        val gone: java.util.concurrent.atomic.AtomicBoolean,
    ) {
        var busy = false
        var retired = false
    }

    private val pool = mutableListOf<Conn>()
    private var opening = 0

    internal fun reset() = synchronized(pool) { pool.toList().forEach(::dropLocked) }
    internal fun size() = synchronized(pool) { pool.size }

    suspend fun send(
        client: OkHttpClient,
        req: NativeRequest,
        idleMs: Long,
        emit: suspend (StreamEvent) -> Unit,
    ) {
        if (!enabled) throw Unavailable("off")
        val body = json.parseToJsonElement(req.body) as? JsonObject ?: throw Unavailable("body")
        val c = acquire(client, req)
        var done = false
        try {
            val msg = JsonObject(body - "stream" - "previous_response_id" +
                ("type" to JsonPrimitive("response.create")))
            if (!c.ws.send(msg.toString())) throw IOException("和 ChatGPT 的连接断了")
            val parser = ResponsesApi.Parser((body["model"] as? JsonPrimitive)?.content.orEmpty())
            var emitted = false
            while (!parser.finished) {
                val r = withTimeoutOrNull(if (emitted) idleMs else 300_000L) { c.inbox.receiveCatching() }
                    ?: throw IOException("回答传到一半卡住了（${idleMs / 1000} 秒没有新内容）")
                val text = r.getOrNull() ?: throw (r.exceptionOrNull() as? IOException
                    ?: IOException("和 ChatGPT 的连接断了", r.exceptionOrNull()))
                for (ev in parser.feed("data: $text")) { emitted = true; emit(ev) }
            }
            done = true
        } finally {
            synchronized(pool) {
                if (done && !c.retired) c.busy = false else dropLocked(c)
            }
        }
    }

    private suspend fun acquire(client: OkHttpClient, req: NativeRequest): Conn {
        val now = System.currentTimeMillis()
        synchronized(pool) {
            pool.filter { !it.busy && (it.gone.get() || now - it.opened >= MAX_AGE_MS) }.forEach(::dropLocked)
            pool.filter {
                it.client === client && it.url == req.url &&
                    it.headers["Authorization"] != req.headers["Authorization"]
            }.forEach { if (it.busy) it.retired = true else dropLocked(it) }
            val free = pool.filter { !it.busy && !it.retired }
            val pick = free.firstOrNull { it.client === client && it.url == req.url && it.headers == req.headers }
            if (pick != null) { pick.busy = true; return pick }
            if (pool.size + opening >= MAX_CONNS) {
                val spare = free.minByOrNull { it.opened } ?: throw Unavailable("busy")
                dropLocked(spare)
            }
            opening++
        }
        var created: Conn? = null
        try {
            return connect(client, req).also { created = it }
        } finally {
            synchronized(pool) {
                opening--
                created?.let { it.busy = true; pool += it }
            }
        }
    }

    private fun dropLocked(c: Conn) {
        pool.remove(c)
        c.ws.cancel()
        c.inbox.cancel()
    }

    private suspend fun connect(client: OkHttpClient, req: NativeRequest): Conn {
        val url = req.url.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        val inbox = Channel<String>(Channel.UNLIMITED)
        val gone = java.util.concurrent.atomic.AtomicBoolean()
        val opened = CompletableDeferred<Result<Unit>>()
        val request = Request.Builder().url(url).apply { req.headers.forEach { (k, v) -> header(k, v) } }
            .header("OpenAI-Beta", "responses_websockets=2026-02-06")
            .build()
        val ws = client.newBuilder().pingInterval(20, TimeUnit.SECONDS).build().newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                com.jack.ai.data.integrations.ChatGptUsage.seeHeaders(response.headers.toMap())
                opened.complete(Result.success(Unit))
            }
            override fun onMessage(webSocket: WebSocket, text: String) { inbox.trySend(text) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                gone.set(true)
                inbox.close(IOException("ChatGPT 关掉了连接（$code）"))
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { gone.set(true); inbox.close(IOException("ChatGPT 关掉了连接（$code）")) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code ?: 0
                response?.close()
                if (!opened.isCompleted) {
                    // 服务不认常连接（404、426、400 之类）：这次进程里不再试；401、429 是令牌、额度的事，下次再试
                    if (code in 400..499 && code != 401 && code != 408 && code != 429) enabled = false
                    opened.complete(Result.failure(Unavailable("handshake $code: ${t.message}")))
                }
                gone.set(true)
                inbox.close(t as? IOException ?: IOException(t.message, t))
            }
        })
        var connected = false
        try {
            val r = withTimeoutOrNull(20_000L) { opened.await() }
            if (r == null || r.isFailure) {
                throw Unavailable(r?.exceptionOrNull()?.message ?: "handshake timeout")
            }
            connected = true
            return Conn(ws, client, req.url, req.headers.toMap(), System.currentTimeMillis(), inbox, gone)
        } finally {
            if (!connected) { ws.cancel(); inbox.cancel() }
        }
    }
}
