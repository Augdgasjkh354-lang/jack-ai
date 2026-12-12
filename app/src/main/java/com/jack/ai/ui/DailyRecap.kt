package com.jack.ai.ui

import com.jack.ai.UiState
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.INBOX_ID
import com.jack.ai.data.Retired
import com.jack.ai.data.Routine
import com.jack.ai.data.RunRecord
import com.jack.ai.data.nextAt
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

// 同一条回答的附件可能增删或重排。按路径生成本次查找用的编号，不按文件名或下标猜。
private val GeneratedFile.recapId get() = UUID.nameUUIDFromBytes(path.toByteArray())

/** 打开回顾时生成一次。保留能回到原处的编号，不保存正文、文件路径或运行日志。 */
internal data class DailyRecap(
    val at: Long, val chats: List<Chat>, val files: List<Source>, val due: Int,
    val upcoming: List<Event>, val runs: List<Event>,
) {
    val fileCount get() = files.size
    data class Chat(val id: String, val title: String, val mode: String, val at: Long, val replies: Int, val files: Int)
    data class Event(val title: String, val at: Long, val status: String, val chatId: String? = null, val problem: Boolean = false)

    /** 列表展示和点击时都向当前对话取原件。换版本、移入隐私项目或删掉回答后不再沿用旧入口。 */
    data class Source(val chatId: String, val messageId: String, val fileId: UUID, val at: Long) {
        fun resolve(state: UiState): GeneratedFile? {
            val chat = state.conversations.firstOrNull { it.id == chatId } ?: return null
            if (state.privateTask(chat) || state.routines.any { it.convId == chatId }) return null
            val m = chat.messages.lastOrNull { it.id == messageId } ?: return null
            if (m.role != "assistant" || m.error != null || m.createdAt + m.durationMs != at ||
                (chatId in state.streamingIds && m === chat.messages.last())) return null
            return m.files.firstOrNull { it.recapId == fileId }
        }
    }
}

private fun Routine.recapTitle() = if (sourceProjects != null && title.isNotBlank()) title else when (kind) {
    "reminder" -> "提醒"
    "watch" -> "监控"
    else -> "定时任务"
}

internal fun UiState.dailyRecap(logs: List<RunRecord>, now: Long = System.currentTimeMillis()): DailyRecap {
    val zone = ZoneId.systemDefault()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val tomorrow = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    val visible = projects.filterNot { it.isolated }.mapTo(hashSetOf()) { it.id }
    val hidden = conversations.filter { it.projectId != null && it.projectId !in visible }.mapTo(hashSetOf()) { it.id }
    val results = routines.mapTo(hashSetOf()) { it.convId }
    val sources = linkedMapOf<String, DailyRecap.Source>()
    val chats = conversations.mapNotNull { c ->
        // 定时任务的结果单列，不当成一次手动对话。兼容任务已删除、对话仍保留的旧收件箱。
        if (c.id in hidden || c.id in results || c.id == INBOX_ID || c.id == Retired.FREE_TIME_CONV ||
            c.ownLife || c.messages.firstOrNull()?.content?.startsWith("⏰ ") == true) return@mapNotNull null
        var replies = 0
        var last = 0L
        val files = hashSetOf<String>()
        c.messages.forEachIndexed { i, m ->
            if (m.role != "assistant" || m.error != null || (i == c.messages.lastIndex && c.id in streamingIds)) return@forEachIndexed
            val at = m.createdAt + m.durationMs
            if (at !in start..now || (m.content.isBlank() && m.files.isEmpty() && m.asks.isEmpty() && m.drafts.isEmpty())) return@forEachIndexed
            replies++
            last = maxOf(last, at)
            m.files.forEach { file ->
                files += file.path
                if (at >= (sources[file.path]?.at ?: Long.MIN_VALUE))
                    sources[file.path] = DailyRecap.Source(c.id, m.id, file.recapId, at)
            }
        }
        if (replies == 0) return@mapNotNull null
        val mode = when {
            c.id.startsWith("remote-") -> "远程"
            c.work -> "Work"
            else -> "Chat"
        }
        DailyRecap.Chat(c.id, c.title.ifBlank { "新对话" }, mode, last, replies, files.size)
    }.sortedByDescending { it.at }

    val scheduled = routines.filter { r ->
        r.convId !in hidden && r.sourceProjects.orEmpty().all { it in visible }
    }.associateBy { it.id }
    val upcoming = scheduled.values.filter { it.kind != "watch" }.mapNotNull { r ->
        val at = r.nextAt(now)?.takeIf { it < tomorrow } ?: return@mapNotNull null
        DailyRecap.Event(r.recapTitle(), at, if (r.kind == "reminder") "提醒" else "定时任务")
    }.sortedBy { it.at }

    // 和运行记录页一样取每项的最后一次。排期、触发、完成三个状态分别处理。
    val runs = logs.asReversed().filter { it.startedAt in start..now }.distinctBy { it.routineId }.mapNotNull { run ->
        val r = scheduled[run.routineId] ?: return@mapNotNull null
        val chat = r.convId.takeIf { id -> r.sourceProjects != null &&
            conversations.any { it.id == id && it.messages.any { m -> m.role == "assistant" && m.createdAt >= run.startedAt } } }
        DailyRecap.Event(r.recapTitle(), run.startedAt, run.statusText(now), chat,
            run.interrupted(now) || run.status in setOf("failed", "paused", "needs_setup", "partial", "unknown"))
    }
    return DailyRecap(now, chats, sources.values.sortedByDescending { it.at }, cards.count { it.due <= now }, upcoming, runs)
}
