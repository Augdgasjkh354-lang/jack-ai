package com.jack.ai.ui

import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.jack.ai.UiState
import com.jack.ai.data.Workspace
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import com.jack.ai.data.MiniApps
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class LibraryItem(val file: File, val title: String, val game: Boolean, val opened: Long)

/** 最近打开的排在前面，区分工作区原件与独立副本。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(state: UiState, onBack: () -> Unit, onOpenChat: (String) -> Unit = {}, onTogglePage: (File) -> Unit = {}, onDevelop: (com.jack.ai.data.AppStudio) -> Unit = {}) {
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var studio by remember { mutableStateOf<com.jack.ai.data.AppStudio?>(null) }
    studio?.let { session ->
        StudioScreen(session, { studio = null; refresh++ }) { onDevelop(session) }
        return
    }
    val library by produceState(emptyList<LibraryItem>(), refresh) {
        val previous = value.map { it.file }
        value = withContext(Dispatchers.IO) {
            MiniApps.list(ctx).keepToolOrder(previous).map { f ->
                LibraryItem(f, MiniApps.title(f), runCatching { MiniApps.game(f) }.getOrDefault(false), MiniApps.recent(f).lastModified())
            }
        }
    }
    val apps = remember(library) { library.map { it.file } }
    val details = remember(library) { library.associateBy { it.file } }
    var open by remember { mutableStateOf<AppLaunch?>(null) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun install(develop: Boolean = false, make: () -> File) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { make() } }
                .onSuccess { refresh++; if (develop) studio = com.jack.ai.data.AppStudio(it) else open = AppLaunch(it) }
                .onFailure { android.widget.Toast.makeText(ctx, "保存失败：" + it.message, android.widget.Toast.LENGTH_LONG).show() }
            busy = false
        }
    }
    var creating by remember { mutableStateOf(false) }
    if (creating) {
        var name by remember { mutableStateOf("") }
        androidx.compose.material3.AlertDialog(onDismissRequest = { creating = false },
            title = { Text("新建多文件应用") },
            text = { androidx.compose.material3.OutlinedTextField(name, { name = it.take(50) }, label = { Text("应用名") }, singleLine = true) },
            confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = {
                creating = false
                install(true) { MiniApps.start(ctx, name.trim()) }
            }) { Text("进入工作室") } },
            dismissButton = { TextButton(onClick = { creating = false }) { Text("取消") } })
    }
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) {
        uri -> if (uri != null) install { MiniApps.importZip(ctx, uri) }
    }
    var filter by remember { mutableIntStateOf(0) }
    var deleting by remember { mutableStateOf<File?>(null) }
    // 做得多了一页翻不完：和下载页一样，多于 8 个出搜索框（按名字和来自哪个对话搜）
    var query by remember { mutableStateOf("") }
    /** 文件夹名是对话编号，或者 p_项目编号。 */
    fun from(f: File): String {
        if (MiniApps.installed(ctx, f)) return "独立应用"
        val key = f.parentFile?.name.orEmpty()
        return if (key.startsWith("p_")) state.project(key.removePrefix("p_"))?.let { "项目「${it.name}」" } ?: ""
        else state.conversations.firstOrNull { it.id == key }?.let { "「${it.title}」" } ?: ""
    }
    // 和设置、提醒这些页一样用大标题，往上滑收成小标题
    val bigBar = androidx.compose.material3.TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(bigBar.nestedScrollConnection),
        topBar = {
            androidx.compose.material3.LargeTopAppBar(
                scrollBehavior = bigBar,
                title = { Text("应用库") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("点应用旁的 ⋮ 保存独立副本，删除原对话后仍可使用。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row {
                        Button(onClick = { creating = true }, enabled = !busy) { Text("新建应用") }
                        TextButton(onClick = { install { MiniApps.ledger(ctx) } }, enabled = !busy) { Text("新建账本") }
                        TextButton(onClick = { picker.launch(arrayOf("application/zip", "application/x-zip-compressed")) }, enabled = !busy) { Text("导入 ZIP") }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("全部", "独立应用", "游戏").forEachIndexed { index, label ->
                            androidx.compose.material3.FilterChip(selected = filter == index, onClick = { filter = index }, label = { Text(label) })
                        }
                    }
                }
            }
            if (apps.isEmpty()) {
                item {
                    Text(
                        "还没有小工具。在聊天里说“做一个能调参数的贷款计算器”试试。",
                        color = MaterialTheme.colorScheme.outline,
                    )
                }
            }
            if (apps.size > 8 || query.isNotEmpty()) item { SearchField(query, { query = it }, placeholder = "搜小工具名字或对话") }
            val q = query.trim()
            val shown = apps.filter { (filter == 0 || filter == 1 && MiniApps.installed(ctx, it) || filter == 2 && details.getValue(it).game) && (q.isEmpty() || details.getValue(it).title.contains(q, true) || from(it).contains(q, true)) }
            if (shown.isEmpty() && apps.isNotEmpty()) item { Text("暂无匹配的应用") }
            val recent = shown.maxByOrNull { details.getValue(it).opened }
            items(shown, key = { it.absolutePath }) { f ->
                ToolCard(onClick = { open = AppLaunch(f, it) }, tint = if (details.getValue(f).game) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary) {
                    Row(Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        val item = details.getValue(f)
                        val color = if (item.game) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.secondaryContainer
                        Box(Modifier.size(44.dp).background(color, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                            Text(if (item.game) "✦" else item.title.take(1), style = MaterialTheme.typography.titleLarge,
                                color = if (item.game) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSecondaryContainer)
                        }
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            if (f == recent && item.opened > 0) Text("最近使用", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                            Text(item.title, style = MaterialTheme.typography.titleSmall)
                            Text(
                                SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(item.opened.takeIf { it > 0 } ?: f.lastModified())) +
                                    from(f).let { if (it.isEmpty()) "" else " · $it" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        // 以前右边只有删除：放到桌面、分享要先点开；想回到做它的那个对话得自己去侧边栏找
                        var menu by remember { mutableStateOf(false) }
                        val convId = f.parentFile?.name?.takeIf { k -> !k.startsWith("p_") && state.conversations.any { it.id == k } }
                        androidx.compose.foundation.layout.Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "更多") }
                            androidx.compose.material3.DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                if (MiniApps.installed(ctx, f)) androidx.compose.material3.DropdownMenuItem(text = { Text("应用工作室") }, onClick = {
                                    menu = false
                                    studio = com.jack.ai.data.AppStudio(f)
                                })
                                else androidx.compose.material3.DropdownMenuItem(text = { Text("保存为独立副本") }, onClick = {
                                    menu = false
                                    install { MiniApps.copy(ctx, f) }
                                })
                                convId?.let { id -> androidx.compose.material3.DropdownMenuItem(text = { Text("去对话") }, onClick = { menu = false; onOpenChat(id) }) }
                                val inDrawer = com.jack.ai.data.PinnedPages.rel(ctx, f) in state.settings.pinnedPages
                                androidx.compose.material3.DropdownMenuItem(text = { Text(if (inDrawer) "移出侧边栏" else "放进侧边栏") }, onClick = { menu = false; onTogglePage(f) })
                                androidx.compose.material3.DropdownMenuItem(text = { Text("放到桌面") }, onClick = {
                                    menu = false
                                    if (!MiniAppActivity.pin(ctx, f)) android.widget.Toast.makeText(ctx, "这个桌面不支持放快捷方式", android.widget.Toast.LENGTH_SHORT).show()
                                })
                                if (!MiniApps.installed(ctx, f)) androidx.compose.material3.DropdownMenuItem(text = { Text("分享") }, onClick = {
                                    menu = false; shareFile(ctx, com.jack.ai.data.GeneratedFile(f.name, f.absolutePath, "text/html"))
                                })
                                androidx.compose.material3.DropdownMenuItem(text = { Text("删除", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; deleting = f })
                            }
                        }
                    }
                }
            }
        }
    }
    open?.let { AppViewerResult(it.file, it.options) { open = null; refresh++ } }
    deleting?.let { f ->
        ConfirmDeleteDialog("删除应用？", "「${MiniApps.title(f)}」和它存的数据都会被删掉。", onDismiss = { deleting = null }) {
            deleting = null
            val pinned = com.jack.ai.data.PinnedPages.rel(ctx, f) in state.settings.pinnedPages
            scope.launch {
                val removed = try { withContext(Dispatchers.IO) {
                    if (MiniApps.installed(ctx, f)) com.jack.ai.data.AppStudio(f).remove()
                    else {
                        Workspace.delete(f)
                        MiniApps.recent(f).delete()
                        MiniApps.data(f).delete()
                        !f.exists()
                    }
                } } catch (e: IllegalStateException) {
                    android.widget.Toast.makeText(ctx, e.message, android.widget.Toast.LENGTH_SHORT).show()
                    return@launch
                }
                if (!removed) android.widget.Toast.makeText(ctx, "删除未完成", android.widget.Toast.LENGTH_SHORT).show()
                else if (pinned) onTogglePage(f)
                refresh++
            }
        }
    }
}
