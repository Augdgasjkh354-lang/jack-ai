package com.jack.ai.data.integrations

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** 任务中心只拿到状态和数量，不带站点、请求文字、文件或确认内容。 */
internal data class RemoteLoad(val busy: Boolean = false, val waiting: Boolean = false, val queued: Int = 0, val mode: String? = null)
internal enum class RemoteLink(val label: String, val needsAttention: Boolean = false) {
    OFF("已断开"), CONNECTING("正在连站点…"), ONLINE("待命"), PAUSED("按设置暂停取件"),
    RESTRICTED("系统或电源限制", true), NETWORK("等待网络恢复", true), FAILED("暂时连不上站点", true),
    STALE("心跳已过期，连接待确认", true), EXITED("远程服务已退出", true),
}
internal data class RemoteActivity(val link: RemoteLink = RemoteLink.OFF, val load: RemoteLoad = RemoteLoad(),
                                   val lastSync: Long = 0, val unsent: Int = 0)

/** 每条连接自己的确认。站点可能在 ask 响应回到手机前就收到了用户的决定，登记与投递要按序。 */
internal class RemoteApprovals(private val timeoutMs: Long = 10 * 60_000L) {
    private val gate = Mutex()
    private val pending = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    suspend fun answered(id: String, ok: Boolean) = gate.withLock { pending.remove(id)?.complete(ok) == true }

    suspend fun confirm(ask: () -> String, revoke: (String) -> Unit, waiting: (Boolean) -> Unit): Boolean {
        val decision = CompletableDeferred<Boolean>()
        val id = gate.withLock { ask().also { pending[it] = decision } }
        return try {
            waiting(true)
            withTimeoutOrNull(timeoutMs) { decision.await() } == true
        } finally {
            waiting(false)
            if (pending.remove(id, decision)) withContext(NonCancellable + Dispatchers.IO) {
                runCatching { revoke(id) }
            }
        }
    }
}

/** 站点已经按发送顺序排好。先登记再交给 IO，避免抢跑、重复领取和旧任务收尾时删掉新任务。 */
internal class RemoteTurns(private val scope: CoroutineScope, private val changed: () -> Unit) {
    val lease = RemoteModeLease()
    val approvals = RemoteApprovals()
    private val queue = Mutex()
    private val jobs = mutableMapOf<Long, Job>()
    private var current: Long? = null
    private var mode: String? = null
    private var waiting = false
    @Volatile var load = RemoteLoad()
        private set

    private fun publish() {
        load = RemoteLoad(current != null, waiting, jobs.size - (if (current == null) 0 else 1), mode)
        changed()
    }

    @Synchronized fun stop(id: Long) { jobs[id]?.cancel() }
    @Synchronized fun stopAll() { jobs.values.toList().forEach { it.cancel() } }

    @Synchronized
    fun submit(message: RemoteMessage, stopped: suspend () -> Unit, run: suspend ((Boolean) -> Unit) -> Unit) {
        val id = message.id
        if (id in jobs || !scope.isActive) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            jobs[id] = coroutineContext.job
            if (message.mode != null) lease.started()
            publish()
            var started = false
            try {
                queue.withLock {
                    // 先按取件顺序排入互斥队列，真正的网络请求不占住轮询。
                    yield()
                    synchronized(this@RemoteTurns) { current = id; mode = message.mode; started = true; publish() }
                    run { value -> synchronized(this@RemoteTurns) { waiting = value; publish() } }
                }
            } catch (e: CancellationException) {
                if (!started) withContext(NonCancellable) { stopped() }
                throw e
            } finally {
                synchronized(this@RemoteTurns) {
                    jobs.remove(id)
                    if (current == id) { current = null; mode = null; waiting = false }
                    if (message.mode != null) lease.finished()
                    publish()
                }
            }
        }
    }
}
