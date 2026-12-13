package com.jack.ai.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TaskCheckpointTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun msg(role: String, content: String) = buildJsonObject { put("role", role); put("content", content) }
    private fun call(vararg ids: String) = buildJsonObject {
        put("role", "assistant")
        put("tool_calls", buildJsonArray { ids.forEach { id -> add(buildJsonObject { put("id", id); put("type", "function") }) } })
    }
    private fun result(id: String) = buildJsonObject { put("role", "tool"); put("tool_call_id", id); put("content", "ok") }

    @Test
    fun savesAndResumesOnlyMatchingFreshProgress() {
        val f = TaskCheckpoint.file(tmp.root, "r1")
        val msgs = listOf(msg("system", "s"), msg("user", "比价"), call("a"), result("a"))
        TaskCheckpoint.save(f, "k", msgs, 0.12, now = 1000)
        val back = TaskCheckpoint.load(f, "k", now = 2000)
        assertNotNull(back)
        assertEquals(4, back!!.messages.size)
        assertEquals(0.12, back.spent, 1e-9)
        // 指令改了、太旧了：不接
        assertNull(TaskCheckpoint.load(f, "other", now = 2000))
        assertNull(TaskCheckpoint.load(f, "k", now = 1000 + TaskCheckpoint.MAX_AGE_MS + 1))
        // 还没做过任何工具：没什么可接的
        TaskCheckpoint.save(f, "k", msgs.take(2), 0.0, now = 1000)
        assertNull(TaskCheckpoint.load(f, "k", now = 2000))
        TaskCheckpoint.clear(f)
        assertNull(TaskCheckpoint.load(f, "k", now = 2000))
    }

    @Test
    fun sameRunResumesHoweverLongItWaited() {
        val f = TaskCheckpoint.file(tmp.root, "r2")
        val msgs = listOf(msg("system", "s"), msg("user", "发周报"), call("a"), result("a"))
        TaskCheckpoint.save(f, "k", msgs, 0.3, now = 1000, run = "work-1")
        val days = 1000 + 3 * 24 * 3600_000L
        // 关机三天后同一次执行重跑：接着做，不从头来（从头来会把发过的邮件再发一遍）
        assertNotNull(TaskCheckpoint.load(f, "k", now = days, run = "work-1"))
        // 已知执行号不同时，即使很新也不能串用；没说是哪次仍按 6 小时过期
        assertNull(TaskCheckpoint.load(f, "k", now = days, run = "work-2"))
        assertNull(TaskCheckpoint.load(f, "k", now = days))
        assertNull(TaskCheckpoint.load(f, "k", now = 2000, run = "work-2"))
    }

    @Test
    fun interruptedFirstCallKeepsUncertainOutcomeAndSpend() {
        val f = TaskCheckpoint.file(tmp.root, "first")
        val msgs = listOf(msg("system", "s"), msg("user", "u"), call("a"))
        TaskCheckpoint.save(f, "k", msgs, 0.25, now = 1000, run = "work-1")
        val resumed = TaskCheckpoint.load(f, "k", now = 2000, run = "work-1")!!
        assertEquals(0.25, resumed.spent, 0.0)
        assertEquals(msgs + buildJsonObject {
            put("role", "tool"); put("tool_call_id", "a"); put("content", TaskCheckpoint.UNKNOWN)
        }, resumed.messages)
    }

    @Test
    fun halfDoneRoundGetsPlaceholderResults() {
        val msgs = listOf(msg("system", "s"), msg("user", "u"), call("a"), result("a"), call("b", "c"), result("b"))
        val fixed = TaskCheckpoint.repair(msgs)
        assertEquals(7, fixed.size)
        val last: JsonObject = fixed.last()
        assertEquals("c", (last["tool_call_id"] as JsonPrimitive).content)
        assertEquals(msgs.take(4), TaskCheckpoint.repair(msgs.take(4)))
    }

    @Test
    fun findsSkillsOpenedBeforeTheInterruption() {
        val use = buildJsonObject {
            put("role", "assistant")
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("id", "x"); put("type", "function")
                    put("function", buildJsonObject { put("name", "use_skill"); put("arguments", "{\"name\":\"操作浏览器\"}") })
                })
            })
        }
        assertEquals(listOf("操作浏览器"), TaskCheckpoint.skillsUsed(listOf(msg("user", "u"), use, result("x"))))
        val interrupted = TaskCheckpoint.repair(listOf(msg("user", "u"), use))
        assertTrue(TaskCheckpoint.skillsUsed(interrupted).isEmpty())
        assertEquals(listOf("操作浏览器"), TaskCheckpoint.skillsUsed(interrupted + use + result("x")))
    }

    @Test
    fun failedWritesAndUnknownEffectsNeverDispatchAgain() {
        val f = TaskCheckpoint.file(tmp.root, "scheduled")
        val intent = buildJsonObject {
            put("role", "assistant")
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("id", "a")
                    put("function", buildJsonObject { put("name", "send_email"); put("arguments", "{}") })
                })
            })
        }
        val msgs = listOf(msg("system", "s"), msg("user", "u"), intent)
        var effects = 0
        val obstacle = java.io.File(f.path + ".tmp")
        fun attempt() {
            TaskCheckpoint.resume(f, "k", "work", null, null)
            TaskCheckpoint.save(f, "k", msgs, 0.1, run = "work")
            effects++
            // 模拟外部操作已成功，但结果写不进去。
            assertTrue(obstacle.mkdirs())
            TaskCheckpoint.save(f, "k", msgs + result("a"), 0.1, run = "work")
        }
        assertTrue(obstacle.mkdirs())
        assertThrows(TaskCheckpoint.Blocked::class.java) { attempt() }
        assertEquals(0, effects)
        assertThrows(TaskCheckpoint.Blocked::class.java) { attempt() }
        assertEquals(1, effects)
        repeat(3) { assertThrows(TaskCheckpoint.Blocked::class.java) { attempt() } }
        assertEquals(1, effects)
        f.writeText("{")
        assertThrows(TaskCheckpoint.Blocked::class.java) { attempt() }
        assertEquals(1, effects)
    }

    @Test
    fun onlyOriginalWorkMayResumeLegacyProgressAndReceiptSurvivesRestart() {
        val f = TaskCheckpoint.file(tmp.root, "scheduled")
        val msgs = listOf(msg("system", "s"), msg("user", "Aa"), call("a"), result("a"))
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertTrue(TaskCheckpoint.keyOf("Aa") != TaskCheckpoint.keyOf("BB"))
        assertTrue(TaskCheckpoint.file(tmp.root, "a/b") != TaskCheckpoint.file(tmp.root, "a_b"))
        TaskCheckpoint.save(f, "Aa".hashCode().toString(), msgs, 0.1, run = "scheduled")
        fun resume(prompt: String, run: String) = TaskCheckpoint.resume(f, TaskCheckpoint.keyOf(prompt), run, prompt, "scheduled")
        assertEquals(msgs, resume("Aa", "uuid1")!!.messages)
        assertThrows(TaskCheckpoint.Blocked::class.java) { resume("BB", "uuid1") }
        TaskCheckpoint.delivered(f, "uuid1")
        assertThrows(TaskCheckpoint.Delivered::class.java) { resume("Aa", "uuid1") }
        assertNull(resume("Aa", "uuid2"))
    }

    @Test
    fun completedSendCannotBeRepeatedWithNewCallIdButReadsCanResume() {
        fun tool(id: String, name: String, args: String) = buildJsonObject {
            put("role", "assistant")
            put("tool_calls", buildJsonArray {
                add(buildJsonObject {
                    put("id", id)
                    put("function", buildJsonObject { put("name", name); put("arguments", args) })
                })
            })
        }
        val f = TaskCheckpoint.file(tmp.root, "send")
        val sent = tool("one", "send_email", """{"to":"test","body":"one"}""")
        val read = tool("two", "read_file", "{}")
        TaskCheckpoint.save(f, "k", listOf(msg("system", "s"), msg("user", "u"), sent, result("one"), read), 0.1, run = "work")
        val saved = TaskCheckpoint.resume(f, "k", "work", null, null)!!
        saved.guardReplay(read)
        saved.guardReplay(tool("three", "send_email", """{"to":"test","body":"two"}"""))
        assertThrows(TaskCheckpoint.Blocked::class.java) {
            saved.guardReplay(tool("four", "send_email", """{ "body":"one", "to":"test" }"""))
        }
    }
}
