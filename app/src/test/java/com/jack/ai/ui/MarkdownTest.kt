package com.jack.ai.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownTest {
    @Test
    fun priceRangesAreNotMath() {
        assertEquals("价格 $5-$10，大概 $8 左右", normalizeLatex("价格 $5-$10，大概 $8 左右"))
        assertEquals("$5到$10元", normalizeLatex("$5到$10元"))
    }

    @Test
    fun inlineMathStillWorks() {
        assertTrue(normalizeLatex("面积是 \$x^2\$。").contains("\$\$x^2\$\$"))
        assertTrue(normalizeLatex("当 \$a+b=2\$ 时").contains("\$\$a+b=2\$\$"))
    }

    @Test
    fun listItemTitlesSplitOnlyOnColonDashOrNewline() {
        assertEquals("设计工作节奏" to "找到精力最好的时段", itemTitle("**设计工作节奏**：找到精力最好的时段"))
        assertEquals("管理注意力" to "一次只做一件事", itemTitle("**管理注意力：**一次只做一件事"))
        assertEquals("先建立整体认知" to "花点时间了解设计理念", itemTitle("**先建立整体认知**\n花点时间了解设计理念"))
        assertEquals("边学边做" to "从小项目开始", itemTitle("**边学边做** - 从小项目开始"))
        // 加粗后面直接接句号、正文：不是小标题
        assertEquals(null to "**结论**。后面接着说", itemTitle("**结论**。后面接着说"))
        assertEquals(null to "普通的一项", itemTitle("普通的一项"))
        // 输出中只写出了小标题：先不拆
        assertEquals(null to "**标题**：", itemTitle("**标题**："))
    }

    @Test
    fun growingAnswerKeepsTablesFencesAndRewritesIntact() {
        val cache = MarkdownBlocksCache()
        val text = "开头\r\n \r\n接着\n|a|b|\n|---|---|\n|1|2|\n总结\n\n~~~kt\nx\n\ny\n~~~\n\n$$\nx\n\ny\n$$\n\n结尾"
        for (n in 0..text.length) {
            val prefix = text.take(n)
            assertEquals("第 $n 字", splitBlocks(prefix).flatMap { splitTables(it) }, cache.update(prefix))
        }
        val old = cache.update(text)
        assertEquals(listOf("新开头", "新回答"), cache.update("新开头\n\n新回答"))
        assertEquals(listOf("新"), cache.update("新"))
        assertEquals("开头\r", old.first())
        assertEquals("结尾", old.last())
    }

    @Test
    fun wrappedItemStopsBeforeOtherBlocks() {
        val text = "- 开头\n  续一\n   续二\n普通段落\n  正文缩进\n2. 第二项\n  续三\n> 引用\n- 末项\n  尾巴"
        assertEquals(listOf(
            MdPart.Item("-", false, 0, "开头\n续一\n续二"),
            MdPart.Para("普通段落\n  正文缩进"),
            MdPart.Item("2.", true, 0, "第二项\n续三"),
            MdPart.Quote("引用"),
            MdPart.Item("-", false, 0, "末项\n尾巴")
        ), parseParts(text))
    }

    @Test
    fun copyKeepsPlainAndFencedTextButRemovesMarkdown() {
        val text = "## 标题\r\n正文😀  \n- [x] **任务**\n| a | b |\n|:---|---:|\n```\n**代码**  \n```\n[看](url)"
        assertEquals("标题\n正文😀\n• 任务\na  b\n**代码**  \n看（url）", markdownToPlain(text))
    }

    @Test
    fun longDividersStayBoundedAndKeepTrailingText() {
        val rule = "-".repeat(30000)
        val separator = "|--".repeat(5000)
        assertEquals(listOf(MdPart.Rule), parseParts(rule))
        assertEquals("正文", markdownToPlain("$rule\n$separator\n正文"))
        assertTrue(!MD_TABLE_SEPARATOR.matches(separator + " 正文"))
    }
}
