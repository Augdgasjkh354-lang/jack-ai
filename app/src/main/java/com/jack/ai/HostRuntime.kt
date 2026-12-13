package com.jack.ai

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import com.jack.ai.data.background.BackgroundMode
import com.jack.ai.data.background.BackgroundPolicy

/** 仅本次进程内有效，不把网络连接时长当作外部可达证明。 */
internal data class HostRuntime(
    val enabled: Boolean = false,
    val paused: Boolean = false,
    val sinceElapsed: Long? = null,
    val lastSuccessAt: Long? = null,
    val lastLatencyMs: Long? = null,
    val connectedSinceElapsed: Long? = null,
    val ackSupported: Boolean = false,
    val reason: String? = null,
    val unresolved: Int = 0,
    val history: List<Pair<Long, String>> = emptyList(),
)

/** 只有已配对网页近期在前台、且设备有余量时才加快下一次取件。 */
internal fun hostPollDelay(previous: Long, elapsed: Long, peerActive: Boolean, charging: Boolean?,
                           unmeteredWifi: Boolean, thermal: Int?, saver: Boolean): Long =
    if (peerActive && charging == true && unmeteredWifi && !saver &&
        thermal != null && thermal < PowerManager.THERMAL_STATUS_MODERATE)
        (1_500L - elapsed.coerceAtLeast(0)).coerceAtLeast(250L)
    else previous

internal fun Context.hostDelay(previous: Long, elapsed: Long): Long {
    val signals = BackgroundPolicy.sample(this)
    val wifi = runCatching {
        val network = getSystemService(ConnectivityManager::class.java)
        network.getNetworkCapabilities(network.activeNetwork)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }.getOrNull() == true
    return hostPollDelay(previous, elapsed, true, signals.charging,
        wifi && signals.metered == false && signals.connected == true, signals.thermalStatus,
        signals.powerSave != false || BackgroundPolicy.read(this).mode == BackgroundMode.SAVER)
}

internal const val HOST_RESERVED_BYTES = 256L * 1024 * 1024
internal fun Context.hostStorageLow() = runCatching {
    noBackupFilesDir.usableSpace < HOST_RESERVED_BYTES
}.getOrDefault(true)
