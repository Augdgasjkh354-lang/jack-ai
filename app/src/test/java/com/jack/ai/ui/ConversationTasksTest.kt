package com.jack.ai.ui

import com.jack.ai.ConfirmRequest
import com.jack.ai.UiState
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.Goal
import com.jack.ai.data.Project
import com.jack.ai.data.SearchRecord
import org.junit.Assert.*
import org.junit.Test

class ConversationTasksTest {
    @Test fun countsMessagesSeparatelyAndFollowsRealOwners() {
        val waiting = Conversation(id = "a", work = true)
        val busy = Conversation(id = "b", messages = listOf(ChatMessage(role = "assistant",
            searches = listOf(SearchRecord("导出", pending = true, progress = "第 3 页")))))
        val scheduled = Conversation(id = "c", goal = Goal("计划", emptyList()))
        val state = UiState(conversations = listOf(busy, scheduled, waiting),
            streamingIds = setOf("b", "a"), queued = mapOf("b" to listOf("排一", "排二")),
            confirmations = listOf(ConfirmRequest("1", "请求", "内容", "同意", convId = "a")))
        val tasks = state.taskOverview(setOf("b"))
        assertEquals(listOf("a", "b"), tasks.active.map { it.id })
        assertEquals(1, tasks.waiting)
        assertEquals(1, tasks.running)
        assertEquals(2, tasks.queued)
        assertEquals("第 3 页", tasks.active.last().detail)
        assertEquals("正在自动续做", state.taskOverview(setOf("c")).active.single { it.id == "c" }.detail)
    }

    @Test fun privateWorkAndStaleQueueEntriesStayOutOfPreviews() {
        val privateWork = Conversation(id = "work", title = "私密标题", projectId = "p", work = true,
            messages = listOf(ChatMessage(role = "assistant", searches = listOf(SearchRecord("私密查询", pending = true)))))
        val state = UiState(conversations = listOf(privateWork), projects = listOf(Project("p", "项目", isolated = true)),
            streamingIds = setOf("work"), queued = mapOf("work" to listOf("私密草稿")))
        val row = state.taskOverview(emptySet()).active.single()
        assertTrue(row.privateProject)
        assertFalse(row.toString().contains("私密"))
        assertEquals(TaskPhase.QUEUED, state.copy(streamingIds = emptySet()).taskOverview(emptySet()).active.single().phase)
        val removed = state.copy(conversations = emptyList())
        assertTrue(removed.taskOverview(emptySet()).active.isEmpty())
    }
}
