package com.jack.ai

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jack.ai.api.ApiException
import com.jack.ai.chat.Agent
import com.jack.ai.chat.ContextSlim
import com.jack.ai.chat.PromptBuilder
import com.jack.ai.chat.DeepSeekReplay
import com.jack.ai.chat.StopReport
import com.jack.ai.tools.ToolHost
import com.jack.ai.tools.ToolSession
import com.jack.ai.tools.ToolUi
import com.jack.ai.tools.search
import com.jack.ai.features.AppCore
import com.jack.ai.features.BackupFeature
import com.jack.ai.features.CompressFeature
import com.jack.ai.features.FilesFeature
import com.jack.ai.features.KnowledgeFeature
import com.jack.ai.features.ProjectsFeature
import com.jack.ai.features.RoutinesFeature
import com.jack.ai.features.SettingsFeature
import com.jack.ai.api.DeepSeekClient
import com.jack.ai.api.TavilyClient
import com.jack.ai.data.Attachment
import com.jack.ai.data.globalAllowed
import com.jack.ai.data.workMemoryAllowed
import com.jack.ai.data.isChat
import com.jack.ai.data.ChatExport
import com.jack.ai.data.Workspace
import com.jack.ai.data.Flashcard
import com.jack.ai.data.LibraryDoc
import com.jack.ai.data.Routine
import com.jack.ai.data.Routines
import com.jack.ai.data.UsageDay
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.DreamEntry
import com.jack.ai.data.Dreamer
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.activeSkills
import com.jack.ai.data.readyMails
import com.jack.ai.data.MemoryItem
import com.jack.ai.data.Project
import com.jack.ai.data.SearchRecord
import com.jack.ai.data.Settings
import com.jack.ai.data.Store
import com.jack.ai.data.ThinkLevel
import com.jack.ai.data.MODEL_FLASH
import com.jack.ai.data.endpoint
import com.jack.ai.data.backgroundEndpoint
import com.jack.ai.data.backgroundModelKey
import com.jack.ai.data.visionModelKey
import com.jack.ai.data.Provider
import com.jack.ai.tools.SpendGate
import com.jack.ai.tools.TaskCheckpoint
import com.jack.ai.data.Goals
import com.jack.ai.data.background.BackgroundPolicy
import kotlinx.coroutines.job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import com.jack.ai.api.StreamEvent
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException

/**
 * 界面的总入口。具体活交给各个功能块（features/），回答循环在 chat/Agent，工具在 tools/。
 * 这里留下的是对话本身：新建、切换、删除、发消息、生成回答。
 */
class ChatViewModel(app: Application) : AndroidViewModel(app) {
    private val replyEngine = (app as KaviApp).replyEngine
    internal val store = Store(app)
    internal val client = DeepSeekClient(store.usage("其他"))
    private val tavily = TavilyClient()
    private val dsFiles = com.jack.ai.api.DeepSeekFiles(app.filesDir)
    private val web = com.jack.ai.api.WebClient(tavily, { store.addPaidCall(com.jack.ai.api.WebClient.USAGE_KEY, com.jack.ai.api.WebClient.PRICE) },
            onFree = { store.addPaidCall(it, 0.0) })
    internal val core = AppCore(app, store, viewModelScope).also {
        it.stopConv = { id -> stop(id) }
    }
    internal val _state = core.state
    val state: StateFlow<UiState> = _state.asStateFlow()
    /** 每个对话正在进行的回答（几个对话可以同时答）。 */
    internal val jobs get() = replyEngine.jobs
    /** 每个 Work 对话连着自动接着做了几次（答成功一次、用户发新消息就清零）。 */
    internal val autoResumes = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** 一件事（用户发一条消息起，含之后的自动接着做、手动接着做）累计花了多少、到多少再问：上限按整件事算，不按每段回答各算各的。 */
    private val taskSpend = java.util.concurrent.ConcurrentHashMap<String, SpendGate.Progress>()

    internal val files = FilesFeature(core)
    private val projects = ProjectsFeature(core, files)
    internal val knowledge = KnowledgeFeature(core)
    private val routines = RoutinesFeature(core)
    private val settingsFeature = SettingsFeature(core, client)
    private val backup = BackupFeature(core, knowledge)
    private val feedback = com.jack.ai.features.FeedbackFeature(core)
    private val compression = CompressFeature(core)
    private val snapshots = com.jack.ai.chat.MemorySnapshots()

    init {
        val loaded = store.loadConversations()
        val recovered = recoverReplies(app, loaded)
        _state.value = UiState(
            conversations = recovered,
            projects = store.loadProjects().sortedByDescending { it.updatedAt },
            settings = store.loadSettings(),
            memories = store.loadMemories(),
            dreams = store.loadDreams(),
        )
        if (recovered != loaded) persist()
        // 转到后台的下载做完了：告诉对应对话里的 Kavi（界面被回收期间攒下的，这里一并取走）
        com.jack.ai.data.BackgroundReports.listener = { deliverReports() }
        // 排到主线程稍后再取：这时下面的成员还没初始化完
        android.os.Handler(android.os.Looper.getMainLooper()).post { deliverReports() }
        // 思路来自 deepseek-ai/deepseek-harness packages/goal/goal/，MIT。后台只更新目标字段，不替换正在生成的消息。
        viewModelScope.launch {
            com.jack.ai.data.Goals.changes.collect { id ->
                val disk = withContext(Dispatchers.IO) { store.loadConversation(id) }
                if (disk != null) updateConvQuiet(id) { it.copy(goal = disk.goal, goalChangedAt = disk.goalChangedAt) }
                mergeInbox()
            }
        }
        // 设置在别处存过（后台任务、连接器续了令牌、通知栏断开远程）：界面这份跟着换，之后的回答也拿新的。
        // 在主线程上按存的先后一份份换，快速连改时最后停在最新的那份
        viewModelScope.launch {
            Store.settingsChanged.collect { saved ->
                val fresh = com.jack.ai.Edition.limit(saved)
                if (fresh != _state.value.settings) _state.update { it.copy(settings = fresh) }
            }
        }
        Dreamer.schedule(app, _state.value.settings.dreamEnabled)
        // Linux 沙箱装没装看手机上的文件：启动时核对一次，设置里的标记跟着走（模型要靠它知道能不能跑命令），
        // 不用等用户进一次沙箱那页
        if (com.jack.ai.Edition.linux) viewModelScope.launch {
            val ready = withContext(Dispatchers.IO) { runCatching { com.jack.ai.data.phone.LinuxSandbox.ready(app) }.getOrDefault(false) }
            if (_state.value.settings.linuxSandbox != ready) updateSettings { it.copy(linuxSandbox = ready) }
        }
        // 上次录音中途被系统杀掉：救回录到的，放进输入框等用户发（不自动发，免得隔了几天突然开始整理花钱）
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { com.jack.ai.RecordService.recover(app) }.getOrDefault(emptyList()) }
            if (saved.isEmpty()) return@launch
            _state.update { st -> st.copy(pending = st.pending + saved.map { Attachment(kind = "file", name = it.file.name, path = it.file.absolutePath) }) }
            val mins = saved.sumOf { it.seconds } / 60
            core.toast("上次录音被系统打断了，救回了 ${if (mins > 0) "$mins 分钟" else "录到的部分"}，已放进输入框，发出去就整理成纪要")
        }
        com.jack.ai.data.Retired.cleanup(app)
        viewModelScope.launch(Dispatchers.IO) { com.jack.ai.data.memory.MemoryReset.expire(app) }
        // 桌面图标和设置对不上（比如从备份恢复了别的选择）：照设置改过来
        runCatching { com.jack.ai.ui.AppIcon.ensure(app, _state.value.settings.appIcon) }
        com.jack.ai.data.Proactive.schedule(app, _state.value.settings.proactive)
        // 空白页弹幕里 Kavi 自己想的那几条：过期了在后台重新想
        viewModelScope.launch(Dispatchers.IO) { runCatching { com.jack.ai.data.AiStarts.refresh(app) } }
        // 上次开着按 App 分流、进程被收掉了：授权还在就接着开
        if (_state.value.settings.proxyAppsOn && _state.value.settings.proxyHardened && !com.jack.ai.vpn.KaviVpnService.running && com.jack.ai.vpn.TProxyService.available &&
            runCatching { com.jack.ai.vpn.KaviVpnService.consent(app) == null }.getOrDefault(false)) com.jack.ai.vpn.KaviVpnService.start(app)
        _state.update { it.copy(routines = store.loadRoutines(), library = store.loadLibrary(), kbs = store.loadKbs(), cards = store.loadCards()) }
        knowledge.startup()
        viewModelScope.launch(Dispatchers.IO) {
            Routines.scheduleAll(app)
            runCatching { com.jack.ai.data.workflow.Workflows.scheduleAll(app) }
        }
        runCatching { com.jack.ai.data.Updater.schedule(app, _state.value.settings) }
        // 选了本地模型：开 App 后稍等一会在后台加载好，聊天时不用现等
        com.jack.ai.chat.LocalBrain.warmUp(app, _state.value.settings, delayMs = 5_000)
        mergeInbox()
        core.refreshWidget()
        // 数据文件坏了被自动恢复过，告诉用户一声
        val fixed = generateSequence { Store.recovered.poll() }.toList()
        if (fixed.isNotEmpty()) {
            val lost = fixed.any { it.endsWith(":empty") }
            core.toast(if (lost) "有数据文件损坏且没有副本，已清空并保留坏文件；可以从备份恢复" else "有数据文件损坏，已自动换用最近的副本")
        }
    }

    fun consumeToast() = _state.update { it.copy(toast = null) }
    fun consumeToastGo() = _state.update { it.copy(toastGo = null) }

    /** 用户在确认弹窗里点了确认或取消。 */
    fun answerConfirm(id: String, ok: Boolean) = core.answerConfirm(id, ok)
    /** 「以后都允许」：这次允许，再把这一类记下，以后不问。 */
    fun answerAlways(req: ConfirmRequest) {
        req.always?.let { rule -> updateSettings { s -> s.copy(alwaysAllow = s.alwaysAllow.filterNot { it.key == rule.key } + rule) } }
        core.answerConfirm(req.id, true)
    }
    fun revokeAllow(key: String) = updateSettings { s -> s.copy(alwaysAllow = s.alwaysAllow.filterNot { it.key == key }) }

    // ---------- 对话管理 ----------

    fun openStudio(studio: com.jack.ai.data.AppStudio) {
        val id = studio.chat.takeIf { it.isFile }?.readText()
        if (_state.value.conversations.any { it.id == id }) { select(requireNotNull(id)); return }
        val c = Conversation(title = "开发 · " + com.jack.ai.data.MiniApps.title(studio.entry),
            skillTools = setOf(com.jack.ai.data.SkillIds.APP),
            systemPrompt = "这是应用工作室专属开发对话。只用 app_studio 改此应用。先 context，再按需 read、replace、write。依赖全部本地化，保留入口和已有数据格式。新增快照字段可在 manifest.json 的 dataDefaults 给出默认值。不要清库。交付前 check 用 script 实测改动，失败先修复再检查。调整界面或游戏画面时，用截图实际看一遍，按画面发现的问题修复后再截图；模型不支持图片时明确说明。只能交付草稿，提醒用户回工作室试用和采用。",
            messages = listOf(ChatMessage(role = "assistant", content = "想给这个应用增加什么功能？我会在草稿中修改和测试，试用满意后再由你采用。")))
        com.jack.ai.data.SafeFile.writeText(studio.chat, c.id)
        _state.update { it.copy(conversations = listOf(c) + it.conversations) }
        select(c.id)
        persist()
    }

    fun newChat(projectId: String? = null) {
        handoff(_state.value.currentId)
        // 不打断别的对话里正在写的回答：它在后台写完，回去就能看到
        _state.update { it.copy(currentId = null, draftProjectId = projectId, draftWork = false, pending = emptyList()) }
    }

    /** 新对话页上切 Chat / Work：还没发消息时才能切（对话开始后模式固定，换了缓存全断）。 */
    fun setDraftWork(work: Boolean) {
        val cur = _state.value.current
        if (cur != null && cur.messages.isNotEmpty()) return
        _state.update { it.copy(draftWork = work) }
        if (cur != null) updateConvQuiet(cur.id) { it.copy(work = work) }
    }

    /**
     * App 自带的网页游戏（德州扑克）：放在一个专门的对话里，文件就在那个对话的文件夹，Kavi 在那里能直接改它。
     * 第一次打开时建对话、从安装包里拷出游戏；[reset] 是「恢复原版」，用安装包里的覆盖掉改过的。返回游戏文件。
     */
    fun ensureGame(game: com.jack.ai.data.games.BuiltinGame, reset: Boolean = false): java.io.File {
        val app = getApplication<Application>()
        val dir = Workspace.dir(app, game.convId)
        val file = java.io.File(dir, game.title + ".html")
        com.jack.ai.data.games.GameFiles.keepOutdated(file, game.version)
        if (reset || !file.exists()) {
            dir.mkdirs()
            val html = app.assets.open(game.asset).bufferedReader().use { it.readText() }
            com.jack.ai.data.SafeFile.writeText(file, html)
            // 记成 create_app 做的小工具：Kavi 用 edit_file 改的就是它
            Workspace.saveSource(file, "create_app", kotlinx.serialization.json.buildJsonObject {
                put("title", game.title); put("html", html)
            })
            // 恢复原版时把存的进度也清掉（改过的游戏存的格式可能对不上）
            if (reset) java.io.File(dir, ".appdata/${file.name}.json").delete()
        }
        if (_state.value.conversations.none { it.id == game.convId }) {
            val intro = ChatMessage(role = "assistant", content = game.intro,
                files = listOf(com.jack.ai.data.GeneratedFile(file.name, file.absolutePath, "text/html", file.length())))
            val c = Conversation(id = game.convId, title = game.title, messages = listOf(intro))
            _state.update { it.copy(conversations = it.conversations + c) }
            persist()
        }
        return file
    }

    /** 小工具网页放进或移出侧边栏「我的页面」；返回放进去以后的状态（满了放不进去返回 false 并提示）。 */
    fun togglePage(file: java.io.File): Boolean {
        val app = getApplication<Application>()
        val rel = com.jack.ai.data.PinnedPages.rel(app, file)
        val cur = _state.value.settings.pinnedPages
        if (rel in cur) { updateSettings { it.copy(pinnedPages = it.pinnedPages - rel) }; return false }
        val next = com.jack.ai.data.PinnedPages.add(cur, rel)
            ?: run { core.toast("侧边栏最多放 ${com.jack.ai.data.PinnedPages.MAX} 个页面，先移出一个"); return false }
        updateSettings { it.copy(pinnedPages = next) }
        return true
    }

    fun select(id: String) {
        if (id != _state.value.currentId) handoff(_state.value.currentId)
        _state.update { it.copy(currentId = id, pending = emptyList()) }
    }

    /** 离开项目里的对话：最近几轮还没回看的，补一次，把进度、决定、待办记进项目记忆，下个对话接得上。 */
    private fun handoff(leaving: String?) {
        val conv = _state.value.conversations.firstOrNull { it.id == leaving } ?: return
        if (conv.projectId != null && leaving !in _state.value.streamingIds) maybeReviewMemory(conv.id, handoff = true)
    }

    /** 刚删的对话：[UNDO_MS] 内能撤销，文件过了这段时间才真删。 */
    private class DeletedConv(val conv: Conversation, val index: Int) { var cleanup: Job? = null }
    private var deletedConv: DeletedConv? = null

    /** 删对话：先从列表拿掉，文件等撤销时间过了再删。 */
    fun delete(id: String) {
        if (busy(id)) stop(id)
        val list = _state.value.conversations
        val index = list.indexOfFirst { it.id == id }
        val conv = list.getOrNull(index)
        _state.update { s ->
            s.copy(
                conversations = s.conversations.filterNot { it.id == id },
                currentId = if (s.currentId == id) null else s.currentId,
            )
        }
        if (conv != null) core.recordConversationDeletes(listOf(id))
        // 上一个删的不等了，现在就清掉
        deletedConv?.let { d -> d.cleanup?.cancel(); purge(d.conv) }
        deletedConv = conv?.let { c ->
            DeletedConv(c, index).also { d ->
                d.cleanup = viewModelScope.launch {
                    kotlinx.coroutines.delay(UNDO_MS)
                    if (deletedConv === d) deletedConv = null
                    purge(c)
                }
            }
        }
        persist()
    }

    /** 把刚删的对话放回原来的位置。过了撤销时间就放不回去了。 */
    fun undoDeleteConversation(): Boolean {
        val d = deletedConv ?: return false
        deletedConv = null
        d.cleanup?.cancel()
        _state.update { s -> s.copy(conversations = s.conversations.toMutableList().apply { add(d.index.coerceIn(0, size), d.conv) }) }
        persist()
        return true
    }

    private fun purge(c: Conversation) {
        files.cleanup(c.messages)
        // 普通对话整个文件夹删掉；项目里的对话只删它自己的记忆文件
        if (c.projectId == null) files.deleteWorkspace(c.id) else knowledge.deleteChatMemory(c)
    }

    fun rename(id: String, title: String) {
        updateConv(id) { it.copy(title = title.ifBlank { it.title }) }
        persist()
    }

    fun togglePin(id: String) {
        updateConvQuiet(id) { it.copy(pinned = !it.pinned) }
        persist()
    }

    fun clearAll() {
        viewModelScope.launch {
            if (restoring.value) return@launch
            if (_state.value.settings.remoteOn ||
                RemoteService.activity.value.link != com.jack.ai.data.integrations.RemoteLink.OFF) {
                core.toast("请先在设置里关闭远程连接，再清空本机聊天记录")
                return@launch
            }
            val disk = try {
                withContext(core.ioSerial) {
                    val live = store.conversationsForDeletion()
                    store.clearRemoteHistory()
                    live
                }
            } catch (_: java.io.IOException) {
                core.toast("未能确认已完整清空。请检查存储，再重新打开 Kavi 核对")
                return@launch
            }
            if (restoring.value) return@launch
            jobs.values.forEach { it.cancel() }
            val removed = (_state.value.conversations + disk).distinctBy { it.id }
            _state.update { it.copy(conversations = emptyList(), currentId = null) }
            core.recordConversationDeletes(removed.map { it.id })
            try {
                withContext(core.ioSerial) { core.saveConversationState() }
            } catch (_: java.io.IOException) {
                core.toast("未能确认所有对话已清空，附件仍保留。请检查存储")
                return@launch
            }
            files.cleanup(removed.flatMap { it.messages })
            removed.filter { it.projectId == null }.forEach { files.deleteWorkspace(it.id) }
            core.refreshWidget()
        }
    }

    // ---------- 发消息 ----------

    /** 回答进行中用户插的话（按对话分开），等下一轮工具做完时交给 AI。 */
    private val interjections = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<String>>()
    private fun interjectionsOf(convId: String) = interjections.getOrPut(convId) { java.util.concurrent.ConcurrentLinkedQueue() }

    /** 后台做完的事（下载）要告诉 Kavi 的话：回答还在进行时先放这里，下一步带给模型。 */
    private val reports = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<String>>()
    private fun reportsOf(convId: String) = reports.getOrPut(convId) { java.util.concurrent.ConcurrentLinkedQueue() }

    /** 把文件挂到一条回答上，显示成卡片。 */
    private fun attachTo(convId: String, replyId: String, file: java.io.File) {
        val gen = GeneratedFile(file.name, file.absolutePath, ToolSession.mimeOf(file.name), file.length())
        patchMessage(convId, replyId) { m -> m.copy(files = m.files.filterNot { it.path == gen.path } + gen) }
    }

    /** 取走后台报告：对话正在回答就插进下一步，否则叫醒 Kavi 接着做。 */
    private fun deliverReports() {
        com.jack.ai.data.BackgroundReports.drain().forEach { r ->
            if (_state.value.conversations.none { it.id == r.convId }) return@forEach
            val replyId = running[r.convId]
            if (busy(r.convId) && replyId != null) {
                reportsOf(r.convId) += r.text
                r.file?.takeIf { it.exists() }?.let { attachTo(r.convId, replyId, it) }
            } else wake(r.convId, r.text, r.file)
        }
    }

    // 等并发空位的交接也算在途，不能在等待时恢复同编号的旧对话再自动执行。
    private var waitingReplies = 0
    private suspend fun waitForSlot(convId: String) {
        waitingReplies++
        try {
            while (jobs.filter { (id, j) -> id != convId && j.isActive }.size >= MAX_PARALLEL) delay(3000)
        } finally {
            waitingReplies--
        }
    }

    /** 回答已经结束：后台的事做完了，开一条新回答让 Kavi 接着做。同时在答的太多就等一等。 */
    internal fun wake(convId: String, text: String, file: java.io.File? = null, files: List<java.io.File> = emptyList(), handoffTo: String = "") {
        viewModelScope.launch {
            if (restoring.value) return@launch
            waitForSlot(convId)
            jobs[convId]?.takeIf { it.isActive }?.let { reportsOf(convId) += text; return@launch }
            val conv = _state.value.conversations.firstOrNull { it.id == convId } ?: return@launch
            if (conv.closedReason.isNotEmpty()) return@launch
            startReply(convId, extraUser = text)
            val reply = _state.value.conversations.firstOrNull { it.id == convId }?.messages?.lastOrNull { it.role == "assistant" }
            if (reply != null && file?.exists() == true) attachTo(convId, reply.id, file)
            if (reply != null) files.filter { it.exists() }.forEach { attachTo(convId, reply.id, it) }
            if (reply != null && handoffTo.isNotEmpty()) patchMessage(convId, reply.id) { it.copy(handoffTo = handoffTo) }
        }
    }

    /**
     * Chat 把大活交给 Work（start_work）：新开一个 Work 对话（同一个项目、同一个记忆空间），交接说明当第一条消息，
     * 要用的文件拷过去，等有空位就开始做。用户留在 Chat 里；做完由 [reportToChat] 报回来。返回新对话的标题。
     */
    internal fun handOffToWork(fromId: String, replyId: String, h: com.jack.ai.tools.WorkHandoff): String? {
        val from = _state.value.conversations.firstOrNull { it.id == fromId } ?: return null
        val work = Conversation(projectId = from.projectId, work = true, handoffFrom = fromId, title = h.title,
            memorySpace = from.memorySpace, useGlobalMemory = from.useGlobalMemory)
        val app = getApplication<Application>()
        val src = Workspace.dir(app, Workspace.key(from))
        val dst = Workspace.dir(app, Workspace.key(work))
        // 同一个项目共用文件夹，不用拷
        if (src.canonicalPath != dst.canonicalPath) {
            dst.mkdirs()
            h.files.forEach { f -> runCatching { f.copyTo(java.io.File(dst, f.name), overwrite = true) } }
        }
        val text = "【从 Chat「${from.title.take(20)}」交过来的】\n\n" + h.brief +
            (if (h.files.isNotEmpty()) "\n\n带过来的文件：" + h.files.joinToString("、") { it.name } else "")
        val first = ChatMessage(role = "user", content = text)
        _state.update { it.copy(conversations = listOf(work.copy(messages = listOf(first))) + it.conversations) }
        patchMessage(fromId, replyId) { it.copy(handoffTo = work.id) }
        persist()
        viewModelScope.launch {
            // Chat 这条回答还没收尾，算一个；满了等一等
            waitForSlot(work.id)
            startReply(work.id)
        }
        return work.title
    }

    /**
     * 交过来的 Work 做完一轮：把结果报回原来的 Chat（叫醒 Kavi 转述，交付的文件挂在那条回答上）。
     * 只报交接的那件事本身：用户自己在 Work 里接着发的消息不再报，免得两头都花钱。
     */
    private fun reportToChat(workId: String, replyId: String) {
        val work = _state.value.conversations.firstOrNull { it.id == workId } ?: return
        if (work.handoffFrom.isEmpty() || work.messages.count { it.role == "user" } != 1) return
        if (_state.value.conversations.none { it.id == work.handoffFrom }) return
        val m = work.messages.firstOrNull { it.id == replyId } ?: return
        if (m.error != null || m.content.isBlank()) return
        // 进行中的目标会在后台接着做，等它做完再说
        if (work.goal?.status == "active") return
        val files = m.files.map { java.io.File(it.path) }
        val text = "【Work report】Work 对话「${work.title}」" + (if (m.asks.isNotEmpty()) "有问题要问用户，要用户去那边回答" else "做完了") + "。它最后说：\n\n" +
            m.content.trim().takeLast(4000) +
            (if (m.delivered.isNotEmpty()) "\n\n文件夹里的改动：" + m.delivered.joinToString("、") { "${it.name}（${it.kind}）" } else "")
        wake(work.handoffFrom, text, files = files, handoffTo = workId)
    }

    override fun onCleared() {
        // 等着撤销的对话：页面没了就不等了，文件现在删
        deletedConv?.let { d -> d.cleanup?.cancel(); purge(d.conv); deletedConv = null }
        com.jack.ai.data.BackgroundReports.listener = null
        super.onCleared()
    }
    /** 正在进行的回答：对话 id → 回答消息 id。 */
    private val running = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal val restoring get() = replyEngine.restoring
    internal val restartRequired get() = replyEngine.restartRequired

    /** 返回 true 表示已发出，输入框可以清空。 */
    fun send(text: String): Boolean {
        if (restoring.value) return false
        val trimmed = text.trim()
        val atts = _state.value.pending
        val here = _state.value.currentId
        val replyId = here?.let { running[it] }
        // 这个对话正在回答：发的话当插话，下一步就会看到
        if (here != null && busy(here) && replyId != null && trimmed.isNotEmpty()) {
            interjectionsOf(here) += trimmed
            patchMessage(here, replyId) { it.copy(searches = it.searches + SearchRecord("💬 $trimmed")) }
            return true
        }
        if ((trimmed.isEmpty() && atts.isEmpty()) || (here != null && busy(here)) || _state.value.importing) return false
        if (tooMany(here)) return false
        com.jack.ai.data.Quota.blocked(getApplication(), _state.value.settings)?.let { w ->
            _state.update { it.copy(toastGo = com.jack.ai.data.Quota.message(w) + "。点「去看看」看用量、改额度" to "USAGE") }
            return false
        }
        // 带图但当前模型看不了：这一条临时换一个能看图的来答，不用自己去换模型再回来
        var visionModel: String? = null
        if (atts.any { it.kind == "image" } && _state.value.settings.endpoint()?.vision == false) {
            visionModel = _state.value.settings.visionModelKey() ?: run {
                _state.update { it.copy(toastGo = "当前模型看不了图片，也没有别的能看图的模型，加一个能看图的服务" to "PROVIDERS") }
                return false
            }
            _state.update { it.copy(toast = "当前模型看不了图片，这一条换成 ${com.jack.ai.data.modelLabel(visionModel!!)} 来看") }
        }
        // 前面的检查都过了才换（没发出去时，输入框的字还留在原对话）。Kavi 结束了这个对话：不再让人自己去点新对话，直接新开一个（同一个项目里）接着发
        _state.value.current?.takeIf { it.closedReason.isNotEmpty() }?.let { closed ->
            handoff(closed.id)
            _state.update { it.copy(currentId = null, draftProjectId = closed.projectId, draftWork = closed.work, toast = "上一个对话已经结束，新开了一个") }
        }
        var conv = _state.value.current
        if (conv == null) {
            conv = Conversation(projectId = _state.value.draftProjectId, work = _state.value.draftWork)
            val c = conv
            _state.update { it.copy(conversations = listOf(c) + it.conversations, currentId = c.id) }
        }
        val id = conv.id
        val title = trimmed.ifEmpty { atts.first().name }.take(20).replace('\n', ' ')
        val moved = files.moveToWorkspace(conv, atts)
        // 以前在第一条消息时记下最近几场对话；现在每轮都带着经历流里的「刚才」（Timeline），旧对话里记下的照旧
        val recap = conv.recap
        updateConv(id) { c ->
            c.copy(
                title = if (c.messages.isEmpty()) title else c.title,
                messages = c.messages + ChatMessage(role = "user", content = trimmed, attachments = moved),
                recap = recap,
            )
        }
        _state.update { it.copy(pending = emptyList()) }
        autoResumes.remove(id)
        taskSpend.remove(id)
        startReply(id, modelOverride = visionModel)
        return true
    }

    /** 正在准备重新回答、改消息、切版本（退回文件要一点时间）的对话：这时再点不重复做。 */
    internal val preparing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 在这个对话里开一个回答：先等这个对话上一个回答收尾，标上「正在回答」，再跑 block。
     * block 在自己的收尾里调 done() 撤掉标记（自动压缩要在撤掉之后才做得了）；没调的话结束时也会撤。
     * 别的对话的回答不受影响，各答各的。
     */
    internal fun launchReply(convId: String, block: suspend (done: () -> Unit) -> Unit) {
        replyEngine.launchReply(convId) {
            _state.update { it.copy(streamingIds = it.streamingIds + convId) }
            var cleared = false
            val done = { if (!cleared) { cleared = true; _state.update { it.copy(streamingIds = it.streamingIds - convId) } } }
            try {
                // 思路来自 deepseek-ai/deepseek-harness packages/goal/goal-round-driver/，MIT。人类发言先接回执行权，持久保留一个后续调度。
                com.jack.ai.data.Goals.foreground.add(convId)
                goalOf(convId)?.takeIf { it.status == "active" }?.let {
                    Goals.schedule(getApplication(), convId, replace = true, goalId = it.id)
                }
                com.jack.ai.data.Goals.workers[convId]?.cancelAndJoin()
                if (goalOf(convId)?.status == "active") withContext(Dispatchers.IO) {
                    Goals.change(getApplication(), convId) { g ->
                        if (g?.inRound == true && g.status == "active") g.update("paused", "已由你接管，自动续做暂停。")
                        else g?.copy(autoRounds = 0)
                    }
                }
                block(done)
            } finally {
                done()
                com.jack.ai.data.Goals.foreground.remove(convId)
                goalOf(convId)?.takeIf { it.status == "active" }?.let {
                    Goals.schedule(getApplication(), convId, goalId = it.id)
                }
            }
        }
    }

    /** 对话超过这么多条消息，每轮附加说明里带一小段「我是谁」（防越聊越淡）。 */
    internal val ANCHOR_AFTER = 24

    /** 删除消息后能撤销的时间。 */
    internal val UNDO_MS = 8_000L

    /** 同时在答的回答最多几个：再多花费容易失控，手机也吃不消。 */
    internal fun tooMany(convId: String?): Boolean {
        if (restoring.value) return true
        val others = jobs.filter { (id, j) -> id != convId && j.isActive }.size
        if (others < MAX_PARALLEL) return false
        _state.update { it.copy(toast = "已经有 $MAX_PARALLEL 个回答在同时进行，等其中一个写完再发，或者去那边点停止") }
        return true
    }

    /** 刚删掉、还能撤销的消息：图片和生成的文件先留着，过了撤销时间才真删。 */
    internal class Deleted(val convId: String, val keptLastId: String?, val removed: List<ChatMessage>,
                          val summary: String, val summaryUntilId: String?) {
        var cleanup: Job? = null
    }
    internal var deleted: Deleted? = null

    /** 思路来自 deepseek-ai/deepseek-harness packages/goal/goal/，MIT。顶部操作只改本地状态，不调用模型。 */
    fun goalAction(convId: String, action: String) {
        val expected = goalOf(convId)?.id ?: return
        viewModelScope.launch(core.ioSerial) {
            val app = getApplication<Application>()
            if (action == "resume") {
                val goal = Goals.current(app, convId)?.takeIf { it.id == expected && it.status != "complete" } ?: return@launch
                if (Goals.workers.containsKey(convId)) {
                    core.toast("上次任务还在收尾，请稍后继续。")
                    return@launch
                }
                val pending = try {
                    val f = TaskCheckpoint.file(app.filesDir, Goals.workId(convId))
                    val saved = TaskCheckpoint.load(f, goal.id, run = goal.id)
                    if (saved?.requesting == true) {
                        if (!core.confirm("已核对上次的请求？", "上次中断时模型可能已计费。请先核对用量及已有文件，继续可能产生新费用。",
                                "已核对，继续", convId = convId)) return@launch
                        if (Goals.current(app, convId) != goal || Goals.workers.containsKey(convId)) return@launch
                        TaskCheckpoint.save(f, goal.id, saved.messages, saved.spent, run = goal.id, files = saved.files, roundId = saved.roundId)
                    }
                    // 不可逆工具缺回执时，即使用户点继续，也不能把结果不明的步骤重新交给模型。
                    TaskCheckpoint.resume(f, goal.id, goal.id, null, null)
                        ?.takeIf { it.roundId == goal.roundId || it.roundId == null }?.spent ?: 0.0
                } catch (e: TaskCheckpoint.Blocked) {
                    core.toast(e.message ?: "请先核对上次的操作记录。")
                    return@launch
                }
                Goals.change(app, convId) { g ->
                    if (g == goal) g.manualContinue(pending) else g
                }
            } else {
                Goals.change(app, convId) { g ->
                    if (g?.id != expected) g else if (action == "clear") null else g.update("paused", "用户暂停了目标。")
                }
                stop(convId)
                Goals.workers[convId]?.cancelAndJoin()
            }
        }
    }

    private val backgroundLoss = java.util.concurrent.ConcurrentHashMap<String, String>()

    internal fun clearReplyBackgroundLoss(convId: String) {
        backgroundLoss.remove(convId)
    }

    /** 后台额度被收回或用户禁止新请求时，只阻止下一次外发，不猜测已发请求是否完成。 */
    internal suspend fun guardReplyBackground(convId: String) = guardReplyBackground(convId, null)

    private suspend fun guardReplyBackground(convId: String, tool: String?) {
        if (MainActivity.visible) return
        backgroundLoss[convId]?.let { throw TaskCheckpoint.Blocked(it) }
        val policy = withContext(Dispatchers.IO) { BackgroundPolicy.evaluate(getApplication()) }
        if (!TaskCheckpoint.permitted(policy, tool)) throw TaskCheckpoint.Blocked(policy.reason ?: "后台条件不满足，请稍后继续。")
    }

    /** 系统不再允许长时间前台服务。只记录限制，不替用户重发或对正在执行的操作作成功判断。 */
    internal fun backgroundLost(id: String, reason: String) {
        backgroundLoss[id] = reason
        val replyId = running[id] ?: return
        patchMessage(id, replyId) { it.copy(notices = (it.notices + reason).distinct()) }
        persist()
    }

    /**
     * 停下某个对话（默认是眼前这个）正在进行的回答，别的对话的不动。job 留在表里：这个对话的下一次回答
     * 会先等它收尾完（撤掉「正在回答」、保存），这样点了停止马上再发也不会乱。
     */
    fun stop(convId: String? = _state.value.currentId) {
        convId?.let { id -> jobs[id]?.takeIf { it.isActive }?.let {
            stopping.add(id)
            goalOf(id)?.takeIf { g -> g.status == "active" }?.let { goal ->
                viewModelScope.launch(core.ioSerial) {
                    Goals.change(getApplication(), id) { g ->
                        if (g?.id == goal.id && g.status == "active") g.update("paused", "用户已停止回答。") else g
                    }
                }
            }
            it.cancel()
            // 通知栏马上撤掉「正在回答」：卡在下载、出图这类一时停不下的步骤里时，收尾要等好一会儿
            WorkService.finish(getApplication(), id, "", "", false, notifyResult = false)
        } }
    }

    /** 用户按了停止的对话：回答收尾时补一段做到哪了（见 StopReport）。 */
    private val stopping = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 这个对话有回答正在进行（停止后立刻就不算了，不用等收尾）。 */
    internal fun busy(convId: String) = jobs[convId]?.isActive == true

    /** 让 V4.1 Flash 复核最后一条回答，并给出改进版。 */
    /** 回答是不是被打断了：出错、没写出结论。 */
    fun canContinue(m: ChatMessage): Boolean =
        m.role == "assistant" && (m.error != null || m.content.isBlank())

    /** Work 一时出错（网络、限流、服务端 5xx）才自动接着做；Key 不对、余额不足这类接了也没用。 */
    internal fun transient(e: Exception): Boolean = e is IOException || (e is ApiException && (e.code == 408 || e.code == 429 || e.code >= 500))

    /** 断点续做：让 AI 从没做完的地方接着做（已经做过的事列出来，免得重做）。 */
    fun continueWork(convId: String? = _state.value.currentId) {
        val conv = _state.value.conversations.firstOrNull { it.id == convId } ?: return
        if (busy(conv.id) || tooMany(conv.id)) return
        val last = conv.messages.lastOrNull { it.role == "assistant" } ?: return
        if (last.replyStage == "review") {
            if (!preparing.add(conv.id)) return
            viewModelScope.launch {
                try {
                    if (!core.confirm("已核对上一步？", "上次操作或计费结果不明。请先核对记录和已有文件，避免重复执行或扣费。", "已核对，继续", convId = conv.id)) return@launch
                    if (busy(conv.id) || _state.value.conversations.firstOrNull { it.id == conv.id }?.messages?.lastOrNull()?.id != last.id) return@launch
                    resumeReply(conv, last)
                } finally { preparing.remove(conv.id) }
            }
            return
        }
        resumeReply(conv, last)
    }

    private fun resumeReply(conv: Conversation, last: ChatMessage) {
        val extra = buildString {
            append("刚才的任务被打断了，请接着做完。已经做完的不要重做，文件夹里已有的文件先看一眼再决定。")
            last.error?.let { append("\n上次停下的原因：$it") }
            // 出错的回答不会发回给模型：把它已经发出去的邮件、写过的文件这些列出来，免得接着做时再来一遍
            append(com.jack.ai.chat.DoneSoFar.note(last.trail))
            // 长任务的工作笔记：查到的结论、做过的决定，接着做时直接带上
            append(runCatching { com.jack.ai.data.WorkNotes.recall(com.jack.ai.data.Workspace.dir(getApplication(), com.jack.ai.data.Workspace.key(conv))) }.getOrDefault(""))
        }
        startReply(conv.id, extraUser = extra)
    }

    fun reviewLast() {
        val conv = _state.value.current ?: return
        if (busy(conv.id) || tooMany(conv.id)) return
        if (conv.messages.lastOrNull()?.let { it.role == "assistant" && it.content.isNotBlank() } != true) return
        // 有 DeepSeek Key 时用 V4.1 Flash 复核（比现在的 Pro 强，也便宜），否则用当前模型
        val st = _state.value.settings
        val model = if (st.backgroundModel.isNotBlank()) st.backgroundModelKey() ?: st.model else if (st.apiKey.isNotBlank()) MODEL_FLASH else st.model
        startReply(conv.id, modelOverride = model, extraUser = REVIEW_PROMPT)
    }

    internal fun startReply(convId: String, modelOverride: String? = null, extraUser: String? = null) {
        if (restoring.value) return
        val settings = _state.value.settings
        val conv = _state.value.conversations.firstOrNull { it.id == convId } ?: return
        // Kavi 结束了的对话：重新回答、接着做、改消息都不再开始新的回答
        if (conv.closedReason.isNotEmpty()) { _state.update { it.copy(toast = "这个对话已经结束了，开一个新对话吧") }; return }
        val project = _state.value.project(conv.projectId)
        val model = modelOverride ?: settings.model
        val lastUser = conv.messages.lastOrNull { it.role == "user" }
        // 档位整个对话不变（换档会让整段缓存不中：DeepSeek 把档位写在请求最开头）
        val thinking = if (modelOverride != null && settings.thinking == ThinkLevel.OFF) ThinkLevel.HIGH else settings.thinking
        val reply = ChatMessage(role = "assistant", model = model, appVersion = com.jack.ai.data.appVersion(getApplication()))
        updateConv(convId) { it.copy(messages = it.messages + reply) }

        val ep = settings.endpoint(model)
        if (ep == null || ep.apiKey.isBlank()) {
            patchMessage(convId, reply.id) {
                it.copy(error = if (ep == null) "这个模型已经不在列表里了，请点顶部的模型名重新选一个"
                else if (ep.deepseek) "还没有填写 DeepSeek API Key，请点左上角菜单 → 设置" else "这个服务还没有填写 API Key，请到设置里检查")
            }
            persist()
            return
        }
        val skills = settings.activeSkills()
        // 思考内容只有 DeepSeek 要求原样发回；其他服务不发，免得不认识这个字段报错
        val thinkingOn = ep.deepseek && thinking.effort != null
        val replayScope = if (thinkingOn) DeepSeekReplay.scope(ep) else null
        val images = ep.vision
        // 记忆按对话拍快照，聊天中途不变，保住前缀缓存（见 MemorySnapshots）
        val snap = snapshots.get(conv.id, conv.summaryUntilId, System.currentTimeMillis()) {
            val (chat, proj) = knowledge.memoryTexts(conv)
            com.jack.ai.chat.MemorySnapshots.Snap(
                memories = if (settings.memoryEnabled) store.loadMemories() else emptyList(),
                chatMemory = chat, projectMemory = proj,
                workMemory = if (conv.workMemoryAllowed(project)) knowledge.workMemoryText() else "",
                summaryUntilId = conv.summaryUntilId, usedAt = 0,
            )
        }
        val memories = if (settings.memoryEnabled) snap.memories else emptyList()
        // 工具按需出现的技能：这个对话以前打开过的，加上这条消息里 @ 到的，开场就带着它们的工具
        val asked = lastUser?.content.orEmpty()
        val unlockedStart = conv.skillTools + skills.filter { it.id in com.jack.ai.data.lazySkills(project, settings, conv) && "@${it.name}" in asked }.map { it.id }
        val toolSet = PromptBuilder.toolSet(settings, skills, conv, project, unlockedStart)

        var promptInput = PromptBuilder.Input(settings, conv, project, memories, skills, vision = images, sendReasoning = thinkingOn,
            appVersion = reply.appVersion,
            extraUser = extraUser, chatMemory = snap.chatMemory, projectMemory = snap.projectMemory,
            workMemory = snap.workMemory, deepSeekReplayScope = replayScope)
        fun buildHistory(withTools: Boolean, flat: Boolean = false): MutableList<JsonObject> =
            PromptBuilder.history(promptInput, if (withTools) toolSet else null, flat)

        // 这个对话上一次回答（被停止的）先收尾，免得它的收尾把这次的状态改乱；别的对话的回答照常进行
        launchReply(convId) { done ->
            // Chat 和 Work 分开了（见 docs/Chat与Work拆分方案.md）：断了自动接着做只有 Work 有；
            // 花费到上限先问一声、压掉旧的大段工具结果、交付清单两边都有（工具调用次数不设上限，靠花费兜底）。
            val work = !conv.isChat()
            val workTitle = conv.title
            // 趁发送操作仍来自可见页面先申请前台服务，不等文件快照、图片上传和检索。
            clearReplyBackgroundLoss(convId)
            val serviceToken = WorkService.start(getApplication(), convId, workTitle, work, canPause = true, ownerJob = currentCoroutineContext()[Job])
            // 工具会话初始化、目录快照等都有可能在主循环之前被取消。使用本次令牌，不影响后来的回答。
            currentCoroutineContext().job.invokeOnCompletion {
                WorkService.finish(getApplication(), convId, "", "", work, notifyResult = false, token = serviceToken)
            }
            try {
                checkpointReply(convId, reply.id, "preparing")
                guardReplyBackground(convId)
            } catch (e: TaskCheckpoint.Blocked) {
                patchMessage(convId, reply.id) { it.copy(error = e.message, replyStage = "interrupted") }
                core.toast(e.message.orEmpty())
                persist()
                return@launchReply
            }
            // 新的一轮开始前记下对话文件夹的样子：之后改这条消息重发、重新回答时，文件能退回这一刻（见 Checkpoints）
            if (lastUser != null && conv.messages.lastOrNull()?.id == lastUser.id) withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val key = Workspace.key(conv)
                runCatching { com.jack.ai.data.Checkpoints.save(Workspace.dir(app, key), com.jack.ai.data.Checkpoints.store(app, key),
                    com.jack.ai.data.Checkpoints.startName(lastUser.id), overwrite = false) }
            }
            // DeepSeek 看图：图片先传一次，之后只发编号；传不上的照旧内联
            if (ep.deepseek && images) {
                val paths = com.jack.ai.data.memory.Compression.liveMessages(conv).flatMap { m -> m.attachments.filter { it.kind == "image" }.map { it.path } }
                if (paths.isNotEmpty()) promptInput = promptInput.copy(fileIds = runCatching { dsFiles.ensure(ep, paths) }.getOrDefault(emptyMap()))
            }
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { com.jack.ai.data.FreePool.probe(getApplication(), settings) }
            }
            val persistNote = extraUser == null && lastUser != null && lastUser.contextPrefix == null
            val (contextNote, noteSent) = replyContextNote(convId, conv, project, settings, skills, lastUser, persistNote)
            promptInput = promptInput.copy(contextNote = contextNote)
            // 历史里的附加说明必须和第一次发出时一致，才能保住后续请求的前缀缓存。
            if (extraUser == null && lastUser != null && lastUser.contextPrefix == null) {
                val prefix = PromptBuilder.timeNote(promptInput.now) + PromptBuilder.updateNote(conv, reply.appVersion) +
                    promptInput.contextNote + PromptBuilder.mentionNote(lastUser.content, skills, settings.readyMails)
                patchMessage(convId, lastUser.id) { it.copy(contextPrefix = prefix) }
                noteSent?.let { sent -> updateConvQuiet(convId) { it.copy(noteSent = sent) } }
                promptInput = promptInput.copy(conv = conv.copy(messages = conv.messages.map { if (it.id == lastUser.id) it.copy(contextPrefix = prefix) else it }))
                persist()
            }
            var filesDropped = false
            /** 几个对话同时在答时，弹窗上写明是哪个对话在问。 */
            suspend fun ask(title: String, body: String, action: String, always: com.jack.ai.data.AllowRule? = null) =
                confirmDuringReply(convId, title, body, action, always)
            val limit = settings.workCostLimit
            // 接着做（自动或手动）沿用这件事已经花的钱；新消息、重新回答、复核从 0 算
            val carried = if (extraUser != null && extraUser != REVIEW_PROMPT) taskSpend[convId]
                ?: conv.messages.lastOrNull { it.role == "assistant" }?.cost?.takeIf { it > 0 }?.let { SpendGate.Progress(it, limit) }
            else null
            val gate = SpendGate(limit, carried) { spent, over ->
                ask(
                    "这次任务已经花了 ¥%.2f".format(spent),
                    "超过了设定的 ¥%.2f。继续的话，再多花 ¥%.2f 会再问你。".format(over, limit),
                    "继续",
                )
            }
            val ui = ReplyToolUi(this@ChatViewModel, convId, reply.id, workTitle) { title, body, action, always -> ask(title, body, action, always) }
            val session = ToolSession(toolHost, settings, conv, project, skills, ui)
            session.canSee = ep.vision
            session.modelName = com.jack.ai.data.modelLabel(model)
            session.unlocked.addAll(unlockedStart)
            val level = thinking
            var lastRequestHadTools = false
            var terminal: kotlinx.serialization.json.JsonObject? = null
            val agent = Agent({ msgs, t ->
                lastRequestHadTools = !t.isNullOrEmpty()
                client.stream(ep, msgs, level, settings.temperature, t, avoidUncertainReplay = true, studio = session.studioImages)
            }, sendReasoning = thinkingOn, splitNotes = true)
            // 插话队列就是这条活队列本身：上一条回答收尾时还没读到的插话，由这一条接着处理（回答结束时没用上的还会重发成新消息）。
            // 这里不能 clear()：上一条回答在收尾、新回答还没开始跑的窗口里，用户发的话会被 send() 当成插话塞进队列，clear 会把它静默丢掉
            val myInterjections = interjectionsOf(convId)
            val myReports = reportsOf(convId)
            running[convId] = reply.id
            currentCoroutineContext().job.invokeOnCompletion { running.remove(convId, reply.id) }
            val reasoning = agent.reasoning
            val content = agent.content
            var lastFlush = 0L
            var savedAt = android.os.SystemClock.elapsedRealtime()
            var saving: Job? = null
            // 思考摘要：后台模型把一段段思考压成小标题（见 ThinkSummary）
            val summaries = java.util.concurrent.CopyOnWriteArrayList<com.jack.ai.data.ThinkStep>()
            fun steps() = (agent.notes + summaries).sortedBy { it.at }
            // 摘要在另一个线程里读：存一份快照
            val seenReasoning = java.util.concurrent.atomic.AtomicReference("")
            val answering = java.util.concurrent.atomic.AtomicBoolean(false)
            fun flush() {
                val r = reasoning.toString()
                val c = content.toString()
                val t = agent.trail.toList()
                seenReasoning.set(r)
                answering.set(c.isNotBlank())
                val st = steps()
                patchMessage(convId, reply.id) { it.copy(reasoning = r, content = c, trail = t, steps = st) }
            }
            // 先做可能挂起、取消的快照，再启用独立摘要任务，避免首次快照被取消后无人收尾。
            val wsDir = com.jack.ai.data.Workspace.dir(getApplication(), com.jack.ai.data.Workspace.key(conv))
            val before = withContext(Dispatchers.IO) { runCatching { com.jack.ai.data.Deliverables.snapshot(wsDir) }.getOrNull() }
            val summarizer = launchThinkSummarizer(settings, convId, reply.id, summaries, seenReasoning, answering, ::steps)
            // 出错停下时记下是哪种错，能自动接着做的（网络断了、服务一时忙）就接着做
            var failure: Exception? = null
            var cancelled = false
            try {
                // 拼历史要读图、转码，放到后台线程，免得界面卡
                // 按上一条回答当初一轮轮瘦身的样子重放一遍，追问时前面那一大段和上次发的一样，缓存照样命中（见 ContextSlim.replay）
                val history = withContext(Dispatchers.Default) { buildHistory(toolSet != null).also { h -> ContextSlim.replay(h) { com.jack.ai.data.Spill.save(wsDir, it) } } }
                suspend fun boundary(stage: String, tool: String? = null) {
                    val app = getApplication<Application>()
                    WorkService.awaitTurn(app, convId) { checkpointReply(convId, reply.id, "paused") }
                    guardReplyBackground(convId, tool)
                    checkpointReply(convId, reply.id, stage)
                    guardReplyBackground(convId, tool)
                }
                // 创建目标的工具可能刚写盘，不能使用还没来得及更新的 UI 快照。
                suspend fun checkpointGoal() {
                    withContext(Dispatchers.IO) {
                        val app = getApplication<Application>()
                        val g = Goals.current(app, convId)?.takeIf { it.status == "active" } ?: return@withContext
                        TaskCheckpoint.save(TaskCheckpoint.file(app.filesDir, Goals.workId(convId)), g.id, history, gate.spent, run = g.id)
                    }
                }
                agent.run(
                    messages = history,
                    tools = toolSet,
                    maxRounds = { session.maxRounds },
                    maxToolCalls = { session.maxRounds },
                    avoidUncertainReplay = true,
                    beforeRequest = { _, _ -> boundary("request") },
                    execute = { name, args ->
                        boundary("tool", name)
                        replyEngine.execute(getApplication(), settings, session, gate, name, args)
                    },
                    onText = {
                        val now = System.currentTimeMillis()
                        if (now - lastFlush > 60) {
                            lastFlush = now
                            flush()
                            WorkService.stream(getApplication(), convId)
                            val tick = android.os.SystemClock.elapsedRealtime()
                            if (tick - savedAt >= 20_000 && saving?.isActive != true) {
                                savedAt = tick
                                saving = viewModelScope.launch {
                                    try { checkpointReply(convId, reply.id, null) }
                                    catch (e: TaskCheckpoint.Blocked) { core.toast(e.message.orEmpty()) }
                                }
                            }
                        }
                    },
                    onUsage = { ev ->
                        val total = ev.promptTokens + ev.completionTokens
                        updateConvQuiet(convId) { it.copy(lastPromptTokens = total) }
                        patchMessage(convId, reply.id) { it.copy(tokens = it.tokens + total) }
                        val used = ev.endpoint ?: ep
                        core.recordSpend(convId, used, ev.promptTokens, ev.cacheHit, ev.completionTokens, ev.prefix, exact = ev.exactCost)
                        run {
                            val c = ev.exactCost ?: com.jack.ai.data.Pricing.priceAt(used, System.currentTimeMillis())
                                ?.let { com.jack.ai.data.Pricing.cost(it, ev.promptTokens, ev.cacheHit ?: 0, ev.completionTokens) } ?: 0.0
                            gate.add(c)
                            val total = gate.spent
                            patchMessage(convId, reply.id) { it.copy(cost = total) }
                        }
                    },
                    onTools = { flush(); checkpointGoal(); checkpointReply(convId, reply.id, "ready") },
                    onRound = { flush() },
                    onFinish = { end ->
                        if (replayScope != null && lastRequestHadTools && agent.terminalUnmodified && !agent.truncated) terminal = end
                    },
                    // 调工具前那句话挪进了进度：马上刷一下界面，不然工具跑得久（下载）时回答里一直挂着这句
                    beforeTools = { flush(); checkpointGoal() },
                    // 带工具的请求被拒（比如旧记录格式接口不认）：先去掉旧的工具调用过程再试，工具照样能用；
                    // 还不行就不用工具，改成“先搜再答”
                    interjections = { generateSequence { myInterjections.poll() }.toList() },
                    notices = { generateSequence { myReports.poll() }.toList() },
                    steerPending = { myInterjections.isNotEmpty() },
                    images = { session.takeImages() },
                    studio = session.studioImages,
                    // use_skill 打开了新技能：下一轮把它的工具加上
                    retool = { PromptBuilder.toolSet(settings, skills, conv, project, session.unlocked.toSet()) },
                    slim = { msgs -> ContextSlim.slim(msgs) { com.jack.ai.data.Spill.save(wsDir, it) } },
                    recovery = Agent.Recovery { tried ->
                        // 先怀疑图片编号失效（过期或被删）：清掉记录，改回内联图片再试一次
                        if (!filesDropped && promptInput.fileIds.isNotEmpty()) {
                            filesDropped = true
                            dsFiles.forget()
                            promptInput = promptInput.copy(fileIds = emptyMap())
                            return@Recovery withContext(Dispatchers.Default) { buildHistory(toolSet != null).also { h -> ContextSlim.replay(h) { com.jack.ai.data.Spill.save(wsDir, it) } } } to toolSet
                        }
                        val attempt = if (filesDropped) tried - 1 else tried
                        when {
                            toolSet == null -> null
                            attempt == 1 -> withContext(Dispatchers.Default) { buildHistory(true, flat = true) } to toolSet
                            attempt == 2 -> {
                                val q = conv.messages.lastOrNull { it.role == "user" }?.content.orEmpty().take(300)
                                val fresh = withContext(Dispatchers.Default) { buildHistory(false) }
                                if (session.web && q.isNotBlank()) {
                                    val results = session.search(q)
                                    fresh.add(1.coerceAtMost(fresh.size), msg("system",
                                        "Web search results below. Use them in your answer and mark sources as [n](link):\n\n$results"))
                                }
                                fresh to null
                            }
                            else -> null
                        }
                    },
                )
                if (content.isBlank() && reasoning.isEmpty()) {
                    patchMessage(convId, reply.id) { it.copy(error = "没有收到回复，请重试") }
                }
                if (agent.truncated) {
                    flush()
                    patchMessage(convId, reply.id) { it.copy(truncated = true) }
                }
            } catch (e: CancellationException) {
                cancelled = true
                flush()
                // 用户按的停止：补一段做到哪了（别的原因取消的，比如删对话，不补）
                if (stopping.remove(convId)) patchMessage(convId, reply.id) { m ->
                    StopReport.build(m).takeIf { it.isNotEmpty() }?.let { m.copy(content = m.content.trimEnd() + it) } ?: m
                }
                throw e
            } catch (e: TaskCheckpoint.Blocked) {
                flush()
                failure = e
                patchMessage(convId, reply.id) { it.copy(error = e.message, replyStage = "review") }
            } catch (e: ApiException) {
                flush()
                failure = e
                patchMessage(convId, reply.id) { it.copy(error = e.message) }
            } catch (e: IOException) {
                flush()
                failure = e
                patchMessage(convId, reply.id) { it.copy(error = "网络连接失败：${e.message ?: "请检查网络"}" + com.jack.ai.api.Net.hint()) }
            } catch (e: Exception) {
                flush()
                patchMessage(convId, reply.id) { it.copy(error = "出错了：${e.message}") }
            } finally {
                stopping.remove(convId)
                clearReplyBackgroundLoss(convId)
                saving?.cancel()
                summarizer?.cancel()
                // 停止或出错时，把还在“搜索中”的标记清掉
                // 顺便记下这条回答用了多久（回答底下那行总账用）
                val ended = System.currentTimeMillis()
                patchMessage(convId, reply.id) { m ->
                    val interrupted = cancelled && m.replyStage in setOf("request", "tool")
                    val shown = m.content.trimEnd()
                    val exactEnd = if (!cancelled && m.error == null) {
                        DeepSeekReplay.capture(replayScope, terminal, shown, m.reasoning, m.trail, trimmedDisplay = true)
                    } else null
                    m.copy(content = shown, searches = m.searches.map { if (it.pending) it.copy(pending = false) else it },
                        deepSeekReplayEnd = exactEnd,
                        replyStage = if (m.replyStage == "review" || interrupted) "review" else "",
                        error = if (interrupted) "已停止。上一步可能已执行或计费，请核对后再继续。" else m.error,
                        durationMs = (ended - m.createdAt).coerceAtLeast(0))
                }
                running.remove(convId, reply.id)
                if (before != null) {
                    val delivered = withContext(NonCancellable + Dispatchers.IO) { runCatching { com.jack.ai.data.Deliverables.diff(before, wsDir) }.getOrDefault(emptyList()) }
                    if (delivered.isNotEmpty()) patchMessage(convId, reply.id) { it.copy(delivered = delivered) }
                }
                // 占着浏览器的话放出来，等着用的回答接着用
                session.releaseBrowser()
                // 这次打开的技能记进对话：之后每轮都带着它的工具，工具列表不再变，缓存照样命中
                if (session.unlocked.any { it !in conv.skillTools }) {
                    val opened = session.unlocked.toSet()
                    updateConvQuiet(convId) { it.copy(skillTools = it.skillTools + opened) }
                }
                withContext(NonCancellable) {
                    try { checkpointReply(convId, reply.id, null) }
                    catch (e: TaskCheckpoint.Blocked) { core.toast(e.message.orEmpty()); persist() }
                }
                done()
                persist()
                // 这段聊天停下一阵后，在后台写进 Kavi 的经历流
                // （关了「记忆」就不写）
                if (_state.value.settings.memoryEnabled) com.jack.ai.data.Timeline.scheduleSummary(getApplication(), convId)
                // 插的话没来得及用上（回答已经收尾了）：等这次结束后当成新消息发出去
                if (extraUser != REVIEW_PROMPT) taskSpend[convId] = gate.progress
                // 已经花到上限的不自动接着做：接了也是马上停下问，不如等用户看了再说
                replyFollowUps(convId, reply.id, currentCoroutineContext()[Job], myInterjections, myReports, work, extraUser,
                    toolsStopped = session.maxRounds == 0, underLimit = gate.underLimit, failure = failure,
                    paused = cancelled || failure is TaskCheckpoint.Blocked)
                run {
                    val m = _state.value.conversations.firstOrNull { it.id == convId }?.messages?.firstOrNull { it.id == reply.id }
                    val result = m?.error ?: m?.content?.takeLast(200)?.trim().orEmpty().ifBlank { "已停止" }
                    WorkService.finish(getApplication(), convId, workTitle, result, work || ui.tasked,
                        notifyResult = !cancelled, token = serviceToken)
                }
                compression.maybeAutoCompress(convId)
                if (failure == null) maybeReviewMemory(convId)
                // 从 Chat 交过来的 Work：做完报回去（用户按了停止的不报）
                if (work && !cancelled && conv.handoffFrom.isNotEmpty()) reportToChat(convId, reply.id)
            }
        }
    }

    /**
     * 回答收尾时还没用上的插话，当成这个对话的新消息发出去。
     * 以前只在用户还停在这个对话时才发，切到别的对话就悄悄丢了；发不出去（同时在答的太多、额度用完）也丢了。
     * 现在不在这个对话也照发；发不出去就先作为一条消息记进对话，不丢字，等用户自己再发。
     */
    internal fun resendLeftover(convId: String, text: String) {
        val conv = _state.value.conversations.firstOrNull { it.id == convId } ?: return
        // 又有新回答开始了（比如用户点了接着做）：交给它当插话
        if (busy(convId)) { interjectionsOf(convId) += text; return }
        if (_state.value.currentId == convId && _state.value.pending.isEmpty() && send(text)) return
        updateConv(convId) { it.copy(messages = it.messages + ChatMessage(role = "user", content = text)) }
        val blocked = conv.closedReason.isNotEmpty() || com.jack.ai.data.Quota.blocked(getApplication(), _state.value.settings) != null
        if (blocked || tooMany(convId)) { core.toast("插的话没来得及用上，已记在对话「${conv.title.take(12)}」里，等会儿再发一次"); persist(); return }
        startReply(convId)
    }

    private val reviewing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * 每聊几轮在后台回看一下，有值得长期记住的就记下（见 MemoryReview）。平常聊天记进全局记忆，做任务（列过清单）记进做事经验；
     * 关了记忆、关了「参与做梦」、隐私项目、Kavi 自己的后台对话不回看。出错就算了，下次再看。
     */
    private fun maybeReviewMemory(convId: String, handoff: Boolean = false) {
        val st = _state.value
        val conv = st.conversations.firstOrNull { it.id == convId } ?: return
        if (!handoff && !com.jack.ai.data.memory.MemoryReview.due(conv)) return
        if (!reviewing.add(convId)) return
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = com.jack.ai.data.memory.MemoryReview.review(
                    app, store, conv, st.project(conv.projectId), st.settings, DeepSeekClient(store.usage("聊天时回看")), handoff = handoff,
                    stillAllowed = { _state.value.acceptsReview(st, conv) },
                ) ?: return@launch
                result.memories?.let { next -> _state.update { it.copy(memories = next) } }
                val notes = listOfNotNull(
                    result.project.takeIf { it.isNotEmpty() }?.let { com.jack.ai.data.memory.MemoryReview.projectNotice(it) },
                    result.done.takeIf { it.isNotEmpty() }?.let { com.jack.ai.data.memory.MemoryReview.notice(it, result.work) },
                )
                if (notes.isNotEmpty()) {
                    val lastAnswer = conv.messages.lastOrNull { it.role == "assistant" }?.id
                    if (lastAnswer != null) patchMessage(convId, lastAnswer) { it.copy(notices = it.notices + notes) }
                }
                updateConvQuiet(convId) { it.copy(memReviewedAt = result.reviewedAt) }
                persist()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 网络、格式出错：不记，下次再回看
            } finally {
                reviewing.remove(convId)
            }
        }
    }

    // ---------- 分享进来、备份、用量 ----------

    suspend fun loadUsage(): List<UsageDay> = withContext(Dispatchers.IO) { store.loadUsage() }
    suspend fun loadToolStats(): List<com.jack.ai.data.ToolStat> = withContext(Dispatchers.IO) { store.loadToolStats() }

    suspend fun loadFlows(): List<com.jack.ai.data.browser.BrowserFlow> = withContext(Dispatchers.IO) { store.loadFlows() }
    suspend fun saveFlows(list: List<com.jack.ai.data.browser.BrowserFlow>) = withContext(Dispatchers.IO) { store.saveFlows(list) }
    suspend fun loadSiteNotes(): List<com.jack.ai.data.browser.SiteNote> = withContext(Dispatchers.IO) { store.loadSiteNotes() }
    suspend fun saveSiteNotes(list: List<com.jack.ai.data.browser.SiteNote>) = withContext(Dispatchers.IO) { store.saveSiteNotes(list) }

    internal fun msg(role: String, content: String) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    companion object {
        /** 最多几个对话同时在回答。 */
        const val MAX_PARALLEL = 3
        /** Work 一时出错后自动接着做：连着最多几次，第 n 次等 n × 这么多秒。 */
        const val AUTO_RESUME_MAX = 3
        const val AUTO_RESUME_DELAY_S = 15

        const val REVIEW_PROMPT = "请换一个更严格的视角，复核你上面那条回答：检查事实错误、计算错误、逻辑漏洞、" +
            "遗漏的重要信息和表达不清的地方，需要时可以联网核实。然后直接给出改进后的完整回答，" +
            "开头用一句话说明修正或补充了什么。如果原回答没有问题，就说“复核没有发现问题”，" +
            "并简要说明理由，不要重复全文。"

    }

    // ---------- 工具函数 ----------

    /** 工具改 App 数据时走这里。 */
    private val toolHost = object : ToolHost {
        override val app: Application get() = getApplication()
        override val store: Store get() = this@ChatViewModel.store
        override val tavily: TavilyClient get() = this@ChatViewModel.tavily
        override val web get() = this@ChatViewModel.web
        override fun conversations() = _state.value.conversations
        override fun setMemories(list: List<MemoryItem>) = _state.update { it.copy(memories = list) }
        override fun editCards(transform: (List<Flashcard>) -> List<Flashcard>) = knowledge.editCards(transform)
        override fun saveRoutine(r: Routine) = routines.saveRoutine(r)
        override fun deleteRoutine(id: String) = routines.deleteRoutine(id)
        override fun libraryIndex() = knowledge.index()
        override fun libraryChanged() = knowledge.libraryChanged()
        override fun projectIndex(p: Project) = projects.projectIndex(p)
        override fun refreshWidget() = core.refreshWidget()
        override fun updateSettings(transform: (Settings) -> Settings) = this@ChatViewModel.updateSettings(transform)
        override fun saveNote(projectId: String?, title: String, content: String) {
            val p = projectId?.let { id -> _state.value.project(id) }
            if (p == null) knowledge.addNote(title, content)
            else {
                projects.saveProject(p.copy(files = p.files + Attachment(kind = "file", name = "$title.md", text = content)))
                // 当场写一次，后面核实时读得到（平时的保存是稍后合并着写的）
                store.saveProjects(_state.value.projects)
            }
        }
    }

    /** 一次请求的上下文大概由哪些部分组成（名字, 估算 token），统计页用。conv 为空时按新对话算。 */
    /** 这个对话里用 use_skill 打开过的技能名（工具按需出现的那些）。 */
    fun openedSkillNames(conv: Conversation?): List<String> {
        val ids = conv?.skillTools.orEmpty()
        return _state.value.settings.activeSkills().filter { it.id in ids }.map { it.name }
    }

    fun contextBreakdown(conv: Conversation?): List<Pair<String, Int>> {
        val st = _state.value
        val c = conv ?: Conversation()
        val memories = if (st.settings.memoryEnabled) st.memories else emptyList()
        val (chatMemory, projectMemory) = knowledge.memoryTexts(c)
        return PromptBuilder.contextBreakdown(st.settings, c, st.project(c.projectId), memories, st.settings.activeSkills(),
            chatMemory, projectMemory, if (c.workMemoryAllowed(st.project(c.projectId))) knowledge.workMemoryText() else "")
    }

    internal fun updateConv(id: String, transform: (Conversation) -> Conversation) = core.updateConv(id, transform)
    internal fun patchMessage(convId: String, msgId: String, transform: (ChatMessage) -> ChatMessage) = core.patchMessage(convId, msgId, transform)
    internal fun updateConvQuiet(id: String, transform: (Conversation) -> Conversation) = core.updateConvQuiet(id, transform)

    /** 这个对话的持久目标：读内存里的（后台改了会经 Goals.changes 同步过来），不在主线程上整份读盘。 */
    internal fun goalOf(convId: String) = _state.value.conversations.firstOrNull { it.id == convId }?.goal
    /** 从事实库里删掉一条（连同向量）。 */
    fun deleteFact(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<android.app.Application>()
            com.jack.ai.data.memory.Facts.save(app, com.jack.ai.data.memory.Facts.load(app).filterNot { it.id == id })
            com.jack.ai.data.memory.Facts.removeVector(app, id)
        }
    }

    internal fun persist() = core.persist()

    // ---------- 交给各功能块（名字不变，界面不用改） ----------

    // 项目
    fun saveProject(project: Project) = projects.saveProject(project)
    fun deleteProject(id: String) = projects.deleteProject(id)
    fun addProjectFile(projectId: String, uri: Uri) = projects.addProjectFile(projectId, uri)

    // 附件和对话文件夹
    fun addImages(uris: List<Uri>) = files.addImages(uris)
    fun addFiles(uris: List<Uri>) = files.addFiles(uris)

    /** 贴进输入框的一大段存成 .txt 附件（见 LongPaste）。 */
    fun pasteAsFile(text: String) {
        viewModelScope.launch {
            val att = runCatching { withContext(Dispatchers.IO) { com.jack.ai.data.LongPaste.attachment(getApplication(), text) } }.getOrNull()
            _state.update {
                if (att == null) it.copy(toast = "存不下这段文字")
                else it.copy(pending = it.pending + att, toast = "贴进来的 ${text.length} 字存成了附件「${att.name}」，点开能看")
            }
        }
    }
    fun removePending(id: String) = files.removePending(id)
    fun workspaceFiles(conv: Conversation): List<File> = files.workspaceFiles(conv)
    fun addWorkspaceFiles(conv: Conversation, uris: List<Uri>, onDone: () -> Unit) = files.addWorkspaceFiles(conv, uris, onDone)
    fun deleteWorkspaceFile(file: File, onDone: () -> Unit) = files.deleteWorkspaceFile(file, onDone)

    // 导出、备份
    val exporting get() = backup.exporting
    fun exportChat(format: ChatExport.Format, image: ChatExport.ImageOptions = ChatExport.ImageOptions(), onReady: (File) -> Unit) =
        backup.exportChat(format, image, onReady)
    fun reportIssue(msgId: String, note: String) { _state.value.current?.let { feedback.report(it.id, msgId, note) } }
    suspend fun feedbackCount() = feedback.count()
    fun exportFeedback(onReady: (File) -> Unit) = feedback.export(onReady)
    fun clearFeedback() = feedback.clear()
    fun exportBackup(uri: Uri) = backup.exportBackup(uri)
    fun importBackup(uri: Uri) {
        if (waitingReplies != 0) {
            core.toast("请等排队的回答完成后再恢复")
            return
        }
        if (preparing.isNotEmpty() || deleted != null || deletedConv != null || _state.value.importing) {
            core.toast("请等文件处理或删除撤销倒计时结束后再恢复")
            return
        }
        snapshots.clear()
        backup.importBackup(uri)
    }

    // 设置和模型服务
    fun updateSettings(transform: (Settings) -> Settings) = settingsFeature.updateSettings(transform)
    suspend fun fetchModels(baseUrl: String, apiKey: String, workspaceId: String = "") = settingsFeature.fetchModels(baseUrl, apiKey, workspaceId)
    suspend fun providerBalance(p: Provider) = settingsFeature.providerBalance(p)
    fun guessModel(id: String, price: com.jack.ai.data.Price? = null) = settingsFeature.guessModel(id, price)
    fun saveProvider(p: Provider) = settingsFeature.saveProvider(p)
    fun deleteProvider(id: String) = settingsFeature.deleteProvider(id)
    suspend fun loginChatGpt(open: (String) -> Unit) = settingsFeature.loginChatGpt(open)
    suspend fun logoutChatGpt() = settingsFeature.logoutChatGpt()
    fun chatGptModel(id: String) = settingsFeature.chatGptModel(id)
    suspend fun checkBalance() = settingsFeature.checkBalance()
    suspend fun testMail(acc: com.jack.ai.data.MailAccount) = settingsFeature.testMail(acc)
    suspend fun saveConnector(server: com.jack.ai.data.integrations.McpServer) = settingsFeature.saveConnector(server)
    suspend fun loginConnector(server: com.jack.ai.data.integrations.McpServer, open: (String) -> Unit) = settingsFeature.loginConnector(server, open)
    fun setConnector(server: com.jack.ai.data.integrations.McpServer) = settingsFeature.setConnector(server)
    fun deleteConnector(id: String) = settingsFeature.deleteConnector(id)
    suspend fun importProxy(input: String) = settingsFeature.importProxy(input)
    suspend fun refreshProxy() = settingsFeature.refreshProxy()
    suspend fun testProxy() = settingsFeature.testProxy()
    fun clearProxy() = settingsFeature.clearProxy()

    // 压缩
    fun compress(convId: String? = _state.value.currentId, manual: Boolean = true) = compression.compress(convId, manual)

    // 资料库、复习卡片、记忆和梦
    fun addLibraryFiles(uris: List<Uri>, kb: String = "") = knowledge.addLibraryFiles(uris, kb)
    fun loadKbCatalog(repo: String) = knowledge.loadCatalog(repo)
    fun closeKbCatalog() = knowledge.closeCatalog()
    fun installKb(dir: String) = knowledge.installKb(dir)
    fun syncKbs() = knowledge.syncKbs()
    fun removeKb(id: String) = knowledge.removeKb(id)
    fun toggleKb(id: String, on: Boolean) = knowledge.toggleKb(id, on)
    fun createKb(name: String, onCreated: (String) -> Unit = {}) = knowledge.createKb(name, onCreated)
    /** 资料库里一份文档的正文（交给 AI 的那份文字）。后台线程调。 */
    fun libraryText(id: String) = store.libraryText(id)
    /** 按意思搜备好了多少段：(有向量的, 全部)；没有向量来源是 null。后台线程调。 */
    fun libraryCoverage() = knowledge.coverage()
    fun deleteLibraryDoc(id: String) = knowledge.deleteLibraryDoc(id)
    fun reviewCard(id: String, grade: Int) = knowledge.reviewCard(id, grade)
    fun deleteCard(id: String) = knowledge.deleteCard(id)
    fun deleteDeck(deck: String) = knowledge.deleteDeck(deck)
    fun reloadMemory() = knowledge.reloadMemory()
    fun reloadLibrary() = knowledge.reloadLibrary()
    // 用户自己在界面上改记忆：快照作废，下一轮就用改过的（Kavi 用工具存的不算，等下一张快照）
    fun addMemory(text: String) { snapshots.clear(); knowledge.addMemory(text) }
    fun updateMemory(id: String, text: String) { snapshots.clear(); knowledge.updateMemory(id, text) }
    fun deleteMemory(id: String) { snapshots.clear(); knowledge.deleteMemory(id) }
    fun clearMemories(space: String) { snapshots.clear(); knowledge.clearMemories(space) }
    fun addMemory(text: String, space: String) { snapshots.clear(); knowledge.addMemory(text, space) }
    fun moveMemory(id: String, space: String) { snapshots.clear(); knowledge.moveMemory(id, space) }

    /** 记忆空间：新建（返回 id）、改名、删掉（里面的记忆并回「生活」）。 */
    fun addSpace(name: String): String {
        val sp = com.jack.ai.data.MemorySpace(name = name.trim())
        updateSettings { it.copy(memorySpaces = it.memorySpaces + sp) }
        return sp.id
    }
    fun renameSpace(id: String, name: String) =
        updateSettings { s -> s.copy(memorySpaces = s.memorySpaces.map { if (it.id == id) it.copy(name = name.trim()) else it }) }
    fun deleteSpace(id: String) {
        updateSettings { s -> s.copy(memorySpaces = s.memorySpaces.filterNot { it.id == id }) }
        knowledge.mergeSpaceIntoDefault(id)
    }
    fun setMemorySpace(convId: String, space: String) {
        updateConvQuiet(convId) { it.copy(memorySpace = space) }
        persist()
    }
    fun resetMemory(withChatFiles: Boolean) { snapshots.clear(); knowledge.resetMemory(withChatFiles) }
    fun restoreMemory() { snapshots.clear(); knowledge.restoreMemory() }
    fun promoteMemory(id: String) { snapshots.clear(); knowledge.promoteMemory(id) }
    fun demoteMemory(id: String) { snapshots.clear(); knowledge.demoteMemory(id) }
    fun markDreamsSeen() = knowledge.markDreamsSeen()
    fun dreamNow() = knowledge.dreamNow()
    fun deleteDream(id: String) { snapshots.clear(); knowledge.deleteDream(id) }
    fun restoreDream(d: com.jack.ai.data.DreamEntry) = knowledge.restoreDream(d)

    // 对话记忆和项目记忆（存在文件夹里的 Markdown 文件）
    fun chatMemory(conv: Conversation) = knowledge.chatMemory(conv)
    fun setChatMemory(conv: Conversation, items: List<String>) { snapshots.clear(); knowledge.setChatMemory(conv, items) }
    fun moveToGlobal(conv: Conversation, item: String) { snapshots.clear(); knowledge.moveToGlobal(conv, item) }
    fun projectMemory(projectId: String) = knowledge.projectMemory(projectId)
    fun workMemory() = knowledge.workMemory()
    fun setWorkMemory(items: List<String>) { snapshots.clear(); knowledge.setWorkMemory(items) }
    fun setProjectMemory(projectId: String, items: List<String>) = editProjectMemory(projectId) { items }
    internal fun editProjectMemory(projectId: String, edit: (List<String>) -> List<String>?) {
        knowledge.editProjectMemory(projectId, edit)
        snapshots.clear()
    }
    fun setMemoryFlags(id: String, useGlobal: Boolean, inDream: Boolean) {
        updateConvQuiet(id) { it.copy(useGlobalMemory = useGlobal, inDream = inDream) }
        persist()
    }

    // 提醒和定时任务
    fun saveRoutine(r: Routine) = routines.saveRoutine(r)
    fun deleteRoutine(id: String) = routines.deleteRoutine(id)
    fun reloadRoutines() = routines.reloadRoutines()
    fun mergeInbox(openId: String? = null) = routines.mergeInbox(openId) { openSavedConversation(it) }
}
