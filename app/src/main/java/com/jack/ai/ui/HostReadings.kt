package com.jack.ai.ui

import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import com.jack.ai.data.Conversation
import com.jack.ai.data.Routines
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.phone.BackgroundRun
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** 本机设置页用的瞬时读数。只汇总数量，不把设备名、消息、站点地址带进观察报告。 */
internal data class HostReadings(
    val now: Long, val elapsed: Long, val processMs: Long?,
    val network: String, val validated: Boolean?, val battery: Int?, val plugged: Boolean?,
    val charging: Boolean?, val temperature: String?, val thermal: String?,
    val memoryFree: String?, val diskFree: String?, val lowSpace: Boolean,
    val background: String, val screenOff: Boolean, val reason: String?,
    val restricted: Boolean?, val exempt: Boolean?, val notices: Boolean?, val channel: Int?,
    val blocked: Int, val today: Int, val errors: Int,
)

/** 会话不可变。只在会话列表换代、日期变化或时钟回拨时重新汇总，不随传感器查询反复扫描。 */
internal class HostAnswerCache {
    data class Counts(val blocked: Int, val today: Int, val errors: Int)
    private var last: List<Conversation>? = null
    private var day = 0L
    private var sampled = 0L
    private var next = Long.MAX_VALUE
    private var result = Counts(0, 0, 0)
    fun read(conversations: List<Conversation>, now: Long, midnight: Long): Counts {
        if (last === conversations && day == midnight && now >= sampled && now < next) return result
        var replies = 0
        var errors = 0
        var blocked = 0
        next = Long.MAX_VALUE
        for (conv in conversations) {
            if (conv.goal?.status == "blocked") blocked++
            if (!conv.id.startsWith("remote-")) continue
            for (message in conv.messages) {
                if (message.role != "assistant" || message.createdAt < midnight) continue
                if (message.createdAt > now) { next = minOf(next, message.createdAt); continue }
                replies++
                if (message.error != null) errors++
            }
        }
        last = conversations
        day = midnight
        sampled = now
        return Counts(blocked, replies, errors).also { result = it }
    }
}

internal fun hostAvailable(total: Long, available: Long) = available.takeIf { total > 0 && it in 0..total }

internal fun hostReadings(ctx: Context, conversations: List<Conversation>, cache: HostAnswerCache): HostReadings {
    val prefs = BackgroundPolicy.read(ctx)
    val signals = BackgroundPolicy.sample(ctx)
    val now = System.currentTimeMillis()
    val elapsed = SystemClock.elapsedRealtime()
    val am = ctx.getSystemService(ActivityManager::class.java)
    val nm = ctx.getSystemService(NotificationManager::class.java)
    val caps = runCatching {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
    }.getOrNull()
    val network = when {
        caps == null -> if (signals.connected == false) "未就绪" else "未知"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线网络"
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
        else -> "其他网络"
    }
    val battery = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
    val plugged = battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)?.takeIf { it >= 0 }?.let { it != 0 }
    val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        ?.takeIf { it in -500..1200 }?.let { String.format(Locale.US, "%.1f °C", it / 10.0) }
    val thermal = when (signals.thermalStatus) {
        null -> null
        PowerManager.THERMAL_STATUS_NONE -> "未触发"
        PowerManager.THERMAL_STATUS_LIGHT -> "轻度"
        PowerManager.THERMAL_STATUS_MODERATE -> "中度"
        in PowerManager.THERMAL_STATUS_SEVERE..PowerManager.THERMAL_STATUS_SHUTDOWN -> "高温保护"
        else -> null
    }
    // 无效的总容量不是「剩余 0」；已知容量、真实 0 字节仍须告警。
    val free = runCatching {
        val fs = StatFs(ctx.filesDir.absolutePath)
        hostAvailable(fs.totalBytes, fs.availableBytes)
    }.getOrNull()
    val memory = runCatching {
        am?.let { manager ->
            val info = ActivityManager.MemoryInfo().apply { manager.getMemoryInfo(this) }
            hostAvailable(info.totalMem, info.availMem)
        }
    }.getOrNull()
    fun size(n: Long?) = n?.let { if (it < (1L shl 30)) formatSize(it) else String.format(Locale.US, "%.1f GiB", it.toDouble() / (1L shl 30)) }
    val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
    // 仅统计已经同步到手机且未被清除的远程对话；不把答案条数当作任务成功数。
    val counts = cache.read(conversations, now, midnight)
    return HostReadings(
        now, elapsed, runCatching { elapsed - Process.getStartElapsedRealtime() }.getOrNull()?.takeIf { it >= 0 },
        network, signals.connected, signals.batteryPercent, plugged, signals.charging, temp, thermal,
        size(memory), size(free), free != null && free < 1024L * 1024 * 1024,
        prefs.mode.label, prefs.screenOff, BackgroundPolicy.decide(prefs, signals).reason,
        if (Build.VERSION.SDK_INT >= 28) runCatching { am?.isBackgroundRestricted }.getOrNull() else null,
        BackgroundRun.batteryExemption(ctx),
        runCatching { if (Routines.canNotify(ctx)) nm?.areNotificationsEnabled() else false }.getOrNull(),
        runCatching { nm?.getNotificationChannel("remote")?.importance }.getOrNull(),
        counts.blocked, counts.today, counts.errors,
    )
}
