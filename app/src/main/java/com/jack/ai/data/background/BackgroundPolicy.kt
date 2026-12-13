package com.jack.ai.data.background

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

enum class BackgroundMode(val label: String) {
    SAVER("省电"), SMART("智能"), CONTINUOUS("持续工作"),
}

data class BackgroundPrefs(
    val mode: BackgroundMode = BackgroundMode.SMART,
    val screenOff: Boolean = true,
    val autoResume: Boolean = false,
    val lowBatteryPercent: Int = 15,
    val allowMetered: Boolean = true,
)

/** null 表示系统没有提供可靠读数，不把未知网络当作免费网络。 */
data class BackgroundSignals(
    val interactive: Boolean,
    val batteryPercent: Int?,
    val charging: Boolean?,
    val powerSave: Boolean?,
    val thermalStatus: Int?,
    val connected: Boolean?,
    val metered: Boolean?,
)

enum class BackgroundBlock(val reason: String) {
    SCREEN_OFF("已关闭熄屏工作"), HOT("设备过热，请等温度下降"), LOW_BATTERY("电量过低，充电后再继续"),
    POWER_SAVE("系统正在省电"), NETWORK("等待网络可用"), METERED("等待非计费网络"),
}

data class BackgroundDecision(
    val wakeMillis: Long,
    val mayResume: Boolean,
    val allowNetwork: Boolean,
    val reason: String?,
    val interactive: Boolean,
    val allowLocal: Boolean,
    val block: BackgroundBlock? = null,
)

/** 只在任务需要时采样。只管额外唤醒和新后台工作，不重放已提交的请求。 */
object BackgroundPolicy {
    private fun store(ctx: Context) = ctx.getSharedPreferences("kavi_background", Context.MODE_PRIVATE)

    fun read(ctx: Context): BackgroundPrefs {
        val values = store(ctx).all
        return BackgroundPrefs(
            mode = BackgroundMode.entries.firstOrNull { it.name == values["mode"] } ?: BackgroundMode.SMART,
            screenOff = values["screenOff"] as? Boolean ?: true,
            autoResume = values["autoResume"] == true,
            lowBatteryPercent = (values["low"] as? Int ?: 15).coerceIn(5, 50),
            allowMetered = values["allowMetered"] as? Boolean ?: true,
        )
    }

    // 各次点按按顺序落盘，离开页面也要写完；写入失败时让页面明确提示。
    private val writes = Dispatchers.IO.limitedParallelism(1)

    internal suspend fun save(ctx: Context, prefs: BackgroundPrefs) = withContext(writes + NonCancellable) {
        store(ctx).edit()
            .putString("mode", prefs.mode.name)
            .putBoolean("screenOff", prefs.screenOff)
            .putBoolean("autoResume", prefs.autoResume)
            .putInt("low", prefs.lowBatteryPercent.coerceIn(5, 50))
            .putBoolean("allowMetered", prefs.allowMetered)
            .commit()
    }

    /** 调用方只在活跃期间保留取消函数，兼作监听器的强引用。 */
    fun register(ctx: Context, onChange: () -> Unit): () -> Unit {
        val p = store(ctx)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChange() }
        p.registerOnSharedPreferenceChangeListener(listener)
        return { p.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun sample(ctx: Context): BackgroundSignals {
        val power = ctx.getSystemService(PowerManager::class.java)
        val battery = ctx.getSystemService(BatteryManager::class.java)
        val net = ctx.getSystemService(ConnectivityManager::class.java)
        val caps = runCatching { net?.activeNetwork?.let { net.getNetworkCapabilities(it) } }
        return BackgroundSignals(
            interactive = power?.isInteractive ?: true,
            batteryPercent = runCatching { battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }
                .getOrNull()?.takeIf { it in 0..100 },
            charging = runCatching { battery?.isCharging }.getOrNull(),
            powerSave = power?.isPowerSaveMode,
            thermalStatus = if (Build.VERSION.SDK_INT >= 29) runCatching { power?.currentThermalStatus }.getOrNull() else null,
            connected = caps.map { it != null && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }.getOrNull(),
            metered = caps.getOrNull()?.let { !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) },
        )
    }

    fun evaluate(ctx: Context): BackgroundDecision = decide(read(ctx), sample(ctx))

    /** 锁有硬期限，靠真实进度才可续期；系统省电和过热保护优先于「持续工作」。 */
    fun decide(prefs: BackgroundPrefs, signals: BackgroundSignals): BackgroundDecision {
        val battery = signals.batteryPercent
        val charging = signals.charging == true
        val thermal = signals.thermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        val powerLimit = when {
            !signals.interactive && !prefs.screenOff -> BackgroundBlock.SCREEN_OFF
            thermal >= PowerManager.THERMAL_STATUS_SEVERE -> BackgroundBlock.HOT
            !charging && battery != null && battery <= prefs.lowBatteryPercent -> BackgroundBlock.LOW_BATTERY
            !charging && signals.powerSave == true -> BackgroundBlock.POWER_SAVE
            else -> null
        }
        val block = powerLimit ?: when {
            signals.connected != true -> BackgroundBlock.NETWORK
            !prefs.allowMetered && signals.metered != false -> BackgroundBlock.METERED
            else -> null
        }
        val wake = when {
            signals.interactive || powerLimit != null -> 0L
            thermal >= PowerManager.THERMAL_STATUS_MODERATE || prefs.mode == BackgroundMode.SAVER -> 90_000L
            prefs.mode == BackgroundMode.CONTINUOUS -> 20 * 60_000L
            charging -> 15 * 60_000L
            else -> 8 * 60_000L
        }
        return BackgroundDecision(wake, prefs.autoResume && block == null, block == null, block?.reason,
            signals.interactive, powerLimit == null, block)
    }
}
