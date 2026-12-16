package com.jack.ai.api

import android.util.JsonReader
import android.util.JsonToken
import com.jack.ai.data.Endpoint
import com.jack.ai.data.Price
import com.jack.ai.data.Pricing
import com.jack.ai.data.Settings
import com.jack.ai.data.ThinkLevel
import com.jack.ai.data.endpoint
import com.jack.ai.data.integrations.GptApiPrice
import com.jack.ai.data.knownCacheHit
import com.jack.ai.data.modelChoices
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.StringReader
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 一次玩家授权只对应一个固定请求：不经过 Agent、备用模型、重试或工具执行器。 */
internal object StudioAiTransport {
    class Failure(val code: String, val usage: StreamEvent.Usage? = null, val costYuan: Double? = null) : Exception(code) {
        val providerReportedCost: Boolean get() = costYuan != null && usage?.exactCost != null
    }
    class Result(val body: JSONObject, val usage: StreamEvent.Usage?, val costYuan: Double?) {
        val providerReportedCost: Boolean get() = costYuan != null && usage?.exactCost != null
    }
    class Prepared(
        val reserveYuan: Double, val maxOutputTokens: Int, val promptBound: Int,
        internal val ep: Endpoint, internal val payload: NativeRequest, internal val json: Boolean,
        internal val names: Set<String>, internal val ceiling: Price,
    ) {
        internal val submitted = AtomicBoolean()
    }

    private val http by lazy {
        modelHttp.newBuilder().retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .callTimeout(120, TimeUnit.SECONDS).build()
    }

    // Settings.endpoint 本身也接受未勾选的型号，所以只能从 modelChoices 出发。不向网页传服务和密钥。
    fun models(settings: Settings): List<Endpoint> = settings.modelChoices().mapNotNull { choice ->
        settings.endpoint(choice.key)?.copy(fallbacks = emptyList())?.takeIf { price(it) != null }
    }.distinctBy { it.key }

    private fun Endpoint.openAiRate() =
        if (baseUrl.toHttpUrlOrNull()?.host == "api.openai.com" && (model == "gpt-6-luna" || model == "gpt-6.3-astra"))
            GptApiPrice.rateOf(model) else null

    // 套餐 Responses 不支持要求的硬输出上限。未知单价、未定价的转发站不能当免费服务。
    private fun price(ep: Endpoint): Price? {
        if (ep.chatgpt || ep.apiKey.isBlank() || ep.apiKey.length > 4096 || ep.model.isBlank() ||
            ep.apiKey in ep.model || ep.apiKey.any { it.code !in 32..126 }) return null
        val url = ep.baseUrl.toHttpUrlOrNull() ?: return null
        if ((!url.isHttps && url.host !in setOf("127.0.0.1", "localhost", "::1")) ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null) return null
        if (ep.deepseek) return if (url.host == "api.deepseek.com") Pricing.legacyPrice(ep.model) else null
        // 直连 OpenAI 的模型列表不带价；按长上下文档和 1.25 倍写缓存计预留。
        ep.openAiRate()?.let { rate ->
            val input = rate.longInput * 1.25 * Pricing.USD_TO_CNY
            return Price(input, input, rate.longOutput * Pricing.USD_TO_CNY)
        }
        return ep.price?.takeIf { it.hit.isFinite() && it.hit >= 0 && it.miss.isFinite() && it.miss > 0 && it.out.isFinite() && it.out > 0 }
    }

    private fun valid(ok: Boolean) { if (!ok) throw Failure("invalid_request") }

    /** 在普通 JSONObject 递归解析前就限制嵌套深度，避免网页工具 schema 挤爆主线程调用栈。 */
    fun packet(raw: String): JSONObject? = try { checked(raw) } catch (_: Failure) { null }

    fun prepare(ep: Endpoint, input: JSONObject): Prepared {
        val price = price(ep) ?: throw Failure("unavailable")
        val limit = when (val n = input.opt("maxOutputTokens")) {
            null -> 512
            is Int -> n
            is Long -> if (n in 1..4096L) n.toInt() else throw Failure("invalid_request")
            else -> throw Failure("invalid_request")
        }
        val format = if (!input.has("responseFormat")) "text" else input.opt("responseFormat")
        valid(limit in 1..4096 && (format == "text" || format == "json"))
        val json = format == "json"
        val messages = input.optJSONArray("messages") ?: throw Failure("invalid_request")
        valid(messages.length() in 1..32 && input.toString().toByteArray().size <= 96 * 1024)
        val turns = mutableListOf<JsonObject>()
        if (json) turns += buildJsonObject {
            put("role", "system"); put("content", "Return only a valid JSON object, with no Markdown or extra text.")
        }
        var user = false
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: throw Failure("invalid_request")
            val role = m.opt("role") as? String ?: throw Failure("invalid_request")
            val content = m.opt("content") as? String ?: throw Failure("invalid_request")
            valid((role == "user" || role == "assistant" || role == "system" && i == 0) && content.isNotBlank())
            if (role == "user") user = true
            turns += buildJsonObject { put("role", role); put("content", content) }
        }
        valid(user)
        val names = mutableSetOf<String>()
        valid(!input.has("tools") || input.opt("tools") is JSONArray)
        val tools = input.optJSONArray("tools")?.takeIf { it.length() > 0 }?.let { list ->
            valid(list.length() <= 8)
            JsonArray(List(list.length()) { i ->
                val fn = list.optJSONObject(i) ?: throw Failure("invalid_request")
                val name = fn.opt("name") as? String ?: throw Failure("invalid_request")
                val params = fn.optJSONObject("parameters") ?: throw Failure("invalid_request")
                valid(name.matches(Regex("[a-zA-Z_][a-zA-Z0-9_-]{0,63}")) && names.add(name) &&
                    params.opt("type") == "object" && (!fn.has("description") || fn.opt("description") is String))
                buildJsonObject {
                    put("type", "function")
                    putJsonObject("function") {
                        put("name", name); put("description", fn.optString("description", ""))
                        put("parameters", Json.parseToJsonElement(params.toString()))
                    }
                }
            })
        }
        val request = when (ApiFormat.of(ep)) {
            ApiFormat.ANTHROPIC -> {
                val native = AnthropicApi.request(ep, turns, ThinkLevel.OFF, tools, true, limit)
                // 不允许服务端自动换模型，不主动创建另收费的缓存。
                native.copy(headers = AnthropicApi.headers(ep, allowFallback = false),
                    body = JsonObject(Json.parseToJsonElement(native.body).jsonObject - "fallbacks" - "cache_control").toString())
            }
            ApiFormat.GEMINI -> {
                val native = GeminiApi.request(ep, turns, ThinkLevel.OFF, 1f, tools, true, json)
                val body = Json.parseToJsonElement(native.body).jsonObject
                val config = body.getValue("generationConfig").jsonObject
                native.copy(body = JsonObject(body + ("generationConfig" to JsonObject(config + ("maxOutputTokens" to JsonPrimitive(limit))))).toString())
            }
            ApiFormat.RESPONSES -> throw Failure("unavailable")
            ApiFormat.OPENAI -> {
                val body = buildJsonObject {
                    put("model", ep.model); put("messages", JsonArray(turns)); put("stream", true)
                    putJsonObject("stream_options") { put("include_usage", true) }
                    if (ep.baseUrl.toHttpUrlOrNull()?.host == "api.openai.com") {
                        put("max_completion_tokens", limit)
                        put("service_tier", "default")
                        put("store", false)
                    }
                    else put("max_tokens", limit)
                    if (ep.deepseek) putJsonObject("thinking") { put("type", "disabled") }
                    else if (ep.model.substringAfterLast('/') == "gpt-6-luna") put("reasoning_effort", "none")
                    else if (ep.openAiRate() != null && ep.model == "gpt-6.3-astra") put("reasoning_effort", "low")
                    else ThinkDialect.put(this, ThinkDialect.of(ep), false)
                    if (json) putJsonObject("response_format") { put("type", "json_object") }
                    if (tools != null) put("tools", tools)
                }
                NativeRequest(ep.baseUrl.trimEnd('/') + "/chat/completions", mapOf("Authorization" to "Bearer " + ep.apiKey), body.toString())
            }
        }
        // 整个请求体的 UTF-8 字节数 + 协议开销，不拿字符数 / 4 低估。预留不是服务商报价。
        val prompt = request.body.toByteArray().size + 1024 + 32 * turns.size
        val reserve = Pricing.cost(price, prompt, if (price.hit > price.miss) prompt else 0, limit)
        valid(reserve.isFinite() && reserve > 0)
        return Prepared(reserve, limit, prompt, ep, request, json, names, price)
    }

    suspend fun generate(req: Prepared, onDelta: (String) -> Unit): Result = suspendCancellableCoroutine { cont ->
        if (!req.submitted.compareAndSet(false, true)) throw Failure("duplicate")
        val bytes = req.payload.body.toByteArray()
        val writing = AtomicBoolean()
        val request = Request.Builder().url(req.payload.url).apply {
            req.payload.headers.forEach { (k, v) -> header(k, v) }
            header("Accept", "text/event-stream")
        }.post(object : RequestBody() {
            override fun contentType() = "application/json".toMediaType()
            override fun contentLength() = bytes.size.toLong()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) { writing.set(true); sink.write(bytes) }
        }).build()
        val call = http.newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        if (!cont.isActive) return@suspendCancellableCoroutine
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                val offline = !writing.get() && (e is UnknownHostException || e is ConnectException || e is NoRouteToHostException)
                cont.resumeWithException(Failure(if (offline) "offline" else "ambiguous"))
            }
            override fun onResponse(call: Call, response: Response) {
                val stream = Answer(req) { if (cont.isActive) onDelta(it) }
                try {
                    response.use { resp ->
                        if (!resp.isSuccessful) throw Failure(if (resp.code in 400..499) "rejected" else "ambiguous")
                        val source = resp.body?.source() ?: throw Failure("ambiguous")
                        var bytesRead = 0
                        while (!source.exhausted()) {
                            if (!cont.isActive) return
                            val line = source.readUtf8LineStrict(512L * 1024)
                            bytesRead += line.length + 1
                            if (bytesRead > 4_000_000) throw Failure("invalid_response")
                            if (line.startsWith("data:") && stream.feed(line)) break
                        }
                    }
                    cont.resume(stream.result())
                } catch (e: Exception) {
                    cont.resumeWithException(stream.failure((e as? Failure)?.code ?: "ambiguous"))
                }
            }
        })
    }

    private class Suggestion(var name: String = "", val args: StringBuilder = StringBuilder())
    private enum class ChatWire { OPENAI, DEEPSEEK, COMPATIBLE }

    private class Answer(private val req: Prepared, private val onDelta: (String) -> Unit) {
        val ep = req.ep
        private val host = ep.baseUrl.toHttpUrlOrNull()?.host
        private val wire = when (host) {
            "api.openai.com" -> ChatWire.OPENAI
            "api.deepseek.com" -> ChatWire.DEEPSEEK
            else -> ChatWire.COMPATIBLE
        }
        private val parser = when (ApiFormat.of(ep)) {
            ApiFormat.GEMINI -> GeminiApi.Parser()
            ApiFormat.ANTHROPIC -> AnthropicApi.Parser()
            else -> null
        }
        private val text = StringBuilder()
        private val calls = sortedMapOf<Int, Suggestion>()
        private var finish = ""
        private var ended = false
        private var complete = false
        private var usage: StreamEvent.Usage? = null
        private var chatUsageFrame: JsonObject? = null
        private var emitted = 0
        private val price = if (ep.deepseek) Pricing.priceAt(ep, System.currentTimeMillis()) ?: req.ceiling else req.ceiling
        private var cacheWrites: Int? = null
        private fun cost(): Double? = usage?.let {
            val rate = ep.openAiRate()
            if (rate == null) it.exactCost ?: Pricing.cost(price, it.promptTokens, it.cacheHit ?: 0, it.completionTokens)
            else {
                // 写入价替代普通输入价，并非叠加；没有写入明细时，非命中的输入按最高写入价估算。
                val hit = it.cacheHit ?: 0
                val long = it.promptTokens > GptApiPrice.LONG_CONTEXT
                val left = it.promptTokens - hit
                val writes = cacheWrites?.takeIf { n -> n in 0..left } ?: left
                (hit * (if (long) rate.longCached else rate.cached) +
                    (left + 0.25 * writes) * (if (long) rate.longInput else rate.input) +
                    it.completionTokens * (if (long) rate.longOutput else rate.output)) * Pricing.USD_TO_CNY / 1_000_000.0
            }
        }?.takeIf { it.isFinite() && it >= 0 }
        // 已消费额度的中间快照不能当作最终账单。断流、解析异常等不确定情况保留整笔预留。
        fun failure(code: String) = if (complete) Failure(code, usage, cost()) else Failure(code)

        private fun accept(ev: StreamEvent) {
            when (ev) {
                is StreamEvent.Text -> if (ev.content.isNotEmpty()) {
                    if (text.length + ev.content.length > 256_000) throw Failure("invalid_response")
                    text.append(ev.content)
                    // 即使兼容服务把请求密钥原样回显、分散在两帧里，也不转交网页。
                    if (text.indexOf(ep.apiKey, emitted) >= 0) throw Failure("invalid_response")
                    var end = text.length
                    for (i in maxOf(emitted, end - ep.apiKey.length + 1) until end) {
                        if (text.regionMatches(i, ep.apiKey, 0, end - i)) { end = i; break }
                    }
                    if (end > emitted) { onDelta(text.substring(emitted, end)); emitted = end }
                }
                is StreamEvent.ToolCall -> {
                    val suggestion = calls.getOrPut(ev.index) { Suggestion() }
                    suggestion.name += ev.name
                    suggestion.args.append(ev.arguments)
                    if (calls.size > 16 || suggestion.name.length > 64 || suggestion.args.length > 64_000) throw Failure("invalid_response")
                }
                is StreamEvent.Usage -> usage = ev.takeIf { it.promptTokens > 0 && it.completionTokens >= 0 }
                is StreamEvent.Finish, is StreamEvent.Carry -> Unit
            }
        }

        fun feed(line: String): Boolean {
            val raw = line.removePrefix("data:").trim()
            if (raw == "[DONE]") {
                if (parser != null || finish.isEmpty()) throw Failure("ambiguous")
                ended = true
                return true
            }
            val obj = Json.parseToJsonElement(raw).jsonObject
            if (obj["error"] is JsonObject) throw Failure("ambiguous")
            val native = parser
            if (native != null) return feedNative(native, line, obj)
            val choices = obj["choices"] as? JsonArray
            val frameUsage = obj["usage"] as? JsonObject
            if (finish.isNotEmpty()) {
                // OpenAI 独立用量帧在结束原因之后；DeepSeek 的用量和结束原因同帧。
                if (wire == ChatWire.DEEPSEEK || choices?.isEmpty() != true || frameUsage == null)
                    throw Failure("ambiguous")
                readChatUsage(frameUsage)
                return false
            }
            val choice = choices?.firstOrNull() as? JsonObject
            if (choice?.get("error") is JsonObject) throw Failure("ambiguous")
            val reason = choice?.get("finish_reason").str()
            if (reason.isNotEmpty()) {
                finish = reason
                if (frameUsage != null && wire != ChatWire.OPENAI) readChatUsage(frameUsage)
            }
            val delta = choice?.get("delta") as? JsonObject ?: return false
            accept(StreamEvent.Text("", delta["content"].str()))
            (delta["tool_calls"] as? JsonArray)?.forEach {
                val call = it.jsonObject
                val fn = call["function"] as? JsonObject
                accept(StreamEvent.ToolCall((call["index"] as? JsonPrimitive)?.intOrNull ?: 0, "",
                    fn?.get("name").str(), fn?.get("arguments").str()))
            }
            return false
        }

        private fun readChatUsage(frame: JsonObject) {
            val previous = chatUsageFrame
            if (previous != null) {
                if (frame != previous) throw Failure("ambiguous")
                return
            }
            chatUsageFrame = frame
            val p = (frame["prompt_tokens"] as? JsonPrimitive)?.intOrNull ?: return
            val c = (frame["completion_tokens"] as? JsonPrimitive)?.intOrNull ?: return
            val details = frame["prompt_tokens_details"] as? JsonObject
            cacheWrites = (details?.get("cache_write_tokens") as? JsonPrimitive)?.intOrNull
            val hit = (frame["prompt_cache_hit_tokens"] as? JsonPrimitive)?.intOrNull
                ?: (details?.get("cached_tokens") as? JsonPrimitive)?.intOrNull
            // BYOK 的 usage.cost 只反映 OpenRouter 自己收的费用，不代表第三方模型账单。
            val exact = if (host == "openrouter.ai" && frame["is_byok"] != JsonPrimitive(true))
                (frame["cost"] as? JsonPrimitive)?.doubleOrNull?.let { it * Pricing.USD_TO_CNY }
                    ?.takeIf { it.isFinite() && it >= 0 } else null
            accept(StreamEvent.Usage(p, c, hit.knownCacheHit(p), exactCost = exact))
        }

        private fun feedNative(native: SseParser, line: String, obj: JsonObject): Boolean {
            val anthropic = native is AnthropicApi.Parser
            val type = obj["type"].str()
            val reason = if (anthropic) {
                if (type == "message_delta") (obj["delta"] as? JsonObject)?.get("stop_reason").str() else ""
            } else {
                val candidate = (obj["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
                candidate?.get("finishReason").str()
            }
            if (finish.isNotEmpty() &&
                (reason.isNotEmpty() || type == "message_start" || type.startsWith("content_block_") ||
                    type == "message_delta" && obj["usage"] is JsonObject)) throw Failure("ambiguous")

            native.feed(line).forEach { event ->
                if (event is StreamEvent.Usage) {
                    // 原生解析器会暂存中途统计并把缺字段当 0；只有终态明确报告的 0 才算已知。
                    val u = obj[if (anthropic) "usage" else "usageMetadata"] as? JsonObject
                    val output = u?.get(if (anthropic) "output_tokens" else "candidatesTokenCount")
                    val reported = (output as? JsonPrimitive)?.intOrNull
                    val thoughts = if (anthropic || u?.containsKey("thoughtsTokenCount") != true) 0
                        else (u["thoughtsTokenCount"] as? JsonPrimitive)?.intOrNull
                    if (reason.isNotEmpty() && reported != null && reported >= 0 && thoughts != null && thoughts >= 0 &&
                        reported.toLong() + thoughts == event.completionTokens.toLong()) accept(event)
                } else accept(event)
            }
            // 聊天用的解析器可能把“有工具块”当成正常结束，工作室只按原始原因判断。
            if (reason.isNotEmpty()) finish = if (anthropic) when (reason) {
                "end_turn", "stop_sequence" -> "stop"
                "tool_use" -> "tool_calls"
                "max_tokens", "model_context_window_exceeded" -> "length"
                else -> "invalid"
            } else when (reason) {
                "STOP" -> "stop"
                "MAX_TOKENS" -> "length"
                else -> "invalid"
            }
            ended = native.finished
            return ended
        }

        fun result(): Result {
            // 兼容地址有只发 finish_reason 再正常结束 HTTP 的实现；断流异常不会进这里。
            if (finish.isEmpty() || (!ended && (parser != null || wire != ChatWire.COMPATIBLE)))
                throw Failure("ambiguous")
            complete = true
            if (finish == "length" || (usage?.completionTokens ?: 0) > req.maxOutputTokens) throw Failure("truncated")
            if (finish !in setOf("stop", "tool_calls") || (calls.isEmpty() && (finish == "tool_calls" || text.isBlank()))) throw Failure("invalid_response")
            val body = JSONObject().put("text", text.toString())
            val tools = JSONArray()
            for ((index, fn) in calls) {
                if (fn.name !in req.names) throw Failure("invalid_response")
                tools.put(JSONObject().put("id", "call_$index").put("name", fn.name).put("arguments", checked(fn.args.toString())))
            }
            body.put("toolCalls", tools)
            if (req.json && text.isNotBlank()) body.put("json", checked(text.toString()))
            if (ep.apiKey in body.toString()) throw Failure("invalid_response")
            body.put("usage", usage?.let { u ->
                JSONObject().put("promptTokens", u.promptTokens).put("completionTokens", u.completionTokens)
                    .put("totalTokens", u.promptTokens.toLong() + u.completionTokens)
            } ?: JSONObject.NULL)
            if (emitted < text.length) onDelta(text.substring(emitted))
            return Result(body, usage, cost())
        }
    }

    // Android 的 JSONObject(String) 也接受无引号、注释等；模型参数必须是完整 JSON 对象。
    private fun checked(raw: String): JSONObject = try {
        JsonReader(StringReader(raw)).use { reader ->
            fun read(depth: Int): Any {
                if (depth > 24) throw Failure("invalid_response")
                return when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> JSONObject().apply {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            val name = reader.nextName()
                            if (has(name)) throw Failure("invalid_response")
                            put(name, read(depth + 1))
                        }
                        reader.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> JSONArray().apply {
                        reader.beginArray()
                        while (reader.hasNext()) put(read(depth + 1))
                        reader.endArray()
                    }
                    JsonToken.STRING -> reader.nextString()
                    JsonToken.NUMBER -> reader.nextString().let { it.toLongOrNull() ?: it.toDouble() }
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
                    else -> throw Failure("invalid_response")
                }
            }
            val value = read(0)
            if (value !is JSONObject || reader.peek() != JsonToken.END_DOCUMENT) throw Failure("invalid_response")
            value
        }
    } catch (_: Exception) { throw Failure("invalid_response") }
}
