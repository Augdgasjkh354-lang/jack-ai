package com.jack.ai.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 回答柔和地放出来；输出时只在用户停在底部时跟着走，往上翻就不拽。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmoothStreamTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun aBigChunkIsRevealedGraduallyThenCatchesUp() {
        var full by mutableStateOf("")
        var streaming by mutableStateOf(true)
        var shown = ""
        rule.mainClock.autoAdvance = false
        rule.setContent { shown = rememberRevealedText("m1", full, streaming) }
        // 模型一下子吐了 600 个字
        full = "字".repeat(600)
        rule.mainClock.advanceTimeByFrame()
        rule.mainClock.advanceTimeByFrame()
        assertTrue("一帧就全出来了：${shown.length}", shown.length in 1..10)
        // 输出中每秒 100 字左右，一帧一两个字地流，不会一下子砸下来
        rule.mainClock.advanceTimeBy(1000)
        assertTrue("一秒放了 ${shown.length} 字", shown.length in 85..115)
        // 回答结束：剩下的六百来字在两秒内放完
        full += "尾巴".repeat(50)
        streaming = false
        rule.mainClock.advanceTimeBy(2000)
        assertEquals(full.length, shown.length)
    }

    @Test
    fun idleStreamResumesAndPendingBelongsToVisibleMessage() {
        var full by mutableStateOf("")
        var visible by mutableStateOf(true)
        var shown = ""
        rule.mainClock.autoAdvance = false
        rule.setContent {
            if (visible) shown = rememberRevealedText("active", full, true)
            rememberRevealedText("history", "旧回答", false)
        }
        rule.mainClock.advanceTimeBy(500)
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot { full = "第一段" }
        rule.mainClock.advanceTimeBy(600)
        assertEquals(full, shown)
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot { full += "后".repeat(300) }
        rule.mainClock.advanceTimeBy(100)
        assertTrue(shown.length in 4..30)
        assertTrue(StreamReveal.pending.containsKey("active"))
        assertFalse(StreamReveal.pending.containsKey("history"))
        visible = false
        rule.mainClock.advanceTimeBy(100)
        assertFalse(StreamReveal.pending.containsKey("active"))
    }

    @Test
    fun nextChunkOnTheFrameInkDriesStillRevealsWhileLive() {
        var full by mutableStateOf("首")
        lateinit var shown: RevealedInk
        rule.mainClock.autoAdvance = false
        rule.setContent { shown = rememberRevealedInk("dry", full, true) }
        // 最后一个字出来后第 18 帧是 288ms，下一帧墨迹干透（300ms）。
        repeat(24) {
            if (shown.tail <= 0f || shown.tail >= 1f) rule.mainClock.advanceTimeByFrame()
        }
        assertTrue("还剩 ${shown.tail} 个字", shown.tail > 0f && shown.tail < 1f)
        androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot { full += "段之后还有正文" }
        rule.mainClock.advanceTimeBy(600)
        assertEquals(full, shown.text)
        assertFalse(StreamReveal.pending.containsKey("dry"))
    }

    @Test
    fun motionChangesDuringAnswerPreserveText() {
        var saving by mutableStateOf(false)
        var reduced by mutableStateOf(false)
        var effects by mutableStateOf(true)
        lateinit var shown: RevealedInk
        rule.mainClock.autoAdvance = false
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                LocalPowerSave provides saving, LocalReducedMotion provides reduced, LocalRichFx provides effects,
            ) { shown = rememberRevealedInk("motion", "字".repeat(300), true) }
        }
        rule.mainClock.advanceTimeBy(200)
        assertTrue(shown.tail > 0f)
        val length = shown.text.length
        saving = true
        rule.mainClock.advanceTimeBy(100)
        assertEquals(0f, shown.tail)
        assertTrue(shown.text.length > length)
        saving = false
        reduced = true
        rule.mainClock.advanceTimeBy(100)
        assertEquals(0f, shown.tail)
        reduced = false
        effects = false
        rule.mainClock.advanceTimeBy(100)
        assertEquals(0f, shown.tail)
        effects = true
        rule.mainClock.advanceTimeBy(100)
        assertTrue(shown.tail > 0f)
    }

    @Test
    fun oldMessagesShowAtOnce() {
        var shown = ""
        rule.setContent { shown = rememberRevealedText("old", "以前的回答", false) }
        rule.waitForIdle()
        assertEquals("以前的回答", shown)
    }

    /** 输出中「每帧贴底」的循环一直在跑，测试框架等不到空闲：手动推进时钟。 */
    private fun frames(ms: Long = 300) { rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() }

    private fun chat(growing: () -> String): Pair<() -> LazyListState, () -> FollowBottom> {
        rule.mainClock.autoAdvance = false
        var ls: LazyListState? = null
        var fb: FollowBottom? = null
        rule.setContent {
            val s = rememberLazyListState().also { ls = it }
            val f = rememberFollowBottom(s, "c", "u1", moving = true).also { fb = it }
            LazyColumn(Modifier.fillMaxSize().testTag("list").nestedScroll(f.connection), state = s) {
                items(20) { i -> Text("第 $i 条：" + "旧消息内容。".repeat(10), Modifier.fillMaxWidth()) }
                item { Text(growing(), Modifier.fillMaxWidth()) }
            }
        }
        return { ls!! } to { fb!! }
    }

    @Test
    fun followsWhileAtTheBottom() {
        var text by mutableStateOf("开始")
        val (ls, _) = chat { text }
        frames()
        repeat(10) {
            androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot { text += "新的一行字。".repeat(20) + "\n" }
            frames(50)
        }
        frames()
        assertFalse("在底部时没跟上", ls().canScrollForward)
    }

    @Test
    fun scrollingUpStopsFollowingAndNothingJumps() {
        var text by mutableStateOf("开始")
        val (ls, fb) = chat { text }
        frames()
        rule.onNodeWithTag("list").performTouchInput { swipeDown() }
        frames(1000)
        assertFalse(fb().on)
        val index = ls().firstVisibleItemIndex
        val offset = ls().firstVisibleItemScrollOffset
        repeat(10) {
            androidx.compose.runtime.snapshots.Snapshot.withMutableSnapshot { text += "新的一行字。".repeat(20) + "\n" }
            frames(50)
        }
        frames()
        // 正在看的那段不动：不被拽到底，也不跳
        assertEquals(index, ls().firstVisibleItemIndex)
        assertEquals(offset, ls().firstVisibleItemScrollOffset)
        assertTrue(ls().canScrollForward)
    }

    @Test
    fun paragraphsSplitButCodeBlocksStayWhole() {
        val md = "第一段\n\n## 标题\n\n```kotlin\nval a = 1\n\nval b = 2\n```\n\n- 一\n- 二\n\n$$\nx\n\ny\n$$"
        assertEquals(listOf("第一段", "## 标题", "```kotlin\nval a = 1\n\nval b = 2\n```", "- 一\n- 二", "$$\nx\n\ny\n$$"), splitBlocks(md))
    }
}
