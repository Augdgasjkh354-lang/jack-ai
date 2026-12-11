package com.jack.ai.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

@Composable
internal fun StudioScreen(studio: AppStudio, onBack: () -> Unit, develop: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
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
    var confirm by remember { mutableStateOf<Long?>(null) }
    fun perform(action: suspend () -> String) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                status = withContext(Dispatchers.IO) { action() }
                files = withContext(Dispatchers.IO) { studio.files() }
                current = studio.current
                versions = studio.versions()
                report = studio.log
                if (!studio.ready || studio.revision != tested) tested = ""
            } catch (e: Exception) {
                status = e.message ?: "操作失败"
            } finally { busy = false }
        }
    }
    LaunchedEffect(studio) { perform { "" } }
    fun back() { if (editing) editing = false else onBack() }
    androidx.activity.compose.BackHandler { if (!busy) back() }
    fun label(id: Long) = if (id == 0L) "初始版本" else SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(id))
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
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(MiniApps.title(studio.entry), style = MaterialTheme.typography.headlineSmall)
                Text("正在使用 · ${label(current)}")
                Text("修改只写入草稿。检查和试用从空数据开始，不会调用真实模型。", style = MaterialTheme.typography.bodyMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = develop, enabled = !busy) { Text("让 Kavi 改") }
                    OutlinedButton(onClick = { perform { studio.checkDraft(ctx); "检查已完成" } }, enabled = !busy) { Text("运行检查") }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp)) {
                        Text("检查日志", style = MaterialTheme.typography.titleMedium)
                        Text(report, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row {
                    TextButton(onClick = { perform {
                        val sample = studio.preview(ctx)
                        if (!studio.ready) {
                            sample.second.parentFile!!.parentFile!!.deleteRecursively()
                            error("请先通过运行检查")
                        }
                        trial = sample
                        ""
                    } }, enabled = !busy) { Text("试用草稿") }
                    Button(onClick = { confirm = -1L }, enabled = !busy && tested.isNotEmpty()) { Text("采用新版") }
                    TextButton(onClick = { confirm = -2L }, enabled = !busy) { Text("重置草稿") }
                }
                Text("历史版本", style = MaterialTheme.typography.titleMedium)
                versions.forEach { id ->
                    if (id != current) TextButton(onClick = { confirm = id }, enabled = !busy) { Text("恢复 · ${label(id)}") }
                }
                if (versions.size <= 1) Text("首次采用后可恢复初始版本。")
                Text("草稿源码 · ${files.size} 个文件", style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { path = ""; code = ""; editing = true }, enabled = !busy) { Text("＋ 新建文件") }
                files.forEach { name ->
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
            tested = if (ok) token else ""
            status = if (ok) "试用结束，满意后可采用新版" else "试用未完成或出现错误，请重新检查"
            trial = null
        }
    }
    confirm?.let { id ->
        val title = when (id) { -1L -> "采用试用过的版本？"; -2L -> "放弃全部草稿修改？"; else -> "恢复${label(id)}？" }
        ConfirmDeleteDialog(title, "当前草稿将被替换。版本切换保留现有存档和记录，不会恢复过去的数据。请确认新版兼容原数据。",
            onDismiss = { confirm = null }) {
            confirm = null
            perform {
                when (id) {
                    -1L -> studio.publish(tested)
                    -2L -> studio.discard()
                    else -> studio.switch(id)
                }
                "已完成"
            }
        }
    }
}
