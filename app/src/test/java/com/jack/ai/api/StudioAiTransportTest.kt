package com.jack.ai.api

import android.app.Application
import com.jack.ai.data.Endpoint
import com.jack.ai.data.MODEL_FLASH
import com.jack.ai.data.Price
import com.jack.ai.data.Provider
import com.jack.ai.data.ProviderModel
import com.jack.ai.data.Settings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class StudioAiTransportTest {
    private val model = "gpt-6-luna"
    private val secret = "offline-test-key"
    private fun endpoint(site: MockWebServer) = StudioAiTransport.models(Settings(providers = listOf(
        Provider("game", "测试", site.url("/v1").toString(), secret,
            listOf(ProviderModel(model, price = Price(0.1, 1.0, 5.0)), ProviderModel("unknown"))),
    ))).single()

    private val chat = """{"messages":[{"role":"user","content":"库存"},{"role":"assistant","content":"3"},{"role":"user","content":"给出建议"}],"maxOutputTokens":128,"responseFormat":"json"}"""

    @Test fun reservesOnlyForConfiguredApiModelsAndPinsStandardPricing() {
        val models = listOf(ProviderModel("gpt-6.3-astra"), ProviderModel(model), ProviderModel("unknown"))
        val api = Provider("api", "API", "https://api.openai.com/v1", secret, models)
        val proxy = api.copy(id = "other", baseUrl = "https://unpriced.invalid")
        val plan = api.copy(id = "sub", baseUrl = com.jack.ai.data.CHATGPT_PROVIDER_URL)
        val offered = StudioAiTransport.models(Settings(providers = listOf(api, proxy, plan)))
        assertEquals(listOf("gpt-6.3-astra", model), offered.map { it.model })
        offered.forEach { ep ->
            val request = StudioAiTransport.prepare(ep, StudioAiTransport.packet(chat)!!)
            val body = JSONObject(request.payload.body)
            assertEquals("default", body.getString("service_tier"))
            assertFalse(body.has("prompt_cache_retention"))
            assertEquals(128, body.getInt("max_completion_tokens"))
            assertEquals(if (ep.model == model) "none" else "low", body.getString("reasoning_effort"))
            if (ep.model != model) assertEquals((request.promptBound * 20 + 128 * 60) * 7.1 / 1e6, request.reserveYuan, 1e-10)
        }
    }

    @Test fun sendsOnlyDeclaredFieldsAndReturnsConfirmedUsageAndSuggestions() = runBlocking {
        MockWebServer().use { site ->
            val ep = endpoint(site)
            val input = StudioAiTransport.packet(chat)!!.put("baseUrl", "https://not-the-model.invalid")
            input.put("tools", org.json.JSONArray("""[{"name":"restock","parameters":{"type":"object"}}]"""))
            val req = StudioAiTransport.prepare(ep, input)
            site.enqueue(MockResponse().setBody("""
                data: {"choices":[{"delta":{"content":"{\"n\":"}}]}
                data: {"choices":[{"delta":{"content":"3}","tool_calls":[{"index":0,"function":{"name":"restock","arguments":"{\"n\":"}}]}}]}
                data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"2}"}}]},"finish_reason":"tool_calls"}]}
                data: {"choices":[],"usage":{"prompt_tokens":180,"completion_tokens":22}}
                data: [DONE]
            """.trimIndent() + "\n\n"))
            val deltas = mutableListOf<String>()
            val result = StudioAiTransport.generate(req) { deltas.add(it) }
            val captured = site.takeRequest()
            val body = JSONObject(captured.body.readUtf8())
            assertEquals("Bearer $secret", captured.getHeader("Authorization"))
            assertEquals("/v1/chat/completions", captured.path)
            assertFalse(body.has("baseUrl"))
            assertEquals(model, body.getString("model"))
            assertEquals("none", body.getString("reasoning_effort"))
            assertEquals(128, body.getInt("max_tokens"))
            assertEquals(4, body.getJSONArray("messages").length())
            assertEquals(listOf("""{"n":""", "3}"), deltas)
            assertEquals(3, result.body.getJSONObject("json").getInt("n"))
            val call = result.body.getJSONArray("toolCalls").getJSONObject(0)
            assertEquals("restock", call.getString("name"))
            assertEquals(2, call.getJSONObject("arguments").getInt("n"))
            assertFalse(result.body.toString().contains(secret))
            assertEquals(202, result.body.getJSONObject("usage").getInt("totalTokens"))
            assertEquals(0.00029, result.costYuan!!, 1e-10)
            assertTrue(req.reserveYuan > result.costYuan)
            assertEquals(1, site.requestCount)
        }
    }

    @Test fun refusesReplayRedirectAndMalformedRepliesWithoutLeakingProviderDetails() = runBlocking {
        MockWebServer().use { site ->
            val ep = endpoint(site)
            fun prepared() = StudioAiTransport.prepare(ep, JSONObject(chat))
            suspend fun code(req: StudioAiTransport.Prepared): String {
                val e = try { StudioAiTransport.generate(req) { }; error("不应成功") }
                catch (e: StudioAiTransport.Failure) { e }
                assertFalse(e.toString().contains(secret))
                return e.code
            }
            site.enqueue(MockResponse().setResponseCode(307).setHeader("Location", site.url("/wrong")).setBody(secret))
            site.enqueue(MockResponse().setBody("""data: {"choices":[{"delta":{"content":"{n:2}"},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n"))
            site.enqueue(MockResponse().setResponseCode(401).setBody(secret))
            val req = prepared()
            assertEquals("ambiguous", code(req))
            assertEquals("duplicate", code(req))
            assertEquals("invalid_response", code(prepared()))
            assertEquals("rejected", code(prepared()))
            assertEquals(3, site.requestCount)
            assertNull(StudioAiTransport.packet("""{"a":1,"a":2}"""))
            assertNull(StudioAiTransport.packet("""{"a":""" + "[".repeat(25) + "1" + "]".repeat(25) + "}"))
        }
    }

    @Test fun billsOnlyFinalUsageEvenWhenFinalOutputIsInvalid() = runBlocking {
        MockWebServer().use { site ->
            val ep = endpoint(site)
            fun prepared() = StudioAiTransport.prepare(ep, JSONObject(chat))
            val partial = """data: {"choices":[{"delta":{"content":"{}"},"finish_reason":null}],"usage":{"prompt_tokens":5,"completion_tokens":1}}"""
            val stop = """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}"""
            suspend fun failure(body: String): StudioAiTransport.Failure {
                site.enqueue(MockResponse().setBody(body + "\n\n"))
                return try { StudioAiTransport.generate(prepared()) { }; error("不应成功") }
                catch (e: StudioAiTransport.Failure) { e }
            }
            val lost = failure(partial)
            assertEquals("ambiguous", lost.code)
            assertNull(lost.usage)
            assertNull(lost.costYuan)
            site.enqueue(MockResponse().setBody("$partial\n$stop\ndata: [DONE]\n\n"))
            val done = StudioAiTransport.generate(prepared()) { }
            assertNull(done.usage)
            assertNull(done.costYuan)
            val invalid = failure("""data: {"choices":[{"delta":{"content":"not JSON"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10000,"completion_tokens":12}}""" + "\ndata: [DONE]")
            assertEquals("invalid_response", invalid.code)
            assertEquals(12, invalid.usage!!.completionTokens)
            assertTrue(invalid.costYuan!! > prepared().reserveYuan)
            assertEquals(3, site.requestCount)
        }
    }

    private fun local(
        site: MockWebServer, baseUrl: String, id: String = model, deepseek: Boolean = false, tools: Boolean = false,
    ): StudioAiTransport.Prepared {
        val ep = Endpoint(baseUrl, secret, id, deepseek, vision = false, reasoning = false, price = Price(0.1, 1.0, 5.0))
        val input = JSONObject(chat).put("responseFormat", "text")
        if (tools) input.put("tools", JSONArray("""[{"name":"restock","parameters":{"type":"object"}}]"""))
        // 保留服务商识别、请求内容和计价，只把真正的网络地址换成本地。
        val req = StudioAiTransport.prepare(ep, input)
        return StudioAiTransport.Prepared(req.reserveYuan, req.maxOutputTokens, req.promptBound, ep,
            req.payload.copy(url = site.url("/stream").toString()), req.json, req.names, req.ceiling)
    }

    private fun MockWebServer.stream(vararg data: String) {
        enqueue(MockResponse().setHeader("Content-Type", "text/event-stream").setBody(
            data.joinToString(separator = "\n\n", postfix = "\n\n") { "data: $it" }
        ))
    }

    private suspend fun failure(req: StudioAiTransport.Prepared, code: String): StudioAiTransport.Failure {
        val err = try { StudioAiTransport.generate(req) {}; error("不应成功") }
        catch (e: StudioAiTransport.Failure) { e }
        assertEquals(code, err.code)
        return err
    }

    @Test fun chatRequiresImmutableEndAndProviderSpecificUsage() = runBlocking {
        MockWebServer().use { site ->
            fun openAi() = local(site, "https://api.openai.com/v1")
            fun deepSeek() = local(site, "https://api.deepseek.com", MODEL_FLASH, deepseek = true)
            fun compatible() = local(site, site.url("/v1").toString())
            val text = """{"choices":[{"delta":{"content":"库存"}}]}"""
            val stop = """{"choices":[{"finish_reason":"stop","delta":{}}]}"""
            val length = """{"choices":[{"finish_reason":"length"}]}"""
            val total = """{"choices":[],"usage":{"prompt_tokens":180,"completion_tokens":0}}"""
            val sameFrame = """{"choices":[{"finish_reason":"stop","delta":{}}],"usage":{"prompt_tokens":80,"completion_tokens":2}}"""

            site.stream(text, sameFrame, total, "[DONE]")
            val open = StudioAiTransport.generate(openAi()) {}
            assertEquals(180, open.usage!!.promptTokens)
            assertEquals(0, open.body.getJSONObject("usage").getInt("completionTokens"))
            assertTrue(open.costYuan!! > 0)
            assertFalse(open.providerReportedCost)

            site.stream(text, sameFrame, "[DONE]")
            val ds = StudioAiTransport.generate(deepSeek()) {}
            assertEquals(80, ds.usage!!.promptTokens)
            assertEquals(2, ds.usage!!.completionTokens)

            // 直连版本未收到约定结束标记时，即使收到用量也不能确认。
            site.stream(text, stop, total)
            assertNull(failure(openAi(), "ambiguous").usage)
            site.stream(text, sameFrame)
            assertNull(failure(deepSeek(), "ambiguous").usage)
            // 自定义兼容地址继续支持正常 HTTP EOF，且不把没有用量当零。
            site.stream(text, stop)
            assertNull(StudioAiTransport.generate(compatible()) {}.usage)

            site.stream(text, length, stop, total, "[DONE]")
            assertNull(failure(compatible(), "ambiguous").usage)
            site.stream(text, stop, text, "[DONE]")
            assertNull(failure(compatible(), "ambiguous").usage)
            site.stream(text, stop, total, total.replace("180", "10"), "[DONE]")
            assertNull(failure(compatible(), "ambiguous").usage)
            assertEquals(8, site.requestCount)
        }
    }

    @Test fun nativeStopReasonsWinOverToolSuggestions() = runBlocking {
        MockWebServer().use { site ->
            fun gemini() = local(site, "https://generativelanguage.googleapis.com", "gemini-3-flash-preview", tools = true)
            fun anthropic() = local(site, "https://api.anthropic.com", "claude-sonnet-5-5", tools = true)
            fun geminiEnd(reason: String, output: String) =
                """{"candidates":[{"finishReason":"$reason","content":{"parts":[{"functionCall":{"name":"restock","args":{"n":3}}}]}}],"usageMetadata":{"promptTokenCount":80$output}}"""
            val start = """{"type":"message_start","message":{"usage":{"input_tokens":12}}}"""
            val tool = """{"type":"content_block_start","index":0,"content_block":{"type":"tool_use","id":"toolu_1","name":"restock","input":{}}}"""
            val toolEnd = """{"type":"content_block_stop","index":0}"""
            fun anthropicEnd(reason: String, output: Int) =
                """{"type":"message_delta","delta":{"stop_reason":"$reason"},"usage":{"output_tokens":$output}}"""
            val end = """{"type":"message_stop"}"""

            site.stream(geminiEnd("MAX_TOKENS", ""","candidatesTokenCount":4"""))
            assertEquals(4, failure(gemini(), "truncated").usage!!.completionTokens)
            site.stream(geminiEnd("SAFETY", ""","candidatesTokenCount":0"""))
            assertEquals(0, failure(gemini(), "invalid_response").usage!!.completionTokens)
            site.stream(geminiEnd("STOP", ""))
            val normal = StudioAiTransport.generate(gemini()) {}
            assertEquals("restock", normal.body.getJSONArray("toolCalls").getJSONObject(0).getString("name"))
            assertNull(normal.usage) // 缺少字段不是明示为 0。

            site.stream(start, tool, toolEnd, anthropicEnd("refusal", 0), end)
            assertEquals(0, failure(anthropic(), "invalid_response").usage!!.completionTokens)
            site.stream(start, tool, toolEnd, anthropicEnd("tool_use", 3))
            assertNull(failure(anthropic(), "ambiguous").costYuan)
            site.stream(start, tool, toolEnd, anthropicEnd("tool_use", 3), end)
            assertEquals(3, StudioAiTransport.generate(anthropic()) {}.usage!!.completionTokens)
            assertEquals(6, site.requestCount)
        }
    }

    @Test fun distinguishesExplicitProviderZeroFromMissingCostAndByok() = runBlocking {
        MockWebServer().use { site ->
            fun prepared() = local(site, "https://openrouter.ai/api/v1", "openai/gpt-6-luna")
            val text = """{"choices":[{"delta":{"content":"库存"}}]}"""
            val stop = """{"choices":[{"finish_reason":"stop"}]}"""
            fun usage(fields: String) = """{"choices":[],"usage":{"prompt_tokens":30,"completion_tokens":1$fields}}"""
            site.stream(text, stop, usage(""","cost":0,"is_byok":false"""), "[DONE]")
            val zero = StudioAiTransport.generate(prepared()) {}
            assertEquals(0.0, zero.costYuan!!, 0.0)
            assertTrue(zero.providerReportedCost)
            for (fields in listOf("", ""","cost":0,"is_byok":true""")) {
                site.stream(text, stop, usage(fields), "[DONE]")
                val estimated = StudioAiTransport.generate(prepared()) {}
                assertTrue(estimated.costYuan!! > 0.0)
                assertFalse(estimated.providerReportedCost)
            }
            assertEquals(3, site.requestCount)
        }
    }
}
