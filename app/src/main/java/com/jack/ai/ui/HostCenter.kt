package com.jack.ai.ui

import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jack.ai.ChatViewModel
import com.jack.ai.HostRuntime
import com.jack.ai.RemoteService
import com.jack.ai.hostReady
import com.jack.ai.data.SafeFile
import com.jack.ai.data.Settings
import com.jack.ai.data.integrations.HostTrial
import com.jack.ai.data.integrations.HostTrialSummary
import com.jack.ai.data.integrations.RemoteActivity
import com.jack.ai.data.integrations.RemoteLink
import com.jack.ai.data.phone.BackgroundRun
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun duration(ms: Long?): String = when {
    ms == null || ms < 0 -> "未知"
    ms < 60_000 -> "${ms / 1000} 秒"
    ms < 3_600_000 -> "${ms / 60_000} 分"
    else -> "${ms / 3_600_000} 小时 ${ms / 60_000 % 60} 分"
}

private fun clock(at: Long) = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(at))
private fun HostRuntime.needsResume(link: RemoteLink) = paused || link == RemoteLink.OFF || link == RemoteLink.EXITED
private fun HostRuntime.mayObserve(link: RemoteLink) = enabled && sinceElapsed != null && !needsResume(link)

private enum class HostAction(val title: String) {
    START("开启主机"), PAUSE("暂停"), RESUME("继续待命"), EXIT("退出主机"),
}

/** 只观察现有服务。离开或熄屏即取消页面采样，不启动探活任务。 */
@Composable
internal fun HostCenter(vm: ChatViewModel, settings: Settings, onRemote: () -> Unit, onBackground: () -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext
    val host by RemoteService.host.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val remote by RemoteService.activity.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
    val scope = rememberCoroutineScope()
    var readings by remember { mutableStateOf<HostReadings?>(null) }
    var trial by remember { mutableStateOf<HostTrialSummary?>(null) }
    var ready by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    var showChecks by rememberSaveable { mutableStateOf(false) }
    var confirm by remember(settings.remoteUrl, settings.remoteKey) { mutableStateOf<HostAction?>(null) }
    val nameFile = remember(app) { File(app.noBackupFilesDir, "kavi-host-name") }
    var nickname by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    val canConnect = remember(settings.remoteUrl, settings.remoteKey) { settings.hostReady() }
    LifecycleResumeEffect(settings.remoteUrl, settings.remoteKey, revision) {
        ready = false
        val monitor = scope.launch {
            nickname = withContext(Dispatchers.IO) {
                RemoteService.refreshHost(app)
                runCatching { SafeFile.readText(nameFile).trim() }.getOrDefault("")
            }
            val answers = HostAnswerCache()
            while (isActive) {
                val next = withContext(Dispatchers.IO) {
                    runCatching { hostReadings(app, vm.state.value.conversations, answers) }.getOrNull() to HostTrial.snapshot(app)
                }
                readings = next.first
                trial = next.second
                ready = true
                delay(15_000)
            }
        }
        onPauseOrDispose { monitor.cancel() }
    }
    fun action(request: HostAction) {
        if (request == HostAction.RESUME) RemoteService.configureHost(ctx, enabled = true) else confirm = request
    }
    HostHero(nickname.ifBlank { Build.MODEL.orEmpty().ifBlank { "我的主机" } }, host, remote, readings,
        canConnect, ready, onEdit = { editing = true }, onRemote = onRemote,
        onToggle = { action(if (it) HostAction.START else HostAction.EXIT) },
        onPause = { action(if (host.needsResume(remote.link)) HostAction.RESUME else HostAction.PAUSE) })
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 660.dp && LocalDensity.current.fontScale < 1.5f
        val summary: @Composable () -> Unit = {
            HostDevice(readings)
            HostQueue(host, remote, readings, onRemote)
        }
        val tools: @Composable () -> Unit = {
            TrialCard(trial, host.mayObserve(remote.link), ready) { revision++ }
            HostChecks(readings, showChecks, onCheck = {
                showChecks = true
                readings = null
                revision++
            }, onBackground = onBackground)
        }
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) { summary() }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) { tools() }
            }
        } else Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { summary(); tools() }
    }
    if (editing) {
        var draft by remember { mutableStateOf(nickname) }
        var saving by remember { mutableStateOf(false) }
        AlertDialog(onDismissRequest = { editing = false }, title = { Text("主机名称") },
            text = { OutlinedTextField(value = draft, onValueChange = { draft = it.take(32) }, singleLine = true,
                label = { Text("只在本机显示，留空用机型") }, placeholder = { Text(Build.MODEL.orEmpty()) }) },
            confirmButton = { TextButton(busy = saving, onClick = {
                saving = true
                scope.launch {
                    val name = draft.trim()
                    val saved = withContext(Dispatchers.IO) { runCatching { SafeFile.writeText(nameFile, name) }.isSuccess }
                    if (saved) { nickname = name; editing = false }
                    else Toast.makeText(ctx, "名称未能保存，请检查存储", Toast.LENGTH_SHORT).show()
                    saving = false
                }
            }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
    }
    confirm?.let { request ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(request.title + "？") }, text = { Text(when (request) {
            HostAction.START -> "沿用已配对的站点和设备，开启长期远程待命。系统允许时可尝试恢复连接，不重做结果未知的操作。远程消息会经过站点；长期待命可能增加耗电。"
            HostAction.PAUSE -> "断开远程连接，正在处理的任务可能中断。保留主机配置，仅在你手动继续后恢复待命。"
            HostAction.EXIT -> "关闭主机模式和远程连接，取消系统恢复授权。已配对设备仍然保留，可到远程连接中撤销。"
            HostAction.RESUME -> "重新开始远程待命。"
        }) }, confirmButton = { TextButton(onClick = {
            confirm = null
            RemoteService.configureHost(ctx, enabled = request != HostAction.EXIT, paused = request == HostAction.PAUSE)
        }) { Text(request.title) } }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } })
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Block(title: String, icon: ImageVector, content: @Composable () -> Unit) {
    Surface(shape = Radii.l, color = plainCard, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Icon(icon, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            content()
        }
    }
}

@Composable
private fun PairLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.weight(1.25f))
    }
}

@Composable
private fun Metrics(first: String, value: String, second: String, other: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf(first to value, second to other).forEach { (title, amount) ->
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Caption(title)
                Text(amount, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun HostHero(name: String, host: HostRuntime, remote: RemoteActivity, readings: HostReadings?,
                      configured: Boolean, ready: Boolean, onEdit: () -> Unit, onRemote: () -> Unit,
                      onToggle: (Boolean) -> Unit, onPause: () -> Unit) {
    val supported = Build.VERSION.SDK_INT >= 30
    val recent = host.enabled && !host.paused && remote.link == RemoteLink.ONLINE && host.lastSuccessAt != null
    val label = when {
        !ready -> "正在读取"
        !host.enabled -> if (remote.link == RemoteLink.ONLINE) "普通连接中" else "主机未开启"
        host.paused -> "已暂停"
        remote.link == RemoteLink.ONLINE && !recent -> "待核验"
        remote.link == RemoteLink.ONLINE && remote.load.waiting -> "等待确认"
        remote.link == RemoteLink.ONLINE && remote.load.busy -> "工作中"
        remote.link == RemoteLink.ONLINE -> "最近取件成功"
        else -> remote.link.label
    }
    val indicator = when {
        !ready || !host.enabled || host.paused -> Hue.GRAY.color
        recent -> Hue.GREEN.color
        remote.link.needsAttention -> Hue.ORANGE.color
        else -> Hue.SKY.color
    }
    val hues = auroraColors()
    val lift = if (isDarkSurface) 0.25f else 0.12f
    val layer = Brush.linearGradient(listOf(hues.first().copy(alpha = lift), hues[1].copy(alpha = lift * 0.6f), hues.last().copy(alpha = lift)))
    val colors = MaterialTheme.colorScheme
    // 不依赖外层 Scaffold 传入文字色；纯组件在深色下同样可读。
    CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
    Column(Modifier.fillMaxWidth().clip(Radii.l).background(plainCard).background(layer)
        .border(1.dp, glassEdge(), Radii.l).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(40.dp).glass(CircleShape), contentAlignment = Alignment.Center) {
                Icon(AppIcons.Radar, null, modifier = Modifier.size(23.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).background(indicator, CircleShape))
                    Caption(label)
                }
            }
            TextButton(onClick = onEdit, enabled = ready) { Text("改名", color = colors.onPrimaryContainer) }
        }
        if (host.enabled) {
            val connected = host.connectedSinceElapsed?.let { start -> readings?.elapsed?.minus(start) }
            Column(Modifier.fillMaxWidth().glass(Radii.m).padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Metrics("进程已运行", duration(readings?.processMs), "本段连接", if (recent) duration(connected) else "未核验")
                Metrics("最近一次取件", host.lastSuccessAt?.let(::clock) ?: "暂无",
                    "取件往返", host.lastLatencyMs?.let { "$it ms" } ?: "未测")
            }
            Caption(host.reason ?: when {
                host.paused -> "已停止取件，手动继续前不会重连。"
                host.ackSupported -> "站点支持消息签收。取件往返不代表指令送达用时。"
                recent -> "站点未确认支持签收。已下发不等于已执行。"
                else -> "等待站点核验。最近取件不能证明全程在线。"
            })
        } else Caption(host.reason ?: when {
            !supported -> "需要 Android 11 或更新系统。仍可使用普通远程连接。"
            !configured -> "先为这台手机配置 HTTPS 远程站点，再用 iPhone 配对。"
            else -> "专供长期插电与 Wi-Fi 待命。沿用现有连接，不新增远程权限。"
        })
        if (!configured && !host.enabled && supported) Button(onClick = onRemote, modifier = Modifier.fillMaxWidth()) { Text("配置远程连接", color = colors.onPrimary) }
        else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (host.enabled) "主机模式" else "开启主机", Modifier.weight(1f))
                Switch(checked = host.enabled, onCheckedChange = onToggle, modifier = Modifier.semantics { contentDescription = "主机模式" },
                    enabled = ready && (host.enabled || supported))
            }
            if (host.enabled) Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onPause, enabled = ready, modifier = Modifier.weight(1f)) {
                    Text(if (host.needsResume(remote.link)) "继续待命" else "暂停", color = colors.onPrimaryContainer)
                }
                TextButton(onClick = { onToggle(false) }, modifier = Modifier.weight(1f)) { Text("退出主机", color = colors.onPrimaryContainer) }
            }
        }
    }
    }
}

@Composable
internal fun HostDevice(readings: HostReadings?) {
    Block("设备状态", AppIcons.Chip) {
        val r = readings
        if (r == null) { Caption("暂未取得系统读数"); return@Block }
        Metrics("当前网络", r.network, "剩余电量", r.battery?.let { "$it%" } ?: "未知")
        val power = when (r.plugged) { true -> "已插电"; false -> "未插电"; null -> "电源未知" }
        val charging = when (r.charging) { true -> "充电或已满"; false -> "未在充电"; null -> "充电未知" }
        PairLine("供电", "$power · $charging")
        PairLine("电池温度 / 温控", (r.temperature ?: "未知") + " · " + (r.thermal ?: "未知"))
        PairLine("系统可用内存", r.memoryFree ?: "未知")
        PairLine("应用分区可用", r.diskFree ?: "未知")
        if (r.lowSpace) Text("剩余空间不足 1 GiB，建议在离家前清理。", color = MaterialTheme.colorScheme.error)
        Caption("采样于 " + clock(r.now) + " · 仅在此页可见时刷新")
    }
}

@Composable
internal fun HostQueue(host: HostRuntime, remote: RemoteActivity, r: HostReadings?, onRemote: () -> Unit) {
    Block("任务与设备", AppIcons.Work) {
        val current = when { remote.load.waiting -> "等你确认"; remote.load.busy -> "1 项处理中"; else -> "无执行中任务" }
        PairLine("远程任务", current)
        PairLine("本机排队 / 待补发", "${remote.load.queued} / ${remote.unsent}")
        if (host.unresolved < 0) Text("无法核对本机回执。请检查存储和任务结果，暂勿重发。", color = MaterialTheme.colorScheme.error)
        if (host.unresolved >= 256) Text("本机回执已满，暂停接收新任务。请先核对已有任务，不要清除应用数据。", color = MaterialTheme.colorScheme.error)
        else if (host.unresolved > 0) Text("${host.unresolved} 项签收或执行结果待核对。请先确认，不要重复发送。", color = MaterialTheme.colorScheme.error)
        r?.let {
            PairLine("受阻的工作目标", "${it.blocked} 项")
            Caption("今日已在本机同步的远程回答 ${it.today} 条，其中 ${it.errors} 条标为异常。未同步或已清理的记录不计入。")
        }
        if (host.history.isNotEmpty()) {
            Caption("本进程最近状态")
            host.history.take(4).forEach { (at, text) -> Caption(clock(at) + "  " + text) }
        }
        OutlinedButton(onClick = onRemote, modifier = Modifier.fillMaxWidth()) { Text("配对设备与撤销授权") }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrialCard(trial: HostTrialSummary?, allowed: Boolean, ready: Boolean, refresh: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var minutes by rememberSaveable { mutableIntStateOf(480) }
    var busy by remember { mutableStateOf(false) }
    var prompt by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    fun runTrial(start: Boolean) {
        if (busy) return
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (!start) HostTrial.stop(ctx.applicationContext)
                    else RemoteService.host.value.let { host ->
                        host.mayObserve(RemoteService.activity.value.link) &&
                            HostTrial.start(ctx.applicationContext, minutes, host.unresolved.takeIf { it >= 0 })
                    }
                }.getOrDefault(false)
            }
            notice = if (!ok) "未能保存测试状态，请检查主机模式和存储空间。"
                else if (start) "开始记录。现在可以熄屏，结束时再来查看。" else "已结束记录，远程服务未改变。"
            refresh()
            busy = false
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openOutputStream(uri, "wt")?.use { HostTrial.export(ctx.applicationContext, it) } == true }.getOrDefault(false)
            }
            notice = if (ok) "脱敏报告已导出。" else "导出未完成，原记录仍可查看。请检查目标位置和存储空间。"
            busy = false
        }
    }
    Block("观察测试", AppIcons.Chart) {
        if (trial != null) {
            val total = trial.durationMs
            val progress = if (total > 0) (trial.elapsedMs.toFloat() / total).coerceIn(0f, 1f) else 0f
            PairLine(if (trial.running) "正在观察" else "已结束", "${duration(trial.elapsedMs)} / ${duration(total)}")
            Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(glassFill)) {
                Box(Modifier.fillMaxWidth(progress).height(6.dp).background(Brush.horizontalGradient(auroraColors()), CircleShape))
            }
            Metrics("心跳成功 / 尝试", if (trial.attempts > 0) "${trial.successes} / ${trial.attempts}" else "未采样",
                "心跳 P95", trial.p95Ms?.let { "≤ $it ms" } ?: "未测")
            PairLine("最长无成功心跳", duration(trial.maxGapMs))
            PairLine("熄屏估算", duration(trial.screenOffMs))
            PairLine("进程重启", "${trial.restarts} 次")
            if (!trial.saved) Text("部分记录未写入磁盘，建议立即导出。", color = MaterialTheme.colorScheme.error)
            if (trial.lastEvent.isNotBlank()) Caption(trial.lastEvent)
            Caption("未采到的数据不算在线。确认外部可达性还需要独立观察端，手机心跳不能代替。")
            if (trial.running) OutlinedButton(onClick = { runTrial(false) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("提前结束") }
            OutlinedButton(onClick = {
                runCatching { save.launch("Kavi-Host.zip") }.onFailure { notice = "未找到可用的文件保存器。" }
            }, modifier = Modifier.fillMaxWidth(), enabled = !busy) { Text("导出 ZIP") }
        }
        if (trial?.running != true) {
            Caption("随正常待命记录，不额外唤醒或轮询。若系统暂停应用，报告将在下次运行时结算。")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HostTrial.minutes.forEach { choice ->
                    FilterChip(selected = choice == minutes, enabled = !busy,
                        onClick = { minutes = choice },
                        label = { Text(if (choice < 60) "$choice 分钟" else "${choice / 60} 小时") })
                }
            }
            Button(onClick = { prompt = true }, busy = busy,
                modifier = Modifier.fillMaxWidth(), enabled = ready && allowed && !busy,
                whyDisabled = if (!allowed) "先开启主机或继续待命" else null) { Text("开始测试") }
            if (!allowed) Caption("开启主机后可以开始观察。")
        }
        notice?.let { Caption(it) }
    }
    if (prompt) AlertDialog(onDismissRequest = { prompt = false }, title = { Text("开始观察测试？") },
        text = { Text("记录主机心跳、系统读数和中断事件，不含对话与密钥。新测试将替换上次记录，如需保留请先导出 ZIP。") },
        confirmButton = { TextButton(enabled = ready && allowed && !busy, onClick = { prompt = false; runTrial(true) }) {
            Text(if (trial == null) "开始" else "替换并开始")
        } },
        dismissButton = { TextButton(onClick = { prompt = false }) { Text("取消") } })
}

@Composable
private fun HostChecks(r: HostReadings?, expanded: Boolean, onCheck: () -> Unit, onBackground: () -> Unit) {
    val ctx = LocalContext.current
    val vendor = remember { BackgroundRun.vendor() }
    Block("主机诊断", AppIcons.Radar) {
        Caption("核对当前网络、通知和电源限制。仅读取本机配置，不上传数据，也不代替外网探测。")
        Button(onClick = onCheck, modifier = Modifier.fillMaxWidth()) { Text("立即检查") }
        if (expanded && r != null) {
            PairLine("系统验证网络", when (r.validated) { true -> "已验证"; false -> "未就绪"; null -> "未知" })
            PairLine("熄屏策略", r.background + if (r.screenOff) " · 已允许" else " · 已关闭")
            r.reason?.let { Caption("当前限制：$it") }
            HostSetting("远程通知", when {
                r.notices == false -> "应用通知已关闭"
                r.notices == null -> "通知权限未知"
                r.channel == NotificationManager.IMPORTANCE_NONE -> "远程连接频道已关闭"
                r.channel == null -> "应用通知已允许，频道状态未知"
                else -> "应用通知与远程连接频道已开启"
            }) { BackgroundRun.openNotificationSettings(ctx, "remote".takeIf { r.notices == true && r.channel != null }) }
            HostSetting("后台活动", when (r.restricted) {
                true -> "Android 已限制后台活动"
                false -> "Android 未标记受限，不代表厂商已放行"
                null -> "系统未提供限制状态"
            }) { BackgroundRun.openAppDetails(ctx) }
            HostSetting("电池优化", when (r.exempt) {
                true -> "已豁免，仍受休眠及温控影响"
                false -> "未豁免，系统可能限制待命"
                null -> "无法读取豁免状态"
            }) { BackgroundRun.openBatterySettings(ctx) }
        }
        OutlinedButton(onClick = onBackground, modifier = Modifier.fillMaxWidth()) { Text("后台运行与续航") }
    }
    Block(if (vendor == BackgroundRun.Vendor.HONOR) "荣耀配置助手" else "${vendor.label}的后台设置", AppIcons.Phone) {
        Caption("以下设置需手动核对。系统版本不同，名称和入口可能不同。")
        HostSetting("应用启动管理", if (vendor == BackgroundRun.Vendor.HONOR)
            "设置 → 应用 → 应用启动管理。仅对 Kavi 关闭自动管理，核对自启动、关联启动和后台活动。"
            else vendor.steps) {
            if (!BackgroundRun.openVendorPage(ctx)) Toast.makeText(ctx, "请在系统设置中搜索「启动管理」或「后台」", Toast.LENGTH_LONG).show()
        }
        if (vendor == BackgroundRun.Vendor.HONOR) {
            Caption("在设置中搜索「电池优化」，如需豁免，选择所有应用 → Kavi → 不允许优化。到通知和状态栏中检查 Kavi 的「远程连接」，锁屏隐藏内容。")
            Caption("搜索「休眠时始终保持网络连接」，确认已打开。移动数据仍受 Kavi 的计费网络开关限制。")
            HostSetting("充电保护", "设置 → 电池 → 更多电池设置或电池健康。保留智能充电和智能峰值容量（如有）。插电时暂停充电不一定是故障。") {
                runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    .onFailure { BackgroundRun.openAppDetails(ctx) }
            }
        }
        Caption("重启后首次解锁、主动强停或系统禁止恢复时，可能需要在这台手机上重新开启。出门前请用外网实测。")
    }
}

@Composable
private fun HostSetting(title: String, detail: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) { Text(title); Caption(detail) }
        TextButton(onClick = onClick) { Text("设置") }
    }
}
