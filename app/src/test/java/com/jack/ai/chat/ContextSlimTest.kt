package com.jack.ai.chat

import com.jack.ai.data.Spill
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 长任务瘦身：超了才压，只压较早的大段工具结果，链接和结尾留着，压过的不再压。 */
class ContextSlimTest {
    private fun tool(text: String) = JsonObject(mapOf("role" to JsonPrimitive("tool"), "content" to JsonPrimitive(text)))
    private fun content(m: JsonObject) = m["content"]!!.jsonPrimitive.content

    @Test
    fun onlyOldBigResultsAreTrimmedOnceOverBudget() {
        val big = "开头" + "正文".repeat(6000) + " https://a.com/x " + "正文".repeat(100) + "\n【核实】✓ 已生成"
        val small = mutableListOf(tool(big), tool(big))
        assertEquals(0, ContextSlim.slim(small))  // 没超不动
        val msgs = MutableList(ContextSlim.KEEP_RECENT + 3) { tool(big) }
        msgs.add(1, tool("短的结果"))
        val n = ContextSlim.slim(msgs)
        assertEquals(3, n)
        val trimmed = content(msgs[0])
        assertTrue(trimmed.startsWith(ContextSlim.MARK))
        assertTrue(trimmed.contains("https://a.com/x"))
        assertTrue(trimmed.endsWith("【核实】✓ 已生成"))
        assertEquals("短的结果", content(msgs[1]))
        assertEquals(big, content(msgs.last()))  // 最近的原样
        assertEquals(0, ContextSlim.slim(msgs).let { if (it > 0) -1 else 0 }.coerceAtMost(0))
    }

    @Test
    fun spilledResultsPointToTheSavedFile() {
        val big = "开头" + "正文".repeat(6000) + "\n结尾"
        val msgs = MutableList(ContextSlim.KEEP_RECENT + 2) { tool(big + it) }
        val saved = mutableListOf<String>()
        ContextSlim.slim(msgs) { saved += it; ".spill/r000000000000.txt" }
        assertEquals(2, saved.size)
        assertEquals(big + 0, saved[0])  // 存的是全文
        val trimmed = content(msgs[0])
        assertTrue(trimmed.startsWith(ContextSlim.MARK))
        assertTrue(trimmed.contains("read_file (name = .spill/r000000000000.txt)"))
        // 存不了就照旧提示重新调工具
        val m2 = MutableList(ContextSlim.KEEP_RECENT + 1) { tool(big + it) }
        ContextSlim.slim(m2) { null }
        assertTrue(content(m2[0]).contains("Call the tool again"))
    }

    @Test
    fun oldResultsHaveAHardCapAndKeepTheSavedFileName() {
        // 已经压过一轮（带着全文文件名）的旧结果攒多了，再加几条大的：还得压回预算以内
        val trimmed = ContextSlim.shrink("y".repeat(5_000), "网页-1.txt")
        val m = MutableList(80) { tool(trimmed) }
        repeat(ContextSlim.KEEP_RECENT) { m += tool("z".repeat(3_000) + it) }
        val recent = m.takeLast(ContextSlim.KEEP_RECENT).map { content(it) }
        ContextSlim.slim(m) { null }
        assertTrue(m.sumOf { content(it).length } <= ContextSlim.BUDGET)
        assertTrue(m.dropLast(ContextSlim.KEEP_RECENT).sumOf { content(it).length } <= ContextSlim.OLD_BUDGET)
        assertTrue(content(m[0]).startsWith(ContextSlim.STUB))
        assertTrue("压狠了也要留着全文在哪个文件", "网页-1.txt" in content(m[0]))
        assertEquals("最近几条模型正要用，原样留着", recent, m.takeLast(ContextSlim.KEEP_RECENT).map { content(it) })
    }

    @Test
    fun evaluatePreviewBeforeLongReadEntersHistoryWithoutLosingTheOriginal() {
        // 仅对照候选形态；现有入口仍先发送原文，不在这里改变工具行为。
        val raw = List(7) { i ->
            "测试材料 $i\n" + "段落。\n".repeat(1930) +
                "依据： https://example.com/evidence-$i \n" + "正文。".repeat(400) + "结论 $i"
        }
        val before = raw.dropLast(1).map(::tool)
        assertTrue(before.sumOf { content(it).length } <= ContextSlim.BUDGET)
        val current = raw.map(::tool).toMutableList()
        assertTrue(current.sumOf { content(it).length } > ContextSlim.BUDGET)
        assertEquals(1, ContextSlim.slim(current))
        assertTrue(before.first() != current.first())

        val dir = kotlin.io.path.createTempDirectory("kavi-tool-result").toFile()
        try {
            val previews = raw.mapIndexed { i, text ->
                val ref = checkNotNull(Spill.save(dir, text))
                val preview = ContextSlim.shrink(text, ref)
                assertEquals(text, Spill.file(dir, ref)?.readText())
                assertTrue("中间证据链接还在", "https://example.com/evidence-$i" in preview)
                assertTrue(preview.length < 2_000)
                tool(preview)
            }.toMutableList()
            val prior = previews.dropLast(1)
            assertEquals(0, ContextSlim.slim(previews))
            assertEquals(prior, previews.take(prior.size))
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun replayMatchesRoundByRoundSlimming() {
        // 模拟一条长回答：每轮一条 assistant + 一条大结果，每次请求前压一回
        fun assistant(n: Int) = JsonObject(mapOf("role" to JsonPrimitive("assistant"), "content" to JsonPrimitive("第 $n 步")))
        val sent = mutableListOf(JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive("查一下"))))
        val original = sent.toMutableList()
        repeat(40) { n ->
            ContextSlim.slim(sent)
            val a = assistant(n); val t = tool("结果$n " + "字".repeat(4_000 + n * 97))
            sent += a; sent += t; original += a; original += t
        }
        ContextSlim.slim(sent)
        // 一次性压整段和当初发的不一样（这就是以前追问时缓存断掉的原因）
        val once = original.toMutableList().also { ContextSlim.slim(it) }
        assertTrue(once != sent)
        // 重放和当初发的一模一样；再重放一次也不变
        val replayed = original.toMutableList().also { ContextSlim.replay(it) }
        assertEquals(sent, replayed)
        assertEquals(0, ContextSlim.replay(replayed))
    }
}
