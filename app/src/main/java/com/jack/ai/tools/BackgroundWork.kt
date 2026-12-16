package com.jack.ai.tools

import android.app.Application
import android.content.Context
import com.jack.ai.AskWidget
import com.jack.ai.api.DeepSeekClient
import com.jack.ai.api.TavilyClient
import com.jack.ai.api.WebClient
import com.jack.ai.chat.Agent
import com.jack.ai.chat.PromptBuilder
import com.jack.ai.data.Conversation
import com.jack.ai.data.Flashcard
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.LibraryIndex
import com.jack.ai.data.MemoryItem
import com.jack.ai.data.Pricing
import com.jack.ai.data.Project
import com.jack.ai.data.Routine
import com.jack.ai.data.Routines
import com.jack.ai.data.SearchRecord
import com.jack.ai.data.Store
import com.jack.ai.data.ThinkLevel
import com.jack.ai.data.activeSkills
import com.jack.ai.data.backgroundEndpoint
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.endpoint
import com.jack.ai.data.globalAllowed
import com.jack.ai.data.workMemoryAllowed
import com.jack.ai.data.projectScope
import com.jack.ai.data.checkpointKey
import com.jack.ai.data.fullAuth
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** App 没打开时（定时 Work）工具要改数据就直接读写存储。 */
class BackgroundToolHost(ctx: Context) : ToolHost {
    override val app: Application = ctx.applicationContext as Application
    override val store = Store(app)
    override val tavily = TavilyClient()
    override val web = WebClient(tavily, { store.addPaidCall(WebClient.USAGE_KEY, WebClient.PRICE) }, onFree = { store.addPaidCall(it, 0.0) })
    override fun conversations(): List<Conversation> = store.loadConversations()
    override fun setMemories(list: List<MemoryItem>) {}
    override fun editCards(transform: (List<Flashcard>) -> List<Flashcard>) = store.saveCards(transform(store.loadCards()))
    override fun saveRoutine(r: Routine) {
        Routines.saveEdited(app, r)
    }
    override fun deleteRoutine(id: String) {
        Routines.delete(app, id)
    }
    override fun libraryIndex() = LibraryIndex(com.jack.ai.data.KnowledgeBases.searchable(store))
    override fun projectIndex(p: Project) =
        LibraryIndex(p.files.filter { it.text.length > PromptBuilder.PROJECT_INLINE_CHARS }.map { it.name to it.text })
    override fun refreshWidget() = AskWidget.refresh(app)
    override fun saveNote(projectId: String?, title: String, content: String) {
        if (projectId == null) {
            val doc = com.jack.ai.data.LibraryDoc(name = "$title.md", chars = content.length)
            store.saveLibraryText(doc.id, content)
            store.saveLibrary(store.loadLibrary() + doc)
        } else {
            store.saveProjects(store.loadProjects().map { p ->
                if (p.id != projectId) p
                else p.copy(files = p.files + com.jack.ai.data.Attachment(kind = "file", name = "$title.md", text = content), updatedAt = System.currentTimeMillis())
            })
        }
    }
}

const val NO_KEY = "还没有填写 API Key，任务没法执行。到设置里填好以后，下次会按时再跑。"

/** 后台任务跑得怎么样：OK 产出了结果；FAILED 没产出；NEEDS_SETUP 没配置好（没有 API Key），根本没跑。 */
enum class TaskStatus { OK, FAILED, NEEDS_SETUP }

/** 定时 Work 的结果：文字、生成的文件，以及成没成（由代码置位，不看文字）。 */
data class TaskResult(val text: String, val files: List<GeneratedFile> = emptyList(), val status: TaskStatus = TaskStatus.OK, val spent: Double = 0.0)

/**
 * 到点在后台跑一个 Work 任务：和聊天里的 Work 一样能用全部开着的技能（邮箱、文件、联网……），
 * 文件存进这个任务对话的文件夹。用户不在线，需要确认的操作（发邮件等）一律不做。
 * 花费到 Work 上限就收尾。
 */
suspend fun runBackgroundWork(
    ctx: Context,
    r: Routine,
    log: (com.jack.ai.data.RunStep) -> Unit = {},
    /** 只给哪些工具：args 为 null 时问「给不给这个工具」，不为 null 时问「这次调用放不放行」。 */
    allow: (name: String, args: String?) -> Boolean = { _, _ -> true },
    /** 换掉默认的「后台定时任务」说明。 */
    brief: String? = null,
    /** 用哪个模型，不填用 Work 的模型。 */
    model: String? = null,
    /** 思路来自 deepseek-ai/deepseek-harness packages/goal/goal-round-driver/，MIT。目标续做使用同一份断点。 */
    goalId: String? = null,
    /** 目标这次自动续做以来已经花了多少（不含这一轮）：单次上限按「目标累计 + 这一轮」算。 */
    goalSpent: Double = 0.0,
    /** 目标：这一轮是上次被杀、接着做的（断点里记的花费是这一轮被杀前花的，要接上）；新的一轮从 0 算。 */
    roundResumed: Boolean = false,
    /** 同一目标有多轮；一轮只有一个交付编号。 */
    goalRoundId: String? = null,
    /** 拿到这次的工具会话（手机操作考试看它读到过哪些屏幕）。 */
    onSession: (ToolSession) -> Unit = {},
    /** 这是哪一次执行（WorkManager 的任务编号）：同一次的断点隔多久都接着用，见 TaskCheckpoint.save。 */
    runId: String? = null,
    /** 做完不删断点，由调用方写完收件箱、通知后自己删（[TaskCheckpoint.clear]）：中间被杀，重跑时不至于从头再做一遍。 */
    keepCheckpoint: Boolean = false,
    onProgress: (String) -> Unit = {},
): TaskResult {
    val checkpoint = TaskCheckpoint.file(ctx.filesDir, r.id)
    val prompt = r.prompt.ifBlank { r.title }
    val host = BackgroundToolHost(ctx)
    val store = host.store
    val source = r.projectScope(store.loadProjects())
    val cpKey = goalId ?: r.checkpointKey((brief ?: "") + prompt, source)
    val cpRun = goalId ?: runId
    val previous = TaskCheckpoint.resume(checkpoint, cpKey, cpRun, prompt.takeIf { brief == null && goalId == null && source == null }, r.id)
    // 上次已拿到结果，仅交付。这里不能先要求网络、模型凭据或预算，也不能重复扣费。
    if (cpRun != null && previous?.answer != null && previous.roundId == goalRoundId) {
        return TaskResult(previous.answer, previous.files, spent = previous.spent)
    }
    val s = store.loadSettings()
    // 用当前选的模型；第三方的（c: 开头）多半是聊天时临时换的、没标价格，定时任务不跟着它跑
    val ep = s.endpoint(model ?: s.backgroundModel.ifBlank { null } ?: s.model.takeIf { !it.startsWith("c:") } ?: com.jack.ai.data.MODEL_FLASH)?.takeIf { it.apiKey.isNotBlank() } ?: s.backgroundEndpoint()
        ?: return TaskResult(NO_KEY, status = TaskStatus.NEEDS_SETUP)
    com.jack.ai.data.Quota.blocked(ctx, s)?.let { return TaskResult(com.jack.ai.data.Quota.message(it) + "，这次没跑。", status = TaskStatus.FAILED) }
    val stored = store.loadConversation(r.convId)
    if (source != null && stored?.projectId != null && stored.projectId != source.id)
        throw TaskCheckpoint.Blocked("任务结果与来源项目不一致，请在原项目核对后重新安排。")
    val conv = (stored ?: Conversation(id = r.convId, title = "⏰ " + r.title))
        .copy(projectId = source?.id ?: stored?.projectId, work = true, ownLife = true)
    val skills = s.activeSkills()
    // 项目里设的任务：工具也要知道在哪个项目（隐私项目的隔离、项目资料的检索都靠它）
    val project = source ?: conv.projectId?.let { id -> store.loadProjects().firstOrNull { it.id == id } }
    // allow 筛过的工具列表；use_skill 打开了新技能时重算（见下面 retool）
    fun toolsFor(unlocked: Set<String>) = PromptBuilder.toolSet(s, skills, conv, project, unlocked)?.let { all ->
        kotlinx.serialization.json.JsonArray(all.filter { t ->
            val name = ((t as? kotlinx.serialization.json.JsonObject)?.get("function") as? kotlinx.serialization.json.JsonObject)?.get("name")
            allow((name as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty(), null)
        })
    }
    val tools = toolsFor(conv.skillTools)
    // 隐私项目里的任务不带全局记忆
    val memories = if (s.memoryEnabled && conv.globalAllowed(project)) store.loadMemories() else emptyList()
    val now = SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", Locale.ENGLISH).format(Date())
    val system = PromptBuilder.systemPrompt(s, conv, project, tools, memories, skills,
        workMemory = if (conv.workMemoryAllowed(project)) com.jack.ai.data.memory.ChatMemory.read(com.jack.ai.data.memory.ChatMemory.workFile(ctx)) else "") +
        "\n\n" + com.jack.ai.data.Persona.fill(
            (brief ?: "【Background scheduled task】It is now $now. You're running a scheduled task {user} set up in advance: 「${r.title}」. {User} isn't online and can't be asked anything, so just get it done. ") +
                (if (s.fullAuth) "{User} has turned on full authorization: actions like sending email or deleting run without a confirmation prompt. Do only what the task explicitly asks for, and nothing you're unsure about. "
                    else "Actions that need {user}'s confirmation, like sending email or deleting, will be refused; don't try them. ") +
                    "Put everything {user} needs in your final result. That result is the message {user} will read later: short, easy to read, no preamble.",
            s,
        )
    val messages = mutableListOf(
        buildJsonObject { put("role", "system"); put("content", system) },
        buildJsonObject {
            put("role", "user")
            put("content", runCatching { ContextNote.build(ctx, store, conv, skills.map { it.id }.toSet()) }.getOrDefault("") + r.prompt.ifBlank { r.title })
        },
    )
    // 上次半路被打断了：从断点接着做（系统提示换成这次的，时间是新的）
    var resumed = false
    var spent = 0.0
    previous?.let { saved ->
        resumed = true
        val fresh = messages.first()
        messages.clear()
        messages += fresh
        messages += saved.messages.drop(1)
        val notes = runCatching { com.jack.ai.data.WorkNotes.recall(com.jack.ai.data.Workspace.dir(ctx, com.jack.ai.data.Workspace.key(conv))) }.getOrDefault("")
        messages += buildJsonObject { put("role", "user"); put("content", TaskCheckpoint.RESUME_NOTE + notes) }
        // 目标的断点一直留着（一轮接一轮），里面的花费是上一轮存的：新的一轮从 0 算，免得每轮都把以前的再加一遍
        spent = if (goalId == null || (roundResumed && (saved.roundId == null || saved.roundId == goalRoundId))) saved.spent else 0.0
        onProgress("接着上次断掉的地方做")
    }
    val files = previous?.takeIf { it.roundId == goalRoundId }?.files.orEmpty().toMutableList()
    fun checkpointNow(requesting: Boolean = false, answer: String? = null) = TaskCheckpoint.save(
        checkpoint, cpKey, messages, spent, run = cpRun, requesting = requesting, files = files, answer = answer, roundId = goalRoundId)
    fun allowed(tool: String? = null) {
        if (!r.sourceProjects.isNullOrEmpty() && r.projectScope(store.loadProjects())?.id != source?.id)
            throw TaskCheckpoint.Blocked("任务的项目隐私范围已变更，请核对后继续。")
        if (cpRun == null) return
        val state = BackgroundPolicy.evaluate(ctx)
        if (!TaskCheckpoint.permitted(state, tool)) throw TaskCheckpoint.Blocked(state.reason ?: "后台运行条件不满足，请稍后继续。")
    }
    val session = ToolSession(host, s, conv, project, skills, object : ToolUi {
        override fun started(label: String) = onProgress(label)
        override fun finished(label: String, record: SearchRecord) {}
        override fun attach(file: File) {
            files.removeAll { it.path == file.absolutePath }
            files += GeneratedFile(file.name, file.absolutePath, ToolSession.mimeOf(file.name), file.length())
        }
        override suspend fun confirm(title: String, body: String, action: String): Boolean {
            if (goalId != null) com.jack.ai.data.Goals.change(ctx, conv.id) { it?.update("blocked", "$title：$body") }
            return false
        }
    })
    session.interactive = false
    onSession(session)
    session.goalRun = goalId != null
    session.unlocked.addAll(conv.skillTools)
    // 接着上次做：上次用 use_skill 打开过的技能，工具要接着带上
    if (resumed) TaskCheckpoint.skillsUsed(messages).forEach { name ->
        findSkill(skills, name)?.id?.takeIf { it in com.jack.ai.data.lazySkills(project, s, conv) }?.let { id ->
            session.unlocked.add(id)
            if (id == com.jack.ai.data.SkillIds.FLOWS) session.unlocked.add(com.jack.ai.data.SkillIds.BROWSER)
        }
    }
    val thinking = if (ep.reasoning && ep.deepseek) s.workThinking else ThinkLevel.OFF
    val client = DeepSeekClient()
    val agent = Agent({ msgs, t -> client.stream(ep, msgs, thinking, s.temperature, t, avoidUncertainReplay = cpRun != null) }, sendReasoning = ep.deepseek && thinking.effort != null)
    // 思路来自 deepseek-ai/deepseek-harness packages/goal/goal-round-driver/，MIT。只观察本次会话占用的手机端口。
    val goalMonitor = if (goalId != null) kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch {
        while (true) {
            val phone = session.phoneControl
            if (phone?.background?.paused?.value == true || phone?.background?.stopped == true ||
                (phone != null && session.phoneStops >= 0 && com.jack.ai.a11y.KaviAccessibility.stops.get() != session.phoneStops)) {
                com.jack.ai.data.Goals.change(ctx, conv.id) { it?.update("blocked", "用户已接管或停止手机操作，请查看后手动继续。") }
                break
            }
            kotlinx.coroutines.delay(200)
        }
    } else null
    try {
        agent.run(
            messages = messages,
            tools = if (resumed) toolsFor(session.unlocked.toSet()) else tools,
            maxRounds = { session.maxRounds },
            maxToolCalls = { session.maxRounds },
            execute = { name, args ->
                allowed(name)
                val limit = s.workCostLimit
                val quota = com.jack.ai.data.Quota.blocked(ctx, s)
                if (quota != null) {
                    session.maxRounds = 0
                    com.jack.ai.data.Quota.message(quota) + "。不要再调用工具，直接写出目前的结果，并说明还差什么。"
                } else if (limit > 0 && (if (goalId != null) goalSpent + spent else spent) >= limit) {
                    session.maxRounds = 0
                    "花费到了上限，不要再调用工具，直接写出目前的结果，并说明还差什么。"
                } else if (goalId != null && (com.jack.ai.data.Goals.current(ctx, conv.id)?.let { it.id != goalId || it.status != "active" } != false ||
                        com.jack.ai.data.Goals.pauseForBudget(ctx, conv.id))) "目标已停止，不要再调用工具。"
                else if (goalId != null && name == "phone" && (ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).let { it.isKeyguardLocked || it.isDeviceLocked }) {
                    com.jack.ai.data.Goals.change(ctx, conv.id) { it?.update("blocked", "需要用户解锁手机，请解锁后手动继续。") }
                    "手机已锁定，目标受阻，已通知用户。"
                } else if (!allow(name, args)) "这个工具这次不能用。"
                else session.perform(name, args).also { log(com.jack.ai.data.RunLog.stepOf(name, it.status, it.text)) }.text
            },
            retool = { toolsFor(session.unlocked.toSet()) },
            onTools = { checkpointNow() },
            beforeTools = {
                previous?.guardReplay(messages.last())
                checkpointNow()
            },
            slim = { msgs -> com.jack.ai.chat.ContextSlim.slim(msgs) },
            avoidUncertainReplay = cpRun != null,
            beforeRequest = { _, _ ->
                allowed()
                // 思路来自 deepseek-ai/deepseek-harness packages/goal/goal-round-driver/，MIT。每次模型请求前现读状态与月度预算。
                if (goalId != null) {
                    val g = com.jack.ai.data.Goals.current(ctx, conv.id)
                    if (g?.id != goalId || g.status != "active" || com.jack.ai.data.Goals.pauseForBudget(ctx, conv.id)) throw com.jack.ai.data.GoalStopped()
                }
                if (cpRun != null) checkpointNow(requesting = true)
            },
            onFinish = { final ->
                if (cpRun != null) {
                    messages += final
                    val answer = agent.lastRound.trim().ifBlank { agent.content.toString().trim() }
                    if (answer.isBlank()) throw TaskCheckpoint.Blocked("这次没有收到有效结果，请核对用量后手动继续。")
                    checkpointNow(answer = answer)
                }
            },
            onUsage = { ev ->
                val used = ev.endpoint ?: ep
                spent += ev.exactCost ?: Pricing.priceAt(used, System.currentTimeMillis())
                    ?.let { Pricing.cost(it, ev.promptTokens, ev.cacheHit ?: 0, ev.completionTokens) } ?: 0.0
                // 在结果落定之前仍保留“可能已执行”栅栏。断流返回的估算用量也不能随着下一次重启消失。
                try {
                    store.addUsage(used, ev.promptTokens, ev.cacheHit, ev.completionTokens, label = "任务「${r.title.take(12)}」", exact = ev.exactCost)
                } finally {
                    if (cpRun != null) checkpointNow(requesting = true)
                }
            },
        )
    } catch (e: com.jack.ai.data.GoalStopped) {
        val g = com.jack.ai.data.Goals.current(ctx, conv.id)
        val answer = "目标${g?.label.orEmpty()}：${g?.objective.orEmpty()}\n${g?.progress?.lastOrNull().orEmpty()}"
        checkpointNow(answer = answer)
        return TaskResult(answer, files, spent = spent)
    } catch (e: Exception) {
        // 安全拒绝可以重试；断流、超时及取消必须保留请求发出后的栅栏。
        if (cpRun != null && com.jack.ai.api.safeToResend(e)) checkpointNow()
        throw e
    } finally {
        goalMonitor?.cancel()
        // 占着浏览器的话放出来，聊天里等着用的回答接着用
        session.releaseBrowser()?.let { log(com.jack.ai.data.RunStep("phone-close", true, it)) }
    }
    if (!keepCheckpoint && goalId == null) TaskCheckpoint.clear(checkpoint)
    val text = agent.lastRound.trim().ifBlank { agent.content.toString().trim() }
    return if (text.isBlank()) TaskResult("（这次没有生成内容）", files, TaskStatus.FAILED, spent) else TaskResult(text, files, spent = spent)
}
