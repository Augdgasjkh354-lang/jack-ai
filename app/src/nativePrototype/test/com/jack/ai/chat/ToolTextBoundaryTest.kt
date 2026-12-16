package com.jack.ai.chat

import com.jack.ai.api.StreamEvent
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolTextBoundaryTest {
    private val names = listOf("web_search", "phone")
    private val xml = """<tool_call>{"name":"web_search","arguments":{"query":"sample"}}</tool_call>"""
    private val dsml = """<｜DSML｜function_calls>
        |<｜DSML｜invoke name="web_search">
        |<｜DSML｜parameter name="query" string="true">sample</｜DSML｜parameter>
        |</｜DSML｜invoke>
        |</｜DSML｜function_calls>""".trimMargin()
    private val start = "<｜tool▁calls▁begin｜><｜tool▁call▁begin｜>"
    private val end = "<｜tool▁call▁end｜><｜tool▁calls▁end｜>"

    @Test fun onlyCompleteKnownEnvelopesAreEligibleForCorrection() {
        val prefix = "先核对一下。"
        val cases = listOf(xml, dsml, "<tool_call>web_search", start + "web_search<｜tool▁sep｜>{}" + end,
            start + "function<｜tool▁sep｜>web_search\n```json\n{}\n```" + end)
        for (sample in cases) {
            assertEquals(ToolTextBoundary.Signal(prefix.length, "web_search", true),
                ToolTextBoundary.inspect(prefix + sample, names))
            assertFalse(ToolTextBoundary.inspect(sample, names, truncated = true)!!.mayCorrect)
        }
        for (broken in listOf(xml.dropLast(14), dsml.dropLast(6), dsml.replace("</｜DSML｜parameter>", ""),
            xml.replace("sample", "x".repeat(100_000)), xml.replace("\"sample\"", "[".repeat(512) + "0" + "]".repeat(512)))) {
            assertFalse(ToolTextBoundary.inspect(broken, names)!!.mayCorrect)
        }
        val longText = "正文".repeat(500_000) + "。"
        assertEquals(longText.length, ToolTextBoundary.inspect(longText + dsml, names)!!.offset)
    }

    @Test fun examplesAndUnregisteredNamesRemainPlainText() {
        for (sample in listOf("示例： $xml", "格式是 <tool_call>phone", "例如 $xml", "> $xml", "    $xml", "`$xml`", "“$xml”", "「<tool_call>phone」",
            "```xml\n$xml\n```", "~~~xml\n$dsml\n~~~", "格式是 <tool_call> 加 JSON", "他说 \"<tool_call>phone\"",
            """{"name":"web_search","arguments":{}}""", """{"example":"<tool_call>phone"}""",
            xml.replace("web_search", "web_search_extra"), "<tool_call>phonebook", xml + " 是一段示例")) {
            assertNull(sample, ToolTextBoundary.inspect(sample, names))
        }
        val example = "```\n$xml\n```\n这才是正文。"
        assertEquals(example, LeakedToolCall.before(example + dsml))
        assertNull(ToolTextBoundary.inspect(dsml, emptyList()))
    }

    @Test fun agentNeverExecutesTextAndDoesNotResubmitCutOffReplies() = runBlocking {
        val tools = Json.parseToJsonElement("""[{"type":"function","function":{"name":"web_search"}}]""").jsonArray
        for ((payload, finish, count) in listOf(Triple(xml, "stop", 2), Triple(xml, "length", 1),
            Triple(dsml.dropLast(20), "stop", 1), Triple("`$xml`", "stop", 1))) {
            val example = payload.startsWith('`')
            var requests = 0
            var delivered: String? = null
            val agent = Agent({ messages, _ -> flow {
                check(++requests <= count)
                if (requests > 1) assertFalse(messages.toString().contains("sample"))
                for (part in ("核对。" + payload).chunked(3)) emit(StreamEvent.Text("", part))
                emit(StreamEvent.Finish(finish))
            } })
            agent.run(mutableListOf(), tools, maxRounds = { 5 }, execute = { _, _ -> error("正文不能执行") },
                onFinish = { delivered = it.getValue("content").jsonPrimitive.content }, avoidUncertainReplay = true)
            assertEquals(count, requests)
            assertEquals(if (example) "核对。$payload" else "核对。\n\n" + LeakedToolCall.NOTICE, delivered)
            assertEquals(delivered, agent.content.toString())
            assertEquals(delivered, agent.lastRound)
            assertEquals(example, agent.terminalUnmodified)
            assertTrue(agent.trail.isEmpty())
        }
    }
}
