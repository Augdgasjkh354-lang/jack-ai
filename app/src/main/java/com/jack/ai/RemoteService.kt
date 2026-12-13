package com.jack.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jack.ai.api.sharedHttp
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.integrations.ChatGptAuth
import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteModels
import com.jack.ai.data.integrations.RemoteActivity
import com.jack.ai.data.integrations.RemoteLink
import com.jack.ai.data.integrations.RemoteTurns
import com.jack.ai.data.integrations.RemoteOutbox
import com.jack.ai.data.Settings
import com.jack.ai.data.Store
import com.jack.ai.tools.RemoteChat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 远程连接（设置 → 远程连接）：常驻通知里一直开着，隔几秒去站点取一次别的设备发来的消息，交给 [RemoteChat] 回答。
 * 有活时快速取件；后台空闲退到低频，不持有唤醒锁。没有服务器推送时，Doze 不保证及时取件。
 * 一次答一条，按先来后到；网页上点「停止」就停掉那条。
 */
class RemoteService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var turns = RemoteTurns(scope) { update() }
    @Volatile private var outbox: RemoteOutbox? = null
    private var lastSync = 0L
    private var failure: String? = null
    private var wake: PowerManager.WakeLock? = null
    private var wakeAt = 0L
    private var admitted = false
    @Volatile private var lastWork = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stoppedByUser = true
            // 在冷启动已请求但尚未晋升的窗口里，必须先履行系统握手。
            if (!admitted && starting.get()) runCatching {
                ServiceCompat.startForeground(this, ID, notice("远程连接已停止"), type())
            }
            starting.set(false)
            loop?.cancel()
            releaseWake()
            runCatching { Store(this).updateSettings { if (it.remoteOn) it.copy(remoteOn = false) else it } }
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            val text = when {
                loop == null -> "正在读取连接设置…"
                _activity.value.link == RemoteLink.FAILED -> "暂时连不上站点"
                else -> _status.value
            }
            ServiceCompat.startForeground(this, ID, notice(text), type())
            admitted = true
        } catch (e: Exception) {
            starting.set(false)
            startFailed = true
            cannotStart("开不了远程连接的常驻通知，请在应用内重新连接")
            stopSelf()
            return START_NOT_STICKY
        }
        starting.set(false)
        val desired = Store(this).loadSettings().let { it.remoteOn && it.remoteUrl.isNotBlank() && it.remoteKey.isNotBlank() }
        if (!desired) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop == null) start()
        return START_NOT_STICKY
    }

    private var loop: Job? = null
    private var startFailed = false

    private fun start() {
        update(RemoteLink.CONNECTING)
        loop = scope.launch {
            var fails = 0
            var lastSettings: Settings? = null
            var signedIn = false
            var refreshAt = 0L
            var advertising: Job? = null
            var sending: Job? = null
            var retryAt = 0L
            var connection: Pair<String, String>? = null
            while (isActive) {
                val store = Store(this@RemoteService)
                val s = store.loadSettings()
                if (!s.remoteOn || s.remoteUrl.isBlank() || s.remoteKey.isBlank()) { stopSelf(); return@launch }
                val beforePoll = BackgroundPolicy.evaluate(this@RemoteService)
                if (!beforePoll.allowNetwork) {
                    releaseWake()
                    update(RemoteLink.PAUSED, beforePoll.reason)
                    delay(remotePollDelay(fails, busy = false, interactive = beforePoll.interactive, allowNetwork = false))
                    continue
                }
                val client = RemoteClient(s.remoteUrl, s.remoteKey, sharedHttp)
                try {
                    // 只有当前连接的目录上报明确获得站点确认后才领带模式的任务。
                    val endpoint = s.remoteUrl to s.remoteKey
                    if (connection != endpoint) {
                        if (connection != null) {
                            advertising?.cancel()
                            advertising = null
                            sending?.cancel()
                            sending = null
                            retryAt = 0L
                            lastSettings = null
                            turns.stopAll()
                            turns = RemoteTurns(scope) { update() }
                            update(RemoteLink.CONNECTING)
                        }
                        connection = endpoint
                        outbox = RemoteOutbox(noBackupFilesDir, s.remoteUrl, s.remoteKey,
                            { scope.isActive && !stoppedByUser && store.stillConnected(s) }) { update() }
                    }
                    client.outbox = outbox
                    val prev = lastSettings
                    val session = turns
                    val negotiated = session.lease
                    val p = client.poll(negotiated.enabled(android.os.SystemClock.elapsedRealtime()))
                    if (!isActive) return@launch
                    // 取件期间用户可能已断开或切换站点，不能把旧请求交给新连接。
                    if (!store.stillConnected(s)) continue
                    // 旧站点没有目录接口。单独上报，超时或 404 都不影响取消息、停止和确认。
                    val now = android.os.SystemClock.elapsedRealtime()
                    val loggedIn = ChatGptAuth.account != null
                    val changed = prev == null || s.model != prev.model || s.providers != prev.providers ||
                        s.apiKey != prev.apiKey || s.baseUrl != prev.baseUrl || s.remoteUrl != prev.remoteUrl ||
                        s.remoteKey != prev.remoteKey || loggedIn != signedIn
                    if (advertising?.isActive != true && (now >= refreshAt || changed)) {
                        lastSettings = s
                        signedIn = loggedIn
                        refreshAt = now + 60_000L
                        advertising = scope.launch {
                            runCatching { client.capabilities(RemoteModels(s, loggedIn).capabilities()) }
                                .onSuccess { negotiated.advertised(it, now) }
                        }
                    }
                    // 补发不能阻塞轮询，否则其他任务的停止和确认也会被卡住。
                    if ((outbox?.count ?: 0) > 0 && sending?.isActive != true && (fails > 0 || now >= retryAt)) {
                        retryAt = now + 30_000L
                        sending = scope.launch { client.resendReplies() }
                    }
                    fails = 0
                    update(RemoteLink.ONLINE)
                    p.stops.forEach { session.stop(it) }
                    p.answers.forEach { (id, ok) -> session.approvals.answered(id, ok) }
                    p.messages.forEach { m ->
                        lastWork = System.currentTimeMillis()
                        suspend fun stopped() {
                            runCatching { client.reply(m.id, "（已停止）", emptyList(), emptyList(), "done",
                                deferDelivery = !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork) }
                        }
                        if (m.id in p.stops) { launch { stopped() }; return@forEach }
                        session.submit(m, ::stopped) { waiting ->
                            try {
                                if (store.stillConnected(s)) RemoteChat.reply(this@RemoteService, client, m, session.approvals, waiting)
                                else stopped()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                runCatching { client.reply(m.id, "出错了：" + com.jack.ai.tools.ToolSession.errorText(e), emptyList(), emptyList(), "error",
                                    deferDelivery = !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork) }
                            } finally {
                                lastWork = System.currentTimeMillis()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fails++
                    update(RemoteLink.FAILED, (e.message ?: e.javaClass.simpleName).take(80))
                }
                val busy = turns.load.busy || turns.load.queued > 0 || System.currentTimeMillis() - lastWork < 2 * 60_000
                val policy = BackgroundPolicy.evaluate(this@RemoteService)
                val load = turns.load
                if (fails == 0 && load.busy && !load.waiting && policy.allowNetwork && policy.wakeMillis > 0) {
                    holdWake(minOf(policy.wakeMillis, 20_000L))
                } else releaseWake()
                delay(remotePollDelay(fails, busy, policy.interactive, policy.allowNetwork))
            }
        }
    }

    @Synchronized
    private fun holdWake(duration: Long) {
        if (!scope.isActive || stoppedByUser) return
        val now = SystemClock.elapsedRealtime()
        if (wake?.isHeld == true && now - wakeAt < 5_000L) return
        runCatching {
            val lock = wake ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kavi:remote-active")
                .apply { setReferenceCounted(false) }.also { wake = it }
            lock.acquire(duration)
            wakeAt = now
        }
    }

    @Synchronized
    private fun releaseWake() { runCatching { wake?.takeIf { it.isHeld }?.release() } }

    /** 只有轮询成功才恢复在线，任务结束不能覆盖断线信息。通知栏不展示站点返回的文字。 */
    @Synchronized
    private fun update(poll: RemoteLink? = null, error: String? = null) {
        if (!scope.isActive) return
        val link = poll ?: _activity.value.link
        if (poll == RemoteLink.CONNECTING) lastSync = 0
        if (poll == RemoteLink.ONLINE) lastSync = System.currentTimeMillis()
        if (link != RemoteLink.FAILED || error != null) failure = error
        val load = turns.load
        val unsent = outbox?.count ?: 0
        _activity.value = RemoteActivity(link, load, if (link == RemoteLink.FAILED) lastSync else 0, unsent)
        val text = when {
            link == RemoteLink.FAILED -> "暂时连不上站点"
            link == RemoteLink.PAUSED -> "取件和网页停止指令已暂停，可在手机断开"
            link == RemoteLink.CONNECTING -> "正在连站点…"
            load.waiting -> "等待你在远程设备上确认"
            load.busy -> "正在回答远程消息" + if (load.queued > 0) "，另有 ${load.queued} 条排队" else ""
            load.queued > 0 -> "有 ${load.queued} 条远程消息排队"
            unsent > 0 -> "在线，$unsent 条回答待补发"
            else -> "在线，等别的设备发消息"
        }
        val detail = failure?.let { "$text：$it" } ?: text
        if (_status.value != detail) {
            _status.value = detail
            notify(text)
        }
    }

    private fun notify(text: String) = runCatching {
        getSystemService(NotificationManager::class.java).notify(ID, notice(text))
    }

    private fun notice(text: String) = run {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) nm.createNotificationChannel(NotificationChannel(CHANNEL, "远程连接", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1, Intent(this, RemoteService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        NotificationCompat.Builder(this, CHANNEL)
            .publicTask(this, CHANNEL, "Kavi 远程连接")
            .setSmallIcon(R.drawable.ic_widget_chat)
            .setContentTitle("Kavi 远程连接")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "断开", stop)
            .build()
    }

    override fun onDestroy() {
        loop?.cancel()
        scope.cancel()
        releaseWake()
        if (!startFailed) {
            _status.value = "没开"
            _activity.value = RemoteActivity()
        }
        // 通知栏点了「断开」：设置里也关掉，免得下次开 App 又连上
        if (stoppedByUser) runCatching {
            Store(this).updateSettings { if (it.remoteOn) it.copy(remoteOn = false) else it }
        }
        stoppedByUser = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "remote"
        private const val ID = 7401
        private const val ACTION_STOP = "com.jack.ai.REMOTE_STOP"
        private val starting = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile private var stoppedByUser = false
        private val _activity = MutableStateFlow(RemoteActivity())
        internal val activity: StateFlow<RemoteActivity> = _activity
        private val _status = MutableStateFlow("没开")
        /** 给设置页看的状态。 */
        val status: StateFlow<String> = _status

        /** 安卓 14 以上用「远程消息」类型（专门给跨设备接着聊天用的，没有每天的时长限制）。 */
        private fun type(): Int = when {
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }

        private fun cannotStart(message: String) {
            _status.value = message
            _activity.value = RemoteActivity(RemoteLink.FAILED)
        }

        /** 按设置开或关（开 App、改设置时调）。 */
        fun sync(ctx: Context) {
            val s = Store(ctx).loadSettings()
            val i = Intent(ctx, RemoteService::class.java)
            if (s.remoteOn && s.remoteUrl.isNotBlank() && s.remoteKey.isNotBlank()) {
                if (!starting.compareAndSet(false, true)) return
                runCatching { ContextCompat.startForegroundService(ctx, i) }.onFailure {
                    starting.set(false)
                    if (_activity.value.link == RemoteLink.OFF) cannotStart("系统未能启动远程连接，请在应用内重新连接")
                }
            } else {
                // 开关快速反转时让已受理的请求在 onStartCommand 读最新设置并完成握手后停。
                if (!starting.get()) ctx.stopService(i)
                _status.value = "没开"
                _activity.value = RemoteActivity()
            }
        }

    }
}

internal fun remotePollDelay(fails: Int, busy: Boolean, interactive: Boolean, allowNetwork: Boolean): Long = when {
    !allowNetwork -> 60_000L
    fails > 0 -> minOf(30_000L, 2_000L * (1 shl minOf(fails, 4)))
    busy -> 2_000L
    interactive -> 5_000L
    else -> 30_000L
}
