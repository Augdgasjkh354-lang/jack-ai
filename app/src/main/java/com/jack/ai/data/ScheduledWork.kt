package com.jack.ai.data

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import com.jack.ai.MainActivity
import com.jack.ai.R
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.publicTask
import java.util.UUID

/** 只给用户指定的提醒争取准时送达；网络任务可被系统合并。权限检查与排闹钟间也可能被撤权。 */
internal fun AlarmManager.scheduleKavi(time: Long, intent: PendingIntent, reminder: Boolean) {
    if (reminder) try {
        if (Build.VERSION.SDK_INT < 31 || canScheduleExactAlarms()) {
            setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, intent)
            return
        }
    } catch (_: SecurityException) {
        // 使用系统允许的非精确闹钟。
    }
    setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, intent)
}

internal fun scheduledConstraints(ctx: Context, network: Boolean = true): Constraints =
    Constraints.Builder().setRequiresStorageNotLow(true).apply {
        if (network) setRequiredNetworkType(if (BackgroundPolicy.read(ctx).allowMetered) NetworkType.CONNECTED else NetworkType.UNMETERED)
    }.build()

/** 工作流与定时任务各用独立通知编号范围，不能互相移除，也不覆盖浏览器下载。 */
internal fun scheduledForeground(
    ctx: Context, worker: UUID, target: String, startedAt: Long, step: String, workflow: Boolean = false,
): ForegroundInfo {
    val nm = ctx.getSystemService(NotificationManager::class.java)
    if (nm.getNotificationChannel("work") == null)
        nm.createNotificationChannel(NotificationChannel("work", "回答和任务进度", NotificationManager.IMPORTANCE_LOW))
    val route = Intent(ctx, MainActivity::class.java).apply {
        if (workflow) setAction(MainActivity.ACTION_OPEN_WORKFLOW).putExtra("wfId", target)
        else setAction(MainActivity.ACTION_OPEN_TAB).putExtra("tab", "routines").putExtra("routineId", target)
        data = android.net.Uri.parse("kavi-task://scheduled/$worker")
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
    val id = (if (workflow) 0x50000000 else 0x40000000) or (worker.hashCode() and 0x0fffffff)
    val open = PendingIntent.getActivity(ctx, id, route, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    val title = if (workflow) "Kavi 正在执行工作流" else "Kavi 正在执行定时任务"
    val notification = NotificationCompat.Builder(ctx, "work")
        .publicTask(ctx, "work", title)
        .setSmallIcon(R.drawable.ic_widget_chat)
        .setContentTitle(title).setContentText(step).setContentIntent(open)
        .setWhen(startedAt).setUsesChronometer(true).setOngoing(true).setOnlyAlertOnce(true)
        .build()
    return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(id, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    else ForegroundInfo(id, notification)
}
