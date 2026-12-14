package com.jack.ai.chat

import com.jack.ai.api.StreamEvent
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.DEFAULT_BASE_URL
import com.jack.ai.data.Endpoint
import com.jack.ai.data.MODEL_FLASH
import com.jack.ai.data.MODEL_PRO
import com.jack.ai.data.Settings
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeepSeekReplayTest {
    private val endpoint = Endpoint(DEFAULT_BASE_URL, "synthetic-key", MODEL_FLASH, deepseek = true, vision = true, reasoning = true)
    private val scope = requireNotNull(DeepSeekReplay.scope(endpoint))
    private val tools = JsonArray(listOf(json("""{"type":"function","function":{"name":"web_search"}}""")))
    private val call = json("""{"role":"assistant","reasoning_content":"first thought","content":"searching","tool_calls":[{"id":"1","type":"function","function":{"name":"web_search","arguments":"{}"}}]}""")
    private val result = json("""{"role":"tool","tool_call_id":"1","content":"source"}""")

    private fun json(text: String) = Json.decodeFromString(JsonObject.serializer(), text)

    private fun answer(text: String, thinking: String) = buildJsonObject {
        put("role", "assistant")
        put("content", text)
        put("reasoning_content", thinking)
    }

    private fun history(
        m: ChatMessage, tools: JsonArray? = this.tools, scope: String? = this.scope, flat: Boolean = false,
    ): List<JsonObject> {
        val conv = Conversation(messages = listOf(
            ChatMessage(role = "user", content = "request", contextPrefix = "time\n"), m,
            ChatMessage(role = "user", content = "follow-up", contextPrefix = "later\n"),
        ))
        val input = PromptBuilder.Input(Settings(), conv, null, emptyList(), emptyList(), vision = false,
            sendReasoning = true, deepSeekReplayScope = scope)
        return PromptBuilder.history(input, tools, flat).drop(2).dropLast(1)
    }

    @Test
    fun exactTerminalAfterToolCallSurvivesSaveAndReplayWithoutChangingDisplay() = runBlocking {
        val terminal = answer("answer \n", "last thought")
        val rounds = ArrayDeque(listOf(
            listOf(StreamEvent.Text("first thought", "searching"), StreamEvent.ToolCall(0, "1", "web_search", "{}")),
            listOf(StreamEvent.Text("last thought", "answer \n")),
        ))
        val agent = Agent({ _, _ -> flowOf(*rounds.removeFirst().toTypedArray()) }, sendReasoning = true)
        var captured: com.jack.ai.data.DeepSeekReplayEnd? = null
        agent.run(mutableListOf(PromptBuilder.msg("user", "request")), tools, maxRounds = { 10 }, execute = { _, _ -> "source" },
            onFinish = { end ->
                assertTrue(agent.terminalUnmodified)
                assertEquals(terminal, end)
                captured = DeepSeekReplay.capture(scope, end, agent.content.toString().trimEnd(),
                    agent.reasoning.toString(), agent.trail, trimmedDisplay = true)
            })
        val shown = "searching\n\nanswer"
        val thinking = "first thoughtlast thought"
        val record = ChatMessage(role = "assistant", content = shown, reasoning = thinking,
            trail = agent.trail.toList(), deepSeekReplayEnd = captured)
        val restored = Json.decodeFromString(ChatMessage.serializer(), Json.encodeToString(ChatMessage.serializer(), record))
        assertEquals(shown, restored.content)
        assertEquals(thinking, restored.reasoning)
        assertEquals(listOf(call, result, terminal), history(restored))
        val changedTrail = listOf(call.toString().replace("first thought", "other thought"), result.toString())
        assertEquals(shown, history(restored.copy(trail = changedTrail)).last()["content"]!!.jsonPrimitive.content)
        assertEquals(listOf(PromptBuilder.msg("assistant", shown)), history(restored, tools = null))
        assertEquals(listOf(PromptBuilder.msg("assistant", shown)), history(restored, flat = true))
    }

    @Test
    fun sanitizedToolTextIsNotAnExactTerminal() = runBlocking {
        val leaked = "checking <tool_call>web_search"
        val agent = Agent({ _, _ -> flowOf(StreamEvent.Text("thinking", leaked)) }, sendReasoning = true)
        val messages = mutableListOf(PromptBuilder.msg("user", "request"))
        var calls = 0
        agent.run(messages, tools, maxRounds = { 10 }, execute = { _, _ -> calls++; "" }, onFinish = { terminal ->
            assertFalse(agent.terminalUnmodified)
            assertTrue(terminal["content"]!!.jsonPrimitive.content.contains(LeakedToolCall.NOTICE))
        })
        assertEquals(0, calls)
        assertTrue(messages.size > 1) // 第一次漏出后确实走过了重试。
    }

    @Test
    fun finishedReplyWithoutAnActualToolCallStillReplaysReasoningWithToolsEnabled() {
        val terminal = answer("answer", "last thought")
        val captured = DeepSeekReplay.capture(scope, terminal, "answer", "last thought", emptyList())
        val record = ChatMessage(role = "assistant", content = "answer", reasoning = "last thought", deepSeekReplayEnd = captured)
        assertEquals(listOf(terminal), history(record))
        val legacy = Json.decodeFromString(ChatMessage.serializer(), """{"role":"assistant","content":"answer"}""")
        assertEquals(listOf(PromptBuilder.msg("assistant", "answer")), history(legacy))
    }

    @Test
    fun mismatchOrMissingProvenanceUsesExistingHistoryInsteadOfGuessing() {
        val terminal = answer("answer", "last thought")
        val captured = DeepSeekReplay.capture(scope, terminal, "answer", "last thought", emptyList())
        val record = ChatMessage(role = "assistant", content = "answer", reasoning = "last thought", deepSeekReplayEnd = captured)
        val other = DeepSeekReplay.scope(endpoint.copy(model = MODEL_PRO))
        assertNotEquals(scope, other)
        assertNull(DeepSeekReplay.scope(endpoint.copy(baseUrl = "https://example.com")))
        assertNull(DeepSeekReplay.scope(endpoint.copy(fallbacks = listOf(endpoint.copy(model = MODEL_PRO)))))
        assertEquals(listOf(PromptBuilder.msg("assistant", "answer")), history(record, scope = other))
        assertEquals(listOf(PromptBuilder.msg("assistant", "edited")), history(record.copy(content = "edited")))
        assertEquals(listOf(PromptBuilder.msg("assistant", "answer")), history(record.copy(reasoning = "fake thought")))
        assertEquals(listOf(PromptBuilder.msg("assistant", "answer")), history(record.copy(trail = listOf(call.toString()))))
        assertNull(DeepSeekReplay.capture(scope, PromptBuilder.msg("assistant", "answer"), "answer", "last thought", emptyList()))
    }
}
