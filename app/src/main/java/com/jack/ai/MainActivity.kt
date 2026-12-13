package com.jack.ai

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.update
import com.jack.ai.data.Project
import com.jack.ai.data.hasAnyKey
import com.jack.ai.ui.ChatScreen
import com.jack.ai.ui.JackTheme
import com.jack.ai.ui.LibraryScreen
import com.jack.ai.ui.TablesScreen
import com.jack.ai.ui.LockScreen
import com.jack.ai.ui.MemoryScreen
import com.jack.ai.ui.ProjectScreen
import com.jack.ai.ui.RenameDialog
import com.jack.ai.ui.ReviewScreen
import com.jack.ai.ui.RoutinesScreen
import com.jack.ai.ui.SettingsScreen
import com.jack.ai.ui.SkillsScreen
import com.jack.ai.ui.UsageScreen
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader

sealed interface Screen {
    /** page：直接打开设置里的哪一页（SettingsPage 的名字），null 是首页。 */
    data class Settings(val page: String? = null) : Screen
    data object Memory : Screen
    data object Skills : Screen
    data object Usage : Screen
    data object Routines : Screen
    data object Workflows : Screen
    data object Library : Screen
    data object Tables : Screen
    data object Review : Screen
    data object Apps : Screen
    data object Games : Screen
    /** 侧边栏「我的页面」里的一个小工具网页，rel 见 PinnedPages。 */
    data class Page(val rel: String) : Screen
    data object Downloads : Screen
    data object Files : Screen
    /** 新手任务。 */
    data object Guide : Screen
    data class ProjectPage(val id: String) : Screen
    /** 终端：folder 是对话文件夹的 key（Workspace.key），空的是终端自己的「主目录」。 */
    data class Terminal(val folder: String = "") : Screen
}

/** 这一页是分组里的哪一页（资料库、文件……）；不是分组页的返回 null。 */
internal fun subOf(s: Screen?): com.jack.ai.ui.SubPage? = when (s) {
    Screen.Library -> com.jack.ai.ui.SubPage.LIBRARY
    Screen.Files -> com.jack.ai.ui.SubPage.FILES
    Screen.Tables -> com.jack.ai.ui.SubPage.TABLES
    Screen.Downloads -> com.jack.ai.ui.SubPage.DOWNLOADS
    Screen.Memory -> com.jack.ai.ui.SubPage.MEMORY
    Screen.Review -> com.jack.ai.ui.SubPage.REVIEW
    Screen.Skills -> com.jack.ai.ui.SubPage.SKILLS
    Screen.Apps -> com.jack.ai.ui.SubPage.APPS
    Screen.Games -> com.jack.ai.ui.SubPage.GAMES
    else -> null
}

internal fun screenOf(p: com.jack.ai.ui.SubPage): Screen = when (p) {
    com.jack.ai.ui.SubPage.LIBRARY -> Screen.Library
    com.jack.ai.ui.SubPage.FILES -> Screen.Files
    com.jack.ai.ui.SubPage.TABLES -> Screen.Tables
    com.jack.ai.ui.SubPage.DOWNLOADS -> Screen.Downloads
    com.jack.ai.ui.SubPage.MEMORY -> Screen.Memory
    com.jack.ai.ui.SubPage.REVIEW -> Screen.Review
    com.jack.ai.ui.SubPage.SKILLS -> Screen.Skills
    com.jack.ai.ui.SubPage.APPS -> Screen.Apps
    com.jack.ai.ui.SubPage.GAMES -> Screen.Games
}

/** 这一页是底栏上的哪一个分组（聊天是 null 那页）；不是分组里的页面返回 null。 */
internal fun tabOf(s: Screen?): com.jack.ai.ui.KaviTab? = when (s) {
    null -> com.jack.ai.ui.KaviTab.CHAT
    Screen.Routines -> com.jack.ai.ui.KaviTab.ROUTINES
    else -> subOf(s)?.group
}

/** 点了一个分组打开哪一页：上次在这个分组里看的那页，没看过就是第一页。 */
internal fun screenOf(t: com.jack.ai.ui.KaviTab): Screen? = when (t) {
    com.jack.ai.ui.KaviTab.ROUTINES -> Screen.Routines
    com.jack.ai.ui.KaviTab.CHAT, com.jack.ai.ui.KaviTab.BROWSER -> null
    else -> com.jack.ai.ui.SubPage.lastOf(t)?.let { screenOf(it) }
}

class MainActivity : FragmentActivity() {
    private val vm: ChatViewModel get() = (application as KaviApp).chatViewModel

    /** 正式版第一次打开、还没同意用户协议和隐私政策：只显示同意页，主界面和 ChatViewModel 都不建（见 Legal）。 */
    private var waitingConsent = false

    /** 开了应用锁时，是否需要解锁。 */
    private var locked by mutableStateOf(false)
    internal val browserInputAllowed: Boolean get() = !locked && !waitingConsent
    private val stack = mutableStateListOf<Screen>()
    private val reading = com.jack.ai.ui.ChatPositions()
    /** 下一次换页是点底栏换的：淡入淡出，不是「进一页」的滑动。 */
    private val tabJump = booleanArrayOf(false)
    /** 从分享菜单「交给 Kavi 工作流」进来的文字：等用户挑一个工作流。 */
    private var workflowShare by mutableStateOf<String?>(null)

    override fun onStart() {
        super.onStart()
        if (waitingConsent) return
        // 离开超过 30 秒再回来，重新上锁
        if (vm.state.value.settings.appLock && (lastActive == 0L || SystemClock.elapsedRealtime() - lastActive > 30_000)) {
            locked = true
        }
    }

    override fun onStop() {
        super.onStop()
        if (waitingConsent) return
        if (!locked) lastActive = SystemClock.elapsedRealtime()
    }

    override fun onPause() {
        super.onPause()
        if (waitingConsent) return
        if (!locked) lastActive = SystemClock.elapsedRealtime()
        visible = false
        Widgets.refreshAll(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        if (waitingConsent) return
        visible = true
        Widgets.refreshAll(applicationContext)
        // 后台做梦可能更新了记忆
        vm.reloadMemory()
        vm.reloadLibrary()
        vm.reloadRoutines()
        vm.mergeInbox()
        if (locked) unlock() else syncRemote()
    }

    /** 只有真正打开、解锁主界面才恢复普通连接；后台任务创建 ViewModel 不算用户打开应用。 */
    private fun syncRemote() {
        if (visible && !locked && vm.state.value.settings.remoteOn) RemoteService.sync(applicationContext)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (waitingConsent) return
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        // 从分享菜单的「交给 Kavi 工作流」进来：挑一个「分享时跑」的工作流，分享的内容当 {{输入}}
        if (intent?.component?.className?.endsWith(".WorkflowShare") == true && intent.action == Intent.ACTION_SEND) {
            workflowShare = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getStringExtra(Intent.EXTRA_TEXT))
                .joinToString("\n").ifBlank { null }
            return
        }
        // 从分享菜单的「存进 Kavi 收件箱」进来：直接交给收件箱自动归档
        if (intent?.component?.className?.endsWith(".InboxShare") == true &&
            (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE)) {
            stack.clear()
            val text = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getStringExtra(Intent.EXTRA_TEXT))
                .joinToString("\n").takeIf { it.isNotBlank() }
            val uris = if (intent.action == Intent.ACTION_SEND) listOfNotNull(streamExtra(intent)) else streamListExtra(intent)
            vm.inboxShare(text, uris, intent.type)
            return
        }
        // 从分享菜单的「用 Kavi 总结」进来：链接、视频或录音文件，Kavi 转文字再总结
        if (intent?.component?.className?.endsWith(".SummarizeShare") == true && intent.action == Intent.ACTION_SEND) {
            stack.clear()
            val text = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getStringExtra(Intent.EXTRA_TEXT))
                .joinToString("\n").takeIf { it.isNotBlank() }
            vm.summarizeShare(text, listOfNotNull(streamExtra(intent)))
            return
        }
        // 从分享菜单的「用 Kavi 下载」进来：开个新对话，让 Kavi 把链接里的视频或文件存到手机
        if (intent?.component?.className?.endsWith(".DownloadShare") == true && intent.action == Intent.ACTION_SEND) {
            stack.clear()
            val text = listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getStringExtra(Intent.EXTRA_TEXT))
                .joinToString("\n").takeIf { it.isNotBlank() }
            if (text != null) vm.downloadShare(text)
            return
        }
        when (intent?.action) {
            ACTION_NEW_CHAT -> {
                stack.clear(); vm.newChat()
                intent.getStringExtra("prefill")?.let { vm.receiveText(it) }
            }
            // 兼容以前钉到桌面的「新 Work」，只切换新草稿，不启动任务。
            ACTION_NEW_WORK -> { stack.clear(); vm.newChat(); vm.setDraftWork(true) }
            // 悬浮球或长按电源键叫出来：带上当前屏幕开个新对话
            com.jack.ai.a11y.ScreenAsk.ACTION -> {
                stack.clear()
                // 这个入口别的 App 也能调：文件只认 Kavi 自己截屏时存的那个文件夹里的
                vm.askScreen(intent.getStringExtra("app").orEmpty(), screenAskFile(intent.getStringExtra("text")), screenAskFile(intent.getStringExtra("shot")))
            }
            ACTION_CAMERA -> { stack.clear(); vm.newChat(); vm.requestCamera() }
            ACTION_DOWNLOADS -> { stack.clear(); stack.add(Screen.Downloads) }
            // 在浏览器底下的底栏点了别的格子：换到那一页
            ACTION_OPEN_TAB -> intent.getStringExtra("tab").orEmpty().let { id ->
                // 分组的 id（data、tools……）回到那组上次看的页；旧的单页 id（files、games……）直接开那一页
                val sub = if (com.jack.ai.ui.KaviTab.entries.any { it.id == id }) null else com.jack.ai.ui.SubPage.entries.firstOrNull { it.id == id }
                val t = com.jack.ai.ui.KaviTab.of(id) ?: return@let
                tabJump[0] = true
                stack.clear(); (sub?.let { screenOf(it) } ?: screenOf(t))?.let { stack.add(it) }
            }
            ACTION_OPEN_CHAT -> { stack.clear(); vm.mergeInbox(intent.getStringExtra("convId")) }
            "$packageName.OPEN_RUNNING_TASKS" -> { stack.clear(); com.jack.ai.ui.TaskCenterEntry.open.value = true }
            // 工作流的通知：直接打开那个工作流，看是哪一步出的事
            ACTION_OPEN_WORKFLOW -> {
                stack.clear(); stack.add(Screen.Routines); stack.add(Screen.Workflows)
                com.jack.ai.data.workflow.Workflows.openRequest.value = intent.getStringExtra("wfId")
            }
            ACTION_VOICE -> { stack.clear(); vm.newChat(); vm.requestVoice() }
            ACTION_RECORD -> { stack.clear(); if (RecordService.current == null) { vm.newChat(); vm.requestRecord() } }
            // 通知栏点了「停止并整理」：停下，录好的由聊天页交给 Kavi
            ACTION_RECORD_STOP -> { stack.clear(); RecordService.stop(this) }
            Intent.ACTION_SEND -> {
                stack.clear()
                val uri = streamExtra(intent)
                vm.handleShare(
                    listOfNotNull(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getStringExtra(Intent.EXTRA_TEXT))
                        .joinToString("\n").takeIf { it.isNotBlank() },
                    listOfNotNull(uri),
                    intent.type,
                )
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                stack.clear()
                vm.handleShare(null, streamListExtra(intent), intent.type)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun streamExtra(intent: Intent): Uri? =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM))?.takeIf { sharedFromOutside(it, intent) }

    @Suppress("DEPRECATION")
    private fun streamListExtra(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty().filter { sharedFromOutside(it, intent) }

    /**
     * 分享进来的地址能不能收：Kavi 读得到自己的私有文件（聊天记录、设置、Key），别的 App 要是递一个指向它们的地址
     * （file:// 指到 Kavi 的数据目录，或 Kavi 自己的 content://），Kavi 会把私有文件当成附件放进对话，一发就交给了模型。
     * 正常分享都是对方 App 自己的 content://，不受影响；Kavi 自己的浏览器带着 [INTERNAL_TOKEN]，照收。
     */
    private fun sharedFromOutside(uri: Uri, intent: Intent): Boolean =
        (intent.getStringExtra(EXTRA_INTERNAL) == INTERNAL_TOKEN ||
            ShareGuard.outside(uri.scheme, uri.authority, uri.path, packageName, listOfNotNull(java.io.File(applicationInfo.dataDir), getExternalFilesDir(null)?.parentFile)))
            .also { ok -> if (!ok) android.widget.Toast.makeText(this, "不能从这里打开 Kavi 自己的私有文件", android.widget.Toast.LENGTH_SHORT).show() }

    /** 「问这一屏」带来的文件：只认 [com.jack.ai.a11y.ScreenAsk] 存截屏的那个文件夹里的。 */
    private fun screenAskFile(path: String?): String? = path?.takeIf { p ->
        runCatching {
            val f = java.io.File(p).canonicalFile
            f.isFile && f.parentFile?.canonicalPath == java.io.File(cacheDir, "screen_ask").canonicalPath
        }.getOrDefault(false)
    }

    fun canLock(): Boolean =
        BiometricManager.from(this).canAuthenticate(BIOMETRIC_WEAK or DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS

    private var prompting = false

    fun unlock() {
        if (prompting) return
        if (!canLock()) { locked = false; syncRemote(); return }
        prompting = true
        val prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                prompting = false
                locked = false
                lastActive = SystemClock.elapsedRealtime()
                syncRemote()
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                prompting = false
            }
        })
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle("解锁 Kavi")
                .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
                .build(),
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (!waitingConsent) {
            val current = vm.state.value
            outState.putStringArrayList("kavi.routes", stack.savedRoutes())
            outState.putString("kavi.chat", current.currentId)
            reading.save(current.currentId, outState)
            if (current.currentId == null) {
                outState.putString("kavi.project", current.draftProjectId)
                outState.putBoolean("kavi.work", current.draftWork)
            }
        }
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        CrashLog.install(this)
        super.onCreate(savedInstanceState)
        if (com.jack.ai.ui.Legal.mustAsk(this)) {
            waitingConsent = true
            enableEdgeToEdge()
            setContent {
                JackTheme(com.jack.ai.data.ThemeMode.SYSTEM) {
                    com.jack.ai.ui.ConsentScreen(
                        onAgree = { com.jack.ai.ui.Legal.agree(this); waitingConsent = false; recreate() },
                        onExit = { finishAndRemoveTask() },
                    )
                }
            }
            return
        }
        val lastCrash = CrashLog.take(this)
        PDFBoxResourceLoader.init(applicationContext)
        enableEdgeToEdge()
        val routes = savedInstanceState?.getStringArrayList("kavi.routes")
        if (routes != null) {
            vm._state.update { it.restoreChat(savedInstanceState.getString("kavi.chat"),
                savedInstanceState.getString("kavi.project"), savedInstanceState.getBoolean("kavi.work")) }
            stack.addAll(vm.state.value.restoreRoutes(routes))
            reading.restore(savedInstanceState.getString("kavi.chat"), savedInstanceState)
        } else if (!vm.state.value.settings.hasAnyKey()) stack.add(Screen.Settings())
        // 重建时 intent 仍可能是上一次分享、录音或发送的请求。
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            val state by vm.state.collectAsStateWithLifecycle()
            var creatingProject by remember { mutableStateOf(false) }
            var crash by remember { mutableStateOf(lastCrash) }
            crash?.let { text ->
                val clip = androidx.compose.ui.platform.LocalClipboardManager.current
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { crash = null },
                    title = { androidx.compose.material3.Text("上次闪退了") },
                    text = {
                        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                            androidx.compose.material3.Text(text, style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(onClick = {
                            clip.setText(androidx.compose.ui.text.AnnotatedString(text)); crash = null
                        }) { androidx.compose.material3.Text("复制") }
                    },
                    dismissButton = { androidx.compose.material3.TextButton(onClick = { crash = null }) { androidx.compose.material3.Text("关闭") } },
                )
            }

            LaunchedEffect(state.toast) {
                state.toast?.let {
                    Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show()
                    vm.consumeToast()
                }
            }

            JackTheme(state.settings.themeMode, state.settings.accent, state.settings.fontScale, state.settings.appIcon, state.settings.fontChoice, richFx = state.settings.richMotion) {
                val restoring by vm.restoring.collectAsStateWithLifecycle()
                val restartRequired by vm.restartRequired.collectAsStateWithLifecycle()
                if (restoring) AlertDialog(
                    onDismissRequest = {},
                    title = { Text(if (restartRequired) "请重启 Kavi" else "正在恢复备份") },
                    text = { Text(if (restartRequired) "数据已恢复，但未能重新读取。为防止旧数据覆盖备份，请在系统设置的应用信息里强行停止 Kavi，再重新打开。"
                        else "请稍候，恢复完成后再继续操作。") },
                    confirmButton = {},
                )
                if (locked && state.settings.appLock) {
                    LockScreen(onUnlock = ::unlock)
                } else {
                // Kavi 写好工具包要装时弹的权限确认页（在哪一页都能弹）
                com.jack.ai.ui.PackInstallHost()
                workflowShare?.let { text -> com.jack.ai.ui.WorkflowSharePicker(text) { workflowShare = null } }
                val top = stack.lastOrNull()
                val lastDepth = remember { intArrayOf(stack.size) }
                val back: () -> Unit = { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) }
                androidx.compose.runtime.SideEffect { subOf(top)?.let { com.jack.ai.ui.SubPage.remember(it) } }
                if (top != null) BackHandler(onBack = back)
                // 进一页：新页从右边滑进来；返回：往右滑出去。底下垫一层背景色，交替的那一下不透出窗口的白底
                val forward = stack.size >= lastDepth[0]
                androidx.compose.runtime.SideEffect { lastDepth[0] = stack.size }
                // 底栏：放哪几个在侧边栏里拖着改。点底栏换页不是「进一页」：淡入淡出，底栏那块玻璃自己流过去
                val tabs = com.jack.ai.ui.KaviTab.bar(state.settings.tabBar)
                fun openTab(t: com.jack.ai.ui.KaviTab) {
                    if (t == com.jack.ai.ui.KaviTab.BROWSER) { com.jack.ai.ui.BrowserTabActivity.open(this@MainActivity); return }
                    if (tabOf(stack.lastOrNull()) == t) return
                    tabJump[0] = true
                    stack.clear()
                    screenOf(t)?.let { stack.add(it) }
                }
                val jump = tabJump[0]
                androidx.compose.runtime.SideEffect { tabJump[0] = false }
                val page: @Composable (Screen?) -> Unit = { screen ->
                    when (screen) {
                        null -> ChatScreen(
                            vm = vm, reading = reading,
                            state = state,
                            onOpenSettings = { stack.add(Screen.Settings()) },
                            onOpenSettingsPage = { if (it == "USAGE") stack.add(Screen.Usage) else stack.add(Screen.Settings(it)) },
                            onOpenProject = { stack.add(Screen.ProjectPage(it)) },
                            onNewProject = { creatingProject = true },
                            onOpenMemory = { stack.add(Screen.Memory) },
                            onOpenSkills = { stack.add(Screen.Skills) },
                            onOpenRoutines = { stack.add(Screen.Routines) },
                            onOpenLibrary = { stack.add(Screen.Library) },
                            onOpenTables = { stack.add(Screen.Tables) },
                            onOpenReview = { stack.add(Screen.Review) },
                            onOpenApps = { stack.add(Screen.Apps) },
                            onOpenDownloads = { stack.add(Screen.Downloads) },
                            onOpenFiles = { stack.add(Screen.Files) },
                            onOpenGames = { stack.add(Screen.Games) },
                            onOpenPage = { stack.add(Screen.Page(it)) },
                            onOpenTab = { openTab(it) },
                            onOpenTerminal = { stack.add(Screen.Terminal(it)) },
                            onOpenGuide = { stack.add(Screen.Guide) },
                        )
                        Screen.Guide -> com.jack.ai.ui.GuideScreen(state = state, onBack = back) { a ->
                            when (a) {
                                is com.jack.ai.ui.Guide.Action.Try -> { stack.clear(); vm.newChat(); com.jack.ai.ui.ChatFocus.prefill = a.prompt }
                                com.jack.ai.ui.Guide.Action.ChatTour -> { stack.clear(); com.jack.ai.ui.Tour.replay = true }
                                com.jack.ai.ui.Guide.Action.Memory -> stack.add(Screen.Memory)
                                com.jack.ai.ui.Guide.Action.Routines -> stack.add(Screen.Routines)
                                com.jack.ai.ui.Guide.Action.NewProject -> creatingProject = true
                                is com.jack.ai.ui.Guide.Action.Settings -> stack.add(Screen.Settings(a.page))
                            }
                        }
                        Screen.Routines -> RoutinesScreen(vm = vm, state = state, onBack = back, onOpenWorkflows = { stack.add(Screen.Workflows) },
                            onOpenChat = { id -> vm.openSavedConversation(id).also { if (it) stack.clear() } },
                            onOpenReview = { stack.add(Screen.Review) })
                        Screen.Workflows -> com.jack.ai.ui.WorkflowsScreen(onBack = back)
                        Screen.Library -> LibraryScreen(vm = vm, state = state, onBack = back)
                        Screen.Tables -> TablesScreen(onBack = back)
                        Screen.Review -> ReviewScreen(vm = vm, state = state, onBack = back)
                        Screen.Apps -> com.jack.ai.ui.AppsScreen(state = state, onBack = back, onOpenChat = { id -> if (vm.openSavedConversation(id)) stack.clear() }, onTogglePage = vm::togglePage, onDevelop = { vm.openStudio(it); stack.clear() })
                        Screen.Downloads -> com.jack.ai.ui.DownloadsScreen(onBack = back)
                        Screen.Games -> com.jack.ai.ui.GamesScreen(vm = vm, state = state, onBack = back, onOpenChat = { stack.clear() })
                        is Screen.Page -> com.jack.ai.ui.PageScreen(vm = vm, state = state, rel = screen.rel, onBack = back, onOpenChat = { stack.clear() })
                        Screen.Files -> com.jack.ai.ui.FileLibraryScreen(state = state, onBack = back, onOpenChat = { id -> if (vm.openSavedConversation(id)) stack.clear() })
                        Screen.Memory -> MemoryScreen(vm = vm, state = state, onBack = back)
                        Screen.Skills -> SkillsScreen(vm = vm, settings = state.settings, onBack = back)
                        Screen.Usage -> UsageScreen(vm = vm, state = state, onBack = back)
                        is Screen.Settings -> SettingsScreen(
                            vm = vm,
                            startPage = screen.page,
                            settings = state.settings,
                            onBack = back,
                            onOpenSkills = { stack.add(Screen.Skills) },
                            onOpenUsage = { stack.add(Screen.Usage) },
                            canLock = ::canLock,
                            onOpenTerminal = { stack.add(Screen.Terminal()) },
                            onOpenGuide = { stack.add(Screen.Guide) },
                        )
                        is Screen.Terminal -> com.jack.ai.ui.TerminalScreen(folder = screen.folder,
                            title = screen.folder.removePrefix("p_").let { id -> state.project(id)?.name } ?: state.current?.title.orEmpty(), onBack = back)
                        is Screen.ProjectPage -> ProjectScreen(
                            vm = vm,
                            state = state,
                            projectId = screen.id,
                            onBack = back,
                            onOpenChat = { stack.clear() },
                            onOpenTerminal = { stack.add(Screen.Terminal(it)) },
                        )
                    }
                }
                val richMotion = com.jack.ai.ui.richFx() && !com.jack.ai.ui.LocalLowRam.current
                val cursor = com.jack.ai.ui.rememberTabPosition(tabs.indexOf(tabOf(top)))
                androidx.compose.runtime.CompositionLocalProvider(com.jack.ai.ui.LocalTabPosition provides cursor) {
                    androidx.compose.animation.AnimatedContent(
                        targetState = top,
                        transitionSpec = {
                            if (!richMotion) androidx.compose.animation.EnterTransition.None togetherWith androidx.compose.animation.ExitTransition.None
                            else if (jump) com.jack.ai.ui.tabTransition()
                            else com.jack.ai.ui.pageTransition(forward, stack.size)
                        },
                        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                        label = "page",
                    ) { screen ->
                        // 底栏里放了的页面（资料库、记忆……）：底栏常驻在下面，点一下直接换，不用先返回聊天
                        val tab = tabOf(screen)
                        val sub = subOf(screen)
                        val withBar = screen != null && tab != null && tab in tabs && tabs.size > 1
                        if (withBar || sub != null) androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                            androidx.compose.foundation.layout.Box(Modifier.weight(1f).consumeWindowInsets(androidx.compose.foundation.layout.WindowInsets.navigationBars)) { page(screen) }
                            androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                                .navigationBarsPadding().padding(top = 4.dp, bottom = if (withBar) 0.dp else 6.dp)) {
                                // 资料、记忆、工具箱里的几页：底下一排子标签换页（换页不算「进一页」，淡入淡出）
                                if (sub != null) com.jack.ai.ui.SubPageBar(sub, badge = { p ->
                                    if (p == com.jack.ai.ui.SubPage.REVIEW) state.cards.count { it.due <= System.currentTimeMillis() }.takeIf { it > 0 }?.toString() else null
                                }) { p ->
                                    // 退出中的旧页仍可能收到抬手，不能改写下一页或已清空的栈。
                                    if (subOf(stack.lastOrNull())?.group == p.group) {
                                        tabJump[0] = true
                                        stack[stack.lastIndex] = screenOf(p)
                                    }
                                }
                                if (withBar) androidx.compose.foundation.layout.Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 8.dp)) {
                                    com.jack.ai.ui.LiquidTabBar(tabs.map { t -> com.jack.ai.ui.TabItem(t.icon, t.barLabel, selected = t == tab) { openTab(t) } }, tabs.indexOf(tab))
                                }
                            }
                        } else page(screen)
                    }
                }
                // 工具执行前的确认（发邮件之类），在哪个页面都能弹出来
                state.confirm?.let { req ->
                    val source = state.conversations.firstOrNull { it.id == req.convId }
                    val origin = source?.takeIf { it.id != state.currentId || state.streamingIds.size > 1 }?.let {
                        if (it.projectId != null && state.project(it.projectId)?.isolated != false && it.projectId != state.currentProjectId) "隐私项目对话"
                        else "对话「${it.title.take(40)}」"
                    }
                    AlertDialog(
                        onDismissRequest = { vm.answerConfirm(req.id, false) },
                        // 点外面不算「取消」：手指碰一下空白处，Kavi 就当被拒了、白干一场。返回键和「取消」照常拒绝
                        properties = androidx.compose.ui.window.DialogProperties(dismissOnClickOutside = false),
                        title = { Text(req.title) },
                        text = {
                            androidx.compose.runtime.key(req.id) {
                                androidx.compose.foundation.layout.Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                                    val remaining = state.confirmations.size - 1
                                    val caption = listOfNotNull(origin, "另有 $remaining 项待确认".takeIf { remaining > 0 }).joinToString(" · ")
                                    if (caption.isNotEmpty()) Text(caption, Modifier.padding(bottom = 8.dp),
                                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                                    Text(req.body, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        },
                        confirmButton = {
                            androidx.compose.foundation.layout.Row {
                                // 这一类事以后都不问（只认这一类，设置里能撤销）
                                req.always?.let { TextButton(onClick = { vm.answerAlways(req) }) { Text("以后都允许") } }
                                TextButton(onClick = { vm.answerConfirm(req.id, true) }) { Text(req.action) }
                            }
                        },
                        dismissButton = { TextButton(onClick = { vm.answerConfirm(req.id, false) }) { Text("取消") } },
                    )
                }
                if (creatingProject) {
                    com.jack.ai.ui.ProjectDialog(null, onDismiss = { creatingProject = false }) { p ->
                        vm.saveProject(p)
                        creatingProject = false
                        stack.add(Screen.ProjectPage(p.id))
                    }
                }
                }
            }
        }
    }

    companion object {
        /** Kavi 自己（浏览器）把自己的文件交给聊天时带上的暗号：每次启动随机生成，别的 App 不知道，见 [sharedFromOutside]。 */
        val INTERNAL_TOKEN: String = java.util.UUID.randomUUID().toString()
        const val EXTRA_INTERNAL = "com.jack.ai.INTERNAL"
        /** 最后一次在前台（已解锁）的时间，跨页面重建保留。 */
        /** 上次用 Kavi 的时间（聊天页和浏览器共用）：离开超过 30 秒再回来才上锁，两边来回切不锁。 */
        var lastActive = 0L
        /** App 现在是否在眼前（Work 任务做完时据此决定要不要发通知）。 */
        private val visibleState = kotlinx.coroutines.flow.MutableStateFlow(false)
        internal val visibility: kotlinx.coroutines.flow.StateFlow<Boolean> = visibleState
        var visible: Boolean
            get() = visibleState.value
            set(value) { visibleState.value = value }

        const val ACTION_NEW_CHAT = "com.jack.ai.NEW_CHAT"
        const val ACTION_VOICE = "com.jack.ai.VOICE"
        const val ACTION_RECORD = "com.jack.ai.RECORD"
        const val ACTION_RECORD_STOP = "com.jack.ai.RECORD_STOP"
        const val ACTION_NEW_WORK = "com.jack.ai.NEW_WORK"
        const val ACTION_CAMERA = "com.jack.ai.CAMERA"
        const val ACTION_DOWNLOADS = "com.jack.ai.DOWNLOADS"
        const val ACTION_OPEN_TAB = "com.jack.ai.OPEN_TAB"
        const val ACTION_OPEN_CHAT = "com.jack.ai.OPEN_CHAT"
        const val ACTION_OPEN_WORKFLOW = "com.jack.ai.OPEN_WORKFLOW"
    }
}
