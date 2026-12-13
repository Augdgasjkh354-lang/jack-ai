package com.jack.ai.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReplyFeedbackTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun interruptedStreamKeepsTextAndHandsOffToRetryWithoutMotion() {
        var message by mutableStateOf(ChatMessage(role = "assistant", content = "保留这句"))
        var streaming by mutableStateOf(true)
        var retries = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            JackTheme(ThemeMode.DARK, fontScale = 1.3f, richFx = false) {
                Box(Modifier.width(320.dp)) {
                    AssistantMessage(message, streaming, isLast = true, onRegenerate = { retries++ }, onDelete = {})
                }
            }
        }
        rule.mainClock.advanceTimeBy(750)
        rule.onNodeWithText("正在生成").assertIsDisplayed()
        rule.onNodeWithContentDescription("重新回答").assertDoesNotExist()
        // 手动时钟下先发布这次失败，不能依赖额外的动画帧触发重组。
        Snapshot.withMutableSnapshot {
            message = message.copy(error = "连接中断")
            streaming = false
        }
        rule.mainClock.advanceTimeBy(750)
        rule.onNodeWithText("正在生成").assertDoesNotExist()
        rule.onNodeWithText("连接中断").assertIsDisplayed()
        rule.onNodeWithText("保留这句").assertIsDisplayed()
        rule.onNodeWithContentDescription("重新回答").performClick()
        rule.runOnIdle { assertEquals(1, retries) }
    }
}
