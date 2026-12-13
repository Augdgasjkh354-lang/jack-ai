package com.jack.ai

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jack.ai.api.sharedHttp
import com.jack.ai.data.background.BackgroundDecision
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.background.ExitKind
import com.jack.ai.data.background.RecoveryPolicy
import com.jack.ai.data.integrations.ChatGptAuth
import com.jack.ai.data.integrations.HostDelivery
import com.jack.ai.data.integrations.HostTrial
import com.jack.ai.data.integrations.HostTrialEvent
import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteModels
import com.jack.ai.data.integrations.RemotePermit
import com.jack.ai.data.integrations.RemoteStandby
import com.jack.ai.data.integrations.RemoteSequence
import com.jack.ai.data.integrations.RemoteSignal
import com.jack.ai.data.integrations.remoteMayRestart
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
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
    @Volatile private var confirmedAt = -1L
    private var expiry: Job? = null
    private var loop: Job? = null
    private var startFailed = false
    @Volatile private var closing = false
    @Volatile private var presence: RemoteClient? = null
    @Volatile private var target: Triple<String, String, Boolean>? = null
    @Volatile private var hosting = false
    @Volatile private var route = 0L

    /** 切站或换钥即撤销旧心跳。即使切回原站，旧请求也不属于新连接。 */
    @Synchronized private fun selectRoute(s: Settings, hostMode: Boolean) {
        val next = Triple(s.remoteUrl, s.remoteKey, hostMode)
        if (next == target || closing) return
        if (target != null && hosting) trial(HostTrialEvent.USER_STOP)
        target = next
        hosting = hostMode
        route++
        _host.value = if (hostMode) HostRuntime(enabled = true, sinceElapsed = SystemClock.elapsedRealtime()) else HostRuntime()
        presence = null
        update(RemoteLink.CONNECTING)
    }

    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val policySignals by lazy { WorkWake(this) { policyChanged() } }
    private val network = object : ConnectivityManager.NetworkCallback() {
        private var current: Network? = null
        private var last: List<Boolean>? = null
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val flags = listOf(
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            )
            if (hosting && network == current && last == flags) return
            val changed = current != null && network != current
            current = network
            last = flags
            scope.launch {
                if (changed && hosting) changes.trySend(Unit)
                policyChanged()
            }
        }
        override fun onLost(network: Network) {
            if (network != current) return
            current = null
            last = null
            scope.launch { policyChanged() }
        }
    }
    @Volatile private var lastPolicy: BackgroundDecision? = null
    @Volatile private var progressAt = -1L
    private var failure: String? = null
    private var wake: PowerManager.WakeLock? = null
    private var wakeAt = 0L
    private var admitted = false
    private var watching = false
    @Volatile private var lastWork = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 冷启动时已受理的前台请求仍须完成握手；断开不等网络响应。
            if (!admitted && starting.get()) runCatching {
                ServiceCompat.startForeground(this, ID, notice("远程连接已停止"), type())
            }
            starting.set(false)
            disconnect(this)
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this, ID, notice(if (loop == null) "正在读取连接设置…" else lastNotice), type())
            admitted = true
        } catch (_: Exception) {
            starting.set(false)
            startFailed = true
            cannotStart("系统未允许启动远程服务，请在应用内重新连接")
            stopSelf()
            return START_NOT_STICKY
        }
        val requestedHere = starting.getAndSet(false)
        val s = Store(this).loadSettings()
        val auth = RemoteStandby(noBackupFilesDir)
        val (permit, since) = auth.read(s.remoteUrl, s.remoteKey)
        val restoring = !requestedHere || intent == null || flags and (START_FLAG_RETRY or START_FLAG_REDELIVERY) != 0
        val exit = if (restoring) RecoveryPolicy.exitSince(this, since) else ExitKind.UNKNOWN
        if (restoring && exit == ExitKind.USER) disconnect(this, "上次有停止应用的记录，请手动开启远程连接")
        if (!s.remoteConfigured() || !permit.allowed || (permit == RemotePermit.HOST && !s.hostReady()) ||
            (restoring && !remoteMayRestart(permit, s.remoteConfigured(), exit))) {
            if (restoring && exit != ExitKind.USER && s.remoteOn) {
                startFailed = true
                cannotStart("未确认是系统回收，远程服务未恢复。请打开 Kavi 后重新连接")
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        // 一次准入只对应这一段进程历史。恢复成功后更新起点，下次仍能核对是否仅有一次系统回收。
        if ((restoring || since == 0L) && !auth.write(permit, s.remoteUrl, s.remoteKey)) {
            disconnect(this, "未能记录本次远程连接，已停止。请检查存储空间")
            stopSelf()
            return START_NOT_STICKY
        }
        if (closing) {
            // 快速关开时，系统可能把新命令交给同一个尚未销毁的服务。
            loop = null
            outbox = null
            turns = RemoteTurns(scope) { update() }
            closing = false
        }
        active = this
        selectRoute(s, permit == RemotePermit.HOST)
        standby.value = permit.sticky && Build.VERSION.SDK_INT >= 30
        if (hosting && loop == null) trial(if (restoring) HostTrialEvent.SERVICE_RESTORED else HostTrialEvent.SERVICE_START)
        if (loop == null) start() else changes.trySend(Unit)
        // 只请 Android 在系统回收后尝试恢复；不用定时器、开机广播或任务调度重新拉起。
        return if (standby.value) START_STICKY else START_NOT_STICKY
    }

    /** 网络验证、解锁和电源策略改变时才打断等待，不因 Wi-Fi 信号强弱变化而频繁取件。 */
    private fun policyChanged() {
        if (closing || active !== this) return
        val current = BackgroundPolicy.evaluate(this)
        val previous = lastPolicy
        lastPolicy = current
        if (!current.allowNetwork || current.interactive) releaseWake()
        if (!current.allowNetwork) update(remoteBlockedLink(current.block), current.reason) else update()
        if (previous != null && (previous.block != current.block || previous.interactive != current.interactive)) {
            if (hosting) trial(HostTrialEvent.POLICY)
            changes.trySend(Unit)
        }
    }

    private suspend fun waitForNext(ms: Long) {
        withTimeoutOrNull(ms) { changes.receive() }
    }

    private fun start() {
        update(RemoteLink.CONNECTING)
        if (!watching) {
            policySignals.observe()
            runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network) }
            watching = true
        }
        loop = scope.launch {
            var fails = 0
            var lastSettings: Settings? = null
            var signedIn = false
            var refreshAt = 0L
            var advertising: Job? = null
            var sending: Job? = null
            var retryAt = 0L
            var connection = -1L
            var probe: Job? = null
            var delivery: HostDelivery? = null
            while (isActive && !closing) {
                val revision = route
                val hostMode = hosting
                var peerActive = false
                val started = SystemClock.elapsedRealtime()
                update() // 息屏期间 delay 可能未运行，先核对心跳是否过期。
                val store = Store(this@RemoteService)
                val s = store.loadSettings()
                if (revision != route) continue
                if (!s.remoteConfigured()) { stopSelf(); return@launch }
                // 恢复备份、换钥等不经由设置页的修改也不能复用旧授权、队列或确认。
                if (target != Triple(s.remoteUrl, s.remoteKey, hostMode)) {
                    if (revision != route) continue
                    turns.stopAll()
                    update(RemoteLink.RESTRICTED, "连接已变更，请在应用内重新确认", revision = revision)
                    waitForNext(60_000L)
                    continue
                }
                val beforePoll = BackgroundPolicy.evaluate(this@RemoteService)
                lastPolicy = beforePoll
                if (!beforePoll.allowNetwork) {
                    releaseWake()
                    update(remoteBlockedLink(beforePoll.block), beforePoll.reason)
                    waitForNext(remotePollDelay(fails, busy = false, interactive = beforePoll.interactive, allowNetwork = false, elapsed = 0))
                    continue
                }
                if (hostMode && hostStorageLow()) {
                    // 不能再接收网页停止指令时，不让正在运行的任务继续执行外部步骤。
                    turns.stopAll()
                    update(RemoteLink.RESTRICTED, "可用存储不足 256 MB，暂停取件")
                    waitForNext(60_000L)
                    continue
                }
                val client = RemoteClient(s.remoteUrl, s.remoteKey, sharedHttp)
                try {
                    // 只有当前连接的目录上报明确获得站点确认后才领带模式的任务。
                    if (revision != route) continue
                    if (connection != revision) {
                        if (connection >= 0) {
                            probe?.cancel()
                            probe = null
                            presence = null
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
                        delivery = if (hostMode) HostDelivery(noBackupFilesDir, s.remoteUrl, s.remoteKey) else null
                        if (hostMode) showPending(delivery!!, revision)
                        outbox = RemoteOutbox(noBackupFilesDir, s.remoteUrl, s.remoteKey,
                            { scope.isActive && !closing && route == revision && store.stillConnected(s) }) { update() }
                        connection = revision
                    }
                    client.outbox = outbox
                    client.hostTurn = hostMode
                    val ledger = delivery
                    fun current() = !closing && revision == route && active === this@RemoteService && store.stillConnected(s)
                    if (hostMode) {
                        client.permitted = { current() && !hostStorageLow() }
                        client.terminalReceived = { id ->
                            if (ledger != null) {
                                ledger.received(id)
                                if (current()) showPending(ledger, revision)
                            }
                        }
                    }
                    val prev = lastSettings
                    val session = turns
                    val negotiated = session.lease
                    // 旧服务的阻塞取件可能尚未返回。包括快速断开重连在内，永远只有一次取件在途。
                    var attempted = 0L
                    var latency = 0L
                    val p = pollGate.withLock {
                        if (!isActive || !store.stillConnected(s) || !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork)
                            return@withLock null
                        val seq = synchronized(this@RemoteService) {
                            if (!isActive || closing || active !== this@RemoteService || revision != route) return@withLock null
                            sequence(this@RemoteService).next()
                        }
                        if (!isActive || closing || active !== this@RemoteService || revision != route) return@withLock null
                        attempted = SystemClock.elapsedRealtime()
                        try {
                            client.poll(negotiated.enabled(attempted), seq, hostMode)
                        } catch (e: Exception) {
                            if (hostMode && current()) pulse(false, SystemClock.elapsedRealtime() - attempted)
                            throw e
                        }.also { latency = SystemClock.elapsedRealtime() - attempted }
                    } ?: continue
                    if (!isActive || closing) return@launch
                    // 取件期间用户可能已断开或切换站点，不能把旧请求交给新连接。
                    if (revision != route || !store.stillConnected(s)) continue
                    if (hostMode) pulse(p.presenceAccepted != false, latency)
                    if (p.presenceAccepted == false) {
                        sequence(this@RemoteService).observe(p.presenceSeq!!)
                        throw java.io.IOException("站点未接受旧心跳，正在重新同步")
                    }
                    synchronized(this@RemoteService) {
                        if (!isActive || closing || active !== this@RemoteService) return@launch
                        if (revision != route) return@synchronized
                        presence = client.takeIf { p.presenceAccepted == true }
                        if (hostMode) {
                            peerActive = p.peerActive && latency < REMOTE_FRESH_MS
                            _host.update { it.copy(lastSuccessAt = System.currentTimeMillis(), lastLatencyMs = latency, ackSupported = p.hostV1) }
                        }
                    }
                    if (revision != route) continue
                    val after = BackgroundPolicy.evaluate(this@RemoteService)
                    // 旧站点没有目录接口。单独上报，超时或 404 都不影响取消息、停止和确认。
                    val now = SystemClock.elapsedRealtime()
                    val loggedIn = ChatGptAuth.account != null
                    val changed = prev == null || s.model != prev.model || s.providers != prev.providers ||
                        s.apiKey != prev.apiKey || s.baseUrl != prev.baseUrl || s.remoteUrl != prev.remoteUrl ||
                        s.remoteKey != prev.remoteKey || loggedIn != signedIn
                    if (after.allowNetwork && advertising?.isActive != true && (now >= refreshAt || changed)) {
                        lastSettings = s
                        signedIn = loggedIn
                        refreshAt = now + 60_000L
                        advertising = scope.launch {
                            runCatching { client.capabilities(RemoteModels(s, loggedIn).capabilities()) }
                                .onSuccess { negotiated.advertised(it, now) }
                        }
                    }
                    // 补发不能阻塞轮询，否则其他任务的停止和确认也会被卡住。
                    if (after.allowNetwork && (outbox?.count ?: 0) > 0 && sending?.isActive != true && (fails > 0 || now >= retryAt)) {
                        retryAt = now + 30_000L
                        sending = scope.launch { client.resendReplies() }
                    }
                    fails = 0
                    if (after.allowNetwork) update(RemoteLink.ONLINE, pollStarted = attempted, revision = revision)
                    else update(remoteBlockedLink(after.block), after.reason)
                    if (revision != route) continue
                    p.stops.forEach { session.stop(it) }
                    p.answers.forEach { (id, ok) -> session.approvals.answered(id, ok) }
                    if (p.probe != null && probe?.isActive != true && after.allowNetwork &&
                        runCatching { HostTrial.active(this@RemoteService) }.getOrDefault(false)) {
                        probe = scope.launch {
                            val initiated = SystemClock.elapsedRealtime()
                            if (current() && BackgroundPolicy.evaluate(this@RemoteService).allowNetwork &&
                                runCatching { HostTrial.active(this@RemoteService) }.getOrDefault(false)) {
                                val echoed = runCatching { client.echo(p.probe) }.getOrDefault(false)
                                if (current()) runCatching { HostTrial.probe(this@RemoteService, echoed, initiated) }
                            }
                        }
                    }
                    p.messages.forEach { m ->
                        if (p.hostV1 && (!after.allowNetwork || !current())) return@forEach
                        lastWork = SystemClock.elapsedRealtime()
                        suspend fun stopped() {
                            // 签收前取消只撤销本地排队，不把仍在站点上的待签收请求伪报为已完成。
                            if (p.hostV1) return
                            runCatching { client.reply(m.id, "（已停止）", emptyList(), emptyList(), "done",
                                deferDelivery = !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork) }
                        }
                        if (m.id in p.stops) { launch { stopped() }; return@forEach }
                        session.submit(m, ::stopped) { waiting ->
                            var acknowledged = false
                            var begun = false
                            var outcome = HostTrialEvent.TASK_UNCERTAIN
                            try {
                                if (!current()) { stopped(); return@submit }
                                if (p.hostV1) {
                                    val ticket = m.receipt ?: return@submit
                                    if (ledger == null || !client.permitted() ||
                                        !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork) return@submit
                                    // 签收在真正轮到这条时才做，确认/停止的取件循环不等它。
                                    if (!ledger.prepare(m.id, ticket) || !currentCoroutineContext().isActive ||
                                        !current() || !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork ||
                                        !client.receive(m.id, ticket) || !ledger.begin(m.id, ticket)) {
                                        trial(HostTrialEvent.ACK_UNKNOWN)
                                        return@submit
                                    }
                                    acknowledged = true
                                    if (!currentCoroutineContext().isActive || !client.permitted() ||
                                        !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork) {
                                        trial(HostTrialEvent.ACK_UNKNOWN)
                                        return@submit
                                    }
                                }
                                if (hostMode) {
                                    begun = true
                                    trial(HostTrialEvent.TASK_START)
                                }
                                progressAt = SystemClock.elapsedRealtime()
                                val result = RemoteChat.reply(this@RemoteService, client, m, session.approvals, waiting) {
                                    progressAt = SystemClock.elapsedRealtime()
                                }
                                outcome = when (result) {
                                    RemoteChat.Outcome.DONE -> HostTrialEvent.TASK_DONE
                                    RemoteChat.Outcome.FAILED -> HostTrialEvent.TASK_FAILED
                                    RemoteChat.Outcome.UNCERTAIN -> HostTrialEvent.TASK_UNCERTAIN
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                if (p.hostV1 && !acknowledged) {
                                    trial(HostTrialEvent.ACK_UNKNOWN)
                                    return@submit
                                }
                                runCatching { client.reply(m.id, "出错了：" + com.jack.ai.tools.ToolSession.errorText(e), emptyList(), emptyList(), "error",
                                    deferDelivery = !BackgroundPolicy.evaluate(this@RemoteService).allowNetwork) }
                            } finally {
                                if (begun && current()) trial(outcome)
                                if (acknowledged && outcome != HostTrialEvent.TASK_UNCERTAIN)
                                    runCatching { ledger?.complete(m.id) }
                                if (ledger != null && current()) showPending(ledger, revision)
                                lastWork = SystemClock.elapsedRealtime()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isActive || closing) return@launch
                    if (revision != route) continue
                    fails++
                    val failed = BackgroundPolicy.evaluate(this@RemoteService)
                    if (!failed.allowNetwork) update(remoteBlockedLink(failed.block), failed.reason)
                    else update(RemoteLink.FAILED, if (hostMode) "请核对网络与站点授权，稍后自动重连"
                        else (e.message ?: e.javaClass.simpleName).take(80), revision = revision)
                }
                val busy = turns.load.busy || turns.load.queued > 0 || (lastWork > 0 && SystemClock.elapsedRealtime() - lastWork < 2 * 60_000)
                val policy = BackgroundPolicy.evaluate(this@RemoteService)
                val load = turns.load
                if (fails == 0 && load.busy && !load.waiting && policy.allowNetwork && policy.wakeMillis > 0) {
                    holdWake(minOf(policy.wakeMillis, 20_000L))
                } else releaseWake()
                val elapsed = SystemClock.elapsedRealtime() - started
                val delay = remotePollDelay(fails, busy, policy.interactive, policy.allowNetwork, elapsed)
                waitForNext(if (peerActive && fails == 0 && policy.allowNetwork) hostDelay(delay, elapsed) else delay)
            }
        }
    }

    private fun trial(event: HostTrialEvent) { runCatching { HostTrial.event(this, event) } }
    private fun pulse(success: Boolean, latency: Long) { runCatching { HostTrial.pulse(this, success, latency) } }

    private fun showPending(ledger: HostDelivery, revision: Long) {
        val count = runCatching { ledger.unresolved() }.getOrDefault(-1)
        synchronized(this) {
            if (closing || !hosting || active !== this || revision != route) return
            _host.update { it.copy(unresolved = count) }
        }
        if (count >= 0) runCatching { HostTrial.pending(this, count) }
    }

    @Synchronized
    private fun holdWake(duration: Long) {
        if (!scope.isActive || closing || progressAt <= wakeAt) return
        val now = SystemClock.elapsedRealtime()
        if (wake?.isHeld == true && now - wakeAt < 5_000L) return
        runCatching {
            val lock = wake ?: getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kavi:remote-active")
                .apply { setReferenceCounted(false) }.also { wake = it }
            // 取件成功不算工作进展。没有新输出、工具步骤时不能靠轮询一直续锁。
            val remaining = duration - (now - progressAt)
            if (remaining <= 0L) return
            lock.acquire(remaining)
            wakeAt = now
        }
    }

    @Synchronized
    private fun releaseWake() { runCatching { wake?.takeIf { it.isHeld }?.release() } }

    private var lastNotice = "正在连站点…"

    /** 心跳按最早可能到站的时刻算；慢请求、任务进度或补发均不能延长在线时间。 */
    @Synchronized
    private fun update(poll: RemoteLink? = null, error: String? = null, pollStarted: Long = -1, revision: Long = route) {
        if (!scope.isActive || closing || active !== this || revision != route) return
        val now = SystemClock.elapsedRealtime()
        val contiguous = confirmedAt >= 0 && now - confirmedAt in 0 until REMOTE_FRESH_MS
        if (poll == RemoteLink.CONNECTING) { lastSync = 0; confirmedAt = -1L }
        if (poll == RemoteLink.ONLINE) {
            confirmedAt = pollStarted
            lastSync = System.currentTimeMillis() - (now - pollStarted)
            expiry?.cancel()
            val remaining = REMOTE_FRESH_MS - (now - confirmedAt)
            if (remaining > 0) expiry = scope.launch { delay(remaining); update() }
        }
        val link = remoteFreshLink(poll ?: _activity.value.link, confirmedAt, now)
        if (poll != null) failure = error
        if (hosting) {
            val changed = link != _activity.value.link
            if (changed) when {
                link == RemoteLink.NETWORK -> trial(HostTrialEvent.NETWORK)
                link == RemoteLink.RESTRICTED && error?.contains("存储") == true -> trial(HostTrialEvent.STORAGE)
                link == RemoteLink.RESTRICTED && error?.contains("过热") == true -> trial(HostTrialEvent.THERMAL)
                link == RemoteLink.RESTRICTED && error?.contains("电量") == true -> trial(HostTrialEvent.BATTERY)
            }
            _host.update { state ->
                val label = failure ?: link.label
                state.copy(connectedSinceElapsed = if (link == RemoteLink.ONLINE)
                    state.connectedSinceElapsed?.takeIf { contiguous } ?: now else null,
                    reason = label.takeUnless { link == RemoteLink.ONLINE },
                    history = if (changed) (listOf(System.currentTimeMillis() to label) + state.history).take(12) else state.history)
            }
        }
        val load = turns.load
        if (!load.busy || load.waiting || link != RemoteLink.ONLINE) releaseWake()
        val unsent = outbox?.count ?: 0
        _activity.value = RemoteActivity(link, load, if (link.needsAttention) lastSync else 0, unsent)
        val text = when {
            link != RemoteLink.ONLINE -> link.label
            load.waiting -> "等待你在远程设备上确认"
            load.busy -> "正在回答远程消息" + if (load.queued > 0) "，另有 ${load.queued} 条排队" else ""
            load.queued > 0 -> "有 ${load.queued} 条远程消息排队"
            unsent > 0 -> "$unsent 条回答待补发"
            else -> "最近取件成功，等待消息"
        }
        _status.value = failure?.let { "$text：$it" } ?: text
        if (lastNotice != text) {
            lastNotice = text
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
            .setOngoing(true).setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "断开", stop)
            .build()
    }

    /** 与取件分配序号共用同一把锁。已经在途的请求无论何时返回，序号都早于停止。 */
    @Synchronized private fun closeAdmission() {
        closing = true
        route++
        target = null
    }

    /** 不抢在下次取件之后发送旧状态。只送一次，最多 3 秒，不等待响应、不重试。 */
    private fun signalStop(paused: Boolean = false) {
        val client = presence ?: return
        presence = null
        val app = applicationContext
        val seq = runCatching { sequence(app).next() }.getOrNull() ?: return
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                if (BackgroundPolicy.evaluate(app).allowNetwork) client.signal(seq, if (paused) RemoteSignal.PAUSED else RemoteSignal.STOPPED)
            }
        }
    }

    override fun onDestroy() {
        if (active === this) {
            val unexpected = !closing && !startFailed
            if (unexpected && hosting) trial(HostTrialEvent.SERVICE_EXIT)
            closeAdmission()
            active = null
            if (unexpected) {
                signalStop()
                cannotStart("远程服务已退出，请在应用内重新连接")
            }
        }
        scope.cancel()
        if (watching) policySignals.close()
        runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network) }
        releaseWake()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "remote"
        private const val ID = 7401
        private const val ACTION_STOP = "com.jack.ai.REMOTE_STOP"
        private val starting = java.util.concurrent.atomic.AtomicBoolean(false)
        @Volatile private var active: RemoteService? = null
        private val pollGate = Mutex()
        private var seq: RemoteSequence? = null
        @Synchronized private fun sequence(ctx: Context) = seq ?: RemoteSequence(ctx.noBackupFilesDir).also { seq = it }
        internal val standby = MutableStateFlow(false)
        private val _host = MutableStateFlow(HostRuntime())
        internal val host: StateFlow<HostRuntime> = _host
        @Volatile internal var revision = 0L
            private set
        private val _activity = MutableStateFlow(RemoteActivity())
        internal val activity: StateFlow<RemoteActivity> = _activity
        private val _status = MutableStateFlow("没开")
        /** 给设置页看的状态。 */
        val status: StateFlow<String> = _status

        /** 这里只为跨设备接着聊天使用远程消息类型，仍受系统和厂商的后台限制。 */
        private fun type(): Int = when {
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }

        private fun cannotStart(message: String) {
            _status.value = message
            _activity.value = RemoteActivity(RemoteLink.EXITED)
            if (_host.value.enabled) _host.update { it.copy(connectedSinceElapsed = null, sinceElapsed = null, reason = message) }
        }

        /** 只在用户明确操作时改本机授权，普通打开应用不能清除停止标记。 */
        internal fun configure(ctx: Context, on: Boolean, prolonged: Boolean = false) {
            if (!on) { disconnect(ctx); return }
            connect(ctx, if (prolonged && Build.VERSION.SDK_INT >= 30) RemotePermit.STANDBY else RemotePermit.NORMAL)
        }

        /** 只读本机授权，不启动服务，也不把已暂停的主机重新打开。 */
        internal fun refreshHost(ctx: Context) {
            val observed = revision
            if (active != null || starting.get()) return
            val s = Store(ctx).loadSettings()
            val grant = RemoteStandby(ctx.noBackupFilesDir).read(s.remoteUrl, s.remoteKey).permit
            val paused = grant == RemotePermit.HOST_PAUSED
            if (active != null || starting.get()) return
            _host.update { state ->
                when {
                    observed != revision || active != null || starting.get() -> state
                    paused -> HostRuntime(enabled = true, paused = true, reason = "主机已暂停")
                    grant == RemotePermit.HOST && s.remoteOn ->
                        state.copy(enabled = true, paused = false, reason = state.reason ?: "服务未运行，请重新连接")
                    else -> HostRuntime()
                }
            }
        }

        internal fun configureHost(ctx: Context, enabled: Boolean, paused: Boolean = false) {
            when {
                !enabled -> disconnect(ctx, "主机已退出")
                paused -> disconnect(ctx, "主机已暂停", pause = true)
                !Store(ctx).loadSettings().hostReady() ->
                    _host.update { it.copy(reason = "主机需要 Android 11 或更新系统，并先连接有效的 HTTPS 站点") }
                else -> connect(ctx, RemotePermit.HOST)
            }
        }

        private fun connect(ctx: Context, permit: RemotePermit) {
            revision++
            val store = Store(ctx)
            val s = store.loadSettings()
            if (s.remoteUrl.isBlank() || s.remoteKey.isBlank() || (permit == RemotePermit.HOST && !s.hostReady()) ||
                !RemoteStandby(ctx.noBackupFilesDir).write(permit, s.remoteUrl, s.remoteKey) ||
                !runCatching { store.commitRemoteOn(true) }.getOrDefault(false)) {
                disconnect(ctx, "未能保存远程连接设置，已停止。请检查存储空间")
                return
            }
            active?.selectRoute(s, permit == RemotePermit.HOST)
            sync(ctx, explicit = true)
        }

        private fun disconnect(ctx: Context, message: String = "已断开", pause: Boolean = false) {
            revision++
            val service = active
            service?.closeAdmission()
            runCatching { HostTrial.event(ctx, HostTrialEvent.USER_STOP) }
            val auth = RemoteStandby(ctx.noBackupFilesDir)
            val saved = if (pause) {
                val s = Store(ctx).loadSettings()
                auth.write(RemotePermit.HOST_PAUSED, s.remoteUrl, s.remoteKey)
            } else auth.write(RemotePermit.OFF)
            val disabled = runCatching { Store(ctx).commitRemoteOn(false) }.getOrDefault(false)
            standby.value = false
            service?.scope?.coroutineContext?.cancelChildren()
            service?.releaseWake()
            service?.signalStop(pause)
            if (!starting.get()) ctx.stopService(Intent(ctx, RemoteService::class.java))
            _status.value = if (saved && disabled) message else "已停止，但断开设置未完整保存，请检查存储空间"
            _activity.value = RemoteActivity()
            _host.value = if (pause && saved) HostRuntime(enabled = true, paused = true, reason = _status.value)
                else HostRuntime(reason = _status.value.takeUnless { saved && disabled })
        }

        /** 打开 App 时恢复普通连接；若上次是用户停止，先持久化退出意图，再等手动开启。 */
        internal fun sync(ctx: Context, explicit: Boolean = false) {
            if (!explicit) active?.let { it.policyChanged(); return }
            val s = Store(ctx).loadSettings()
            if (!s.remoteConfigured()) return
            val (permit, since) = RemoteStandby(ctx.noBackupFilesDir).read(s.remoteUrl, s.remoteKey)
            if (!explicit && RecoveryPolicy.exitSince(ctx, since) == ExitKind.USER) {
                disconnect(ctx, "上次有停止应用的记录，请手动开启远程连接")
                return
            }
            if (permit == RemotePermit.HOST_PAUSED) {
                disconnect(ctx, "主机已暂停", pause = true)
                return
            }
            if (!permit.allowed || (permit == RemotePermit.HOST && !s.hostReady())) {
                disconnect(ctx, "远程连接已停用，请手动开启")
                return
            }
            standby.value = permit.sticky && Build.VERSION.SDK_INT >= 30
            if (permit == RemotePermit.HOST && !_host.value.enabled)
                _host.value = HostRuntime(enabled = true, reason = "正在启动主机")
            else if (permit != RemotePermit.HOST) _host.value = HostRuntime()
            if (!starting.compareAndSet(false, true)) return
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, RemoteService::class.java)) }.onFailure {
                starting.set(false)
                if (active == null) cannotStart("系统未能启动远程连接，请在应用内重新连接")
            }
        }
    }
}

private fun Settings.remoteConfigured() = remoteOn && remoteUrl.isNotBlank() && remoteKey.isNotBlank()


internal fun Settings.hostReady(): Boolean {
    if (Build.VERSION.SDK_INT < 30 || remoteKey.isBlank()) return false
    val url = remoteUrl.toHttpUrlOrNull() ?: return false
    return url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null
}
