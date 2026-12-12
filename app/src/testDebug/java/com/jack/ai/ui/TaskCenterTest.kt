package com.jack.ai.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.jack.ai.UiState
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskCenterTest {
    @get:Rule val rule = createComposeRule()

    @Test fun completedWorkMovesToRecentAndOpensOriginalConversation() {
        val work = Conversation(id = "report", title = "周报", work = true, messages = listOf(ChatMessage(role = "user")))
        var state by mutableStateOf(UiState(conversations = listOf(work), streamingIds = setOf(work.id)))
        var opened = ""
        rule.setContent {
            JackTheme(ThemeMode.DARK, richFx = false) {
                val tasks = state.taskOverview(emptySet())
                TaskList(tasks, state.otherTasks(tasks), null, { opened = it }, {})
            }
        }
        rule.onNodeWithText("1 个对话进行中").assertExists()
        rule.runOnIdle { state = state.copy(streamingIds = emptySet()) }
        rule.onNodeWithText("最近的 Work").assertExists()
        rule.onNodeWithText("周报").performClick()
        rule.runOnIdle { assertEquals(work.id, opened) }
    }
}
