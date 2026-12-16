package com.jack.ai.features

import android.app.Application
import android.net.Uri
import com.jack.ai.AskWidget
import com.jack.ai.UiState
import com.jack.ai.api.ApiException
import com.jack.ai.api.DeepSeekClient
import com.jack.ai.chat.PromptBuilder
import com.jack.ai.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** 提醒和定时任务，以及后台任务结果并回对话。 */
class RoutinesFeature(core: AppCore) : Feature(core) {
    fun saveRoutine(r: Routine) {
        val list = Routines.saveEdited(app, r)
        state.update { it.copy(routines = list) }
        refreshWidget()
    }

    fun deleteRoutine(id: String) {
        val list = Routines.delete(app, id)
        state.update { it.copy(routines = list) }
        refreshWidget()
    }

    fun reloadRoutines() = state.update { it.copy(routines = store.loadRoutines()) }

    /** 把后台任务的结果并进对话。openId 不为空时，合并后打开那个对话。 */
    fun mergeInbox(openId: String? = null, open: (String) -> Unit = {}) {
        scope.launch(ioSerial) {
            if (core.restorationNeedsRestart) return@launch
            try {
                val projects = store.loadProjects()
                val routines = store.loadRoutines().associateBy { it.id }
                val scoped = HashMap<String, String>()
                store.takeInbox(accept = { item ->
                    val routine = routines[item.routineId]
                    val source = item.sourceProjects.orEmpty() + routine?.sourceProjects.orEmpty()
                    val pinned = item.privateSourceProjectId ?: routine?.privateSourceProjectId
                    val project = try { routineProject(source, projects, pinned) } catch (_: com.jack.ai.tools.TaskCheckpoint.Blocked) {
                        return@takeInbox false // 原文和文件索引保留在收件箱，不并入普通对话。
                    }
                    val currentProject = state.value.conversations.firstOrNull { it.id == item.convId }?.projectId
                    if (project != null && currentProject != null && currentProject != project.id) return@takeInbox false
                    project?.let { scoped[item.convId] = it.id }
                    true
                }) { items ->
                    val version = appVersion(app)
                    state.update { s -> s.copy(conversations = s.conversations.withInbox(items, version, scoped)) }
                    core.saveConversationState()
                }
            } catch (e: IOException) {
                state.update { it.copy(toast = "后台结果还没存好，已保留在收件箱") }
            }
            // 交给调用方像点抽屉里的对话一样打开：要换上这个对话的 Chat/Work 模型，正在回答的也要停下
            if (openId != null && state.value.conversations.any { it.id == openId }) {
                withContext(Dispatchers.Main) { open(openId) }
            }
        }
    }
}

/** 后台结果按原回答编号合并。写完对话、还没清空收件箱时被回收，也只显示一次。 */
internal fun List<Conversation>.withInbox(items: List<InboxItem>, version: Int,
                                          scoped: Map<String, String> = emptyMap()): List<Conversation> {
    val conversations = associateByTo(linkedMapOf()) { it.id }
    for (item in items) {
        val initial = conversations[item.convId]
        val projectId = scoped[item.convId]
        val old = if (projectId != null) initial?.copy(projectId = projectId) else initial
        if (old?.messages?.any { it.id == item.answerId } == true) {
            conversations[old.id] = old
            continue
        }
        val messages = listOfNotNull(
            ChatMessage(role = "user", content = (if (item.remote) "" else "⏰ ") + item.prompt.ifBlank { item.title },
                createdAt = item.at).takeUnless { item.aside },
            ChatMessage(id = item.answerId, role = "assistant", content = item.result, model = item.model ?: MODEL_FLASH,
                files = item.files, error = item.error, appVersion = version, createdAt = item.at + 1),
        )
        val title = if (item.aside) item.title else (if (item.remote) "📱 " else "⏰ ") + item.title
        val c = old ?: Conversation(id = item.convId, title = title, work = item.work, projectId = projectId)
        // 只认手机执行端已经核对过的模式，给之前丢了标记的本地副本补齐。
        val mode = c.remoteMode ?: item.remoteMode?.takeIf { item.remote }
        conversations[c.id] = c.copy(messages = c.messages + messages, updatedAt = maxOf(old?.updatedAt ?: 0, item.at),
            remoteMode = mode, work = if (mode != null) mode == com.jack.ai.data.integrations.RemoteModes.WORK else c.work)
    }
    return conversations.values.sortedByDescending { it.updatedAt }
}
