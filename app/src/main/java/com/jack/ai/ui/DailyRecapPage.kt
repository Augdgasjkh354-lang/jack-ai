package com.jack.ai.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jack.ai.UiState
import com.jack.ai.data.RunLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DailyRecapPage(
    state: UiState, onOpen: (String) -> Unit, onReview: () -> Unit, onRoutines: () -> Unit,
    onDismiss: () -> Unit, onBack: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current.applicationContext
    var refresh by remember { mutableIntStateOf(0) }
    // 对话被删除、移入隐私项目时立即撤下旧内容。流式回答期间不用每个字都遍历历史消息。
    val recap by key(state.projects, state.routines, state.conversations.associate { it.id to it.projectId }) {
        produceState<DailyRecap?>(null, refresh, state.cards, state.streamingIds) {
            value = withContext(Dispatchers.IO) { state.dailyRecap(RunLog.all(ctx)) }
        }
    }
    DailyRecapBody(recap, onOpen, onReview, onRoutines, { refresh++ }, onDismiss, onBack)
}

@Composable
internal fun DailyRecapBody(
    recap: DailyRecap?, onOpen: (String) -> Unit, onReview: () -> Unit, onRoutines: () -> Unit,
    onRefresh: () -> Unit, onDismiss: () -> Unit, onBack: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val clock = remember(recap?.at) { SimpleDateFormat("HH:mm", Locale.CHINA) }
    fun time(at: Long) = clock.format(Date(at))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回任务中心") }
            Text("今日回顾", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            IconButton(onClick = onRefresh, enabled = recap != null) { Icon(Icons.Default.Refresh, "刷新今日回顾") }
            IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "关闭今日回顾") }
        }
        if (recap == null) {
            Text("正在汇总本机记录…", Modifier.padding(vertical = 32.dp), color = colors.onSurfaceVariant)
            return@Column
        }
        val date = remember(recap.at) { SimpleDateFormat("M 月 d 日", Locale.CHINA).format(Date(recap.at)) }
        Text("$date · 截至 ${time(recap.at)} · 仅在本机汇总", style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
        LazyColumn(contentPadding = PaddingValues(top = 16.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Row(Modifier.fillMaxWidth().clip(Radii.l).background(Brush.horizontalGradient(listOf(Hue.BLUE.wash, Hue.VIOLET.wash)))
                    .padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Metric(recap.chats.sumOf { it.replies }, "回答")
                    Metric(recap.fileCount, "文件")
                    Metric(recap.due, "待复习", onReview)
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("接下来的安排", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = onRoutines) { Text("提醒和任务"); Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp)) }
                }
                if (recap.upcoming.isEmpty()) Text("今天没有更多定时安排", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            items(recap.upcoming) { event ->
                EventRow(time(event.at), event, onRoutines)
            }
            if (recap.chats.isNotEmpty()) {
                item { TaskSectionTitle("今天的对话 · ${recap.chats.size}") }
                items(recap.chats, key = { it.id }) { chat ->
                    val (icon, hue) = when (chat.mode) {
                        "Work" -> AppIcons.Work to Hue.VIOLET
                        "远程" -> AppIcons.Cloud to Hue.SKY
                        else -> AppIcons.Chat to Hue.BLUE
                    }
                    val detail = "${chat.replies} 条回答" + if (chat.files > 0) " · ${chat.files} 份文件" else ""
                    TaskCard(icon, hue, "${time(chat.at)} · ${chat.mode}", chat.title, detail, "回到对话") { onOpen(chat.id) }
                }
            } else item {
                Text("今天还没有可回顾的对话。收到回答后，点右上角刷新就能在这里找到它。", Modifier.padding(vertical = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (recap.runs.isNotEmpty()) {
                item { TaskSectionTitle("今日执行 · 每项最近一次") }
                items(recap.runs) { event ->
                    EventRow(time(event.at), event) { event.chatId?.let(onOpen) ?: onRoutines() }
                }
            }
            item {
                Text("不含隐私项目对话。文件按回答中的附件去重。旧安排未记录来源，只显示时间、类型和执行状态。",
                    Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun RowScope.Metric(value: Int, label: String, action: (() -> Unit)? = null) {
    Column(Modifier.weight(1f).clip(Radii.m)
        .then(if (action == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "打开复习卡片", onClick = action))
        .padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value.toString(), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
        Row(verticalAlignment = Alignment.CenterVertically) {
            val tint = if (action == null) MaterialTheme.colorScheme.onSurfaceVariant else Hue.VIOLET.color
            Text(label, style = MaterialTheme.typography.labelLarge, color = tint)
            if (action != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp), tint = tint)
        }
    }
}

@Composable
private fun EventRow(time: String, event: DailyRecap.Event, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clip(Radii.m).background(raisedColor).clickable(role = Role.Button, onClick = onOpen)
        .padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(time, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Column(Modifier.weight(1f)) {
            Text(event.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (event.title != event.status) Text(event.status, style = MaterialTheme.typography.bodySmall,
                color = if (event.problem) Hue.ORANGE.color else colors.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.outline)
    }
}
