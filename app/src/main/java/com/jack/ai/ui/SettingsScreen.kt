package com.jack.ai.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.foundation.layout.offset
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Search
import com.jack.ai.data.endpoint
import com.jack.ai.data.hasAnyKey
import com.jack.ai.data.phoneDataOn
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jack.ai.ChatViewModel
import com.jack.ai.data.DEFAULT_BASE_URL
import com.jack.ai.data.COMPRESS_MAX
import com.jack.ai.data.COMPRESS_MIN
import kotlin.math.roundToInt
import com.jack.ai.data.ThinkLevel
import com.jack.ai.data.modelChoices
import com.jack.ai.data.costYuan
import androidx.compose.runtime.produceState
import com.jack.ai.data.Settings
import com.jack.ai.data.ThemeMode
import com.jack.ai.data.fullAuth
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    vm: ChatViewModel,
    settings: Settings,
    onBack: () -> Unit,
    onOpenSkills: () -> Unit,
    onOpenUsage: () -> Unit,
    canLock: () -> Boolean,
    startLook: Boolean = false,
    /** 直接打开的那一页（SettingsPage 的名字）。 */
    startPage: String? = null,
    onOpenTerminal: () -> Unit = {},
    onOpenGuide: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var keyInput by remember { mutableStateOf(settings.apiKey) }
    var showKey by remember { mutableStateOf(false) }
    var balance by remember { mutableStateOf<String?>(null) }
    // 自动查过余额的那把 Key（一开始就填着的不查）
    var checkedKey by remember { mutableStateOf(settings.apiKey) }
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    var confirmClear by remember { mutableStateOf(false) }
    var confirmRestore by remember { mutableStateOf<android.net.Uri?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri?.let { vm.exportBackup(it) }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        confirmRestore = uri
    }

    // null 是首页（分组列表）；还没填任何 Key 时直接打开 Key 那页
    var page by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(startPage?.let { n -> SettingsPage.entries.firstOrNull { it.name == n } }
        ?: if (startLook) SettingsPage.LOOK else if (settings.hasAnyKey()) null else SettingsPage.KEY) }
    // 从别处直接跳进某一页的：返回就回原来的地方，不先绕到设置首页
    var settingsQuery by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    // 从搜索点进「连接」时要直接展开的那一行（比如搜「邮箱」）
    var connectOpen by remember { mutableStateOf<String?>(null) }
    var from by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<SettingsPage?>(null) }
    fun jump(to: SettingsPage) {
        from = if (to == from) null else page
        page = to
    }
    val leave: () -> Unit = {
        if (from != null) { page = from; from = null }
        else if (page == null || (startPage != null && page?.name == startPage)) onBack() else page = null
    }
    androidx.activity.compose.BackHandler(enabled = page != null) { leave() }
    val homeScroll = rememberScrollState()
    val pageScroll = remember(page) { androidx.compose.foundation.ScrollState(0) }
    // 大标题收起的进度：0 是大标题完整露着，1 是滑到顶栏后面了（这时顶栏中间的小标题完全出来）
    val titlePx = with(androidx.compose.ui.platform.LocalDensity.current) { 40.dp.toPx() }
    val collapse = { ((if (page == null) homeScroll else pageScroll).value / titlePx).coerceIn(0f, 1f) }
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    // 和聊天页一样：内容从毛玻璃顶栏后面滚过去
    val glass = remember { dev.chrisbanes.haze.HazeState() }
    androidx.compose.runtime.CompositionLocalProvider(LocalGlass provides glass) {
    Scaffold(
        // 浅灰的底，上面一张张白卡片
        containerColor = plainListBg,
        topBar = {
            androidx.compose.material3.CenterAlignedTopAppBar(
                // 小标题：往下翻、大标题滑到顶栏后面时才淡出来（iOS 的大标题那样）
                title = { Text(page?.title ?: "设置", fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                    modifier = Modifier.graphicsLayer { alpha = collapse() }) },
                colors = androidx.compose.material3.TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = androidx.compose.ui.graphics.Color.Transparent, scrolledContainerColor = androidx.compose.ui.graphics.Color.Transparent),
                modifier = Modifier.glassBar(top = true),
                navigationIcon = {
                    CircleIconButton(Icons.AutoMirrored.Filled.ArrowBack, "返回", Modifier.padding(start = 12.dp)) { leave() }
                },
            )
        },
    ) { padding ->
        GlassSource(glass, Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxSize()
                .imePadding()
                .verticalScroll(if (page == null) homeScroll else pageScroll)
                .padding(padding)
                .padding(horizontal = if (page == null) listGutter else 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // 大标题：往下翻时淡出、轻轻往上收，顶栏里的小标题接着淡出来
            Text(page?.title ?: "设置", style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.padding(start = 4.dp).graphicsLayer {
                    val c = collapse()
                    alpha = 1f - c
                    val s = 1f - 0.08f * c
                    scaleX = s; scaleY = s
                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                })
            if (page == null) {
                // 搜设置：打「字体」「备份」「余额」这类词，直接列出在哪一页，不用一页页点进去找
                SearchField(settingsQuery, { settingsQuery = it }, Modifier.tourTarget("s-search"), placeholder = "搜设置，比如：字体、备份、余额")
                if (settingsQuery.isBlank()) SettingsHome(vm, settings, onPick = { page = it }, onOpenSkills = onOpenSkills, onOpenUsage = onOpenUsage)
                else SettingsResults(settingsQuery) { hit ->
                    when (hit.topic.key) {
                        "SKILLS" -> onOpenSkills()
                        "USAGE" -> onOpenUsage()
                        else -> SettingsPage.entries.firstOrNull { it.name == hit.topic.key }?.let { connectOpen = hit.row; page = it }
                    }
                }
            }
            // ---- 个性化 ----
            if (page == SettingsPage.PROFILE) Section {
                SettingField("怎么称呼你", settings.userName, "例如：Jack") { v ->
                    vm.updateSettings { it.copy(userName = v) }
                }
                SettingField("关于你", settings.aboutMe, "职业、兴趣、所在城市、正在做的事…AI 会参考这些来回答", minLines = 3) { v ->
                    vm.updateSettings { it.copy(aboutMe = v) }
                }
                SettingField("希望 AI 怎么回答", settings.replyStyle, "例如：像朋友一样聊天，轻松一点；正经做事时简洁、先给结论", minLines = 3) { v ->
                    vm.updateSettings { it.copy(replyStyle = v) }
                }
            }

            // ---- API Key ----
            if (page == SettingsPage.KEY) Section {
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = {
                        keyInput = it.trim()
                        vm.updateSettings { s -> s.copy(apiKey = keyInput) }
                    },
                    placeholder = { Text("sk-...") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        // 还没填：右边是「粘贴」，刚从 DeepSeek 网页复制回来点一下就好，不用长按输入框
                        if (keyInput.isEmpty()) TextButton(onClick = {
                            val clip = clipboard.getText()?.text?.trim().orEmpty()
                            if (clip.isEmpty()) android.widget.Toast.makeText(ctx, "剪贴板里没有文字", android.widget.Toast.LENGTH_SHORT).show()
                            else { keyInput = clip; vm.updateSettings { s -> s.copy(apiKey = clip) } }
                        }) { Text("粘贴") }
                        else TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "隐藏" else "显示") }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                // 填好（或粘贴）Key 停一会儿就自动查一次余额：马上知道这把 Key 能不能用，不用再去点「查余额」
                LaunchedEffect(keyInput) {
                    if (keyInput.length < 20 || keyInput == checkedKey) return@LaunchedEffect
                    kotlinx.coroutines.delay(800)
                    checkedKey = keyInput
                    balance = "正在检查这把 Key…"
                    balance = vm.checkBalance()
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = {
                        Links.open(ctx, "https://platform.deepseek.com/api_keys")
                    }) { Text("去获取 Key") }
                    OutlinedButton(onClick = {
                        balance = "查询中…"
                        scope.launch { balance = vm.checkBalance() }
                    }) { Text("查余额") }
                }
                balance?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                Text("这把 Key 也用来：语音输入、录音和视频转文字（没配硅基流动时）、认扫描件和图片里的字（1.5 元/1000 页）。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                // 话筒用谁转文字：手机系统的语音识别很多是 Google 的，国内连不上
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("语音输入用 Kavi 转文字")
                        val downloads by com.jack.ai.data.LocalModels.state.collectAsState()
                        val offline = remember(downloads) { com.jack.ai.api.LocalAsr.ready() }
                        Text(when {
                            settings.voiceInput == "system" -> "关着：用手机系统的语音识别（有的手机是 Google 的，国内连不上）"
                            offline -> "用手机上的离线模型转文字，不联网、不花钱"
                            else -> "Kavi 自己录音、用这把 Key 转文字，国内直连。约 0.4 元/小时，说一句不到 1 分钱"
                        }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = settings.voiceInput != "system", onCheckedChange = { on -> vm.updateSettings { it.copy(voiceInput = if (on) "kavi" else "system") } })
                }
                OfflineAsrRow()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("朗读用 DeepSeek 语音")
                        Text("比手机自带的朗读自然。1.5 元/万字符，一个汉字算 2 个（读 1000 字约 0.3 元）；关着用手机自带的，不花钱",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = settings.dsVoice, onCheckedChange = { on -> vm.updateSettings { it.copy(dsVoice = on) } })
                }
                if (settings.dsVoice) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("stella" to "女声", "tide" to "男声").forEach { (id, label) ->
                        FilterChip(selected = settings.dsVoiceId == id, onClick = { vm.updateSettings { it.copy(dsVoiceId = id) } }, label = { Text(label) })
                    }
                }
            }

            if (page == SettingsPage.PROVIDERS) Section {
                ProvidersSection(vm, settings.providers)
                FreePoolCard(settings)
            }

            if (page == SettingsPage.LOCAL) Section(hint = "装在手机上的向量模型：按意思找记忆、查事实库。不联网、不花钱；默认在硅基流动没配或连不上时用。") {
                LocalModelsSection(vm, settings)
            }

            if (page == SettingsPage.REMOTE) Section(hint = "在 iPhone、电脑上通过你自己的 ChatGPT 站点用这台手机上的 Kavi：记忆、文件、邮件、浏览器都在手机上。") {
                RemoteSection(vm, settings, openDevices = from == SettingsPage.HOST) { jump(SettingsPage.HOST) }
            }

            if (page == SettingsPage.HOST) HostCenter(vm, settings,
                onRemote = { jump(SettingsPage.REMOTE) }, onBackground = { jump(SettingsPage.BACKGROUND) })

            if (page == SettingsPage.CONNECT) Section(hint = "点开一项设置；连好之后只显示一行状态。") {
                ConnectionsSection(vm, settings, startOpen = connectOpen)
            }

            if (page == SettingsPage.PHONE) Section(hint = "让 Kavi 替你在别的 App 里点、输入、翻页（比如在微信里找聊天记录、在淘宝里搜东西）。只能操作你勾过的 App。") {
                PhoneControlSection(vm, settings)
            }

            if (page == SettingsPage.ASK) Section(hint = "随时叫出 Kavi，带上当前屏幕问：「这是什么」「帮我回这条」「这个值不值」。") {
                AskScreenSection(vm, settings)
            }

            if (page == SettingsPage.PHONEDATA) Section(hint = "每样单独开，默认都关着。") {
                PhoneDataSection(vm, settings)
            }

            if (page == SettingsPage.LINUX) Section(hint = "一个装在 App 里的小 Linux（Alpine）：Kavi 能在对话文件夹里跑命令、pip 装库、用 Node 和 git。系统包约 58 MB，第一次装时下载（来自开源项目 Mika 的固定版本，下载后核对校验值），装好后不联网也能用，解开后约占 230 MB。只支持 64 位手机。") {
                LinuxSandboxSection(vm, onOpenTerminal)
            }

            if (page == SettingsPage.FOLDERS) Section(hint = "授权给 Kavi 的文件夹：它能在里面找文件、拷进对话处理、把做好的文件存回去，搬和删之前先问你。别的地方它碰不到。") {
                PhoneFoldersSection(vm, settings)
            }

            // ---- 模型 ----
            if (page == SettingsPage.MODEL) Section {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    settings.modelChoices().forEach { c ->
                        FilterChip(
                            selected = settings.model == c.key,
                            onClick = { vm.updateSettings { it.copy(model = c.key) } },
                            label = { Text(c.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ThinkLevel.entries.forEach { lv ->
                        FilterChip(
                            selected = settings.thinking == lv,
                            onClick = { vm.updateSettings { it.copy(thinking = lv) } },
                            label = { Text(lv.labelFor(settings.endpoint())) },
                        )
                    }
                }
                // 备用模型：主模型出错、限流、没余额时按顺序换用
                val backups = settings.modelChoices().filter { it.key != settings.model }
                if (backups.isNotEmpty()) {
                    Column {
                        Text("备用模型（最多 ${com.jack.ai.data.MAX_FALLBACKS} 个）")
                        Text("主模型报错、限流、余额不足时，自动换成备用的接着答；换过以后 10 分钟内先用备用，之后再试主模型。按点的先后排顺序",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        backups.forEach { c ->
                            val pos = settings.fallbackModels.filter { it != settings.model }.indexOf(c.key)
                            FilterChip(
                                selected = pos >= 0,
                                onClick = {
                                    vm.updateSettings { st ->
                                        val cur = st.fallbackModels.filter { it != st.model }
                                        st.copy(fallbackModels = if (c.key in cur) cur - c.key else (cur + c.key).takeLast(com.jack.ai.data.MAX_FALLBACKS))
                                    }
                                },
                                label = { Text((if (pos >= 0) "${pos + 1}. " else "") + c.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            )
                        }
                    }
                }
                // 后台模型、子 agent 模型：不选时自动挑（有 DeepSeek Key 用 Flash）
                ModelPick(
                    title = "后台模型",
                    hint = "夜间整理、压缩长对话、交付前复核、定时任务、微信消息、思考摘要这些后台活用它。自动：有 DeepSeek Key 用 V4.1 Flash，否则用主模型",
                    auto = "自动", current = settings.backgroundModel, choices = settings.modelChoices(),
                ) { k -> vm.updateSettings { it.copy(backgroundModel = k) } }
                ModelPick(
                    title = "子 agent 模型",
                    hint = "分头做事时每个分身用它，出错也不换别的模型。自动：有 GPT-6 Luna 就用它，没有先用免费模型池，再用后台模型",
                    auto = "自动", current = settings.subagentModel, choices = settings.modelChoices(),
                ) { k -> vm.updateSettings { it.copy(subagentModel = k) } }
                // 思考摘要：思考时一行行小标题；回答出来后展开还是折叠
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("思考摘要")
                        Text("思考时把每段思考压成一行小标题显示出来。另请后台模型，每段花一点点钱",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = settings.thinkSummary, onCheckedChange = { on -> vm.updateSettings { it.copy(thinkSummary = on) } })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("回答出来后折叠思考摘要")
                        Text("关着时摘要一直展开在回答上面；原始思考总是收进「深度思考」",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = settings.summaryCollapsed, onCheckedChange = { on -> vm.updateSettings { it.copy(summaryCollapsed = on) } })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("空白页显示写文案的快捷入口")
                        Text("新对话里点一下就开始：写小红书笔记、产品介绍、发营销朋友圈",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = settings.bizStarts, onCheckedChange = { on -> vm.updateSettings { it.copy(bizStarts = on) } })
                }
            }

            // ---- 长对话 ----
            if (page == SettingsPage.COMPRESS) Section(hint = "对话用到这么多上下文时，较早的部分自动压缩成提要。越高记得越全、每次越贵；模型本身的上限比它低时，以模型为准。") {
                // 松手才生效：在设置页里上下翻时误碰一下不会改掉
                var draft by remember(settings.compressTokens) { mutableStateOf(settings.compressTokens / 1000f) }
                Text("${draft.toInt()}k", style = MaterialTheme.typography.titleMedium)
                Slider(
                    value = draft,
                    onValueChange = { draft = (it / 50).roundToInt() * 50f },
                    onValueChangeFinished = { vm.updateSettings { s -> s.copy(compressTokens = draft.toInt() * 1000) } },
                    valueRange = COMPRESS_MIN / 1000f..COMPRESS_MAX / 1000f,
                    steps = (COMPRESS_MAX - COMPRESS_MIN) / 50_000 - 1,
                )
            }

            // ---- 外观 ----
            if (page == SettingsPage.LOOK) {
                // 上面一台小手机：点下面的颜色，它（和整个 App）跟着变
                LookPreview(settings.bubbleAccent)
                SectionTitle("主题色")
                Section {
                    AccentDots(settings.accent) { id -> vm.updateSettings { it.copy(accent = id) } }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("我的气泡用主题色", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Switch(settings.bubbleAccent, { on -> vm.updateSettings { it.copy(bubbleAccent = on) } })
                    }
                }
                SectionTitle("模式")
                CheckList(ThemeMode.entries.map { it.label }, ThemeMode.entries.indexOf(settings.themeMode)) { i ->
                    vm.updateSettings { it.copy(themeMode = ThemeMode.entries[i]) }
                }
                SectionTitle("动效")
                Section {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("动态特效", style = MaterialTheme.typography.bodyLarge)
                            Text("极光、流光和卡片倾斜。关闭后首页建议可手动横滑。省电模式下自动暂停特效",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.width(12.dp))
                        Switch(settings.richMotion, { on -> vm.updateSettings { it.copy(richMotion = on) } })
                    }
                }
                SectionTitle("字体")
                Section { FontPicker(vm, settings.fontChoice) }
                SectionTitle("桌面图标")
            }
            if (page == SettingsPage.LOOK) Section {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    AppIcon.OPTIONS.forEach { o ->
                        val on = settings.appIcon == o.id
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.weight(1f).clip(Radii.m)
                                .border(if (on) 2.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                    Radii.m)
                                .clickable { if (!on) vm.updateSettings { it.copy(appIcon = o.id) } }
                                .padding(vertical = 10.dp),
                        ) {
                            AppIconTile(o.id, 44.dp)
                            Text(o.label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp), maxLines = 1)
                        }
                    }
                }
                Text("换了以后，桌面上的图标要过几秒才变；有的手机会把它挪到最后一页，或者要重新拖回原来的位置。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("字体大小（${(settings.fontScale * 100).toInt()}%）", style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                var scale by remember { mutableStateOf(settings.fontScale) }
                Slider(
                    value = scale,
                    onValueChange = { scale = it },
                    onValueChangeFinished = { vm.updateSettings { s -> s.copy(fontScale = scale) } },
                    valueRange = 0.85f..1.3f,
                    steps = 8,
                )
                if (com.jack.ai.Edition.browser) Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("链接用 Kavi 浏览器打开")
                        Text(
                            if (settings.linksInApp) "回答和设置里的网页链接在 Kavi 浏览器里打开" else "网页链接交给手机的系统浏览器",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = settings.linksInApp, onCheckedChange = { on -> vm.updateSettings { it.copy(linksInApp = on) } })
                }
            }

            // ---- 隐私和数据 ----
            if (page == SettingsPage.PRIVACY) Section {
                // 为开应用锁去设了锁屏：回来时已经能锁了，就替他把开关打开，不用再点一次
                var lockPending by remember { mutableStateOf(false) }
                androidx.lifecycle.compose.LifecycleResumeEffect(lockPending) {
                    if (lockPending && canLock()) { lockPending = false; vm.updateSettings { it.copy(appLock = true) } }
                    onPauseOrDispose { }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("应用锁")
                    }
                    Switch(
                        checked = settings.appLock,
                        onCheckedChange = { on ->
                            if (on && !canLock()) {
                                // 直接打开系统里设锁屏密码的那页，设好回来再打开开关
                                Toast.makeText(ctx, "先给手机设个锁屏密码或指纹，设好回来就自动打开", Toast.LENGTH_LONG).show()
                                lockPending = true
                                val go = if (android.os.Build.VERSION.SDK_INT >= 30)
                                    android.content.Intent(android.provider.Settings.ACTION_BIOMETRIC_ENROLL).putExtra(
                                        android.provider.Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED,
                                        androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK or androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                                else android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)
                                runCatching { ctx.startActivity(go) }.onFailure {
                                    runCatching { ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_SECURITY_SETTINGS)) }
                                }
                            } else {
                                vm.updateSettings { it.copy(appLock = on) }
                            }
                        },
                    )
                }
                FullAuthRow(vm, settings)
                AllowRulesRow(vm, settings)
                MemoryResetRow(vm)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        val date = java.text.SimpleDateFormat("yyyyMMdd", Locale.US).format(java.util.Date())
                        exportLauncher.launch("Kavi备份-$date.zip")
                    }) { Text("备份") }
                    OutlinedButton(onClick = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) }) {
                        Text("恢复")
                    }
                }
                Text(
                    "换手机时，系统自带的迁移不会带走 Kavi 的设置。用这里的「备份」导出、在新手机上「恢复」，聊天和普通设置都会回来；Key、令牌、邮箱授权码不在备份里，要重新填。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // ---- 高级 ----
            if (page == SettingsPage.LEGAL) Section {
                LegalSection()
            }

            if (page == SettingsPage.BACKGROUND) BackgroundRunSection()

            if (page == SettingsPage.UPDATE) Section {
                UpdateSection(vm, settings)
            }

            if (page == SettingsPage.ADVANCED) Section {
                // 新手教学：分阶段的新手任务；聊天页的界面引导也能从头再看
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("新手教学")
                        Text("分几个阶段学怎么用 Kavi：发图发文件、做文档、记住你、定时做事、替你动手", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = onOpenGuide) { Text("打开") }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("界面引导")
                        Text("回到聊天页，一步一步看常用的地方", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = { Tour.replay = true; onBack() }) { Text("再看一遍") }
                }
                var url by remember { mutableStateOf(settings.baseUrl) }
                OutlinedTextField(
                    value = url,
                    onValueChange = {
                        url = it.trim()
                        vm.updateSettings { s -> s.copy(baseUrl = url.ifBlank { DEFAULT_BASE_URL }) }
                    },
                    label = { Text("接口地址") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "一般不用改。默认 $DEFAULT_BASE_URL",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { confirmClear = true },
                    colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("清空全部聊天记录") }
            }

            Spacer(Modifier.height(24.dp))
        }
        }
    }
    }

    confirmRestore?.let { uri ->
        AlertDialog(
            onDismissRequest = { confirmRestore = null },
            title = { Text("从备份恢复？") },
            text = { Text("现在手机上的聊天记录、项目、记忆和设置会被备份里的内容替换。") },
            confirmButton = {
                TextButton(onClick = { vm.importBackup(uri); confirmRestore = null }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = { confirmRestore = null }) { Text("取消") } },
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空全部聊天记录？") },
            text = { Text("所有对话都会被永久删除，无法恢复。") },
            confirmButton = { TextButton(onClick = { vm.clearAll(); confirmClear = false }) { Text("清空") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
        )
    }
    // 第一次打开设置首页：带一遍搜索和模型在哪
    if (page == null) androidx.compose.runtime.LaunchedEffect(Unit) { Tour.autoStart(ctx, Tour.SETTINGS, settings.tourAsked) }
    androidx.activity.compose.BackHandler(enabled = Tour.step >= 0 && Tour.name == Tour.SETTINGS) { Tour.step = -1 }
    TourOverlay(Tour.SETTINGS)
}

@Composable
private fun SettingField(
    label: String,
    value: String,
    placeholder: String,
    minLines: Int = 1,
    onChange: (String) -> Unit,
) {
    var text by remember { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; onChange(it) },
        label = if (label.isNotEmpty()) ({ Text(label) }) else null,
        placeholder = { Text(placeholder) },
        singleLine = minLines == 1,
        minLines = minLines,
        maxLines = if (minLines == 1) 1 else 10,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** 子页里的一组设置：一张白卡片装内容，说明写在卡片下面（标题在顶栏上）。 */
@Composable
private fun Section(hint: String? = null, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        androidx.compose.material3.Surface(
            shape = Radii.l,
            color = plainCard,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                content()
            }
        }
        hint?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 6.dp))
        }
    }
}

/** 完全授权：开着时发邮件、删邮件、删表格这类操作不再弹窗确认。可以开 1 小时，到点自动关。 */
@Composable
private fun FullAuthRow(vm: ChatViewModel, settings: Settings) {
    // 到点时刷新一下，让开关自己变回关
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(settings.fullAuthUntil, tick) {
        val wait = settings.fullAuthUntil - System.currentTimeMillis()
        if (wait > 0 && settings.fullAuthUntil != Long.MAX_VALUE) {
            kotlinx.coroutines.delay(wait + 500)
            tick++
        }
    }
    val on = tick >= 0 && settings.fullAuth
    var asking by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("完全授权")
            Text(
                when {
                    !on -> "发邮件、删除等操作前弹窗确认"
                    settings.fullAuthUntil == Long.MAX_VALUE -> "已开启：所有操作不再确认，直接执行"
                    else -> "已开启，" + java.text.SimpleDateFormat("HH:mm", Locale.CHINA).format(java.util.Date(settings.fullAuthUntil)) + " 自动关闭"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (on) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = on,
            onCheckedChange = { want ->
                if (want) asking = true else vm.updateSettings { it.copy(fullAuthUntil = 0) }
            },
        )
    }
    if (asking) {
        val grant = { until: Long -> vm.updateSettings { it.copy(fullAuthUntil = until) }; asking = false }
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("开启完全授权？") },
            text = {
                Text("开启后，发邮件、删除和移动邮件、清空已删除、删除表格这些操作都不再弹窗确认，AI 会直接执行，定时任务在后台也能做。\n\n" +
                    "风险：AI 会读你的邮件，如果有人在邮件里藏了指令，可能骗它去删信、移信，没有弹窗替你拦着。" +
                    "只有一种情况仍会弹窗：读过邮件或网页之后，发信给你从没发过的地址。建议只在需要时打开，用完就关。")
            },
            confirmButton = {
                Row {
                    TextButton(onClick = { grant(Long.MAX_VALUE) }) { Text("一直开着") }
                    TextButton(onClick = { grant(System.currentTimeMillis() + 3_600_000L) }) { Text("开 1 小时") }
                }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("取消") } },
        )
    }
}

/** 设置里的一页：首页上的一行，点进去是原来那一块设置。 */
private enum class SettingsPage(val title: String) {
    PROFILE("个性化"), KEY("DeepSeek API Key"), PROVIDERS("其他模型服务"), MODEL("模型和思考"), LOCAL("本地模型"),
    COMPRESS("长对话自动压缩"), CONNECT("连接"), REMOTE("远程连接"), HOST("Kavi Host"), PHONE("操作其他 App"), ASK("问这一屏"),
    PHONEDATA("手机数据"), FOLDERS("手机文件夹"), LOOK("外观"), BACKGROUND("后台运行与续航"), PRIVACY("隐私和数据"), UPDATE("版本更新"), ADVANCED("高级"),
    LINUX("Linux 沙箱"), LEGAL("用户协议和隐私政策"),
}

/** 首页上的一行：图标、名字、右边灰字的当前状态（warn 时标红），点了进子页或跳到别的页面。 */
private class SettingsEntry(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val title: String,
    val value: String? = null,
    val warn: Boolean = false,
    val onClick: () -> Unit,
)

/** 设置首页：像 ChatGPT 那样分几组，每组一张圆角卡片，一行一个入口。 */
@Composable
private fun SettingsHome(
    vm: ChatViewModel,
    settings: Settings,
    onPick: (SettingsPage) -> Unit,
    onOpenSkills: () -> Unit,
    onOpenUsage: () -> Unit,
) {
    val monthSpent by produceState<Double?>(null) {
        val month = java.text.SimpleDateFormat("yyyy-MM", Locale.US).format(java.util.Date())
        value = vm.loadUsage().filter { it.date.startsWith(month) }.sumOf { it.costYuan() ?: 0.0 }
    }
    fun go(p: SettingsPage, icon: androidx.compose.ui.graphics.vector.ImageVector, value: String? = null, warn: Boolean = false) =
        SettingsEntry(icon, p.title, value, warn) { onPick(p) }
    val noKey = !settings.hasAnyKey()
    val model = settings.modelChoices().firstOrNull { it.key == settings.model }?.label
    // 最上面一张用量卡：本月花了多少、预算和额度用到哪了，点进统计
    UsageSummaryCard(settings, monthSpent, onOpenUsage)
    SettingsGroup(order = 1, title = "关于你", listOf(
        go(SettingsPage.PROFILE, Icons.Default.Person, settings.userName.ifBlank { "未设置" }),
    ))
    Box(Modifier.tourTarget("s-model")) { SettingsGroup(order = 2, title = "模型", listOf(
        go(SettingsPage.KEY, AppIcons.Key, if (settings.apiKey.isNotBlank()) "已填" else "未填", warn = noKey),
        go(SettingsPage.PROVIDERS, AppIcons.Cloud, if (settings.providers.isEmpty()) "未添加" else "${settings.providers.size} 个"),
        go(SettingsPage.MODEL, AppIcons.Brain, listOfNotNull(model, settings.thinking.labelFor(settings.endpoint())).joinToString(" · ")),
        go(SettingsPage.LOCAL, AppIcons.Chip),
        go(SettingsPage.COMPRESS, AppIcons.Compress, "${settings.compressTokens / 1000}k"),
    )) }
    // 正式版没有的功能不显示入口（见 Edition）
    SettingsGroup(order = 3, title = "Kavi 能用的", listOfNotNull(
        go(SettingsPage.CONNECT, AppIcons.Globe),
        SettingsEntry(Icons.Default.Build, "技能", onClick = onOpenSkills),
        if (com.jack.ai.Edition.linux) go(SettingsPage.LINUX, AppIcons.Terminal, if (settings.linuxSandbox) "已装" else "未装") else null,
        go(SettingsPage.REMOTE, AppIcons.Share),
        go(SettingsPage.HOST, AppIcons.Computer, "私人主机"),
    ))
    SettingsGroup(order = 4, title = "手机", listOfNotNull(
        if (com.jack.ai.Edition.phoneControl) go(SettingsPage.PHONE, AppIcons.Phone, if (settings.phoneApps.isEmpty()) "未开启" else "${settings.phoneApps.size} 个 App") else null,
        go(SettingsPage.ASK, Icons.Default.Search),
        go(SettingsPage.PHONEDATA, Icons.AutoMirrored.Filled.List, if (settings.phoneDataOn) "已开" else "全关"),
        go(SettingsPage.FOLDERS, AppIcons.Folder, if (settings.phoneFolders.isEmpty()) "未授权" else "${settings.phoneFolders.size} 个"),
    ))
    SettingsGroup(order = 5, title = "应用", listOfNotNull(
        go(SettingsPage.LOOK, AppIcons.Moon, settings.themeMode.label),
        go(SettingsPage.BACKGROUND, AppIcons.Battery, rememberBackgroundMode()),
        // 花费和额度已经在最上面的用量卡里了，这一行不再重复
        SettingsEntry(AppIcons.Chart, "统计", onClick = onOpenUsage),
        go(SettingsPage.PRIVACY, Icons.Default.Lock, when {
            settings.fullAuth -> "完全授权开着"
            settings.appLock -> "应用锁开着"
            else -> null
        }, warn = settings.fullAuth),
        if (com.jack.ai.Edition.selfUpdate) go(SettingsPage.UPDATE, AppIcons.Download) else null,
        go(SettingsPage.ADVANCED, Icons.Default.Settings),
        go(SettingsPage.LEGAL, AppIcons.File),
    ))
    // 最底下：版本号，灰色小字居中
    Text("Kavi v${com.jack.ai.BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.outline, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 8.dp))
}

/** 设置搜索的结果：一张卡片，一行一页，下面灰字写是因为哪个词搜到的；正式版没有的页不列。 */
@Composable
private fun SettingsResults(query: String, onOpen: (SettingsHit) -> Unit) {
    val hidden = setOfNotNull(
        "PHONE".takeIf { !com.jack.ai.Edition.phoneControl }, "LINUX".takeIf { !com.jack.ai.Edition.linux },
        "UPDATE".takeIf { !com.jack.ai.Edition.selfUpdate },
    )
    val hits = remember(query) { searchSettings(query).filter { it.topic.key !in hidden } }
    val colors = MaterialTheme.colorScheme
    if (hits.isEmpty()) {
        Text("没找到「${query.trim()}」相关的设置。换个说法试试，或者直接问 Kavi：它能帮你改设置。",
            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(horizontal = 8.dp))
        return
    }
    androidx.compose.material3.Surface(shape = Radii.l, color = plainCard, modifier = Modifier.fillMaxWidth()) {
        Column {
            hits.forEachIndexed { i, h ->
                if (i > 0) androidx.compose.material3.HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.5.dp, color = colors.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().clickable { onOpen(h) }.heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(h.topic.title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        (h.row ?: h.word)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1) }
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * 一组入口（学 Mika 的简约列表）：灰色小标题，下面一张白卡片，不描边；行和行之间一道从文字起头的细线。
 * 图标是素色线条；右边的当前状态最多占一行的四成多，再长只省略状态，名字不被挤没。
 */
@Composable
private fun SettingsGroup(order: Int = 0, title: String, entries: List<SettingsEntry>) {
    val colors = MaterialTheme.colorScheme
    // 设置首页的几组一组接一组浮上来
    Column(Modifier.fillMaxWidth().appear(order, rise = 8)) {
        ListGroupHeading(title, Modifier.padding(start = 4.dp, bottom = 8.dp))
        androidx.compose.material3.Surface(shape = Radii.l, color = plainCard, modifier = Modifier.fillMaxWidth()) {
            androidx.compose.foundation.layout.BoxWithConstraints {
                val compact = maxWidth < 340.dp * androidx.compose.ui.platform.LocalDensity.current.fontScale
                val valueMax = maxWidth * 0.34f
                Column {
                    entries.forEachIndexed { i, e ->
                        // 细线从文字起头：左边距 16 + 图标 36 + 间距 12
                        if (i > 0) androidx.compose.material3.HorizontalDivider(Modifier.padding(start = 64.dp), thickness = 0.5.dp,
                            color = colors.outlineVariant)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable(onClick = e.onClick).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        ) {
                            ListGlyph(e.icon)
                            Spacer(Modifier.size(12.dp))
                            val value = e.value?.takeIf { it.isNotBlank() }
                            val stack = compact || e.warn
                            val tint = if (e.warn) colors.error else colors.onSurfaceVariant
                            Column(Modifier.weight(1f)) {
                                Text(e.title, style = MaterialTheme.typography.bodyLarge)
                                if (stack && value != null) Text(value, style = MaterialTheme.typography.bodyMedium,
                                    color = tint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            if (!stack && value != null) Text(value, style = MaterialTheme.typography.bodyMedium, color = tint,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp).widthIn(max = valueMax))
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.padding(start = 4.dp).size(18.dp), tint = colors.outline)
                        }
                    }
                }
            }
        }
    }
}


/** 隐私和数据里的「重置记忆」：清掉关于你的，留下做事的经验；7 天内能恢复。 */
@Composable
private fun MemoryResetRow(vm: ChatViewModel) {
    val ctx = androidx.compose.ui.platform.LocalContext.current.applicationContext
    var asking by remember { mutableStateOf(false) }
    var withChat by remember { mutableStateOf(false) }
    var refresh by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    // 重置、恢复是在后台做的：做完记忆列表会变，跟着它重查一次
    val memories = vm.state.collectAsState().value.memories
    val backup by androidx.compose.runtime.produceState<com.jack.ai.data.memory.MemoryReset.Backup?>(null, refresh, memories) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.jack.ai.data.memory.MemoryReset.latest(ctx) }
    }
    val day = remember { java.text.SimpleDateFormat("M月d日 HH:mm", Locale.CHINA) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("重置记忆")
                Text("忘掉关于你的一切，从头认识你；浏览器、手机操作的经验都留着。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedButton(onClick = { withChat = false; asking = true }) { Text("重置") }
        }
        backup?.let { b ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${day.format(java.util.Date(b.at))} 重置过，${day.format(java.util.Date(b.expiresAt))} 前能恢复", Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { vm.restoreMemory(); refresh++ }) { Text("恢复") }
            }
        }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("重置 Kavi 的记忆？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("会清掉：关于你的记忆（常记、深处、作废的、历史版本）、心里挂着的事、最近聊过什么的经历、夜间整理记录。")
                    Text("会留着：浏览器流程和手机流程、网站和 App 备忘、技能、事实库、做事经验，聊天记录也不删。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Checkbox(withChat, { withChat = it })
                        Text("各个对话、项目里的记忆也一起清", style = MaterialTheme.typography.bodyMedium)
                    }
                    Text("清掉的先存 ${com.jack.ai.data.memory.MemoryReset.KEEP_DAYS} 天，这期间能在这里恢复（会换掉重置后新记下的），之后自动删掉。",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = { TextButton(onClick = { vm.resetMemory(withChat); asking = false; refresh++ }) { Text("重置", color = MaterialTheme.colorScheme.error) } },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("取消") } },
        )
    }
}


/** 确认卡片上点过「以后都允许」的那几类事：列出来，点「撤销」以后又会问。 */
@Composable
private fun AllowRulesRow(vm: ChatViewModel, settings: com.jack.ai.data.Settings) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text("以后都允许的事")
        if (settings.alwaysAllow.isEmpty()) Text("还没有。Kavi 问「要不要发送、提交」时点「以后都允许」，同一类事以后就不再问（花钱的、删除的不在此列）。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        settings.alwaysAllow.sortedByDescending { it.at }.forEach { r ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(r.label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { vm.revokeAllow(r.key) }) { Text("撤销") }
            }
        }
    }
}

/** Linux 沙箱：状态、装上（带进度）、删掉。 */
@Composable
private fun LinuxSandboxSection(vm: ChatViewModel, onTerminal: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val status by com.jack.ai.data.phone.LinuxSandbox.status.collectAsState()
    LaunchedEffect(Unit) { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.jack.ai.data.phone.LinuxSandbox.refresh(ctx) } }
    var used by remember { mutableStateOf(0L) }
    LaunchedEffect(status) {
        if (status is com.jack.ai.data.phone.LinuxSandbox.Status.Ready) used = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.jack.ai.data.phone.LinuxSandbox.usedBytes(ctx) }
        // 设置里的开关跟着实际状态走（装好了才给模型 run_shell）
        val ready = status is com.jack.ai.data.phone.LinuxSandbox.Status.Ready
        if (status != null && status !is com.jack.ai.data.phone.LinuxSandbox.Status.Installing) vm.updateSettings { if (it.linuxSandbox == ready) it else it.copy(linuxSandbox = ready) }
    }
    var confirmRemove by remember { mutableStateOf(false) }
    val s = status
    Text(when (s) {
        null -> "正在检查…"
        is com.jack.ai.data.phone.LinuxSandbox.Status.Unsupported -> s.why
        com.jack.ai.data.phone.LinuxSandbox.Status.NotInstalled -> "还没装"
        is com.jack.ai.data.phone.LinuxSandbox.Status.Installing -> "${s.step}（${s.percent}%）"
        com.jack.ai.data.phone.LinuxSandbox.Status.Ready -> "已装好，占 ${used shr 20} MB。聊天里说「用命令行……」「pip 装个……」Kavi 就会用它"
        is com.jack.ai.data.phone.LinuxSandbox.Status.Broken -> "没装好：${s.why}"
    })
    if (s is com.jack.ai.data.phone.LinuxSandbox.Status.Installing) {
        androidx.compose.material3.LinearProgressIndicator(progress = { s.percent / 100f }, modifier = Modifier.fillMaxWidth())
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (s == com.jack.ai.data.phone.LinuxSandbox.Status.NotInstalled || s is com.jack.ai.data.phone.LinuxSandbox.Status.Broken) {
            androidx.compose.material3.Button(onClick = {
                // 装在 App 级的协程里：退出设置页也接着下
                com.jack.ai.data.phone.LinuxSandbox.startInstall(ctx, com.jack.ai.api.sharedHttp) { vm.updateSettings { it.copy(linuxSandbox = true) } }
            }) { Text(if (s is com.jack.ai.data.phone.LinuxSandbox.Status.Broken) "重新装" else "下载并安装（约 58 MB）") }
        }
        if (s == com.jack.ai.data.phone.LinuxSandbox.Status.Ready) {
            androidx.compose.material3.Button(onClick = { onTerminal() }) { Text("打开终端") }
        }
        if (s == com.jack.ai.data.phone.LinuxSandbox.Status.Ready || s is com.jack.ai.data.phone.LinuxSandbox.Status.Broken) {
            OutlinedButton(onClick = { confirmRemove = true }) { Text("删掉沙箱") }
        }
    }
    var licenses by remember { mutableStateOf(false) }
    TextButton(onClick = { licenses = true }) { Text("许可与源码") }
    if (licenses) {
        val text = remember {
            listOf("README.md", "GPL-2.0.txt", "LGPL-3.0.txt", "GPL-3.0.txt").joinToString("\n\n————————\n\n") { name ->
                runCatching { ctx.assets.open("licenses/mika-sandbox/$name").bufferedReader().use { it.readText() } }.getOrDefault("")
            }
        }
        AlertDialog(
            onDismissRequest = { licenses = false },
            title = { Text("Linux 沙箱的许可与源码") },
            text = { Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { licenses = false }) { Text("关闭") } },
        )
    }
    if (confirmRemove) AlertDialog(
        onDismissRequest = { confirmRemove = false },
        title = { Text("删掉 Linux 沙箱？") },
        text = { Text("沙箱里装过的库、软件都会删掉，对话文件夹里的文件不动。以后要用再装一次（重新下载）。") },
        confirmButton = { TextButton(onClick = { confirmRemove = false; scope.launch { com.jack.ai.data.phone.LinuxSandbox.remove(ctx) } }) { Text("删掉") } },
        dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text("取消") } },
    )
}

/** 外观页顶上的小手机：屏幕里一个 Kavi 头像、一段对方的话、两条自己的气泡，边框和气泡跟着主题色变（颜色渐变过去）。 */
@Composable
private fun LookPreview(bubbleAccent: Boolean) {
    val colors = MaterialTheme.colorScheme
    val accent by androidx.compose.animation.animateColorAsState(colors.primary, tween(Motion.PAGE), label = "accent")
    val mine = if (bubbleAccent) accent else colors.surfaceContainerHighest
    val gray = colors.surfaceContainerHigh
    Box(Modifier.fillMaxWidth().padding(top = 4.dp), contentAlignment = Alignment.TopCenter) {
        // 手机下半截藏起来，只露上面，像从卡片里探出头
        Box(Modifier.size(width = 150.dp, height = 176.dp).clipToBounds()) {
            Column(
                Modifier.size(width = 150.dp, height = 220.dp)
                    .border(2.5.dp, accent, RoundedCornerShape(30.dp))
                    .padding(6.dp).clip(RoundedCornerShape(25.dp)).background(colors.background)
                    .padding(horizontal = 10.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AppIconTile(LocalAppIcon.current, 26.dp)
                Text("Kavi", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                Box(Modifier.fillMaxWidth(0.82f).height(12.dp).clip(CircleShape).background(gray).align(Alignment.Start))
                Box(Modifier.fillMaxWidth(0.7f).height(26.dp).clip(Radii.bubbleMine).background(mine).align(Alignment.End))
                Box(Modifier.fillMaxWidth(0.6f).height(12.dp).clip(CircleShape).background(gray).align(Alignment.Start))
                Box(Modifier.fillMaxWidth(0.5f).height(18.dp).clip(Radii.bubbleMine).background(mine).align(Alignment.End))
            }
        }
    }
}

/** 主题色：一排可以横着滑的圆点，选中的外面套一圈。 */
@Composable
private fun AccentDots(selected: String, onPick: (String) -> Unit) {
    val dark = isDarkSurface
    val haptics = rememberHaptics()
    // 一排放下全部颜色：屏幕窄就把圆点缩小，不让最后一个被切掉一半
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    val dot = minOf(44.dp, (maxWidth - 6.dp * (ACCENTS.size - 1)) / ACCENTS.size)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        ACCENTS.forEach { a ->
            val on = a.id == selected
            val ring by androidx.compose.animation.animateColorAsState(if (on) MaterialTheme.colorScheme.onSurface else Color.Transparent, tween(Motion.QUICK), label = "ring")
            Box(
                Modifier.size(dot).clip(CircleShape).border(2.dp, ring, CircleShape)
                    .clickable { if (!on) { haptics.tick(); onPick(a.id) } }.padding(dot / 9)
                    .clip(CircleShape).background(Color(if (dark) a.dark.first else a.light.first))
                    .semantics { contentDescription = a.label },
            )
        }
    }
    }
}

/** 分组上面的小标题（卡片外面、灰色小字）。 */
@Composable
private fun SectionTitle(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp).offset(y = 6.dp))
}

/** 一张卡片里几行单选，选中的那行末尾打勾。 */
@Composable
private fun CheckList(labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    androidx.compose.material3.Surface(
        shape = Radii.l,
        color = plainCard,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            labels.forEachIndexed { i, label ->
                if (i > 0) androidx.compose.material3.HorizontalDivider(Modifier.padding(start = 16.dp), thickness = 0.5.dp, color = colors.outlineVariant)
                Row(
                    Modifier.fillMaxWidth().clickable { if (i != selected) onPick(i) }.heightIn(min = 52.dp).padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    androidx.compose.animation.AnimatedVisibility(i == selected, enter = androidx.compose.animation.scaleIn() + androidx.compose.animation.fadeIn(),
                        exit = androidx.compose.animation.fadeOut()) {
                        Icon(Icons.Default.Check, "已选", Modifier.size(20.dp), tint = colors.primary)
                    }
                }
            }
        }
    }
}

/** 选一个模型，第一个选项是「自动」（存成空字符串）。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ModelPick(title: String, hint: String, auto: String, current: String, choices: List<com.jack.ai.data.ModelChoice>, onPick: (String) -> Unit) {
    val valid = current.isBlank() || choices.any { it.key == current }
    Column {
        Text(title)
        Text(if (valid) hint else "$hint。之前选的模型已经不在了，现在用主模型",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = current.isBlank(), onClick = { onPick("") }, label = { Text(auto) })
        choices.forEach { c ->
            FilterChip(
                selected = current == c.key,
                onClick = { onPick(c.key) },
                label = { Text(c.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
    }
}

/**
 * 选字体：每一项用它自己的字写一行样字，看着挑。跟随系统、宋体、手机里自带的（扫 /system/fonts 这些地方）、自己导入的。
 */
@Composable
private fun FontPicker(vm: ChatViewModel, current: String) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var refresh by remember { mutableStateOf(0) }
    val choices by androidx.compose.runtime.produceState(emptyList<AppFonts.Choice>(), refresh) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            listOf(AppFonts.Choice("", "跟随系统"), AppFonts.Choice("serif", "宋体")) + AppFonts.scanSystem() + AppFonts.scanImported(ctx)
        }
    }
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val id = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { AppFonts.import(ctx, uri) }
            if (id == null) Toast.makeText(ctx, "这个文件不是能用的字体（要 .ttf 或 .otf）", Toast.LENGTH_LONG).show()
            else { refresh++; vm.updateSettings { it.copy(fontChoice = id) } }
        }
    }
    val colors = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        choices.forEach { c ->
            val on = c.id == current
            val family = remember(c.id) { if (c.id.isEmpty()) null else AppFonts.family(ctx, c.id) }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().clip(Radii.m)
                    .background(if (on) colors.onSurface.copy(alpha = 0.06f) else androidx.compose.ui.graphics.Color.Transparent)
                    .clickable { if (!on) { haptics.select(); vm.updateSettings { it.copy(fontChoice = c.id) } } }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(c.label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1)
                    // 样字用这个字体本身写
                    Text("你好，今天想聊点什么？Aa 123", style = MaterialTheme.typography.bodyLarge.copy(fontFamily = family ?: androidx.compose.ui.text.font.FontFamily.Default),
                        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                if (c.id.startsWith("file:")) IconButton(onClick = {
                    AppFonts.importedDir(ctx).resolve(c.id.removePrefix("file:")).delete()
                    if (on) vm.updateSettings { it.copy(fontChoice = "") }
                    refresh++
                }) { Icon(Icons.Default.Close, "删掉这个字体", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
                if (on) Icon(Icons.Default.Check, "正在用", Modifier.size(20.dp), tint = colors.primary)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
            OutlinedButton(onClick = { pick.launch(arrayOf("font/ttf", "font/otf", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream", "*/*")) }) {
                Text("导入字体文件")
            }
        }
        Text("「跟随系统」在有些手机上和系统界面的字不一样（换字体主题只换了老式控件）；那就在上面选手机里自带的那款，比如 MiSans、HarmonyOS Sans、OPPO Sans。也可以导入下载的 .ttf / .otf。",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

/**
 * 设置首页最上面的用量卡：本月花了多少（大字），设了预算和额度的各一条细进度条、多久后恢复；右上角「统计」点进去看明细。
 */
@Composable
private fun UsageSummaryCard(settings: Settings, monthSpent: Double?, onOpenUsage: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val colors = MaterialTheme.colorScheme
    val now = System.currentTimeMillis()
    val windows = remember(settings) { com.jack.ai.data.Quota.windows(ctx, settings).filter { it.limit > 0 } }
    androidx.compose.material3.Surface(
        onClick = onOpenUsage,
        shape = Radii.l,
        color = plainCard,
        modifier = Modifier.fillMaxWidth().appear(0, rise = 8),
    ) {
        Column(Modifier.padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text("本月", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    Text(monthSpent?.let { yuan(it) } ?: "…", style = MaterialTheme.typography.headlineSmall.tabular)
                }
                Text("统计 ›", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            }
            val budget = settings.monthlyBudget
            if (budget > 0 && monthSpent != null) {
                val f = (monthSpent / budget).toFloat()
                UsageLine("预算 ${yuan(budget)}", "${(f * 100).toInt().coerceAtMost(999)}%", f,
                    if (f >= 1f) colors.error else colors.primary, null)
            }
            windows.forEach { w ->
                UsageLine(w.label, "${(w.fraction * 100).toInt()}%", w.fraction,
                    if (w.over) colors.error else if (w.fraction >= 0.8f) Hue.AMBER.color else colors.primary,
                    if (w.start <= 0) "还没开始计时" else com.jack.ai.data.Quota.resetText(w.resetAt, now) + "恢复")
            }
            if (budget <= 0 && windows.isEmpty()) Text("还没设预算和额度，点这里去统计页设置。",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun UsageLine(label: String, value: String, fraction: Float, color: androidx.compose.ui.graphics.Color, note: String?) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(value, style = MaterialTheme.typography.bodyMedium.tabular, color = colors.onSurfaceVariant)
        }
        SoftBar(fraction, color)
        if (note != null) Text(note, style = MaterialTheme.typography.labelSmall, color = colors.outline)
    }
}

/**
 * 离线语音识别（SenseVoice）：没下就给一个「下载」，下着显示进度，下好了说一声。
 * 下好以后语音输入、语音对话、录音纪要都在手机上转文字（Transcriber 优先用它）。也能在 设置 → 本地模型 里管理。
 */
@Composable
private fun OfflineAsrRow() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val downloads by com.jack.ai.data.LocalModels.state.collectAsState()
    val m = com.jack.ai.data.LocalModels.SENSEVOICE
    val d = downloads[m.id]
    val ready = remember(downloads) { com.jack.ai.data.LocalModels.ready(ctx, m) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().clip(Radii.m).background(colors.onSurface.copy(alpha = 0.04f)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("离线语音识别", fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
        when {
            ready -> Text("已下载：语音输入、语音对话、录音纪要都在手机上转文字，不联网、不用 Key、不花钱。",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            d?.running == true -> {
                val p = if (d.total > 0) d.done.toFloat() / d.total else 0f
                SoftBar(p, colors.primary)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("下载中 ${com.jack.ai.data.LocalModels.mb(d.done)} / ${com.jack.ai.data.LocalModels.mb(d.total)}",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { com.jack.ai.data.LocalModels.pause(m) }) { Text("暂停") }
                }
            }
            else -> {
                Text("下一个 ${com.jack.ai.data.LocalModels.mb(m.bytes)} 的模型（阿里开源的 SenseVoice，中文准、带标点），以后转文字都在手机上做，不联网、不花钱。从魔搭下载，国内直连。",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (d?.error?.isNotEmpty() == true) Text(d.error, style = MaterialTheme.typography.bodySmall, color = colors.error)
                OutlinedButton(onClick = { com.jack.ai.data.LocalModels.start(ctx, m) }) {
                    Text(if (com.jack.ai.data.LocalModels.partBytes(ctx, m) > 0) "接着下载" else "下载")
                }
            }
        }
    }
}
