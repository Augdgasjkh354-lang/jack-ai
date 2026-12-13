package com.jack.ai.data.background

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock

/** Android 只保留有限条历史记录。用户请求退出有时也包含划最近任务，不能据此声称强停。 */
internal enum class ExitKind(val label: String) {
    SYSTEM("系统回收了进程"),
    USER("上次有停止应用的记录"),
    UPGRADE("应用已升级"),
    UNKNOWN("系统没有提供明确的中断原因"),
}

internal object RecoveryPolicy {
    fun canResume(exit: ExitKind, mayResume: Boolean) = mayResume && exit == ExitKind.SYSTEM

    fun previousExit(ctx: Context): ExitKind = exitSince(ctx, 0L)

    fun exitSince(ctx: Context, since: Long): ExitKind {
        if (Build.VERSION.SDK_INT < 30 || since < 0L) return ExitKind.UNKNOWN
        return runCatching {
            val am = ctx.getSystemService(ActivityManager::class.java) ?: return ExitKind.UNKNOWN
            val started = System.currentTimeMillis() - (SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime())
            if (since > started) return ExitKind.UNKNOWN
            if (Build.VERSION.SDK_INT >= 35 && am.getHistoricalProcessStartReasons(12).any {
                    it.pid == Process.myPid() && it.processName == ctx.packageName && it.wasForceStopped()
                }) return ExitKind.USER
            val deaths = am.getHistoricalProcessExitReasons(ctx.packageName, 0, 24)
                .filter { it.processName == ctx.packageName && it.timestamp in since..started }
            // 查询任务时不让后一次低内存回收盖住之前的主动停止。只查询上次启动时看最近一次。
            val latest = deaths.maxByOrNull { it.timestamp } ?: return ExitKind.UNKNOWN
            if (since != 0L && deaths.any { classify(it.reason) == ExitKind.USER }) return ExitKind.USER
            if (since != 0L && deaths.size != 1) return ExitKind.UNKNOWN
            classify(latest.reason)
        }.getOrDefault(ExitKind.UNKNOWN)
    }

    internal fun classify(reason: Int): ExitKind = when (reason) {
        ApplicationExitInfo.REASON_LOW_MEMORY, ApplicationExitInfo.REASON_DEPENDENCY_DIED -> ExitKind.SYSTEM
        ApplicationExitInfo.REASON_USER_REQUESTED -> ExitKind.USER
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> ExitKind.UPGRADE
        else -> ExitKind.UNKNOWN
    }
}
