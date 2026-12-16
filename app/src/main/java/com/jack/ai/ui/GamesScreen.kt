package com.jack.ai.ui

import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import com.jack.ai.R
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import com.jack.ai.ChatViewModel
import com.jack.ai.UiState
import com.jack.ai.data.Workspace
import com.jack.ai.data.backgroundModelKey
import com.jack.ai.data.modelChoices
import kotlinx.coroutines.launch
import com.jack.ai.data.MiniApps
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 小工具网页里写了 <meta name="kavi-kind" content="game"> 的算游戏（Kavi 做游戏时会写上）。 */
internal fun isGameHtml(head: String): Boolean = com.jack.ai.data.games.GameFiles.isGame(head)

/** 侧边栏的「游戏」：和 Kavi 一起玩的牌桌，加上 Kavi 做过的小游戏；也能让 Kavi 现做一个。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GamesScreen(vm: ChatViewModel, state: UiState, onBack: () -> Unit, onOpenChat: () -> Unit) {
    val ctx = LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var launching by remember { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val games by produceState(emptyList<File>(), refresh) {
        val previous = value
        value = withContext(Dispatchers.IO) {
            // 自带游戏本身在上面单列；它文件夹里别的游戏（换新版时留下的「（旧版）」）照常列在下面
            val builtin = com.jack.ai.data.games.BuiltinGame.entries.associate { it.convId to it.title + ".html" }
            com.jack.ai.data.MiniApps.list(ctx).filter { f ->
                f.name != builtin[f.parentFile?.name] && !(MiniApps.installed(ctx, f) && MiniApps.isBundledGame(f)) && runCatching { com.jack.ai.data.MiniApps.game(f) }.getOrDefault(false)
            }.keepToolOrder(previous)
        }
    }
    var open by remember { mutableStateOf<AppLaunch?>(null) }
    var asking by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf<com.jack.ai.data.games.BuiltinGame?>(null) }
    fun launchBundled(id: String, origin: ActivityOptionsCompat?, load: () -> File) {
        if (launching != null || open != null) return
        launching = id
        scope.launch {
            try {
                open = AppLaunch(withContext(Dispatchers.IO) { load() }, origin)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.widget.Toast.makeText(ctx, "游戏启动失败：" + e.message, android.widget.Toast.LENGTH_LONG).show()
            } finally {
                launching = null
            }
        }
    }
    /** 回到做这个游戏的对话，输入框里先填好开头，接着说要怎么改。 */
    fun editIn(convId: String, start: String) {
        vm.select(convId)
        ChatFocus.prefill = start
        onOpenChat()
    }
    // 和设置、提醒这些页一样用大标题，往上滑收成小标题
    val bigBar = androidx.compose.material3.TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(bigBar.nestedScrollConnection),
        topBar = {
            androidx.compose.material3.LargeTopAppBar(
                scrollBehavior = bigBar,
                title = { Text("游戏") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "返回") } },
            )
        },
    ) { padding ->
        LazyColumn(
            Modifier.padding(padding).fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item { GameSection("内置小游戏") }
            item {
                BundledGameCard(
                    if (launching == "wind") "正在装船…" else "风屿商行",
                    "接委托、换新船，18 天振兴商行", "出航 ›", R.drawable.game_harbor,
                    Color(0xFF24C8D5), if (isDarkSurface) Color(0xFF79E3E9) else Color(0xFF006174),
                ) { launchBundled("wind", it) { MiniApps.wind(ctx) } }
            }
            item {
                BundledGameCard(
                    if (launching == "shuangliu") "正在展开舆图…" else "双柳浮生",
                    "逛城过河，读书、行商、做官或行医", "入城 ›", R.drawable.game_shuangliu,
                    Color(0xFFD0AD68), if (isDarkSurface) Color(0xFFFFD595) else Color(0xFF755021),
                ) { launchBundled("shuangliu", it) { MiniApps.shuangliu(ctx) } }
            }
            item { GameSection("和 Kavi 一起玩") }
            items(com.jack.ai.data.games.BuiltinGame.entries.toList(), key = { it.convId }) { game ->
                ToolCard(tint = Color(0xFF9771FA), onClick = { open = AppLaunch(vm.ensureGame(game), it) }) {
                    Row(Modifier.padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        GameBadge(R.drawable.game_cards)
                        Column(Modifier.weight(1f)) {
                            Text(game.title, style = MaterialTheme.typography.titleMedium)
                            Text(game.blurb, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        val gameFile = java.io.File(Workspace.dir(ctx, game.convId), game.title + ".html")
                        GameMenu(
                            onEdit = { vm.ensureGame(game); editIn(game.convId, "把${game.title}改成：") },
                            onReset = { resetting = game },
                            inDrawer = gameFile.exists() && com.jack.ai.data.PinnedPages.rel(ctx, gameFile) in state.settings.pinnedPages,
                            onTogglePage = { vm.togglePage(vm.ensureGame(game)) },
                        )
                    }
                }
            }
            item { Spacer(Modifier.height(8.dp)); GameSection("Kavi 做的游戏") }
            item {
                FilledTonalButton(onClick = { asking = true }, modifier = Modifier.fillMaxWidth()) { Text("让 Kavi 做个游戏") }
            }
            if (games.isEmpty()) item {
                Text("还没有。说说想玩什么，Kavi 做成能直接在手机上玩的小游戏，做好会出现在这里。",
                    color = MaterialTheme.colorScheme.outline, style = MaterialTheme.typography.bodyMedium)
            }
            items(games, key = { it.absolutePath }) { f ->
                ToolCard(tint = MaterialTheme.colorScheme.tertiary, onClick = { open = AppLaunch(f, it) }) {
                    Row(Modifier.padding(start = 16.dp, top = 14.dp, bottom = 14.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(com.jack.ai.data.MiniApps.title(f), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        var menu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "更多") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                val convId = f.parentFile?.name?.takeIf { k -> state.conversations.any { it.id == k } }
                                convId?.let { id -> DropdownMenuItem(text = { Text("让 Kavi 改") }, onClick = { menu = false; editIn(id, "把「${f.name.removeSuffix(".html")}」改成：") }) }
                                val inDrawer = com.jack.ai.data.PinnedPages.rel(ctx, f) in state.settings.pinnedPages
                                DropdownMenuItem(text = { Text(if (inDrawer) "移出侧边栏" else "放进侧边栏") }, onClick = { menu = false; vm.togglePage(f) })
                                DropdownMenuItem(text = { Text("放到桌面") }, onClick = {
                                    menu = false
                                    if (!MiniAppActivity.pin(ctx, f)) android.widget.Toast.makeText(ctx, "这个桌面不支持放快捷方式", android.widget.Toast.LENGTH_SHORT).show()
                                })
                                if (!com.jack.ai.data.MiniApps.installed(ctx, f)) DropdownMenuItem(text = { Text("分享") }, onClick = {
                                    menu = false; shareFile(ctx, com.jack.ai.data.GeneratedFile(f.name, f.absolutePath, "text/html"))
                                })
                            }
                        }
                    }
                }
            }
        }
    }
    open?.let { AppViewerResult(it.file, it.options) { open = null; refresh++ } }
    resetting?.let { game ->
        AlertDialog(
            onDismissRequest = { resetting = null },
            title = { Text("恢复原版？") },
            text = { Text("Kavi 对「${game.title}」做的修改和存的进度都会清掉，换回 App 自带的版本。对话记录还在。") },
            confirmButton = { TextButton(onClick = { vm.ensureGame(game, reset = true); resetting = null }) { Text("恢复") } },
            dismissButton = { TextButton(onClick = { resetting = null }) { Text("取消") } },
        )
    }
    if (asking) {
        var idea by remember { mutableStateOf("") }
        val ideas = listOf("贪吃蛇", "2048", "五子棋，Kavi 当对手", "你画我猜，Kavi 来猜", "成语接龙", "打砖块")
        fun make(what: String) {
            asking = false
            vm.newChat()
            vm.send("帮我做一个能在手机上直接玩的小游戏：${what.trim()}。")
            onOpenChat()
        }
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("想玩什么？") },
            text = {
                Column {
                    OutlinedTextField(idea, { idea = it }, placeholder = { Text("比如：五子棋，Kavi 当对手") }, modifier = Modifier.fillMaxWidth().focusOnShow(),
                        keyboardOptions = DoneKeyboard, keyboardActions = doneAction(idea.isNotBlank()) { make(idea) })
                    Spacer(Modifier.height(8.dp))
                    @OptIn(ExperimentalLayoutApi::class)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        // 点建议直接开做：以前只是填进框里，还要再点一下「做」
                        ideas.forEach { t -> androidx.compose.material3.SuggestionChip(onClick = { make(t) }, label = { Text(t) }) }
                    }
                }
            },
            confirmButton = { TextButton(enabled = idea.isNotBlank(), whyDisabled = "先说想玩什么，或者点一个下面的", onClick = { make(idea) }) { Text("做") } },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun BundledGameCard(
    title: String, summary: String, action: String, badge: Int, tint: Color, actionColor: Color,
    onClick: (ActivityOptionsCompat?) -> Unit,
) {
    ToolCard(tint = tint, onClick = onClick) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            GameBadge(badge)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(summary, style = MaterialTheme.typography.bodySmall)
            }
            Spacer(Modifier.width(8.dp))
            Text(action, color = actionColor, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun GameBadge(icon: Int) {
    androidx.compose.foundation.Image(painterResource(icon), null, Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)))
    Spacer(Modifier.width(12.dp))
}

@Composable
private fun GameMenu(onEdit: () -> Unit, onReset: () -> Unit, inDrawer: Boolean, onTogglePage: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "更多") }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("让 Kavi 改") }, onClick = { menu = false; onEdit() })
            DropdownMenuItem(text = { Text(if (inDrawer) "移出侧边栏" else "放进侧边栏") }, onClick = { menu = false; onTogglePage() })
            DropdownMenuItem(text = { Text("恢复原版") }, onClick = { menu = false; onReset() })
        }
    }
}

@Composable
private fun GameSection(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 4.dp))
}
