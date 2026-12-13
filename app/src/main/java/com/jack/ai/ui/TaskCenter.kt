package com.jack.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.jack.ai.UiState
import com.jack.ai.data.integrations.RemoteActivity
import com.jack.ai.data.integrations.RemoteLink
import com.jack.ai.data.integrations.RemoteModes

/** 通知只导航，不启动任务；等主界面（及其解锁页）准备好再消费。 */
internal object TaskCenterEntry {
    val open = kotlinx.coroutines.flow.MutableStateFlow(false)
}

/** 首页或侧栏的一枚玻璃胶囊。首页没有后台工作时不占位置。 */
@Composable
internal fun TaskPill(tasks: TaskOverview, compact: Boolean, onOpen: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    val haptics = rememberHaptics()
    val colors = MaterialTheme.colorScheme
    val count = tasks.count
    Row(
        Modifier.widthIn(max = if (compact) 174.dp else 420.dp).heightIn(min = 48.dp)
            .pressScale(press, if (richFx()) 0.97f else 1f).glass(CircleShape)
            .clickable(interactionSource = press, indication = androidx.compose.foundation.LocalIndication.current,
                role = Role.Button, onClickLabel = "打开任务中心") { haptics.tick(); onOpen() }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tasks.remoteFailed || tasks.remote.unsent > 0) Icon(AppIcons.Cloud, null, Modifier.size(18.dp), tint = Hue.ORANGE.color)
        else if (count > 0) BreathingStar(size = 20.dp, color = if (tasks.waiting > 0 || tasks.remote.load.waiting) Hue.ORANGE.color else Hue.BLUE.color)
        else Icon(AppIcons.Radar, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        Text(if (!compact) tasks.summary else if (count == 0) "任务中心" else "任务中心 · $count",
            Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
            maxLines = if (compact) 1 else 2, overflow = TextOverflow.Ellipsis)
        if (!compact) Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskSheet(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, shape = Radii.sheetTop,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = MaterialTheme.colorScheme.background, content = content)
}

@Composable
internal fun TaskCenter(state: UiState, tasks: TaskOverview, onOpen: (String) -> Boolean, onDismiss: () -> Unit,
                        onRemote: () -> Unit, onDownloads: () -> Unit, onReview: () -> Unit, onRoutines: () -> Unit,
                        latest: () -> UiState = { state }) {
    var today by remember { mutableStateOf(false) }
    TaskSheet(onDismiss) {
        if (today) DailyRecapPage(state, latest, onOpen, onReview, onRoutines, onDismiss, onBack = { today = false })
        else TaskList(tasks, state.otherTasks(tasks), state.currentId, { onOpen(it) }, onDismiss, onRemote, onDownloads) { today = true }
    }
}

@Composable
internal fun TaskList(tasks: TaskOverview, others: List<ConversationTask>, currentId: String?,
                      onOpen: (String) -> Unit, onDismiss: () -> Unit,
                      onRemote: () -> Unit = {}, onDownloads: () -> Unit = {}, onToday: () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val canPause by com.jack.ai.WorkService.pausableIds.collectAsStateWithLifecycle()
    val willPause by com.jack.ai.WorkService.pauseRequestedIds.collectAsStateWithLifecycle()
    val recent = others.filter { it.phase == TaskPhase.RECENT }
    val attention = others.filterNot { it.phase == TaskPhase.RECENT }
    Column(Modifier.fillMaxWidth().padding(horizontal = listGutter)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("任务中心", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = onToday) { Text("今日回顾") }
            IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "关闭任务中心") }
        }
        Text(tasks.summary.ifEmpty { "当前没有进行中的任务" },
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        LazyColumn(contentPadding = PaddingValues(top = 16.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val remoteFirst = tasks.remoteFailed || tasks.remote.load.waiting || tasks.remote.unsent > 0
            if (remoteFirst) item { RemoteRow(tasks.remote, onRemote) }
            items(tasks.active, key = { it.id }) { row ->
                Column {
                    TaskRow(row, row.id == currentId, onOpen)
                    // 隐私对话只有先回到本对话、经过现有应用锁流程，才显示就地控制。
                    if (!row.privateProject || row.id == currentId) {
                        when {
                            row.id in tasks.manuallyPaused -> TextButton(
                                onClick = { com.jack.ai.WorkService.resume(ctx, row.id) }, modifier = Modifier.align(Alignment.End),
                            ) { Text("继续任务") }
                            row.id in willPause -> Text("当前步骤结束后暂停", Modifier.align(Alignment.End).padding(8.dp),
                                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            row.id in canPause -> TextButton(
                                onClick = { com.jack.ai.WorkService.pause(ctx, row.id) }, modifier = Modifier.align(Alignment.End),
                            ) { Text("暂停任务") }
                            else -> Unit
                        }
                    }
                }
            }
            if (tasks.downloads.visible) item { DownloadsRow(tasks.downloads, onDownloads) }
            if (!remoteFirst && tasks.remote.link != RemoteLink.OFF) item { RemoteRow(tasks.remote, onRemote) }
            if (attention.isNotEmpty()) {
                item { TaskSectionTitle("暂停和待处理") }
                items(attention, key = { it.id }) { row -> TaskRow(row, row.id == currentId, onOpen) }
            }
            if (recent.isNotEmpty()) {
                item { TaskSectionTitle("最近的 Work") }
                items(recent, key = { it.id }) { row -> TaskRow(row, row.id == currentId, onOpen) }
            }
            if (tasks.active.isEmpty() && others.isEmpty() && !tasks.downloads.visible && tasks.remote.link == RemoteLink.OFF) item {
                Row(Modifier.fillMaxWidth().clip(Radii.l).background(raisedColor).padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(AppIcons.Work, null, Modifier.size(24.dp), tint = colors.primary)
                    Text("在新对话里选择 Work，交给 Kavi 一项任务。离开对话后，可以从这里回去查看进度和文件。",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun TaskSectionTitle(title: String) {
    ListGroupHeading(title, Modifier.padding(top = 12.dp, start = 4.dp))
}

@Composable
private fun TaskRow(task: ConversationTask, current: Boolean, onOpen: (String) -> Unit) {
    val hue = when (task.phase) {
        TaskPhase.CONFIRM, TaskPhase.BLOCKED -> Hue.ORANGE
        TaskPhase.PAUSED, TaskPhase.RECENT -> Hue.GRAY
        TaskPhase.RUNNING -> Hue.BLUE
        TaskPhase.QUEUED -> Hue.VIOLET
    }
    val icon = if (task.privateProject) AppIcons.Lock else if (task.mode == "Work") AppIcons.Work else AppIcons.Chat
    val label = when (task.phase) {
        TaskPhase.RECENT -> remember(task.updatedAt) {
            java.text.SimpleDateFormat("M 月 d 日 HH:mm", java.util.Locale.CHINA).format(java.util.Date(task.updatedAt))
        }
        TaskPhase.QUEUED -> "${task.queued} 条消息排队"
        else -> task.phase.label + if (task.queued > 0) " · ${task.queued} 条排队" else ""
    }
    TaskCard(icon, hue, "${task.mode} · $label" + if (current) " · 当前" else "", task.title, task.detail, "返回对话") {
        onOpen(task.id)
    }
}

@Composable
private fun RemoteRow(remote: RemoteActivity, onOpen: () -> Unit) {
    val load = remote.load
    val failed = remote.link == RemoteLink.FAILED
    val phase = when {
        failed -> if (remote.lastSync > 0) "连接中断" else "未连上"
        remote.link == RemoteLink.PAUSED -> "取件暂停"
        remote.link == RemoteLink.CONNECTING -> "连接中"
        load.waiting -> "等待确认"
        load.busy -> "回答中"
        load.queued > 0 -> "排队中"
        remote.unsent > 0 -> "待补发"
        else -> "在线"
    }
    val mode = when (load.mode) {
        RemoteModes.CHAT -> "Chat · "
        RemoteModes.WORK -> "Work · "
        else -> ""
    }
    val detail = buildList {
        if (failed && remote.lastSync > 0) add("上次同步 " + stampWhen(remote.lastSync))
        if (load.waiting) add("请在发起任务的设备上确认")
        if (remote.unsent > 0) add("${remote.unsent} 条回答未送达，将自动补发")
        if (load.queued > 0) add("${load.queued} 条消息排队")
        if (failed) add("查看连接设置")
    }.joinToString(" · ")
    TaskCard(AppIcons.Cloud, if (failed || load.waiting || remote.unsent > 0) Hue.ORANGE else Hue.BLUE, "$mode$phase",
        "远程连接", detail, "查看远程连接", onOpen)
}

@Composable
private fun DownloadsRow(downloads: DownloadCounts, onOpen: () -> Unit) {
    val detail = buildList {
        if (downloads.running > 0) add("${downloads.running} 项下载中")
        if (downloads.queued > 0) add("${downloads.queued} 项排队")
        if (downloads.paused > 0) add("${downloads.paused} 项暂停")
        if (downloads.failed > 0) add("${downloads.failed} 项失败")
    }.joinToString(" · ")
    TaskCard(AppIcons.Download, if (downloads.failed > 0) Hue.ORANGE else Hue.VIOLET,
        "浏览器", "下载管理", detail, "查看下载", onOpen)
}

@Composable
internal fun TaskCard(icon: androidx.compose.ui.graphics.vector.ImageVector, hue: Hue, label: String, title: String,
                     detail: String, action: String, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(Radii.l).background(raisedColor)
        .clickable(role = Role.Button, onClickLabel = action, onClick = onOpen)
        .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ListGlyph(icon, hue.color, hue.wash)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label,
                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint = colors.outline)
    }
}
