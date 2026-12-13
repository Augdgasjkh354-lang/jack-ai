package com.jack.ai.features

import android.app.Application
import com.jack.ai.AskWidget
import com.jack.ai.UiState
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.Endpoint
import com.jack.ai.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 各功能块共用的东西：界面状态、存储、协程，以及改对话、保存的几个基本操作。
 * 界面只看一个 UiState，所有功能块都改的是同一个。
 */
class AppCore(val app: Application, val store: Store, val scope: CoroutineScope) {
    val state = MutableStateFlow(UiState())
    /** 写文件按顺序来，免得两次保存互相覆盖。 */
    val ioSerial = Dispatchers.IO.limitedParallelism(1)
    /** 停下某个对话正在进行的回答（由 ChatViewModel 设置）。 */
    var stopConv: (String) -> Unit = {}
    /** 停下所有回答并等它们收尾完（恢复备份前用，免得旧回答收尾时的保存盖掉刚恢复的数据）。 */
    var stopAndWait: suspend () -> Unit = {}

    fun toast(msg: String) = state.update { it.copy(toast = msg) }

    private val waiting = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CompletableDeferred<Boolean>>()

    /**
     * 弹窗问用户，等他点了再继续。几个回答同时要问时排队，一个一个问。
     * 用户停止回答（协程被取消）时这个弹窗自动收起，排在后面的接着出来。
     */
    suspend fun confirm(title: String, body: String, action: String, always: com.jack.ai.data.AllowRule? = null, convId: String? = null): Boolean {
        val req = com.jack.ai.ConfirmRequest(com.jack.ai.data.newId(), title, body, action, always, convId)
        val answer = kotlinx.coroutines.CompletableDeferred<Boolean>()
        waiting[req.id] = answer
        state.update { it.copy(confirmations = it.confirmations + req) }
        return try {
            answer.await()
        } finally {
            waiting.remove(req.id)
            state.update { it.copy(confirmations = it.confirmations - req) }
        }
    }

    fun answerConfirm(id: String, ok: Boolean) {
        waiting[id]?.complete(ok)
    }

    fun updateConv(id: String, transform: (Conversation) -> Conversation) {
        state.update { s ->
            s.copy(conversations = s.conversations.map {
                if (it.id == id) transform(it).copy(updatedAt = System.currentTimeMillis()) else it
            }.sortedByDescending { it.updatedAt })
        }
    }

    fun patchMessage(convId: String, msgId: String, transform: (ChatMessage) -> ChatMessage) {
        state.update { s ->
            // 流式回复大多改最近对话的最后一条。每次都在当前快照里按编号查，不能跨切分支复用下标。
            val ci = s.conversations.indexOfFirst { it.id == convId }
            if (ci < 0) return@update s
            val conv = s.conversations[ci]
            val mi = conv.messages.indexOfLast { it.id == msgId }
            if (mi < 0) return@update s
            val next = transform(conv.messages[mi])
            if (next == conv.messages[mi]) return@update s
            val messages = conv.messages.toMutableList().apply { this[mi] = next }
            s.copy(conversations = s.conversations.toMutableList().apply { this[ci] = conv.copy(messages = messages) })
        }
    }

    /** 修改对话但不改变排序时间。 */
    fun updateConvQuiet(id: String, transform: (Conversation) -> Conversation) {
        state.update { s -> s.copy(conversations = s.conversations.map { if (it.id == id) transform(it) else it }) }
    }

    private val saveQueued = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * 保存全部对话。一次回答里会叫好几次，这里合并成一次：300 毫秒内的多次调用只写一遍，
     * 写的是那一刻最新的状态。
     */
    fun persist() {
        if (!saveQueued.compareAndSet(false, true)) return
        scope.launch(ioSerial) {
            kotlinx.coroutines.delay(300)
            saveQueued.set(false)
            // 空对话不保存
            try {
                store.saveConversations(state.value.conversations.filter { it.messages.isNotEmpty() })
            } catch (_: java.io.IOException) {
                toast("对话未能完整保存，请检查剩余空间，暂时不要关闭应用")
            }
        }
    }

    fun persistProjects() {
        val snapshot = state.value.projects
        scope.launch(ioSerial) {
            try {
                store.saveProjects(snapshot)
            } catch (_: java.io.IOException) {
                toast("项目未能保存，请检查剩余空间，暂时不要关闭应用")
            }
        }
    }

    fun refreshWidget() {
        AskWidget.refresh(app)
    }

    /** 记一笔用量：写进每日统计（当场算钱），再累加到对话上。 */
    fun recordSpend(convId: String, ep: Endpoint, prompt: Int, hit: Int?, completion: Int, prefix: String? = null, tag: String = "", exact: Double? = null) {
        scope.launch(Dispatchers.IO) {
            val title = state.value.conversations.firstOrNull { it.id == convId }?.title.orEmpty()
            val cost = store.addUsage(ep, prompt, hit, completion, label = "对话「${title.take(12)}」" + (if (tag.isNotEmpty()) " · $tag" else ""), prefix = prefix.orEmpty(), exact = exact)
            updateConvQuiet(convId) {
                it.copy(
                    spentTokens = it.spentTokens + prompt + completion,
                    requests = it.requests + 1,
                    spentPrompt = it.spentPrompt + prompt,
                    spentHit = it.spentHit + (hit ?: 0),
                    spentCompletion = it.spentCompletion + completion,
                    spentCost = it.spentCost + (cost ?: 0.0),
                    unpriced = it.unpriced || cost == null,
                )
            }
            persist()
        }
    }
}

/** 功能块的基类：把 AppCore 的常用东西直接拿来用。 */
abstract class Feature(protected val core: AppCore) {
    protected val state get() = core.state
    protected val store get() = core.store
    protected val scope get() = core.scope
    protected val ioSerial get() = core.ioSerial
    protected val app: Application get() = core.app
    protected fun updateConv(id: String, transform: (Conversation) -> Conversation) = core.updateConv(id, transform)
    protected fun updateConvQuiet(id: String, transform: (Conversation) -> Conversation) = core.updateConvQuiet(id, transform)
    protected fun persist() = core.persist()
    protected fun persistProjects() = core.persistProjects()
    protected fun refreshWidget() = core.refreshWidget()
}
