package com.jack.ai

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jack.ai.WorkTaskNotifications.ID
import com.jack.ai.WorkTaskNotifications.Row
import com.jack.ai.data.Routines
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.tools.TaskCheckpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/** 回答由应用进程持有。只有系统已经准入且仍有活跃步骤时，服务才能持有唤醒锁。 */
class WorkService : Service() {
    private var wake: WorkWake? = null
    private val main = Handler(Looper.getMainLooper())
    private var nextPost = 0L
    private val pendingPost = Runnable {
        synchronized(Companion) { if (owner === this) post(this) }
    }

    /** 密集的工具和输出回调共用一次尾部刷新，不为耗时显示轮询。 */
    private fun progressChanged() {
        val now = SystemClock.elapsedRealtime()
        if (now >= nextPost) post(this)
        else {
            main.removeCallbacks(pendingPost)
            main.postDelayed(pendingPost, nextPost - now)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promote(notification: Notification) =
        ServiceCompat.startForeground(this, ID, notification,
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = synchronized(Companion) {
        // 迟到的启动请求、系统重建或旧通知都不能凭空重新执行任务。
        if (requested == null || intent?.getStringExtra("request") != requested || runs.values.none { it.active }) {
            if (owner == null) {
                // 即便任务先结束，也必须兑现已发出的 startForegroundService；否则部分版本会杀进程。
                // 仅同步确认后撤下，不建立执行权、不拿锁，也不能停止排队中的另一个新请求。
                if (intent?.hasExtra("request") == true) runCatching {
                    promote(WorkTaskNotifications.closing(this))
                    stopForeground(STOP_FOREGROUND_REMOVE)
                }
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }
        requested = null
        try {
            promote(notification(this))
        } catch (_: Exception) {
            stopSelf()
            denied(this, "系统未允许后台运行，请回到 Kavi 查看进度")
            return START_NOT_STICKY
        }
        owner = this
        wake = WorkWake(applicationContext) {
            synchronized(Companion) {
                if (owner === this) {
                    wake?.sample()
                    updateWake()
                }
            }
        }.also { it.observe() }
        admitted(this)
        START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) = synchronized(Companion) {
        // Android 15 只给几秒钟，不能等网络回包、文件落盘或下一次进度。
        stopSelf()
        if (owner === this) {
            quotaClosed = true
            detach()
            denied(this, "系统后台运行时长已用完，请回到 Kavi 查看进度")
        }
    }

    private fun detach() {
        owner = null
        main.removeCallbacks(pendingPost)
        wake?.close()
        wake = null
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        synchronized(Companion) {
            if (owner === this) {
                detach()
                denied(this, "后台服务已停止，请回到 Kavi 查看进度")
            }
        }
        super.onDestroy()
    }

    companion object {
        private enum class Phase { RUNNING, REQUESTED, SAVING, PAUSED, RESUMING }
        private class Run(var work: Boolean, val canPause: Boolean, val job: Job?) {
            val token = UUID.randomUUID().toString()
            val started = SystemClock.elapsedRealtime()
            var last = started
            var step = 0
            var status = "正在准备"
            var waiting = 0
            var loss: String? = null
            var phase = Phase.RUNNING
            var gate: CompletableDeferred<Unit>? = null
            val active get() = waiting == 0 && phase != Phase.PAUSED

            fun row(id: String): Row {
                val stage = when (phase) {
                    Phase.REQUESTED -> "当前步骤结束后暂停"
                    Phase.SAVING -> "正在保存进度"
                    Phase.PAUSED -> "已暂停"
                    Phase.RESUMING -> "正在恢复"
                    Phase.RUNNING -> if (step == 0) status else "第 ${step} 步 · $status"
                }
                return Row(id, token, work, System.currentTimeMillis() - (SystemClock.elapsedRealtime() - started),
                    stage, canPause && phase == Phase.RUNNING)
            }
        }

        // 启动、结束、系统回调共用这把锁，最后一个任务收尾不能误撤后来任务的通知。
        private val runs = linkedMapOf<String, Run>()
        private var owner: WorkService? = null
        private var requested: String? = null
        private var quotaClosed = false
        private val paused = MutableStateFlow<Set<String>>(emptySet())
        internal val pausedIds = paused.asStateFlow()
        private val pausable = MutableStateFlow<Set<String>>(emptySet())
        internal val pausableIds = pausable.asStateFlow()
        private val pauseRequested = MutableStateFlow<Set<String>>(emptySet())
        internal val pauseRequestedIds = pauseRequested.asStateFlow()

        private fun publishControls() {
            pausable.value = runs.filterValues { it.active && it.canPause && it.phase == Phase.RUNNING }.keys
            pauseRequested.value = runs.filterValues { it.phase == Phase.REQUESTED || it.phase == Phase.SAVING }.keys
        }

        private fun updateWake() {
            owner?.wake?.update(runs.values.filter { it.active }.maxOfOrNull { it.last })
        }

        private fun notification(ctx: Context) =
            WorkTaskNotifications.summary(ctx, runs.filterValues { it.active }.map { (id, r) -> r.row(id) })

        private fun post(ctx: Context) {
            val service = owner ?: return
            if (!Routines.canNotify(ctx)) return
            service.main.removeCallbacks(service.pendingPost)
            service.nextPost = SystemClock.elapsedRealtime() + 1_000L
            runCatching { NotificationManagerCompat.from(ctx).notify(ID, notification(ctx)) }
        }

        private fun denied(ctx: Context, reason: String) {
            requested = null
            val app = ctx.applicationContext as? KaviApp
            for ((id, run) in runs) {
                if (run.phase == Phase.RESUMING) {
                    run.phase = Phase.PAUSED
                    WorkTaskNotifications.paused(ctx, run.row(id), reason = reason)
                }
                if (run.active) run.loss = reason
                if (run.active && app?.loadedState != null) {
                    Handler(Looper.getMainLooper()).post {
                        if (synchronized(this) { owner == null && runs[id] === run && run.active }) {
                            app.chatViewModel.backgroundLost(id, reason)
                        }
                    }
                }
            }
        }

        private fun admitted(ctx: Context) {
            // 另一任务先获准、旧任务稍后才确认时，两者可共用当前服务。不能沿用旧的拒绝原因。
            for ((id, run) in runs) if (run.active && run.loss != null) {
                run.loss = null
                val app = ctx.applicationContext as? KaviApp
                if (app?.loadedState != null) app.chatViewModel.clearReplyBackgroundLoss(id)
            }
            for ((id, run) in runs) if (run.phase == Phase.RESUMING) {
                run.phase = Phase.RUNNING
                run.last = SystemClock.elapsedRealtime()
                paused.value -= id
                WorkTaskNotifications.clearPaused(ctx, run.token)
                val gate = run.gate
                run.gate = null
                // 恢复用户代码不能占着服务锁。
                Handler(Looper.getMainLooper()).post { gate?.complete(Unit) }
            }
            publishControls()
            updateWake()
        }

        /** 仅新任务、用户回答确认和用户主动继续可发起服务请求。进度更新不能自我拉活。 */
        private fun refresh(ctx: Context, mayStart: Boolean) {
            publishControls()
            if (runs.values.none { it.active }) {
                requested = null
                owner?.let { it.detach(); it.stopSelf() }
                return
            }
            if (owner != null) {
                admitted(ctx)
                post(ctx)
            } else if (mayStart && requested == null) {
                if (MainActivity.visible) quotaClosed = false
                if (quotaClosed) {
                    denied(ctx, "系统后台运行时长已用完，请回到 Kavi 查看进度")
                    return
                }
                val request = UUID.randomUUID().toString()
                requested = request
                val intent = Intent(ctx, WorkService::class.java).putExtra("request", request)
                if (runCatching { ContextCompat.startForegroundService(ctx, intent) }.getOrNull() == null) {
                    denied(ctx, "系统未允许后台运行，请回到 Kavi 查看进度")
                }
            }
        }

        @Synchronized
        internal fun refreshPrivacy(ctx: Context) {
            post(ctx)
            runs.forEach { (id, run) ->
                if (run.phase == Phase.PAUSED) WorkTaskNotifications.paused(ctx, run.row(id))
            }
        }

        @Synchronized
        internal fun owns(id: String, token: String) = runs[id]?.token == token

        @Synchronized
        fun start(ctx: Context, convId: String, title: String, work: Boolean, canPause: Boolean = false, ownerJob: Job? = null): String {
            val run = Run(work, canPause, ownerJob ?: (ctx.applicationContext as? KaviApp)?.replyEngine?.jobs?.get(convId))
            runs.put(convId, run)?.let { old ->
                old.gate?.cancel()
                if (convId in paused.value) {
                    paused.value -= convId
                    WorkTaskNotifications.clearPaused(ctx, old.token)
                }
            }
            refresh(ctx, mayStart = true)
            return run.token
        }

        private fun advance(ctx: Context, run: Run, stage: String, newStep: Boolean = false) {
            if (!run.active || run.phase == Phase.RESUMING) return
            val now = SystemClock.elapsedRealtime()
            val changed = newStep || stage != run.status
            if (!changed && now - run.last < 1_000) return
            run.last = now
            run.status = stage
            updateWake()
            if (changed) owner?.progressChanged()
        }

        @Synchronized
        fun progress(ctx: Context, convId: String, title: String, text: String, work: Boolean) {
            val run = runs[convId] ?: return
            run.work = run.work || work
            advance(ctx, run, "正在使用工具")
        }

        @Synchronized
        internal fun stream(ctx: Context, convId: String) {
            runs[convId]?.let { advance(ctx, it, "模型正在生成") }
        }

        @Synchronized
        internal fun waiting(ctx: Context, convId: String, value: Boolean) {
            val run = runs[convId] ?: return
            // 取消确认也会执行 finally；这不是用户同意继续，不能因此重开服务。
            if (!value && (run.waiting == 0 || run.job?.isActive == false)) return
            run.waiting += if (value) 1 else -1
            if (run.waiting == 0) run.last = SystemClock.elapsedRealtime()
            refresh(ctx, mayStart = run.waiting == 0)
        }

        @Synchronized
        internal fun pause(ctx: Context, convId: String): Boolean {
            val r = runs[convId] ?: return false
            if (!r.canPause || r.phase != Phase.RUNNING || !r.active) return false
            r.gate = CompletableDeferred()
            r.phase = Phase.REQUESTED
            publishControls()
            post(ctx)
            return true
        }

        /** 只在模型请求、工具调用之间暂停。保留当前调用的结果，绝不取消后再重放。 */
        internal suspend fun awaitTurn(ctx: Context, convId: String, beforePause: suspend () -> Unit = {}) {
            val run = synchronized(this) { runs[convId] } ?: throw CancellationException("任务已停止")
            while (true) {
                currentCoroutineContext().ensureActive()
                var save = false
                val gate = synchronized(this) {
                    val r = runs[convId]?.takeIf { it === run } ?: throw CancellationException("任务已停止")
                    if (r.phase == Phase.RUNNING) {
                        // 主线程记录提示前另一线程也可能已经来到下一次调用边界。
                        if (!MainActivity.visible) r.loss?.let { throw TaskCheckpoint.Blocked(it) }
                        r.step++
                        advance(ctx, r, "正在处理", newStep = true)
                        return
                    }
                    if (r.phase == Phase.REQUESTED) {
                        save = true
                        r.phase = Phase.SAVING
                    }
                    requireNotNull(r.gate)
                }
                if (save) {
                    try {
                        beforePause()
                    } catch (t: Throwable) {
                        gate.cancel()
                        throw t
                    }
                    synchronized(this) {
                        val r = runs[convId]?.takeIf { it.gate === gate } ?: throw CancellationException("任务已结束")
                        r.phase = Phase.PAUSED
                        paused.value += convId
                        refresh(ctx, mayStart = false)
                        WorkTaskNotifications.paused(ctx, r.row(convId))
                    }
                }
                gate.await()
            }
        }

        @Synchronized
        internal fun resume(ctx: Context, convId: String): Boolean {
            val r = runs[convId]?.takeIf { it.phase == Phase.PAUSED } ?: return false
            if (!MainActivity.visible) {
                val policy = BackgroundPolicy.evaluate(ctx)
                if (!policy.allowNetwork) {
                    WorkTaskNotifications.paused(ctx, r.row(convId), reason = policy.reason ?: "请打开对话后继续")
                    return false
                }
            }
            r.phase = Phase.RESUMING
            refresh(ctx, mayStart = true)
            return r.phase != Phase.PAUSED
        }

        @Synchronized
        internal fun control(ctx: Context, id: String, token: String, action: String) {
            val r = runs[id]?.takeIf { it.token == token } ?: return
            val app = ctx.applicationContext as? KaviApp ?: return
            if (app.loadedState == null || r.job == null || !r.job.isActive || app.replyEngine.jobs[id] !== r.job) return
            when (action) {
                "pause" -> pause(ctx, id)
                "resume" -> resume(ctx, id)
                "stop" -> app.chatViewModel.stop(id)
            }
        }

        fun goalInfo(ctx: Context, convId: String, workerId: UUID, startedAt: Long, goalId: String, step: String = "") =
            WorkTaskNotifications.goal(ctx, convId, workerId, startedAt, goalId, step)

        fun finish(ctx: Context, convId: String, title: String, result: String, work: Boolean,
                   notifyResult: Boolean = true, token: String? = null) {
            synchronized(this) {
                val run = runs[convId] ?: return
                if (token != null && run.token != token) return
                runs.remove(convId)
                run.gate?.cancel()
                if (convId in paused.value) {
                    paused.value -= convId
                    WorkTaskNotifications.clearPaused(ctx, run.token)
                }
                refresh(ctx, mayStart = false)
            }
            if (notifyResult && !MainActivity.visible) {
                Routines.notify(ctx, "work-$convId", "Kavi 的回答已结束", "点开对话查看结果或中断原因", openChat = convId)
            }
        }

        internal fun summaryText(runs: List<Pair<String, Triple<String, String, Boolean>>>,
                                 preview: (String) -> Boolean = { true }): Pair<String, String> {
            val list = runs.map { (id, row) ->
                id to if (preview(id)) row else Triple(if (row.third) "Work" else "Chat", "打开 Kavi 查看进度", row.third)
            }
            if (list.size == 1) {
                val (title, text, work) = list.single().second
                return ((if (work) "正在工作：" else "正在回答：") + title) to text.ifBlank { "进行中…" }
            }
            return "${list.size} 个在同时进行" to list.joinToString("\n") { (_, r) -> "${r.first}：${r.second.ifBlank { "进行中…" }}" }
        }
    }
}
