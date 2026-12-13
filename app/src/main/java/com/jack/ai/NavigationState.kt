package com.jack.ai

import com.jack.ai.ui.SubPage

/** 只记能安全重开的页面。终端和网页有自己的启动动作，不存路径，也不替用户再开一次。 */
internal fun List<Screen>.savedRoutes(): ArrayList<String> {
    val routes = arrayListOf<String>()
    for (page in this) {
        routes += when (page) {
            is Screen.Settings -> "settings/" + page.page.orEmpty()
            is Screen.ProjectPage -> "project/" + page.id
            Screen.Routines -> "routines"
            Screen.Workflows -> "workflows"
            Screen.Usage -> "usage"
            Screen.Guide -> "guide"
            is Screen.Page, is Screen.Terminal -> break
            else -> subOf(page)?.id ?: break
        }
    }
    return routes
}

internal fun UiState.restoreRoutes(routes: List<String>): List<Screen> = buildList {
    for (route in routes) {
        val page = when {
            route.startsWith("settings/") -> Screen.Settings(route.substringAfter('/').ifEmpty { null })
            route.startsWith("project/") -> project(route.substringAfter('/'))?.let { Screen.ProjectPage(it.id) }
            route == "routines" -> Screen.Routines
            route == "workflows" -> Screen.Workflows
            route == "usage" -> Screen.Usage
            route == "guide" -> Screen.Guide
            else -> SubPage.entries.firstOrNull { it.id == route }?.let { screenOf(it) }
        }
        add(page ?: break)
    }
}

/** 恢复选择不调用 select / newChat，避免触发记忆整理或清掉正在导入的附件。 */
internal fun UiState.restoreChat(id: String?, projectId: String?, work: Boolean): UiState {
    if (currentId != null || draftProjectId != null || draftWork || importing || pending.isNotEmpty()) return this
    return when {
        id != null -> if (conversations.any { it.id == id }) copy(currentId = id) else this
        projectId != null && project(projectId) == null -> this
        else -> copy(draftProjectId = projectId, draftWork = work)
    }
}
