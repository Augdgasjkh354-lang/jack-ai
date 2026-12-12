package com.jack.ai.ui

import com.jack.ai.UiState
import com.jack.ai.api.BrowserQueue.State
import com.jack.ai.data.browser.BrowserDownloads
import com.jack.ai.data.integrations.RemoteActivity
import com.jack.ai.data.integrations.RemoteLink
import com.jack.ai.data.Conversation
import com.jack.ai.data.isChat

/** 首页只用数量。面板不复制正文、排队内容、确认内容、附件路径或推理过程。 */
internal enum class TaskPhase(val label: String) {
    CONFIRM("等待确认"), RUNNING("进行中"), QUEUED("排队中"), BLOCKED("需要处理"), PAUSED("已暂停"), RECENT("最近访问"),
}

internal data class ConversationTask(
    val id: String,
    val title: String,
    val mode: String,
    val phase: TaskPhase,
    val queued: Int,
    val detail: String,
    val updatedAt: Long,
    val privateProject: Boolean,
)

internal data class DownloadCounts(val running: Int, val queued: Int, val paused: Int, val failed: Int) {
    val active = running + queued
    val visible = active + paused + failed > 0

    companion object {
        fun from(tasks: List<BrowserDownloads.Task>): DownloadCounts {
            val states = tasks.filterNot { it.incognito }.groupingBy { it.state }.eachCount()
            return DownloadCounts(states[State.RUNNING] ?: 0, states[State.QUEUED] ?: 0,
                states[State.PAUSED] ?: 0, states[State.FAILED] ?: 0)
        }
    }
}

internal data class TaskOverview(
    val active: List<ConversationTask>,
    val remote: RemoteActivity = RemoteActivity(),
    val downloads: DownloadCounts = DownloadCounts(0, 0, 0, 0),
) {
    val remoteFailed = remote.link == RemoteLink.FAILED
    val count = active.size + downloads.active + remote.load.queued + if (remote.load.busy) 1 else 0
    val showOnHome = count > 0 || remoteFailed
    val waiting = active.count { it.phase == TaskPhase.CONFIRM }
    val running = active.count { it.phase == TaskPhase.RUNNING }
    val queued = active.sumOf { it.queued }
    val summary = buildList {
        if (waiting > 0) add("$waiting 个待确认")
        if (remoteFailed) add(if (remote.lastSync > 0) "远程连接中断" else "远程未连上")
        else if (remote.load.waiting) add("远程待确认")
        else if (remote.load.busy) add("远程回答中")
        if (running > 0) add("$running 个对话进行中")
        if (queued + remote.load.queued > 0) add("${queued + remote.load.queued} 条消息排队")
        if (downloads.active > 0) add("${downloads.active} 项下载")
    }.joinToString(" · ")
}

private fun UiState.task(c: Conversation, phase: TaskPhase, goalRunning: Boolean = false): ConversationTask {
    val project = project(c.projectId)
    // 项目被移除或隔离时，不把项目名、标题和工具参数带到外面。
    val hidden = c.projectId != null && project?.isolated != false && currentProjectId != c.projectId
    val reply = c.messages.lastOrNull()?.takeIf { it.role == "assistant" }
    val detail = when {
        hidden -> ""
        phase == TaskPhase.RUNNING && goalRunning -> "正在自动续做"
        phase == TaskPhase.RUNNING -> {
            val step = reply?.searches?.lastOrNull { it.pending }
            step?.progress?.takeIf { it.isNotBlank() } ?: step?.query
                ?: reply?.plan?.firstOrNull { it.status == "doing" }?.text
                ?: if (!reply?.content.isNullOrBlank()) "正在撰写回答" else "正在思考"
        }
        phase == TaskPhase.BLOCKED || phase == TaskPhase.PAUSED -> c.goal?.objective.orEmpty()
        phase == TaskPhase.RECENT && reply?.files?.isNotEmpty() == true -> "最近一次回答有 ${reply.files.size} 个文件"
        else -> ""
    }
    return ConversationTask(
        c.id, if (hidden) "隐私项目对话" else c.title.ifBlank { "新对话" },
        if (c.isChat()) "Chat" else "Work", phase, queued[c.id].orEmpty().size,
        detail.take(100).lineSequence().first(), c.updatedAt, hidden,
    )
}

/** 以实际执行者为准。同一对话同时在续做、接管、排队时仍然只占一行。 */
internal fun UiState.taskOverview(runningGoals: Set<String>, remote: RemoteActivity = RemoteActivity(),
                                  downloads: DownloadCounts = DownloadCounts(0, 0, 0, 0)): TaskOverview {
    if (streamingIds.isEmpty() && queued.isEmpty() && confirmations.isEmpty() && runningGoals.isEmpty())
        return TaskOverview(emptyList(), remote, downloads)
    val confirming = confirmations.mapNotNull { it.convId }.toSet()
    val ids = confirming + streamingIds + runningGoals + queued.keys
    val rows = ids.mapNotNull { id ->
        val c = conversations.firstOrNull { it.id == id } ?: return@mapNotNull null
        val phase = when {
            id in confirming -> TaskPhase.CONFIRM
            id in streamingIds || id in runningGoals -> TaskPhase.RUNNING
            !queued[id].isNullOrEmpty() -> TaskPhase.QUEUED
            else -> return@mapNotNull null
        }
        task(c, phase, goalRunning = id in runningGoals && id !in streamingIds)
    }.sortedBy { it.phase }
    return TaskOverview(rows, remote, downloads)
}

/** 只在打开面板后查找。近期对话只给入口，不把中断、等待调度的任务推断为已完成。 */
internal fun UiState.otherTasks(overview: TaskOverview): List<ConversationTask> {
    val active = overview.active.mapTo(HashSet()) { it.id }
    val attention = mutableListOf<ConversationTask>()
    val recent = mutableListOf<ConversationTask>()
    for (c in conversations) {
        if (c.id in active) continue
        when (c.goal?.status) {
            "blocked" -> attention.add(task(c, TaskPhase.BLOCKED))
            "paused" -> attention.add(task(c, TaskPhase.PAUSED))
            else -> if (recent.size < 5 && c.work && c.messages.isNotEmpty()) recent.add(task(c, TaskPhase.RECENT))
        }
    }
    return attention + recent
}

/** 从任务、回顾或来源进对话时，重新核对对象和输入框，不丢失正在导入的附件。 */
internal fun com.jack.ai.ChatViewModel.openSavedConversation(
    context: android.content.Context, id: String, projectId: String? = null,
): Boolean {
    val latest = state.value
    val target = latest.conversations.firstOrNull { it.id == id }
    val reason = when {
        target == null -> "对话已移除"
        projectId != null && (target.projectId != projectId || latest.project(projectId) == null) -> "来源对话已不在这个项目"
        id != latest.currentId && (latest.importing || latest.pending.isNotEmpty()) -> "先处理输入框里未发送的附件，再切换对话"
        else -> null
    }
    if (reason != null) {
        android.widget.Toast.makeText(context, reason, android.widget.Toast.LENGTH_SHORT).show()
        return false
    }
    if (id != latest.currentId) select(id)
    return true
}
