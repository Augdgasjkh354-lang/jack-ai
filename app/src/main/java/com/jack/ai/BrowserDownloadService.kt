package com.jack.ai

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.*
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.jack.ai.data.browser.BrowserDownloads
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.api.BrowserQueue

/** 合并所有下载的进度，前台服务让锁屏后的网络传输继续。 */
class BrowserDownloadService : Service() {
    private var lastUpdate = 0L
    private var foreground = false
    private val main = Handler(Looper.getMainLooper())
    private val changes = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = applyPolicy()
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            main.post { applyPolicy() }
        }
        override fun onLost(network: Network) {
            // 再读当前默认网络，而非假定丢失的网络就是唯一可用的网络。
            main.post { applyPolicy() }
        }
    }
    private var watchingPolicy = false
    private var watchingNetwork = false
    private var disposePreferences: (() -> Unit)? = null
    private var disposeThermal: (() -> Unit)? = null

    /** 进度通知。系统要求一启动就进前台，所以下载已经结束也要先显示一次再停。 */
    private fun progressNotice(): Notification {
        val list = BrowserDownloads.tasks.filter { it.state == BrowserQueue.State.RUNNING }
        val known = list.isNotEmpty() && list.all { it.total > 0 }
        val total = list.sumOf { it.total.coerceAtLeast(0) }
        val percent = if (known) (list.sumOf { it.got } * 100 / total).toInt().coerceIn(0, 100) else 0
        val open = PendingIntent.getActivity(this@BrowserDownloadService, 0,
            Intent(this@BrowserDownloadService, MainActivity::class.java).setAction(MainActivity.ACTION_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this@BrowserDownloadService, CHANNEL)
            .publicTask(this, CHANNEL, "Kavi 正在下载").setSmallIcon(R.drawable.ic_widget_chat)
            .setContentTitle(if (list.isEmpty()) "Kavi 正在准备下载" else "正在下载 ${list.size} 个文件" + if (known) "，$percent%" else "")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setProgress(100, percent, !known).build()
    }
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "网页下载", NotificationManager.IMPORTANCE_LOW))
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starting = false
        try {
            ServiceCompat.startForeground(this, ID, progressNotice(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
            foreground = true
            live = this
            watchPolicy()
            applyPolicy()
            refresh(transition = true)
        } catch (_: RuntimeException) {
            stopAdmission()
            if (!visibleInKavi(this)) BrowserDownloads.interruptBackground("系统未允许启动后台下载，请打开 Kavi 后继续")
        }
        return START_NOT_STICKY
    }
    override fun onTimeout(startId: Int, fgsType: Int) {
        // 系统给的时间只够停服务，不等待连接、文件 IO 或暂停结果。
        stopAdmission()
        BrowserDownloads.interruptBackground("系统后台下载时限已到，请打开 Kavi 后继续")
    }
    private fun refresh(transition: Boolean) {
        if (!foreground) return
        if (BrowserDownloads.active == 0) { stopAdmission(); return }
        val now = SystemClock.elapsedRealtime()
        if (!transition && now - lastUpdate < 1000L) return
        lastUpdate = now
        runCatching { getSystemService(NotificationManager::class.java).notify(ID, progressNotice()) }
    }

    private fun stopAdmission() {
        foreground = false
        if (live === this) live = null
        stopSelf()
    }

    private fun watchPolicy() {
        if (watchingPolicy) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        androidx.core.content.ContextCompat.registerReceiver(this, changes, filter, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        watchingPolicy = true
        watchingNetwork = runCatching {
            getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
        }.isSuccess
        disposePreferences = BackgroundPolicy.register(this) { applyPolicy() }
        if (Build.VERSION.SDK_INT >= 29) {
            val power = getSystemService(PowerManager::class.java)
            val listener = PowerManager.OnThermalStatusChangedListener { applyPolicy() }
            runCatching { power.addThermalStatusListener(mainExecutor, listener) }.onSuccess {
                disposeThermal = { power.removeThermalStatusListener(listener) }
            }
        }
    }

    private fun applyPolicy() {
        if (!foreground || BrowserDownloads.active == 0) return
        backgroundBlock(this, network = true)?.let { reason ->
            BrowserDownloads.interruptBackground(reason) { it.pausable }
        }
        backgroundBlock(this, network = false)?.let { reason ->
            BrowserDownloads.interruptBackground(reason) { !it.pausable }
        }
    }

    override fun onDestroy() {
        foreground = false
        if (watchingPolicy) unregisterReceiver(changes)
        if (watchingNetwork) getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        disposePreferences?.invoke()
        disposeThermal?.invoke()
        main.removeCallbacksAndMessages(null)
        if (live === this) live = null
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    companion object {
        private const val CHANNEL = "browser_downloads"
        private const val ID = 7312
        // 队列只在主线程更新。仅活动状态/真实字节变化时发通知，不逐秒重进前台。
        private var live: BrowserDownloadService? = null
        private var starting = false
        internal fun visibleInKavi(ctx: Context): Boolean =
            (ctx.applicationContext as? KaviApp)?.browserInputVisible ?: MainActivity.visible
        internal fun policyChanged() { live?.applyPolicy() }
        internal fun backgroundBlock(ctx: Context, network: Boolean): String? {
            val policy = BackgroundPolicy.evaluate(ctx)
            if (policy.interactive && visibleInKavi(ctx)) return null
            val allowed = if (network) policy.allowNetwork else policy.allowLocal
            return if (allowed) null else policy.reason ?: "当前设置暂停了后台下载，请打开 Kavi 后继续"
        }
        internal fun changed(transition: Boolean = false) { live?.refresh(transition) }
        internal fun start(ctx: Context): Boolean {
            live?.let { it.refresh(transition = true); return true }
            if (starting) return true
            starting = true
            return runCatching {
                androidx.core.content.ContextCompat.startForegroundService(ctx, Intent(ctx, BrowserDownloadService::class.java))
                true
            }.getOrElse { starting = false; false }
        }
    }
}
