package com.jack.ai.api

import android.app.Application
import com.jack.ai.data.Price
import com.jack.ai.data.Provider
import com.jack.ai.data.ProviderModel
import com.jack.ai.data.Settings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
}
