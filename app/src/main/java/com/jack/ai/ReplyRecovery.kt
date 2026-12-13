package com.jack.ai

import android.app.Application
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.background.ExitKind
import com.jack.ai.data.background.RecoveryPolicy
import com.jack.ai.tools.TaskCheckpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.io.IOException

/** 只认本次真正保存过的阶段，绝不从空正文、耗时或消息位置猜测旧版本的执行状态。 */
internal fun ChatMessage.recoverReply(exit: ExitKind): ChatMessage {
    if (role != "assistant" || replyStage.isBlank() || replyStage == "review" || replyStage == "interrupted") return this
    val why = when (replyStage) {
        "paused" -> "这条回答已暂停。"
        "request" -> "${exit.label}。${TaskCheckpoint.UNCONFIRMED_REQUEST}"
        "tool" -> "${exit.label}。上一步操作的结果不明，请先核对已有文件和操作记录。"
        else -> "${exit.label}。已保留上次进度。"
    }
    return copy(error = why + " 核对后可点「继续」。",
        replyStage = if (replyStage == "tool" || replyStage == "request") "review" else "interrupted",
        searches = searches.map { if (it.pending) it.copy(pending = false) else it })
}

internal fun recoverReplies(app: Application, list: List<Conversation>): List<Conversation> {
    val exit by lazy { RecoveryPolicy.previousExit(app) }
    return list.map { conv ->
        val i = conv.messages.indexOfLast { it.role == "assistant" }
        if (i < 0 || conv.messages[i].replyStage.isBlank()) return@map conv
        val m = conv.messages[i]
        if (m.replyStage == "review" || m.replyStage == "interrupted") return@map conv
        val recovered = m.recoverReply(if (m.createdAt > 0) RecoveryPolicy.exitSince(app, m.createdAt) else exit)
        if (recovered === m) conv else conv.copy(messages = conv.messages.toMutableList().also { it[i] = recovered })
    }
}

/** 在请求和工具边界刷盘。排到队首才取当前版本，已删除、已替换的消息不能复活。 */
internal suspend fun ChatViewModel.checkpointReply(convId: String, replyId: String, stage: String?) {
    if (stage != null) patchMessage(convId, replyId) { it.copy(replyStage = stage) }
    withContext(core.ioSerial) {
        val conv = _state.value.conversations.firstOrNull { it.id == convId }
        if (conv == null || conv.messages.none { it.id == replyId } || core.restorationNeedsRestart) {
            // 被删除或替换的消息不能继续产生外部操作。收尾只需跳过写入，不再复活旧数据。
            if (stage != null) throw CancellationException("任务已被移除或替换")
            return@withContext
        }
        try {
            store.saveReplySnapshot(conv)
        } catch (e: IOException) {
            throw TaskCheckpoint.Blocked("任务进度未能保存，请检查剩余空间。已停止自动执行，请勿关闭应用。", e)
        }
    }
}
