package com.jack.ai

import com.jack.ai.api.DeepSeekClient
import com.jack.ai.data.spaceOf
import com.jack.ai.data.isChat
import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.Project
import com.jack.ai.data.SearchRecord
import com.jack.ai.data.Settings
import com.jack.ai.data.Skill
import com.jack.ai.data.endpoint
import com.jack.ai.data.backgroundEndpoint
import com.jack.ai.data.globalAllowed
import com.jack.ai.tools.ToolSession
import com.jack.ai.tools.ToolUi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

// startReply 里几块自成一体的部分，原样搬出来，主流程读起来短一些（见 docs/架构优化.md 第 5 批）。

/** 跟这一条回答同一个主线程、同一个生命周期。首段立即显示，窗口内的尾段不必等下一个包。 */
internal class ReplyTextUpdates(
    private val scope: CoroutineScope,
    private val publish: () -> Unit,
    private val onStream: () -> Unit,
) {
    private var next = 0L
    private var pending: Job? = null

    fun changed() {
        val wait = next - SystemClock.elapsedRealtime()
        if (wait <= 0) {
            pending?.cancel()
            tick()
        } else if (pending == null) {
            pending = scope.launch {
                delay(wait)
                tick()
            }
        }
    }

    private fun tick() {
        pending = null
        next = SystemClock.elapsedRealtime() + 60
        publish()
        onStream()
    }

    /** 换轮、进工具、停止或出错时，立即对齐最新内容，不再事后补发。 */
    fun flush() {
        pending?.cancel()
        pending = null
        next = 0L
        publish()
    }
}

/**
 * 这一轮附在最后一条用户消息前面的清单，和只发变了的段落时要记进对话的「已发内容」（没有就是 null）。
 * 清单分两块：固定的（文件、表格、任务……）只发变了的段落（见 ContextNote.delta）；每条消息现算的（经历、相关记忆、推荐技能）照发。
 */
internal suspend fun ChatViewModel.replyContextNote(
    convId: String,
    conv: Conversation,
    project: Project?,
    settings: Settings,
    skills: List<Skill>,
    lastUser: ChatMessage?,
    persistNote: Boolean,
): Pair<String, Map<String, String>?> {
    var noteSent: Map<String, String>? = null
    val note = withContext(Dispatchers.IO) {
        // Chat 每轮不附最近的经历、多久没聊、深处的记忆、推荐技能、文件清单（Jack 定的：这些会把话题往别处带）；
        // 表格、提醒清单只在这个对话打开过那个技能后才带（操作它们要用编号）
        val chat = conv.isChat()
        val stable =
            runCatching { com.jack.ai.tools.ContextNote.build(getApplication(), store, conv,
                if (chat) skills.map { it.id }.filter { it in conv.skillTools }.toSet() else skills.map { it.id }.toSet(), chat = chat) }.getOrDefault("") +
            // 很长的对话里重新锚定一下「我是谁」：越聊越长时开头的设定会被冲淡（隔一阵提一次，见 ContextNote.REPEAT_AFTER）
            (if (conv.messages.size >= ANCHOR_AFTER) com.jack.ai.data.Persona.fill("【Still you】" + com.jack.ai.data.KaviSelf.text(settings).replace("\n【", "\n[") +
                "\nThis conversation has run long: keep " + (if (com.jack.ai.data.KaviSelf.plain(settings)) "" else "your own voice and ") + "the principles you started with.\n", settings) else "")
        val shown = if (persistNote) com.jack.ai.tools.ContextNote.delta(stable, conv.noteSent, conv, lastUser!!.id).also { noteSent = it.second }.first
            else stable
        shown +
            // Kavi 的连续性：最近的经历、上次见用户是什么时候（每轮变，放这里不影响缓存）
            (if (chat) "" else runCatching { com.jack.ai.data.Timeline.noteFor(getApplication(), settings, _state.value.conversations, _state.value.projects, conv) }.getOrDefault("")) +
            // 深处的记忆：和这句话相关的浮上来（不常用的不再每轮都带着）
            (if (!chat && conv.globalAllowed(project)) runCatching { com.jack.ai.data.memory.DeepRecall.note(getApplication(), settings, lastUser?.content.orEmpty(), settings.spaceOf(conv)) }.getOrDefault("") else "") +
            // 按意思推荐一两个技能（技能多了模型容易挑错）
            (if (chat) "" else runCatching { com.jack.ai.data.SkillMatcher.note(getApplication(), settings, lastUser?.content.orEmpty(), skills) }.getOrDefault("")) +
            // 语音对话：回答会被读出来，说短一点、别排版
            com.jack.ai.data.Persona.fill(com.jack.ai.chat.VoiceMode.note(convId), settings)
    }
    return note to noteSent
}

/** 回答中途要用户确认。几个对话同时在答时，弹窗上写明是哪个对话在问。 */
internal suspend fun ChatViewModel.confirmDuringReply(
    convId: String,
    title: String,
    body: String,
    action: String,
    always: com.jack.ai.data.AllowRule? = null,
): Boolean = kotlinx.coroutines.coroutineScope {
    // 只订阅一次离开前台的事件。等待人确认期间不占唤醒锁；通知不含对话、费用或操作内容。
    val app = getApplication<Application>()
    val nid = "confirm-$convId"
    WorkService.waiting(app, convId, true)
    val nag = launch {
        MainActivity.visibility.first { !it }
        runCatching { com.jack.ai.data.Routines.notify(app, nid, "Kavi 等你确认", "打开任务查看详情并决定是否继续。", openChat = convId) }
    }
    try {
        core.confirm(title, body, action, always, convId)
    } finally {
        nag.cancel()
        WorkService.waiting(app, convId, false)
        runCatching { com.jack.ai.data.Routines.cancelNotice(app, nid) }
    }
}

/** 工具执行时怎么在这条回答上显示：进度、清单、卡片、确认弹窗、文件。 */
internal class ReplyToolUi(
    private val vm: ChatViewModel,
    private val convId: String,
    private val replyId: String,
    private val workTitle: String,
    private val ask: suspend (title: String, body: String, action: String, always: com.jack.ai.data.AllowRule?) -> Boolean,
) : ToolUi {
    /** Kavi 列了清单，算在做任务：通知上写「正在工作」「完成了」。 */
    var tasked = false
        private set

    override fun started(label: String) {
        vm.patchMessage(convId, replyId) { it.copy(searches = it.searches + SearchRecord(label, pending = true, at = System.currentTimeMillis())) }
        WorkService.progress(vm.getApplication(), convId, workTitle, label, tasked)
    }


    override fun notice(text: String) = vm.patchMessage(convId, replyId) { it.copy(notices = it.notices + text) }

    override fun ask(cards: List<com.jack.ai.data.AskCard>): Boolean {
        vm.patchMessage(convId, replyId) { it.copy(asks = cards) }
        return true
    }

    override fun draft(card: com.jack.ai.data.DraftCard): Boolean {
        // 同一个平台再出一版就换掉旧的（改稿时只留最新的）
        vm.patchMessage(convId, replyId) { m -> m.copy(drafts = m.drafts.filterNot { it.platform == card.platform } + card) }
        return true
    }

    override fun endConversation(reason: String) = vm.updateConv(convId) { it.copy(closedReason = reason) }

    override fun startWork(handoff: com.jack.ai.tools.WorkHandoff): String? = vm.handOffToWork(convId, replyId, handoff)

    private var progressAt = 0L
    override fun progress(text: String) {
        WorkService.progress(vm.getApplication(), convId, workTitle, text, tasked)
        // 聊天里正在做的那一步也显示进度（一秒最多改一次，免得一直重画、一直存盘）
        val now = System.currentTimeMillis()
        if (now - progressAt < 1000) return
        progressAt = now
        vm.patchMessage(convId, replyId) { m ->
            val i = m.searches.indexOfLast { it.pending }
            if (i < 0) m else m.copy(searches = m.searches.toMutableList().also { it[i] = it[i].copy(progress = text) })
        }
    }

    override fun finished(label: String, record: SearchRecord) = vm.patchMessage(convId, replyId) { m ->
        m.copy(searches = m.searches.map { if (it.query == label && it.pending) record.copy(at = it.at) else it })
    }

    override suspend fun confirm(title: String, body: String, action: String) = ask(title, body, action, null)
    override suspend fun confirmAlways(title: String, body: String, action: String, always: com.jack.ai.data.AllowRule) = ask(title, body, action, always)

    /** 把生成或修改过的文件挂到这条回答上，显示成卡片。 */
    override fun attach(file: File) {
        val gen = GeneratedFile(file.name, file.absolutePath, ToolSession.mimeOf(file.name), file.length())
        vm.patchMessage(convId, replyId) { m -> m.copy(files = m.files.filterNot { it.path == gen.path } + gen) }
    }
}

/**
 * 思考摘要：后台模型把一段段思考压成小标题（见 ThinkSummary），写进 [summaries]。没开或没有可用的模型时返回 null。
 * [seenReasoning]、[answering] 是回答那边存的快照（摘要在另一个线程里读）。
 */
internal fun ChatViewModel.launchThinkSummarizer(
    settings: Settings,
    convId: String,
    replyId: String,
    summaries: MutableList<com.jack.ai.data.ThinkStep>,
    seenReasoning: java.util.concurrent.atomic.AtomicReference<String>,
    answering: java.util.concurrent.atomic.AtomicBoolean,
    steps: () -> List<com.jack.ai.data.ThinkStep>,
): Job? {
    // GPT（ChatGPT 账号）自己的思考摘要就带小标题（**…**）：直接拿来用，不用再请后台模型写
    if (settings.endpoint()?.chatgpt == true) return if (!settings.thinkSummary) null else viewModelScope.launch(Dispatchers.IO) {
        while (summaries.size < com.jack.ai.chat.ThinkSummary.MAX) {
            delay(com.jack.ai.chat.ThinkSummary.POLL_MS)
            val previous = summaries.map { it.text }
            val fresh = com.jack.ai.chat.ThinkSummary.gptHeadings(seenReasoning.get()).filter { it !in previous }
            if (fresh.isEmpty()) continue
            fresh.take(com.jack.ai.chat.ThinkSummary.MAX - summaries.size).forEach { summaries += com.jack.ai.data.ThinkStep("summary", it) }
            val st = steps()
            patchMessage(convId, replyId) { it.copy(steps = st) }
        }
    }
    val summaryEp = settings.backgroundEndpoint()
    // 选了「思考摘要用本地生成模型」又下好了：用手机上的 Qwen 写，不调后台模型
    val localLlm = com.jack.ai.data.LocalModels.activeLlm(getApplication(), settings)
    return if (!settings.thinkSummary || (summaryEp == null && localLlm == null)) null else viewModelScope.launch(Dispatchers.IO) {
        var done = 0
        while (summaries.size < com.jack.ai.chat.ThinkSummary.MAX) {
            delay(com.jack.ai.chat.ThinkSummary.POLL_MS)
            val r = seenReasoning.get()
            if (!com.jack.ai.chat.ThinkSummary.due(r.length - done, answering.get())) continue
            val chunk = r.substring(done)
            done = r.length
            val previous = summaries.map { it.text }
            val line = runCatching {
                if (localLlm != null) com.jack.ai.api.LocalLlm.generate(
                    com.jack.ai.data.LocalModels.dir(getApplication(), localLlm), localLlm.llm!!,
                    com.jack.ai.chat.ThinkSummary.SYSTEM, com.jack.ai.chat.ThinkSummary.input(previous, chunk.takeLast(1200)), maxNew = 32, maxPrompt = 900)
                else DeepSeekClient(store.usage("思考摘要")).complete(summaryEp!!, listOf(
                    buildJsonObject { put("role", "system"); put("content", com.jack.ai.chat.ThinkSummary.SYSTEM) },
                    buildJsonObject { put("role", "user"); put("content", com.jack.ai.chat.ThinkSummary.input(previous, chunk)) },
                ), maxTokens = 60)
            }.getOrNull()?.let { com.jack.ai.chat.ThinkSummary.clean(it, previous) } ?: continue
            summaries += com.jack.ai.data.ThinkStep("summary", line)
            val st = steps()
            patchMessage(convId, replyId) { it.copy(steps = st) }
        }
    }
}

/**
 * 回答收尾后的后续：没来得及用上的插话、来晚的后台消息等这次结束后再发；一时出错停下的自动接着做。
 * [me] 是这次回答的任务，后续都等它结束再开始。
 */
internal fun ChatViewModel.replyFollowUps(
    convId: String,
    replyId: String,
    me: Job?,
    myInterjections: java.util.Queue<String>,
    myReports: java.util.Queue<String>,
    work: Boolean,
    extraUser: String?,
    toolsStopped: Boolean,
    underLimit: Boolean,
    failure: Exception?,
    paused: Boolean = false,
) {
    // 停止或结果不明时不得让排队消息、插话或重试暗中重新启动模型。
    if (paused) {
        val unsent = generateSequence { myInterjections.poll() }.toList()
        if (unsent.isNotEmpty()) {
            updateConv(convId) { c -> c.copy(messages = c.messages + unsent.map { com.jack.ai.data.ChatMessage(role = "user", content = it) }) }
            persist()
        }
        return
    }
    // 插的话没来得及用上（回答已经收尾了）：等这次结束后当成新消息发出去
    val leftover = generateSequence { myInterjections.poll() }.toList()
    // 后台下好的消息来晚了（回答已经收尾，没带给模型）：等这次结束后叫醒 Kavi 接着做
    val lateReports = generateSequence { myReports.poll() }.toList()
    if (lateReports.isNotEmpty()) viewModelScope.launch {
        me?.join()
        wake(convId, lateReports.joinToString("\n\n"))
    }
    if (leftover.isNotEmpty()) viewModelScope.launch {
        me?.join()
        resendLeftover(convId, leftover.joinToString("\n"))
    }
    // 排队的消息：这一轮（做完、停下、出错都算）结束后发最前面那条；它答完再轮到下一条。插话要先发，排队的等下一轮
    val queuedNext = if (leftover.isEmpty()) takeQueued(convId) else null
    if (queuedNext != null) viewModelScope.launch {
        me?.join()
        resendLeftover(convId, queuedNext)
    }
    // Work 一时出错停下（网络断了、服务忙）：等一会儿自动接着做，连着最多 AUTO_RESUME_MAX 次；用户停下、花费到上限、复核的不接
    if (failure == null) autoResumes.remove(convId)
    val resumes = autoResumes[convId] ?: 0
    if (work && goalOf(convId) == null && leftover.isEmpty() && queuedNext == null && _state.value.queued[convId].isNullOrEmpty() && extraUser != ChatViewModel.REVIEW_PROMPT && !toolsStopped && underLimit &&
        failure?.let(::transient) == true && com.jack.ai.api.safeToResend(failure) &&
        com.jack.ai.data.background.BackgroundPolicy.read(getApplication()).autoResume && resumes < ChatViewModel.AUTO_RESUME_MAX) {
        autoResumes[convId] = resumes + 1
        val wait = ChatViewModel.AUTO_RESUME_DELAY_S * (resumes + 1)
        patchMessage(convId, replyId) { it.copy(error = (it.error ?: "出错了") + "\n${wait} 秒后自动接着做（第 ${resumes + 1}/${ChatViewModel.AUTO_RESUME_MAX} 次）") }
        viewModelScope.launch {
            me?.join()
            delay(wait * 1000L)
            // 这期间用户自己发了消息、点了接着做，或者对话被删了，就不再接
            val cur = _state.value.conversations.firstOrNull { it.id == convId }
            if (!busy(convId) && cur?.messages?.lastOrNull()?.id == replyId &&
                com.jack.ai.data.background.BackgroundPolicy.evaluate(getApplication()).mayResume) continueWork(convId)
        }
    }
}
