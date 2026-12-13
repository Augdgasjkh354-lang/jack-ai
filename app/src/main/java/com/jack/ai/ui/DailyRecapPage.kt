package com.jack.ai.ui

import android.widget.Toast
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
import com.jack.ai.data.FileLibrary
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.RunLog
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun DailyRecapPage(
    state: UiState, latest: () -> UiState, onOpen: (String) -> Boolean, onReview: () -> Unit, onRoutines: () -> Unit,
    onDismiss: () -> Unit, onBack: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current.applicationContext
    var refresh by remember { mutableIntStateOf(0) }
    var showFiles by remember { mutableStateOf(false) }
    // 对话被删除、移入隐私项目时立即撤下旧内容。流式回答期间不用每个字都遍历历史消息。
    val recap by key(state.projects, state.routines, state.conversations.associate { it.id to it.projectId }) {
        produceState<DailyRecap?>(null, refresh, state.cards, state.streamingIds) {
            value = withContext(Dispatchers.IO) { state.dailyRecap(RunLog.all(ctx)) }
        }
    }
    val today = recap
    if (showFiles && today != null) {
        RecapFiles(today, latest, onOpen, refresh, { refresh++ }, onDismiss) { showFiles = false }
    } else {
        DailyRecapBody(today, { onOpen(it) }, onReview, onRoutines, { refresh++ }, onDismiss, onBack, { showFiles = true })
    }
}

@Composable
internal fun DailyRecapBody(
    recap: DailyRecap?, onOpen: (String) -> Unit, onReview: () -> Unit, onRoutines: () -> Unit,
    onRefresh: () -> Unit, onDismiss: () -> Unit, onBack: (() -> Unit)?, onFiles: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val clock = remember(recap?.at) { SimpleDateFormat("HH:mm", Locale.CHINA) }
    fun time(at: Long) = clock.format(Date(at))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        RecapHeader("今日回顾", "返回任务中心", onBack, onRefresh.takeIf { recap != null }, onDismiss)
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
                    Metric(recap.fileCount, "文件", onFiles.takeIf { recap.files.isNotEmpty() })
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
private fun RecapHeader(title: String, backLabel: String, back: (() -> Unit)?, refresh: (() -> Unit)?, close: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(onClick = back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, backLabel) }
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        IconButton(onClick = { refresh?.invoke() }, enabled = refresh != null) { Icon(Icons.Default.Refresh, "刷新$title") }
        IconButton(onClick = close) { Icon(Icons.Default.Close, "关闭$title") }
    }
}

/** 只在用户展开文件时检查原件。不把文件名写入回顾、导航状态或搜索历史。 */
@Composable
private fun RecapFiles(recap: DailyRecap, latest: () -> UiState, onOpen: (String) -> Boolean,
                       refresh: Int, onRefresh: () -> Unit, onDismiss: () -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val open = rememberFileOpener()
    var query by remember { mutableStateOf("") }
    val clock = remember(recap.at) { SimpleDateFormat("HH:mm", Locale.CHINA) }
    val titles = remember(recap.chats) { recap.chats.associate { it.id to it.title } }
    val files by produceState<List<Pair<DailyRecap.Source, GeneratedFile>>?>(null, recap.files, refresh) {
        val state = latest()
        value = withContext(Dispatchers.IO) {
            recap.files.mapNotNull { ref ->
                val f = ref.resolve(state) ?: return@mapNotNull null
                if (File(f.path).isFile) ref to f else null
            }
        }
    }
    fun visit(ref: DailyRecap.Source, file: GeneratedFile, source: Boolean) {
        if (ref.resolve(latest()) != file || !File(file.path).isFile) {
            Toast.makeText(ctx, "文件或来源已变动，正在刷新", Toast.LENGTH_SHORT).show()
            onRefresh()
        } else if (!source) {
            open(file)
        } else if (onOpen(ref.chatId)) {
            ChatJump.target = ref.chatId to ref.messageId
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        val all = files
        RecapHeader("今日文件", "返回今日回顾", onBack, onRefresh.takeIf { all != null }, onDismiss)
        if (all == null) {
            Text("正在核对文件…", Modifier.padding(vertical = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@Column
        }
        if (all.isNotEmpty()) SearchField(query, { query = it }, Modifier.padding(vertical = 8.dp), placeholder = "搜文件名或对话")
        val q = query.trim()
        val shown = remember(all, titles, q) {
            if (q.isEmpty()) all else all.filter { (ref, file) ->
                file.name.contains(q, true) || titles[ref.chatId].orEmpty().contains(q, true)
            }
        }
        LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(shown, key = { it.first.fileId }) { (ref, file) ->
                val kind = FileLibrary.kindOf(file.name)
                val (icon, hue) = when (kind) {
                    FileLibrary.Kind.SHEET -> AppIcons.Chart to Hue.GREEN
                    FileLibrary.Kind.CODE -> AppIcons.Code to Hue.VIOLET
                    FileLibrary.Kind.IMAGE -> AppIcons.Image to Hue.ORANGE
                    FileLibrary.Kind.MEDIA -> AppIcons.Speaker to Hue.SKY
                    else -> AppIcons.File to Hue.BLUE
                }
                val info = listOfNotNull(kind.label, file.size.takeIf { it > 0 }?.let(::formatSize), clock.format(Date(ref.at)))
                Column(Modifier.fillMaxWidth().clip(Radii.l).background(raisedColor)) {
                    TaskCard(icon, hue, info.joinToString(" · "), file.name, "", "打开文件") { visit(ref, file, source = false) }
                    val colors = MaterialTheme.colorScheme
                    Spacer(Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(1.dp).background(colors.outlineVariant.copy(alpha = 0.5f)))
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClickLabel = "回到${file.name}的原回答") {
                        visit(ref, file, source = true)
                    }.heightIn(min = 48.dp).padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(titles[ref.chatId].orEmpty(), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        Text("原回答", Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge, color = colors.primary)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp), tint = colors.primary)
                    }
                }
            }
            if (shown.isEmpty()) item {
                Text(if (all.isEmpty()) "今天还没有可打开的文件" else "没有匹配的文件或对话", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (all.size < recap.fileCount) item {
                Text("${recap.fileCount - all.size} 份文件已移除或暂时无法访问", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun RowScope.Metric(value: Int, label: String, action: (() -> Unit)? = null) {
    Column(Modifier.weight(1f).clip(Radii.m)
        .then(if (action == null) Modifier else Modifier.clickable(role = Role.Button, onClickLabel = "查看$label", onClick = action))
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
