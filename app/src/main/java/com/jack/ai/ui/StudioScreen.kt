package com.jack.ai.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jack.ai.data.AppStudio
import com.jack.ai.data.MiniApps
import com.jack.ai.tools.checkDraft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private class StudioChange(val title: String, val detail: String, val action: String, val apply: () -> String)

@Composable
internal fun StudioScreen(studio: AppStudio, onBack: () -> Unit, develop: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var trial by remember { mutableStateOf<Pair<String, File>?>(null) }
    var tested by remember { mutableStateOf("") }
    var files by remember { mutableStateOf(emptyList<String>()) }
    var versions by remember { mutableStateOf(emptyList<Long>()) }
    var current by remember { mutableLongStateOf(0L) }
    var report by remember { mutableStateOf("") }
    var path by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<StudioChange?>(null) }
    var points by remember { mutableStateOf(emptyList<AppStudio.SavePoint>()) }
    var hasSave by remember { mutableStateOf(false) }
    fun perform(action: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                status = withContext(Dispatchers.IO) { action() }
                withContext(Dispatchers.IO) {
                    current = studio.current
                    versions = studio.versions()
                    points = studio.savePoints()
                    hasSave = MiniApps.data(studio.entry).isFile
                    files = studio.files(prepareDraft = false)
                    report = studio.log
                    if (!studio.ready || studio.revision != tested) tested = ""
                    StudioTrial.clearIfChanged(studio)
                }
            } catch (e: Exception) {
                status = e.message ?: "操作失败"
            } finally { busy = false }
        }
    }
    LaunchedEffect(studio) { perform { "" } }
    fun back() { if (editing) editing = false else onBack() }
    androidx.activity.compose.BackHandler { if (!busy) back() }
    fun label(id: Long) = if (id == 0L) "初始版本" else SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(id))
    fun switchTo(id: Long?) {
        val action = if (id == null) "采用新版" else "恢复版本"
        val title = if (id == null) "采用试用过的版本？" else "恢复到${label(id)}？"
        val token = tested
        confirm = StudioChange(title, "将替换当前草稿。切换前会保留一份已有存档，新打开的程序仍使用最新进度和账本记录。", action) {
            if (id == null) studio.publish(token) else studio.switch(id)
            "已切换版本"
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(16.dp)) {
        Row {
            TextButton(onClick = { back() }, enabled = !busy) { Text(if (editing) "取消" else "‹ 应用库") }
            Text("应用工作室", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(8.dp))
        }
        if (busy) Text("处理中…")
        else if (status.isNotBlank()) Text(status, color = MaterialTheme.colorScheme.primary)
        if (editing) {
            OutlinedTextField(path, { path = it }, label = { Text("相对路径") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(code, { code = it }, modifier = Modifier.weight(1f).fillMaxWidth(), textStyle = MaterialTheme.typography.bodySmall)
            Button(onClick = { perform { studio.edit(path, code); editing = false; "草稿已保存" } }, enabled = !busy) { Text("保存草稿") }
        } else {
            LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text(MiniApps.title(studio.entry), style = MaterialTheme.typography.headlineSmall) }
                item { Text("正在使用 · ${label(current)}") }
                item { Text("修改只写入草稿。检查和试用从空数据开始。先点「让 Kavi 改」建立开发对话，试用时可选择截图给 AI。", style = MaterialTheme.typography.bodyMedium) }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(onClick = develop, enabled = !busy) { Text("让 Kavi 改") }
                        OutlinedButton(onClick = { perform { studio.checkDraft(ctx); "检查已完成" } }, enabled = !busy) { Text("运行检查") }
                    }
                }
                if (StudioTrial.pendingFor(studio)) item {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Text("试用截图已授权一次。5 分钟内点「让 Kavi 改」，请它查看试用截图。", Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { StudioTrial.revoke(studio) }) { Text("撤销") }
                    }
                }
                item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp)) {
                            Text("检查日志", style = MaterialTheme.typography.titleMedium)
                            Text(report, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item {
                    Row {
                        TextButton(onClick = { perform {
                            val sample = studio.preview(ctx)
                            if (!studio.ready || sample.first != studio.revision) {
                                sample.second.parentFile!!.parentFile!!.deleteRecursively()
                                error("请先通过运行检查")
                            }
                            StudioTrial.open(ctx, studio, sample.first, sample.second)
                            trial = sample
                            ""
                        } }, enabled = !busy) { Text("试用草稿") }
                        Button(onClick = { switchTo(null) }, enabled = !busy && tested.isNotEmpty()) { Text("采用新版") }
                        TextButton(onClick = {
                            confirm = StudioChange("放弃全部草稿修改？", "将从当前正式版本重新创建草稿，存档和账本记录保持不变。", "重置草稿") {
                                studio.discard()
                                "草稿已重置"
                            }
                        }, enabled = !busy) { Text("重置草稿") }
                    }
                }
                item { Text("历史版本", style = MaterialTheme.typography.titleMedium) }
                items(versions.filterNot { it == current }, key = { it }) { id ->
                    TextButton(onClick = { switchTo(id) }, enabled = !busy) { Text("恢复 · ${label(id)}") }
                }
                if (versions.size == 1 && current == 0L) item { Text("首次采用后可恢复初始版本。") }
                if (hasSave || points.isNotEmpty()) item {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                Text("存档保护", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                if (hasSave) TextButton(onClick = { perform {
                                    studio.keepSave()
                                    "已保留当前进度"
                                } }, enabled = !busy) { Text("保留当前进度") }
                            }
                            Text("最多保留 3 份存档，包含全部游戏档位。恢复存档不影响程序版本、草稿或账本记录。",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            for (point in points) {
                                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(label(point.at), style = MaterialTheme.typography.bodyMedium)
                                        Text(if (point.version == current) "当前版本" else "来自${label(point.version)}",
                                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    TextButton(enabled = !busy, onClick = {
                                        confirm = StudioChange("找回这份存档？",
                                            "将用${label(point.at)} 的存档替换全部档位。恢复前会先保留现有进度。", "恢复存档") {
                                            studio.restoreSave(point)
                                            "存档已恢复，下次打开应用时生效"
                                        }
                                    }) { Text("找回") }
                                }
                            }
                        }
                    }
                }
                item { Text("草稿源码 · ${files.size} 个文件", style = MaterialTheme.typography.titleMedium) }
                item { TextButton(onClick = { path = ""; code = ""; editing = true }, enabled = !busy) { Text("＋ 新建文件") } }
                items(files, key = { it }) { name ->
                    TextButton(onClick = { perform {
                        val content = studio.read(name)
                        require(content.length < 16000) { "大文件请通过开发对话分段修改" }
                        path = name
                        code = content
                        editing = true
                        ""
                    } }, enabled = !busy) { Text(name) }
                }
            }
        }
    }
    trial?.let { (token, file) ->
        AppViewerResult(file) { ok ->
            StudioTrial.close(file)
            tested = if (ok) token else ""
            status = if (ok) "试用结束，满意后可采用新版" else "试用未完成或出现错误，请重新检查"
            trial = null
        }
    }
    confirm?.let { change ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(change.title) },
            text = { Text(change.detail) },
            confirmButton = { TextButton(onClick = {
                confirm = null
                perform { change.apply() }
            }) { Text(change.action) } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
}
