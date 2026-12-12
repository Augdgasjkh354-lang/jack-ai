package com.jack.ai

import com.jack.ai.data.Conversation
import com.jack.ai.data.Project
import com.jack.ai.ui.draftKey
import com.jack.ai.ui.quickDraftKey
import org.junit.Assert.*
import org.junit.Test

class NavigationStateTest {
    @Test fun onlyReopensSafePagesWithLiveParents() {
        val state = UiState(projects = listOf(Project("p", "项目")))
        val pages = listOf(Screen.Files, Screen.ProjectPage("p"), Screen.Settings("REMOTE"))
        val routes = (pages + Screen.Terminal("路径") + Screen.Page("文件")).savedRoutes()
        assertEquals(pages, state.restoreRoutes(routes))
        assertEquals(listOf(Screen.Files), UiState().restoreRoutes(routes))
        assertTrue(listOf(Screen.Page("文件")).savedRoutes().isEmpty())
    }

    @Test fun restoreKeepsDraftsInTheirOriginalProjectAndDropsMissingTargets() {
        val state = UiState(conversations = listOf(Conversation(id = "c")),
            projects = listOf(Project("a", "项目 A"), Project("b", "项目 B")))
        val a = state.restoreChat(null, "a", true)
        val b = state.restoreChat(null, "b", false)
        assertTrue(a.draftWork)
        assertNotEquals(draftKey(null, a.currentProjectId), draftKey(null, b.currentProjectId))
        assertNotEquals(draftKey(null, "a"), quickDraftKey("a"))
        assertNull(draftKey(null, null))
        assertEquals("c", state.restoreChat("c", "b", true).currentId)
        assertSame(state, state.restoreChat("已删除", "b", true))
        assertSame(state, state.restoreChat(null, "已删除", true))
        assertSame(a, a.restoreChat("c", null, false))
    }
}
