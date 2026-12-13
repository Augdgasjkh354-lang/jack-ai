package com.jack.ai.data.integrations

import com.jack.ai.data.SafeFile
import com.jack.ai.data.background.ExitKind
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** 本机的待命授权，不随设置导出。未升级的普通连接仍能在打开 App 时连接，但不能由系统重建。 */
internal enum class RemotePermit {
    OFF, NORMAL, STANDBY, HOST, HOST_PAUSED;
    val allowed get() = this != OFF && this != HOST_PAUSED
    val sticky get() = this == STANDBY || this == HOST
}
internal data class RemoteGrant(val permit: RemotePermit, val since: Long = 0L)

internal fun remoteMayRestart(permit: RemotePermit, configured: Boolean, exit: ExitKind): Boolean =
    configured && permit.sticky && exit == ExitKind.SYSTEM

internal class RemoteStandby(root: File) {
    private val file = File(root, "remote-permit")
    private fun marker(url: String, key: String) = MessageDigest.getInstance("SHA-256")
        .digest((url + "\n" + key).toByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    fun read(url: String, key: String): RemoteGrant {
        if (!file.exists()) return RemoteGrant(RemotePermit.NORMAL)
        val off = RemoteGrant(RemotePermit.OFF)
        return runCatching {
            val value = SafeFile.readText(file).split(':')
            if (value.size != 3 || value[1] != marker(url, key)) return off
            val since = value[2].toLongOrNull()?.takeIf { it > 0L } ?: return off
            RemoteGrant(RemotePermit.valueOf(value.first()), since)
        }.getOrDefault(off)
    }

    /** 写失败不沿用旧的长期授权；断开还会同步写 remoteOn=false，取消授权不以网络成功为条件。 */
    fun write(permit: RemotePermit, url: String = "", key: String = ""): Boolean {
        val value = if (permit == RemotePermit.OFF) "off" else "${permit.name}:${marker(url, key)}:${System.currentTimeMillis()}"
        return runCatching {
            SafeFile.writeText(file, value)
            SafeFile.readText(file) == value
        }.getOrDefault(false).also { saved ->
            // 磁盘已满时通常还能截短旧授权。空文件表示禁止启动，不当成老版本。
            if (!saved && file.exists()) runCatching { java.io.FileOutputStream(file).use { it.fd.sync() } }
        }
    }
}

/** 同一应用进程共用。预留一段序号，重启跳过未用完的部分，不依赖手机时间，也不用每轮写盘。 */
internal class RemoteSequence(root: File) {
    private val file = File(root, "remote-presence-seq")
    private var last = 0L
    private var reserved = 0L

    @Synchronized fun observe(high: Long) {
        last = maxOf(last, high)
    }

    @Synchronized fun next(): Long {
        if (last >= reserved) {
            if (file.exists()) last = maxOf(last, SafeFile.readText(file).toLong())
            if (last !in 0 until MAX) throw IOException("无法分配远程序号")
            val high = minOf(MAX, last + 4096)
            SafeFile.writeText(file, high.toString())
            reserved = high
        }
        return ++last
    }

    companion object { const val MAX = 9_007_199_254_740_991L }
}
