package com.jack.ai.api

import com.jack.ai.chat.Agent
import com.jack.ai.data.Endpoint
import com.jack.ai.data.SkillTools
import com.jack.ai.data.ThinkLevel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class StudioImagesTest {
    private val draft = StudioImages.Draft(java.io.File("app/web/index.html"), "v1")
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    private val url = "data:image/png;base64,$png"
    private val frames = listOf("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mP4z8AAAAMBAQD3A0FDAAAAAElFTkSuQmCC", url)
    private val tools = JsonArray(listOf(SkillTools.APP_STUDIO))
    private fun parse(s: String) = Json.parseToJsonElement(s).jsonObject
    private fun call(id: String) = MockResponse().setBody(
        """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","function":{"name":"app_studio","arguments":"{\"action\":\"check\"}"}}]}}]}""" + "\n\ndata: [DONE]\n\n"
    )

    @Test(timeout = 15000) fun nativeFramesReachTheToolResultOnceAndNeverEnterHistory() = runBlocking {
        MockWebServer().use { site ->
            site.enqueue(call("visual"))
            site.enqueue(call("text"))
            site.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
            val ep = Endpoint(site.url("/").toString(), "test", "deepseek-flash", true, true, true)
            val shots = StudioImages { draft }
            val client = DeepSeekClient()
            val history = mutableListOf(parse("""{"role":"user","content":"检查草稿"}"""))
            val agent = Agent({ msgs, t -> client.stream(ep, msgs, ThinkLevel.OFF, 1f, t, true, shots) })
            var checks = 0
            agent.run(history, tools, { 3 }, { _, _ ->
                if (checks++ == 0) shots.queue("自动横屏", frames, draft)
                "检查通过"
            }, onTools = { assertFalse(history.toString().contains(png)) }, studio = shots)
            assertEquals(2, checks)
            assertFalse(agent.trail.toString().contains(png))
            site.takeRequest()
            val wire = parse(site.takeRequest().body.readUtf8()).getValue("messages").jsonArray.map { it.jsonObject }
            assertFalse(site.takeRequest().body.readUtf8().contains(png))
            assertEquals("visual", wire.last()["tool_call_id"].str())
            val parts = wire.last().getValue("content").jsonArray
            assertEquals(frames, parts.takeLast(2).map { it.jsonObject.getValue("image_url").jsonObject["url"].str() })
            assertTrue(parts.first().jsonObject["text"].str() == "检查通过")
            assertFalse(wire.toString().contains(STUDIO_CAPTURE))
        }
    }

    @Test(timeout = 15000) fun sameBatchEditDropsOldTrialAndTestButDeliversNewCheck() = runBlocking {
        MockWebServer().use { site ->
            site.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
            val ep = Endpoint(site.url("/").toString(), "test", "vision", true, true, true)
            var current = draft
            val shots = StudioImages { current }.apply { caller = ep }
            val client = DeepSeekClient()
            val agent = Agent({ msgs, t ->
                if (msgs.isEmpty()) flowOf(
                    StreamEvent.ToolCall(0, "trial", "app_studio", """{"action":"check","source":"trial"}"""),
                    StreamEvent.ToolCall(1, "before", "app_studio", """{"action":"check","screenshot":true}"""),
                    StreamEvent.ToolCall(2, "edit", "app_studio", """{"action":"replace"}"""),
                    StreamEvent.ToolCall(3, "after", "app_studio", """{"action":"check","screenshot":true}"""),
                ) else client.stream(ep, msgs, ThinkLevel.OFF, 1f, t, true, shots)
            })
            val history = mutableListOf<JsonObject>()
            agent.run(history, tools, { 3 }, { _, args ->
                if (parse(args)["action"].str() == "replace") current = draft.copy(revision = "v2")
                else shots.queue(parse(args)["source"].str(), listOf(if (current == draft) url else frames.first()), current)
                "完成"
            }, studio = shots)
            val wire = parse(site.takeRequest().body.readUtf8()).getValue("messages").jsonArray.map { it.jsonObject }
            assertFalse(wire.toString().contains(png))
            for (i in 1..2) {
                assertTrue(wire[i]["content"].str().contains("截图未发送"))
                assertEquals(wire[i], history[i])
                assertEquals(wire[i], parse(agent.trail[i]))
            }
            assertEquals("完成", wire[3]["content"].str())
            assertEquals("after", wire.last()["tool_call_id"].str())
            assertTrue(wire.last().toString().contains("拍摄时草稿 #"))
            assertEquals(frames.first(), wire.last().getValue("content").jsonArray.last().jsonObject.getValue("image_url").jsonObject["url"].str())
            assertFalse(history.toString().contains("base64") || agent.trail.toString().contains("base64"))
            assertFalse(shots.hasPending())
        }
    }

    private val transcript = listOf(
        parse("""{"role":"user","content":"看图"}"""),
        parse("""{"role":"assistant","tool_calls":[{"id":"visual","function":{"name":"app_studio","arguments":"{}"}}]}"""),
        parse("""{"role":"tool","tool_call_id":"visual","content":"检查通过"}"""),
    )
    @Test(timeout = 15000) fun recheckBindingOnCollectionEvenWhenRevisionLooksIdentical() = runBlocking {
        MockWebServer().use { site ->
            site.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
            val ep = Endpoint(site.url("/").toString(), "test", "vision", false, true, true)
            var current = draft
            val shots = StudioImages { current }.apply {
                caller = ep
                queue("试用", frames, draft)
                bind(transcript.lastIndex, "visual")
            }
            val request = DeepSeekClient().stream(ep, transcript, ThinkLevel.OFF, 1f, tools, true, shots)
            current = draft.copy(entry = java.io.File("another/web/index.html"))
            request.collect {}
            val wire = parse(site.takeRequest().body.readUtf8()).getValue("messages").jsonArray
            assertEquals(transcript.size, wire.size)
            assertTrue(wire.last().jsonObject["content"].str().contains("重新授权"))
            assertFalse(wire.toString().contains("base64"))
            assertNull(shots.take(transcript))
        }
    }

    private fun captured(ep: Endpoint): List<JsonObject> = runBlocking {
        StudioImages { draft }.apply {
            caller = ep
            queue("自动横屏", frames, draft)
            bind(transcript.lastIndex, "visual")
        }.take(transcript)!!.second
    }

    @Test fun nativeConvertersAttachStudioFramesOnlyAndPreserveOldToolContracts() {
        val ep = Endpoint("https://api.anthropic.com", "fake", "claude-opus-5", false, true, true)
        val claude = AnthropicApi.request(ep, captured(ep), ThinkLevel.OFF, tools, true)
        val tool = parse(claude.body).getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonArray.first().jsonObject
        assertEquals("tool_result", tool["type"].str())
        assertEquals(png, tool.getValue("content").jsonArray.last().jsonObject.getValue("source").jsonObject["data"].str())
        assertFalse(claude.body.contains(STUDIO_CAPTURE))
        assertFalse("fallbacks" in parse(claude.body) || "anthropic-beta" in claude.headers)

        val gpt = ep.copy(model = "gpt", chatgpt = true)
        val openai = ResponsesApi.request(gpt, "fake", captured(gpt), ThinkLevel.OFF, tools)
        val output = parse(openai.body).getValue("input").jsonArray.last().jsonObject
        assertEquals("function_call_output", output["type"].str())
        assertEquals("visual", output["call_id"].str())
        assertEquals(frames, output.getValue("output").jsonArray.takeLast(2).map {
            assertEquals("input_image", it.jsonObject["type"].str())
            it.jsonObject["image_url"].str()
        })
        assertFalse(openai.body.contains(STUDIO_CAPTURE))

        val google = ep.copy(baseUrl = "https://generativelanguage.googleapis.com", model = "gemini-3-pro")
        fun gemini(input: List<JsonObject>, target: Endpoint = google): JsonArray {
            val request = GeminiApi.request(target, input, ThinkLevel.OFF, 1f, tools, true)
            assertFalse(request.body.contains(STUDIO_CAPTURE))
            return parse(request.body).getValue("contents").jsonArray.last().jsonObject.getValue("parts").jsonArray
        }
        val parts = gemini(captured(google)).single().jsonObject.getValue("functionResponse").jsonObject.getValue("parts").jsonArray
        assertEquals(png, parts.last().jsonObject.getValue("inlineData").jsonObject["data"].str())
        assertTrue("inlineData" in gemini(captured(google), google.copy(model = "gemini-2.5-flash")).last().jsonObject)

        val legacy = captured(ep.copy(deepseek = true))
        val old = ResponsesApi.convert(legacy).second
        assertTrue(old[old.lastIndex - 1].getValue("output").jsonPrimitive.isString)
        assertEquals("user", old.last()["role"].str())
        assertTrue("inlineData" in gemini(legacy).last().jsonObject)
        assertTrue("fallbacks" in parse(AnthropicApi.request(ep, legacy, ThinkLevel.OFF, tools, true).body))
    }

    @Test fun changingActionsCannotResetTheAnswerFrameBudget() = runBlocking<Unit> {
        val shots = StudioImages { draft }.apply { caller = Endpoint("https://invalid", "test", "vision", true, true, true) }
        assertThrows(IllegalArgumentException::class.java) { shots.queue("过多", List(5) { url }, draft) }
        repeat(8) { i ->
            shots.queue("不同参数 $i", List(4) { url }, draft)
            shots.bind(transcript.lastIndex, "visual")
            assertNotNull(shots.take(transcript))
            assertNull(shots.take(transcript))
        }
        assertNotNull(shots.blockReason())
        assertThrows(IllegalStateException::class.java) { shots.queue("超限", listOf(url), draft) }
    }

    @Test(timeout = 15000) fun interruptedImageResponseNeverRetriesWithoutTheFrame() = runBlocking {
        for (guard in listOf(false, true)) MockWebServer().use { site ->
            site.enqueue(call("partial"))
            // 没有 [DONE]：已返回部分正文就断开，不能去掉图片后重发，同样不能丢掉计费保护。
            site.enqueue(MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"收到\"}}]}\n\n"))
            site.enqueue(MockResponse().setBody("data: [DONE]\n\n"))
            val ep = Endpoint(site.url("/").toString(), "fake", "vision", true, true, true)
            val shots = StudioImages { draft }
            val client = DeepSeekClient()
            val agent = Agent({ msgs, t -> client.stream(ep, msgs, ThinkLevel.OFF, 1f, t, guard, shots) })
            val failure = runCatching {
                agent.run(mutableListOf(), tools, { 3 }, { _, _ ->
                    shots.queue("试用", listOf(url), draft)
                    "试用画面"
                }, studio = shots, avoidUncertainReplay = guard)
            }.exceptionOrNull()
            if (guard) {
                assertTrue(failure is com.jack.ai.tools.TaskCheckpoint.Blocked)
                assertTrue(failure?.cause is StudioImages.Rejected)
            } else assertTrue(failure is StudioImages.Rejected)
            assertEquals(2, site.requestCount)
            assertEquals("收到", agent.content.toString().trim())
        }
    }

    @Test(timeout = 15000) fun refusalDoesNotRetryWithoutImagesOrTransferToAnotherModel() = runBlocking {
        MockWebServer().use { site ->
            site.enqueue(MockResponse().setResponseCode(401))
            site.enqueue(call("shot"))
            site.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"$url"}}"""))
            val fallback = Endpoint(site.url("/").toString(), "test", "visual-model", false, true, false)
            val ep = fallback.copy(model = "text-model", key = "text", vision = false, fallbacks = listOf(fallback))
            val shots = StudioImages { draft }
            assertNotNull(shots.blockReason())
            shots.caller = ep
            assertThrows(IllegalStateException::class.java) { shots.queue("试用", listOf(url), draft) }
            val client = DeepSeekClient()
            val agent = Agent({ msgs, t -> client.stream(ep, msgs, ThinkLevel.OFF, 1f, t, true, shots) })
            val failure = runCatching {
                agent.run(mutableListOf(), tools, { 3 }, { _, _ ->
                    assertEquals(fallback, shots.caller)
                    shots.queue("试用", listOf(url), draft)
                    Failover.succeeded(ep, ep) // 下一次普通请求将走主模型
                    "试用画面"
                }, studio = shots, avoidUncertainReplay = true)
            }.exceptionOrNull()
            assertTrue(failure is StudioImages.Rejected)
            assertFalse(failure!!.message.orEmpty().contains(png))
            assertEquals(3, site.requestCount)
            site.takeRequest(); site.takeRequest()
            val req = parse(site.takeRequest().body.readUtf8())
            assertEquals("visual-model", req["model"].str())
            assertFalse(req.toString().contains(STUDIO_CAPTURE))
            val image = req.getValue("messages").jsonArray.last().jsonObject.getValue("content").jsonArray.last().jsonObject
            assertEquals(url, image.getValue("image_url").jsonObject["url"].str())
        }
    }
}
