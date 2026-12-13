package com.jack.ai.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import com.jack.ai.UiState
import com.jack.ai.api.BrowserDownload
import com.jack.ai.api.BrowserQueue
import com.jack.ai.data.browser.BrowserDownloads
import com.jack.ai.data.integrations.RemoteActivity
import com.jack.ai.data.integrations.RemoteLink
import com.jack.ai.data.integrations.RemoteLoad
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun opensLocalRecapAndReturnsToTasksOrTheOriginalConversation() {
        val c = Conversation(id = "abc", title = "今日笔记", messages = listOf(ChatMessage(role = "assistant", content = "正文")))
        val state = UiState(conversations = listOf(c))
        val actions = mutableListOf<String>()
        rule.setContent {
            JackTheme(ThemeMode.DARK, richFx = false) {
                TaskCenter(state, state.taskOverview(emptySet()), { actions += it; true }, {}, {}, {}, { actions += "复习" }, { actions += "提醒" })
            }
        }
        rule.onNodeWithText("今日回顾").performClick()
        rule.onNodeWithContentDescription("返回任务中心").performClick()
        rule.onNodeWithText("今日回顾").performClick()
        rule.waitUntil(5000) { rule.onAllNodesWithText("待复习").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("待复习").performClick()
        rule.onNodeWithText("提醒和任务").performScrollTo().performClick()
        rule.onNodeWithText("今日笔记").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf("复习", "提醒", c.id), actions) }
    }

    @Test fun routesRemoteAndPublicDownloadsWithoutExposingPrivateDownloads() {
        val request = BrowserDownload.Pending("https://example.org", "示例", "text/plain", 12, "", "")
        fun download(hidden: Boolean) = BrowserDownloads.Task(hidden, null, "", request, { _, _ -> error("不应开始下载") }, {})
        val hidden = download(true).apply { state = BrowserQueue.State.RUNNING }
        val downloads = DownloadCounts.from(listOf(hidden, download(false)))
        val remote = RemoteActivity(RemoteLink.ONLINE, RemoteLoad(busy = true, waiting = true, mode = "work"))
        val tasks = UiState().taskOverview(emptySet(), remote, downloads)
        assertEquals("远程待确认 · 1 项下载", tasks.summary)
        assertEquals(2, tasks.count)
        val opened = mutableListOf<String>()
        rule.setContent {
            JackTheme(ThemeMode.LIGHT, richFx = false) {
                TaskList(tasks, emptyList(), null, {}, {}, { opened += "远程" }, { opened += "下载" })
            }
        }
        rule.onNodeWithText("请在发起任务的设备上确认").performClick()
        rule.onNodeWithText("下载管理").performClick()
        rule.runOnIdle { assertEquals(listOf("远程", "下载"), opened) }
    }
}
