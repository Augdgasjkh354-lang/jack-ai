package com.jack.ai.ui

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.jack.ai.data.Routines
import com.jack.ai.data.background.BackgroundMode
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.background.BackgroundPrefs
import com.jack.ai.data.background.BackgroundSignals
import com.jack.ai.data.phone.BackgroundRun
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun rememberBackgroundUnrestricted(): Boolean {
    val ctx = LocalContext.current
    var ok by remember { mutableStateOf(BackgroundRun.unrestricted(ctx)) }
    LifecycleResumeEffect(ctx) {
        ok = BackgroundRun.unrestricted(ctx)
        onPauseOrDispose { }
    }
    return ok
}

@Composable
internal fun rememberBackgroundMode(): String {
    val ctx = LocalContext.current
    var mode by remember(ctx) { mutableStateOf(BackgroundPolicy.read(ctx).mode) }
    DisposableEffect(ctx) {
        val unregister = BackgroundPolicy.register(ctx) { mode = BackgroundPolicy.read(ctx).mode }
        mode = BackgroundPolicy.read(ctx).mode
        onDispose { unregister() }
    }
    return mode.label
}

@Composable
fun BackgroundRunSection() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var prefs by remember(ctx) { mutableStateOf(BackgroundPolicy.read(ctx)) }
    var failed by remember { mutableStateOf(false) }
    fun update(next: BackgroundPrefs) {
        prefs = next
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val saved = BackgroundPolicy.save(ctx.applicationContext, next)
            if (prefs == next) failed = !saved
        }
    }
    BackgroundCard {
        ModePicker(prefs.mode) { update(prefs.copy(mode = it)) }
        if (!prefs.screenOff) {
            Detail("已关闭熄屏工作。重新开启后，将按「${prefs.mode.label}」策略运行。")
        } else {
            Detail(when (prefs.mode) {
                BackgroundMode.SAVER -> "适合短任务。熄屏后每次最多保持唤醒 90 秒。"
                BackgroundMode.SMART -> "熄屏后按需唤醒，每次最多 8 分钟，充电时延长至 15 分钟。"
                BackgroundMode.CONTINUOUS -> "适合长任务。熄屏后每次最多保持唤醒 20 分钟，可能更耗电。"
            })
            Detail("任务有新进展时可延长唤醒。系统休眠、过热或后台时限仍可能中断任务。")
        }
        if (failed) {
            Text("设置未能写入，重启后可能恢复旧值。请检查存储空间。", color = MaterialTheme.colorScheme.error)
            OutlinedButton(onClick = { update(prefs) }) { Text("重试保存") }
        }
    }
    BackgroundCard {
        Toggle("熄屏工作", "关闭后不再为任务保持唤醒，不会强制中断已经发出的请求。", prefs.screenOff) {
            update(prefs.copy(screenOff = it))
        }
        DividerLine()
        Toggle("自动恢复", "仅在能确认安全时尝试续做。已停止或结果不明的操作不会自动重做。", prefs.autoResume) {
            update(prefs.copy(autoResume = it))
        }
        DividerLine()
        Toggle("允许使用计费网络", "包括移动数据和按流量计费的 Wi-Fi。关闭后，只在非计费网络上启动后台联网任务。", prefs.allowMetered) {
            update(prefs.copy(allowMetered = it))
        }
        DividerLine()
        var threshold by remember(prefs.lowBatteryPercent) { mutableIntStateOf(prefs.lowBatteryPercent) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("低电量保护", modifier = Modifier.weight(1f))
            Text("$threshold%", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
        }
        Slider(value = threshold.toFloat(), valueRange = 5f..50f, steps = 8,
            onValueChange = { threshold = it.roundToInt() },
            onValueChangeFinished = { update(prefs.copy(lowBatteryPercent = threshold)) },
            modifier = Modifier.semantics { contentDescription = "低电量阈值"; stateDescription = "$threshold%" })
        Detail("未充电且电量降到这一比例时，不再额外唤醒，也不自动续做。")
    }
    Diagnostics(prefs)
}

@Composable
private fun ModePicker(selected: BackgroundMode, onSelect: (BackgroundMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    Row(Modifier.fillMaxWidth().selectableGroup().clip(Radii.m).background(colors.surfaceContainerHigh).padding(4.dp)) {
        BackgroundMode.entries.forEach { mode ->
            val chosen = selected == mode
            Box(Modifier.weight(if (mode == BackgroundMode.CONTINUOUS) 1.45f else 1f)
                .clip(Radii.s)
                .background(if (chosen) colors.primary else colors.surfaceContainerHigh)
                .selectable(selected = chosen, role = Role.RadioButton, onClick = {
                    if (!chosen) { haptics.tick(); onSelect(mode) }
                }).heightIn(min = 48.dp).padding(horizontal = 2.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center) {
                Text(mode.label, color = if (chosen) colors.onPrimary else colors.onSurfaceVariant,
                    style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
            }
        }
    }
}

@Composable
private fun BackgroundCard(content: @Composable () -> Unit) {
    Surface(shape = Radii.l, color = plainCard, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@Composable
private fun Toggle(title: String, detail: String, value: Boolean, change: (Boolean) -> Unit) {
    val haptics = rememberHaptics()
    Row(Modifier.fillMaxWidth().toggleable(value, role = Role.Switch, onValueChange = { haptics.tick(); change(it) }),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) { Text(title); Detail(detail) }
        Switch(checked = value, onCheckedChange = null)
    }
}

@Composable
private fun Detail(text: String) = Text(text, style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun DividerLine() = HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outlineVariant)

private data class Checks(
    val signals: BackgroundSignals,
    val batteryExempt: Boolean?,
    val restricted: Boolean?,
    val notifications: Boolean?,
    val channel: Int?,
    val exact: Boolean?,
)

private fun checkSystem(ctx: Context): Checks {
    val notifications = ctx.getSystemService(NotificationManager::class.java)
    return Checks(
        signals = BackgroundPolicy.sample(ctx),
        batteryExempt = BackgroundRun.batteryExemption(ctx),
        restricted = if (Build.VERSION.SDK_INT >= 28) runCatching {
            ctx.getSystemService(ActivityManager::class.java)?.isBackgroundRestricted
        }.getOrNull() else null,
        notifications = runCatching {
            if (Routines.canNotify(ctx)) notifications?.areNotificationsEnabled() else false
        }.getOrNull(),
        channel = runCatching { notifications?.getNotificationChannel("work")?.importance }.getOrNull(),
        exact = if (Build.VERSION.SDK_INT >= 31) runCatching {
            ctx.getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms()
        }.getOrNull() else null,
    )
}

@Composable
private fun Diagnostics(prefs: BackgroundPrefs) {
    val ctx = LocalContext.current
    val vendor = remember { BackgroundRun.vendor() }
    var version by remember { mutableIntStateOf(0) }
    var checks by remember(ctx) { mutableStateOf<Checks?>(null) }
    LifecycleResumeEffect(ctx) {
        version++
        onPauseOrDispose { }
    }
    LaunchedEffect(ctx, version) {
        checks = withContext(Dispatchers.IO) { checkSystem(ctx.applicationContext) }
    }
    BackgroundCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("系统检查", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { version++ }) { Text("刷新") }
        }
        val current = checks
        if (current == null) {
            Detail("正在读取系统状态…")
        } else {
            val s = current.signals
            val battery = s.batteryPercent?.let { "电量 $it%" } ?: "电量未知"
            val power = when (s.charging) { true -> "充电中"; false -> "未充电"; null -> "充电状态未知" }
            val network = when {
                s.connected == null -> "网络未知"
                !s.connected -> "网络未就绪"
                s.metered == null -> "计费状态未知"
                s.metered -> "计费网络"
                else -> "非计费网络"
            }
            val thermal = when (s.thermalStatus) {
                PowerManager.THERMAL_STATUS_NONE -> "温控未触发"
                PowerManager.THERMAL_STATUS_LIGHT -> "轻度温控"
                PowerManager.THERMAL_STATUS_MODERATE -> "中度温控"
                in PowerManager.THERMAL_STATUS_SEVERE..PowerManager.THERMAL_STATUS_SHUTDOWN -> "高温保护"
                else -> "系统未提供温控信息"
            }
            val saver = when (s.powerSave) { true -> "系统省电开启"; false -> "系统省电关闭"; null -> "系统省电状态未知" }
            Detail("$battery · $power · $network")
            Detail("$saver · $thermal")
            BackgroundPolicy.decide(prefs, s).reason?.let { Detail("后台联网：$it") }
            DividerLine()
            val notice = when {
                current.notifications == false -> "应用通知已关闭，可能看不到进度"
                current.notifications == null -> "系统未返回通知权限状态"
                current.channel == NotificationManager.IMPORTANCE_NONE -> "任务进度频道已关闭"
                current.channel == null -> "应用通知已允许，尚未读到任务进度频道"
                else -> "应用通知与进度频道已允许"
            }
            SystemRow("任务通知", notice) {
                BackgroundRun.openNotificationSettings(ctx, "work".takeIf { current.notifications == true && current.channel != null })
            }
            DividerLine()
            SystemRow("电池优化", when (current.batteryExempt) {
                true -> "已列入豁免名单，仍受系统限制"
                false -> "系统可在休眠时限制后台活动"
                null -> "系统未返回电池优化状态"
            }) { BackgroundRun.openBatterySettings(ctx) }
            if (Build.VERSION.SDK_INT >= 28) {
                DividerLine()
                SystemRow("应用后台限制", when (current.restricted) {
                    true -> "系统已限制 Kavi 的后台活动"
                    false -> "系统未将 Kavi 标为后台受限"
                    null -> "系统未返回限制状态"
                }) { BackgroundRun.openAppDetails(ctx) }
            }
            if (Build.VERSION.SDK_INT >= 31) {
                DividerLine()
                SystemRow("精确闹钟", when (current.exact) {
                    true -> "系统允许精确调度，不保证后台任务准点完成"
                    false -> "提醒可能延后"
                    null -> "系统未返回调度权限状态"
                }, if (current.exact == false) ({ BackgroundRun.openAlarmSettings(ctx) }) else null)
            }
        }
        DividerLine()
        SystemRow("${vendor.label}的后台管理", "需手动核对。界面可能因系统版本而不同。") {
            if (!BackgroundRun.openVendorPage(ctx)) android.widget.Toast.makeText(ctx,
                "请在应用信息中查看「电池」或「后台」", android.widget.Toast.LENGTH_LONG).show()
        }
        Detail(vendor.steps)
    }
    Detail("状态在进入或返回此页时更新。手机重启、系统强行停止和应用升级后，可能需要重新打开 Kavi。")
}

@Composable
private fun SystemRow(title: String, detail: String, open: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) { Text(title); Detail(detail) }
        if (open != null) TextButton(onClick = open) { Text("设置") }
    }
}
