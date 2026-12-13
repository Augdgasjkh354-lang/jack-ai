package com.jack.ai

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.ForegroundInfo
import com.jack.ai.data.Goals
import com.jack.ai.data.Routines
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** 不把标题、参数、正文甚至查询词塞进通知。即使系统允许锁屏显示完整通知也是如此。 */
internal object WorkTaskNotifications {
    const val ID = 7301
    private const val PAUSED = 7304
    private const val CHANNEL = "work"
    private const val GOAL = "pause_goal"
    data class Row(val id: String, val token: String, val work: Boolean, val startedAt: Long,
                   val stage: String, val canPause: Boolean)

    private fun builder(ctx: Context, publicTitle: String = "Kavi 正在处理任务"): NotificationCompat.Builder {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "回答和任务进度", NotificationManager.IMPORTANCE_LOW))
        }
        return NotificationCompat.Builder(ctx, CHANNEL)
            .publicTask(ctx, CHANNEL, publicTitle)
            .setSmallIcon(R.drawable.ic_widget_chat)
            .setOnlyAlertOnce(true)
    }

    private fun uri(ctx: Context, token: String, action: String) =
        Uri.Builder().scheme("kavi-task").authority(ctx.packageName).appendPath(token).appendPath(action).build()

    private fun open(ctx: Context, row: Row?): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java).apply {
            action = if (row == null) "${ctx.packageName}.OPEN_RUNNING_TASKS" else MainActivity.ACTION_OPEN_CHAT
            data = uri(ctx, row?.token ?: "tasks", "open")
            putExtra("convId", row?.id)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivity(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun control(ctx: Context, row: Row, label: String, action: String, goal: String? = null): NotificationCompat.Action {
        val intent = Intent(ctx, WorkTaskReceiver::class.java)
            .setAction(action).setData(uri(ctx, row.token, action))
            .putExtra("convId", row.id).putExtra("goalId", goal)
        val pending = PendingIntent.getBroadcast(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Action.Builder(0, label, pending).setAuthenticationRequired(true).build()
    }

    private fun controlsAllowed(ctx: Context, id: String) =
        (ctx.applicationContext as? KaviApp)?.loadedState?.canPreviewTask(id) == true

    fun closing(ctx: Context): Notification = builder(ctx, "Kavi 任务状态已变化")
        .setContentTitle("Kavi 任务状态已变化")
        .setSilent(true)
        .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
        .build()

    fun summary(ctx: Context, rows: List<Row>): Notification {
        val one = rows.singleOrNull()
        val (title, text) = WorkService.summaryText(rows.mapIndexed { i, row ->
            val mode = if (row.work) "Work" else "Chat"
            row.id to Triple(if (one != null) mode else "${i + 1} · $mode", row.stage, row.work)
        })
        return builder(ctx)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open(ctx, one))
            .setOngoing(true)
            .setWhen(rows.minOf { it.startedAt })
            .setUsesChronometer(true)
            .apply {
                if (one != null && controlsAllowed(ctx, one.id)) {
                    if (one.canPause) addAction(control(ctx, one, "暂停", "pause"))
                    addAction(control(ctx, one, "停止", "stop"))
                }
            }
            .build()
    }

    fun paused(ctx: Context, row: Row, canResume: Boolean = true, reason: String? = null) {
        if (!Routines.canNotify(ctx)) return
        val title = if (canResume) "Kavi 已暂停" else "Kavi 任务状态已变化"
        val notification = builder(ctx, title)
            .setContentTitle(title)
            .setContentText(reason ?: if (canResume) "已停在步骤之间，点开查看进度" else "点开对话查看进度和恢复状态")
            .setContentIntent(open(ctx, row))
            .setAutoCancel(true)
            .setTimeoutAfter(24 * 60 * 60_000L)
            .apply {
                if (canResume && controlsAllowed(ctx, row.id)) {
                    addAction(control(ctx, row, "继续", "resume"))
                    addAction(control(ctx, row, "停止", "stop"))
                }
            }.build()
        runCatching { NotificationManagerCompat.from(ctx).notify(row.token, PAUSED, notification) }
    }

    fun clearPaused(ctx: Context, token: String) {
        runCatching { NotificationManagerCompat.from(ctx).cancel(token, PAUSED) }
    }

    /** Goal 的服务、锁和清理由 WorkManager 持有，不能和正在回答的前台服务抢同一个通知。 */
    fun goal(ctx: Context, id: String, worker: UUID, startedAt: Long, goal: String, step: String): ForegroundInfo {
        val row = Row(id, worker.toString(), true, startedAt, "", false)
        val n = builder(ctx)
            .setContentTitle("Kavi 正在续做目标")
            .setContentText(when (step) {
                "" -> "正在准备下一步"
                "接着上次断掉的地方做" -> "正在恢复进度"
                else -> "正在执行工具"
            })
            .setContentIntent(open(ctx, row))
            .setWhen(startedAt).setUsesChronometer(true)
            .setOngoing(true)
            .apply {
                if (controlsAllowed(ctx, id)) addAction(control(ctx, row, "暂停目标", GOAL, goal))
            }.build()
        val notificationId = 0x30000000 or (worker.hashCode() and 0x0fffffff)
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(notificationId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notificationId, n)
    }

    fun dispatch(ctx: Context, intent: Intent, receiver: BroadcastReceiver) {
        val id = intent.getStringExtra("convId") ?: return
        val action = intent.action ?: return
        val token = intent.data?.pathSegments?.firstOrNull() ?: return
        if (intent.data != uri(ctx, token, action)) return
        val keyguard = ctx.getSystemService(KeyguardManager::class.java) ?: return
        if (keyguard.isDeviceLocked || keyguard.isKeyguardLocked) return
        if (action == "resume" && !WorkService.owns(id, token)) {
            // 用户点到了进程被回收前的通知：只提供查看入口，绝不重建或重发任务。
            paused(ctx, Row(id, token, false, 0L, "", false), canResume = false)
            return
        }
        if (!controlsAllowed(ctx, id)) return
        if (action == GOAL) {
            val goalId = intent.getStringExtra("goalId") ?: return
            val workerId = runCatching { UUID.fromString(token) }.getOrNull() ?: return
            val pending = receiver.goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    runCatching { withTimeoutOrNull(7_000) { Goals.pause(ctx, id, goalId, workerId) } }
                } finally {
                    pending.finish()
                }
            }
        } else WorkService.control(ctx, id, token, action)
    }
}

/** 只接收本应用创建的不可变 PendingIntent；系统或应用锁未放行不能从通知直接控制任务。 */
class WorkTaskReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) =
        WorkTaskNotifications.dispatch(context.applicationContext, intent, this)
}

/** 系统隐藏通知详情时仍能看到状态，不带对话名称、工具参数或回答。 */
internal fun NotificationCompat.Builder.publicTask(ctx: Context, channel: String, label: String): NotificationCompat.Builder =
    setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setPublicVersion(
        NotificationCompat.Builder(ctx, channel).setSmallIcon(R.drawable.ic_widget_chat)
            .setContentTitle(label).setContentText("打开 Kavi 查看详情").build(),
    )
