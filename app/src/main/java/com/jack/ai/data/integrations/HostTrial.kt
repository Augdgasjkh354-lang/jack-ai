package com.jack.ai.data.integrations

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.jack.ai.data.background.RecoveryPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.io.OutputStream

internal data class HostTrialSummary(
    val running: Boolean, val durationMs: Long, val elapsedMs: Long, val screenOffMs: Long,
    val attempts: Int, val successes: Int, val p95Ms: Long?, val maxGapMs: Long,
    val restarts: Int, val saved: Boolean, val lastEvent: String, val history: List<String>,
)

/**
 * 借用远程服务已有的取件与系统事件，不另开连接、定时器、闹钟或唤醒锁。
 * 到期由下一次自然事件、查看或导出结算。未收到事件的一段时间不能算作在线。
 */
internal object HostTrial {
    val minutes = listOf(30, 120, 480, 1440, 4320)
    private val callbacks = CoroutineScope(Dispatchers.IO.limitedParallelism(1))
    private var recorder: HostTrialLog? = null
    private var boot: Int? = null

    private fun log(context: Context): HostTrialLog {
        recorder?.let { return it }
        boot = runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) }.getOrNull()
        return HostTrialLog(context.noBackupFilesDir).also {
            it.reopen(SystemClock.elapsedRealtime(), boot, System.currentTimeMillis()) { since -> RecoveryPolicy.exitSince(context, since) }
            recorder = it
        }
    }

    /** 以下用户操作由页面在 IO 线程调用。只有明确开始新测试才覆盖上次记录。 */
    @Synchronized fun start(context: Context, minutes: Int, pending: Int? = null): Boolean = runCatching {
        val log = log(context)
        log.start(minutes, SystemClock.elapsedRealtime(), boot, System.currentTimeMillis(), screen(context), sample(context), pending)
    }.getOrDefault(false)

    @Synchronized fun stop(context: Context): Boolean = runCatching {
        log(context).stop(SystemClock.elapsedRealtime())
    }.getOrDefault(false)

    @Synchronized fun active(context: Context): Boolean = runCatching {
        log(context).active(SystemClock.elapsedRealtime())
    }.getOrDefault(false)

    @Synchronized fun snapshot(context: Context): HostTrialSummary? = runCatching {
        log(context).summary(SystemClock.elapsedRealtime())
    }.getOrNull()

    /** 生成快照后释放锁，慢速文档提供程序不得卡住取件；流由调用者关闭。 */
    fun export(context: Context, output: OutputStream): Boolean = runCatching {
        val bytes = synchronized(this) { log(context).archive(SystemClock.elapsedRealtime()) } ?: return false
        output.write(bytes)
        output.flush()
        true
    }.getOrDefault(false)

    fun pulse(context: Context, success: Boolean, latencyMs: Long) =
        record(context, pulse = success, latency = latencyMs)

    fun probe(context: Context, success: Boolean, initiated: Long? = null) =
        record(context, probe = success, queuedAt = initiated)

    /** 只接收本地待核对数量，不读取站点、任务编号或签收摘要。 */
    @Synchronized fun pending(context: Context, count: Int) {
        runCatching { log(context).pending(SystemClock.elapsedRealtime(), count) }
    }

    fun event(context: Context, event: HostTrialEvent) {
        // 服务生命周期与系统广播可能运行在主线程。异步保存，旧回调不能写入新测试。
        val at = SystemClock.elapsedRealtime()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val app = context.applicationContext
            callbacks.launch { record(app, event, queuedAt = at) }
        } else record(context, event, queuedAt = at)
    }

    @Synchronized private fun record(
        context: Context, event: HostTrialEvent? = null, pulse: Boolean? = null, latency: Long = 0,
        probe: Boolean? = null, queuedAt: Long? = null,
    ) {
        // 诊断异常不能改变真实任务、回执或扣费路径。
        runCatching {
            val log = log(context)
            val now = SystemClock.elapsedRealtime()
            if (!log.active(now)) return
            log.observe(now, System.currentTimeMillis(), screen(context), event, pulse, latency, probe, queuedAt) {
                sample(context)
            }
        }
    }

    private fun screen(ctx: Context) = runCatching {
        ctx.getSystemService(PowerManager::class.java)?.isInteractive?.not()
    }.getOrNull()

    private fun sample(ctx: Context): TrialVitals {
        val net = runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
            val n = cm.activeNetwork ?: return@runCatching TrialNetwork.NONE
            val caps = cm.getNetworkCapabilities(n) ?: return@runCatching null
            when {
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) -> TrialNetwork.UNVERIFIED
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> TrialNetwork.VPN
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> TrialNetwork.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> TrialNetwork.MOBILE
                else -> TrialNetwork.OTHER
            }
        }.getOrNull()
        val battery = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val bm = ctx.getSystemService(BatteryManager::class.java)
        val values = buildMap {
            fun measure(key: TrialMetric, read: () -> Int?) {
                runCatching { read() }.getOrNull()?.let { put(key, it) }
            }
            measure(TrialMetric.BATTERY) { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } }
            measure(TrialMetric.TEMP) {
                battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.takeIf { it in -500..1200 }
            }
            measure(TrialMetric.PLUG) { battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.coerceAtMost(1) }
            measure(TrialMetric.CHARGING) { bm?.isCharging?.let { if (it) 1 else 0 } }
            measure(TrialMetric.THERMAL) {
                if (Build.VERSION.SDK_INT >= 29) ctx.getSystemService(PowerManager::class.java)?.currentThermalStatus else null
            }
            measure(TrialMetric.FREE_RAM) {
                val am = ctx.getSystemService(ActivityManager::class.java) ?: return@measure null
                (ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem / 1048576).toInt()
            }
            measure(TrialMetric.HEAP) { Runtime.getRuntime().run { ((totalMemory() - freeMemory()) / 1048576).toInt() } }
            measure(TrialMetric.DISK) { (ctx.noBackupFilesDir.usableSpace / 1048576).toInt() }
            measure(TrialMetric.FD) { File("/proc/self/fd").list()?.size }
        }
        return TrialVitals(net, values)
    }
}
