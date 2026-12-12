package com.jack.ai.ui

import androidx.compose.ui.input.nestedscroll.nestedScroll
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jack.ai.api.BrowserDownload
import com.jack.ai.data.DownloadRecord
import com.jack.ai.data.Downloads
import com.jack.ai.data.Store
import com.jack.ai.data.integrations.ToolSizes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 下载过的文件：最新的在上面，点开、分享、重下（从网址再下一份到手机「下载/Kavi」）、从记录里删掉。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // 文字、网页、PDF、Word、Excel、PPT 在 App 里看，和聊天里的文件一样；别的交给手机上的 App
    val viewer = rememberFileOpener()
    var version by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf<DownloadRecord?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    // 提示条以前要点一下才消失：结果类的几秒后自己收起，「正在…」的留着等结果
    androidx.compose.runtime.LaunchedEffect(message) {
        if (message != null && message?.startsWith("正在") != true) { kotlinx.coroutines.delay(6000); message = null }
    }
    // 下载的图片在 App 里看大图（能缩放、分享、存相册），不用跳到别的 App
    var viewingImage by remember { mutableStateOf<String?>(null) }
    // 文件已经不在了的记录：删的时候不用再确认（没有文件可删），也能一下清掉
    fun forget(records: List<DownloadRecord>) {
        scope.launch {
            withContext(Dispatchers.IO) {
                Store(ctx).let { st -> st.saveDownloads(st.loadDownloads().filterNot { d -> records.any { it.at == d.at && it.uri == d.uri } }) }
            }
            version++
        }
    }
    val completed = com.jack.ai.data.browser.BrowserDownloads.tasks.count { it.state == com.jack.ai.api.BrowserQueue.State.COMPLETE }
    val list by produceState(emptyList<Pair<DownloadRecord, Boolean>>(), version, completed) {
        value = withContext(Dispatchers.IO) { Store(ctx).loadDownloads().asReversed().map { it to exists(ctx, it) } }
    }
    val shown = list.filter { query.isBlank() || it.first.name.contains(query.trim(), true) || it.first.url.contains(query.trim(), true) }

    fun redo(r: DownloadRecord) {
        // 正在重下时再点不重复下一份
        if (message?.startsWith("正在重下") == true) return
        message = "正在重下「${r.name}」…"
        scope.launch {
            message = try {
                val p = BrowserDownload.Pending(r.url, r.name, r.mime, -1, JackBrowser.userAgent(), "")
                val cookie = JackBrowser.cookieFor(r.url)
                val s = withContext(Dispatchers.IO) {
                    var t: Downloads.Target? = null
                    BrowserDownload.download(p, cookie, JackBrowser.routeFor(ctx), BrowserDownload.HARD_LIMIT,
                        { n, mime -> Downloads.toPhone(ctx, n, mime).also { t = it }.sink })
                    t!!.finish().also { Downloads.log(ctx, it, r.url) }
                }
                version++
                "「${s.name}」已存到${s.where}"
            } catch (e: Exception) {
                "没下成：" + (e.message ?: e.javaClass.simpleName)
            }
        }
    }

    // 和设置、提醒这些页一样用大标题，往上滑收成小标题
    val bigBar = androidx.compose.material3.TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(bigBar.nestedScrollConnection),
        topBar = {
            androidx.compose.material3.LargeTopAppBar(
                scrollBehavior = bigBar,
                title = { Text("下载") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            // 和侧边栏、文件库同一个圆头搜索框（带清空、键盘搜索键）
            if (list.size > 8 || query.isNotEmpty()) SearchField(query, { query = it }, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), placeholder = "搜文件名或网址")
            val gone = list.filter { !it.second }.map { it.first }
            if (gone.isNotEmpty()) Text("清掉 ${gone.size} 条文件已经不在的记录",
                Modifier.fillMaxWidth().clickable { forget(gone); message = "清掉了 ${gone.size} 条" }.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            message?.let {
                Text(it, Modifier.fillMaxWidth().clickable { message = null }.padding(horizontal = 16.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            if (list.isEmpty() && com.jack.ai.data.browser.BrowserDownloads.tasks.none { !it.incognito && it.state !in listOf(com.jack.ai.api.BrowserQueue.State.COMPLETE, com.jack.ai.api.BrowserQueue.State.CANCELLED) }) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("还没有下载过东西。\n在聊天里给 Kavi 一个网址，或者在浏览器里点下载。", color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(32.dp))
            }
            LazyColumn(contentPadding = PaddingValues(vertical = 4.dp)) {
                item { BrowserDownloadRows(includeCompleted = false) }
                items(shown, key = { it.first.at.toString() + it.first.uri }) { (r, ok) ->
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = ok) {
                            if (isImage(r.name)) scope.launch {
                                val f = withContext(Dispatchers.IO) { runCatching { localCopy(ctx, r) }.getOrNull() }
                                if (f == null) open(ctx, r) { message = it } else viewingImage = f.absolutePath
                            }
                            else if (!inApp(r.name)) open(ctx, r) { message = it }
                            else scope.launch {
                                val f = withContext(Dispatchers.IO) { runCatching { localCopy(ctx, r) }.getOrNull() }
                                if (f == null) open(ctx, r) { message = it }
                                else viewer(com.jack.ai.data.GeneratedFile(r.name, f.absolutePath, r.mime.ifBlank { com.jack.ai.tools.ToolSession.mimeOf(r.name) }, f.length()))
                            }
                        }.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(r.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge,
                                color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                listOfNotNull(
                                    SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(r.at)),
                                    r.size.takeIf { it > 0 }?.let { ToolSizes.text(it) },
                                    if (ok) r.where else "文件已经不在了",
                                ).joinToString(" · "),
                                maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.End) {
                            if (ok) IconButton(onClick = { share(ctx, r) }) { Icon(Icons.Default.Share, "分享") }
                            if (r.url.isNotBlank()) IconButton(onClick = { redo(r) }, enabled = message?.startsWith("正在重下") != true || message == "正在重下「${r.name}」…",
                                busy = message == "正在重下「${r.name}」…") { Icon(Icons.Default.Refresh, "重下") }
                            IconButton(onClick = { if (ok) deleting = r else forget(listOf(r)) }) { Icon(Icons.Default.Delete, "删除") }
                        }
                    }
                }
            }
        }
    }
    viewingImage?.let { p -> ImageViewer(p) { viewingImage = null } }
    deleting?.let { r ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("删掉「${r.name}」？") },
            text = { Text(if (r.path != null) "从记录里删掉，文件也一起删（在对话文件夹里）。" else "从记录里删掉，文件也一起删（在${r.where}）。") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            runCatching { if (r.path != null) File(r.path).delete() else ctx.contentResolver.delete(Uri.parse(r.uri), null, null) }
                            Store(ctx).let { st -> st.saveDownloads(st.loadDownloads().filterNot { it.at == r.at && it.uri == r.uri }) }
                        }
                        version++
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } },
        )
    }
}

/** 文件还在不在（对话被删、用户在文件管理器里删了都会没）。 */
private fun exists(ctx: Context, r: DownloadRecord): Boolean = runCatching {
    if (r.path != null) File(r.path).exists()
    else ctx.contentResolver.query(Uri.parse(r.uri), arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { it.moveToFirst() } == true
}.getOrDefault(false)

private fun uriOf(ctx: Context, r: DownloadRecord): Uri =
    r.path?.let { androidx.core.content.FileProvider.getUriForFile(ctx, ctx.packageName + ".files", File(it)) } ?: Uri.parse(r.uri)

private fun isImage(name: String) = name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic")

private fun inApp(name: String) =
    com.jack.ai.data.TextPreview.isText(name) || isViewableDoc(name) || name.endsWith(".html", true) || name.endsWith(".htm", true)

/**
 * 在 App 里看要一个文件：存在 App 里的直接用；存进手机「下载」文件夹的（只有 content:// 地址）先拷一份到缓存里看，
 * 同一时间只留一份，免得越堆越多。
 */
private fun localCopy(ctx: Context, r: DownloadRecord): File {
    r.path?.let { p -> File(p).takeIf { it.exists() }?.let { return it } }
    val dir = File(ctx.cacheDir, "viewing").apply { deleteRecursively(); mkdirs() }
    val out = File(dir, com.jack.ai.data.Workspace.safeName(r.name))
    ctx.contentResolver.openInputStream(Uri.parse(r.uri))!!.use { input -> out.outputStream().use { input.copyTo(it) } }
    return out
}

private fun open(ctx: Context, r: DownloadRecord, fail: (String) -> Unit) {
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uriOf(ctx, r), r.mime.ifBlank { "*/*" }).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }.onFailure { fail("手机上没有能打开「${r.name}」的 App") }
}

private fun share(ctx: Context, r: DownloadRecord) {
    val send = Intent(Intent.ACTION_SEND).setType(r.mime.ifBlank { "*/*" }).putExtra(Intent.EXTRA_STREAM, uriOf(ctx, r))
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    runCatching { ctx.startActivity(Intent.createChooser(send, r.name)) }
}
