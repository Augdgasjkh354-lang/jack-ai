package com.jack.ai.data.workflow

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.jack.ai.data.Conversation
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.InboxItem
import com.jack.ai.data.Routines
import com.jack.ai.data.queuedName
import com.jack.ai.data.restoreAlarmIdentity
import com.jack.ai.data.SearchRecord
import com.jack.ai.data.Settings
import com.jack.ai.data.SafeFile
import com.jack.ai.data.ScheduleJournal
import com.jack.ai.data.ScheduledTicket
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.background.ExitKind
import com.jack.ai.data.background.RecoveryPolicy
import com.jack.ai.data.scheduleKavi
import com.jack.ai.data.scheduledConstraints
import com.jack.ai.data.scheduledForeground
import com.jack.ai.data.Store
import com.jack.ai.data.Workspace
import com.jack.ai.data.allSkills
import com.jack.ai.data.backgroundEndpoint
import com.jack.ai.data.packs.PackHost
import com.jack.ai.data.packs.PackManifest
import com.jack.ai.data.packs.PackRuntime
import com.jack.ai.data.packs.PackToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 工作流的存取、定时、在后台跑。
 * 存在 files/workflows.json；每个工作流最近 30 次的运行记录在 files/workflow_runs/<id>.json。
 * 定时用和定时任务一样的闹钟（到点由 AlarmReceiver 叫醒），真正跑在 WorkManager 里，App 被杀了也能起来。
 */
object Workflows {
    const val ACTION = "com.jack.ai.WORKFLOW"
    private const val KEEP_RUNS = 30
    private val LOCK = Any()

    private val _all = MutableStateFlow<List<Workflow>?>(null)
    /** 界面看的：工作流列表（第一次读时从文件加载）。 */
    fun flow(ctx: Context): StateFlow<List<Workflow>?> { if (_all.value == null) _all.value = load(ctx); return _all.asStateFlow() }

    /** 正在跑的工作流 id（界面上显示转圈）。 */
    val running = MutableStateFlow<Set<String>>(emptySet())

    private fun file(ctx: Context) = File(ctx.filesDir, "workflows.json")
    private fun runsFile(ctx: Context, id: String) = File(ctx.filesDir, "workflow_runs/$id.json")
    fun filesDir(ctx: Context, id: String) = Workspace.dir(ctx, convId(id))
    fun convId(id: String) = "workflow_$id"

    fun load(ctx: Context): List<Workflow> = synchronized(LOCK) {
        runCatching { WorkflowFormat.json.decodeFromString(ListSerializer(Workflow.serializer()), file(ctx).readText()) }.getOrDefault(emptyList())
    }

    internal fun reloadAfterRestore(ctx: Context) {
        val list = load(ctx)
        _all.value = list
        shareEntry(ctx, list)
    }

    private fun saveAll(ctx: Context, list: List<Workflow>) = synchronized(LOCK) {
        SafeFile.writeText(file(ctx), WorkflowFormat.json.encodeToString(ListSerializer(Workflow.serializer()), list))
        _all.value = list
        shareEntry(ctx, list)
    }

    // ---------- 分享、通知触发 ----------

    /** 分享菜单里的「交给 Kavi 工作流」：有开着的「分享时跑」的工作流才出现，免得平时多一项。 */
    private fun shareEntry(ctx: Context, list: List<Workflow>) = runCatching {
        val on = list.any { it.enabled && it.trigger.type == "share" }
        ctx.packageManager.setComponentEnabledSetting(android.content.ComponentName(ctx, ctx.packageName + ".WorkflowShare"),
            if (on) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            android.content.pm.PackageManager.DONT_KILL_APP)
    }

    fun shareTargets(ctx: Context) = load(ctx).filter { it.enabled && it.trigger.type == "share" }

    /** 通知里写的 App 名字或包名、关键字对不对得上（不分大小写）。 */
    fun matches(t: WfTrigger, pkg: String, app: String, title: String, text: String): Boolean {
        if (t.type != "notify") return false
        val okApp = t.app.isBlank() || listOf(app, pkg).any { it.contains(t.app.trim(), ignoreCase = true) }
        val okWord = t.keyword.isBlank() || t.keyword.split(Regex("[,，|]")).map { it.trim() }.filter { it.isNotEmpty() }
            .any { k -> (title + "\n" + text).contains(k, ignoreCase = true) }
        return okApp && okWord
    }

    /** 读通知那里每来一条就问一下：有对得上的「收到通知时跑」的工作流就放进后台跑（同一个工作流一分钟最多一次）。 */
    fun onNotification(ctx: Context, pkg: String, app: String, title: String, text: String, now: Long = System.currentTimeMillis()) {
        if (pkg == ctx.packageName) return
        load(ctx).filter { it.enabled && matches(it.trigger, pkg, app, title, text) && now - it.lastFiredAt > 60_000 }.forEach { w ->
            val input = kotlinx.serialization.json.buildJsonObject { put("app", app); put("title", title); put("text", text.take(2000)) }
            enqueue(ctx, w, "notify", input.toString())
            update(ctx, w.id) { it.copy(lastFiredAt = now) }
        }
    }

    fun get(ctx: Context, id: String) = load(ctx).firstOrNull { it.id == id }

    /** 按 id 或名字找（聊天里说名字）。 */
    fun find(ctx: Context, key: String): Workflow? {
        val all = load(ctx); val k = key.trim()
        return all.firstOrNull { it.id == k } ?: all.firstOrNull { it.name == k } ?: all.firstOrNull { it.name.contains(k, true) || k.contains(it.name, true) }
    }

    /** 新建或替换（同 id），排好下一次。 */
    fun save(ctx: Context, w: Workflow, now: Long = System.currentTimeMillis()): Workflow = synchronized(LOCK) {
        val old = get(ctx, w.id)
        val saved = w.copy(restoreEpoch = old?.restoreEpoch.orEmpty(), createdAt = old?.createdAt ?: w.createdAt.takeIf { it > 0 } ?: now,
            updatedAt = maxOf(now, (old?.updatedAt ?: -1L) + 1),
            // 改了定时就从现在重新算
            lastFiredAt = if (old != null && old.trigger == w.trigger) old.lastFiredAt else 0)
        saveAll(ctx, load(ctx).filterNot { it.id == w.id } + saved)
        schedule(ctx, saved)
        saved
    }

    fun update(ctx: Context, id: String, f: (Workflow) -> Workflow) = synchronized(LOCK) {
        val w = get(ctx, id) ?: return@synchronized
        val n = f(w).let {
            if (it.enabled != w.enabled) it.copy(updatedAt = maxOf(System.currentTimeMillis(), w.updatedAt + 1)) else it
        }
        saveAll(ctx, load(ctx).map { if (it.id == id) n else it })
        schedule(ctx, n)
    }

    fun delete(ctx: Context, id: String) = synchronized(LOCK) {
        cancel(ctx, id)
        saveAll(ctx, load(ctx).filterNot { it.id == id })
        runsFile(ctx, id).delete()
        Unit
    }

    // ---------- 运行记录 ----------

    fun runs(ctx: Context, id: String): List<WfRun> = synchronized(LOCK) {
        runCatching { WorkflowFormat.json.decodeFromString(ListSerializer(WfRun.serializer()), runsFile(ctx, id).readText()) }.getOrDefault(emptyList())
    }

    internal fun addRun(ctx: Context, r: WfRun) = synchronized(LOCK) {
        val list = (listOf(r) + runs(ctx, r.workflowId).filterNot { it.id == r.id }).take(KEEP_RUNS)
        SafeFile.writeText(runsFile(ctx, r.workflowId), WorkflowFormat.json.encodeToString(ListSerializer(WfRun.serializer()), list))
    }

    // ---------- 定时 ----------

    fun scheduleAll(ctx: Context) = load(ctx).forEach { w ->
        runCatching {
            val due = missed(w, System.currentTimeMillis())
            if (due != null) fire(ctx, w.id, w.restoreEpoch, due, w.updatedAt) else schedule(ctx, w)
        }.onFailure {
            runCatching { Routines.notify(ctx, "wf_${w.id}", "工作流未能安排", "请核对系统限制和存储空间", open = openIntent(ctx, w)) }
        }
    }

    /** 只补最近的一次，不把新建或改过时间的工作流往过去套。 */
    internal fun missed(w: Workflow, now: Long): Long? {
        if (!w.enabled || w.trigger.type != "schedule") return null
        val after = maxOf(w.createdAt, w.updatedAt, w.lastFiredAt)
        if (after <= 0) return null
        if (w.trigger.repeat in setOf("interval", "watch")) {
            val interval = w.trigger.everyMin.coerceAtLeast(15) * 60_000L
            return if (now - after >= interval) now - (now - after) % interval else null
        }
        val window = if (w.trigger.repeat == "once") Routines.CATCH_UP_MS else Routines.CATCH_UP_REPEAT_MS
        return WorkflowFormat.nextAt(w, maxOf(after, now - window - 1))?.takeIf { it <= now }
    }

    fun schedule(ctx: Context, w: Workflow) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val pi = alarm(ctx, w.id, w.restoreEpoch)
        am.cancel(pi)
        val t = WorkflowFormat.nextAt(w, System.currentTimeMillis()) ?: return
        am.scheduleKavi(t, alarm(ctx, w.id, w.restoreEpoch, t, w.updatedAt), reminder = false)
    }

    fun cancel(ctx: Context, id: String) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am?.cancel(alarm(ctx, id))
        get(ctx, id)?.restoreEpoch?.takeIf { it.isNotEmpty() }?.let { am?.cancel(alarm(ctx, id, it)) }
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork("workflow:$id")
        wm.cancelAllWorkByTag("workflow:$id")
    }

    private fun alarm(ctx: Context, id: String, restoreEpoch: String = "", due: Long = 0, version: Long = 0) = PendingIntent.getBroadcast(
        ctx, ("wf:$id").hashCode(),
        Intent(ctx, com.jack.ai.data.AlarmReceiver::class.java).setAction(ACTION)
            .setData(restoreAlarmIdentity("workflow", id, restoreEpoch) ?: android.net.Uri.Builder().scheme("kavi-task").authority("workflow").appendPath(id).build())
            .putExtra("id", id).putExtra("restoreEpoch", restoreEpoch).putExtra("due", due).putExtra("version", version),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** 闹钟登记失败时保留原记录；在 Worker 真正开始时才划掉此次。 */
    fun fire(ctx: Context, id: String, restoreEpoch: String, due: Long = 0L, version: Long = 0L) {
        val w = get(ctx, id) ?: return
        if (!w.enabled || w.restoreEpoch != restoreEpoch || w.trigger.type != "schedule" || version != 0L && w.updatedAt != version) return
        val now = System.currentTimeMillis()
        val at = due.takeIf { it > 0 } ?: missed(w, now) ?: return
        if (at <= w.lastFiredAt || at > now) return
        try {
            enqueue(ctx, w, "schedule", due = at).result.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            synchronized(LOCK) {
                val current = get(ctx, id)
                if (current != null && current.restoreEpoch == w.restoreEpoch && current.updatedAt == w.updatedAt && current.enabled)
                    schedule(ctx, current.copy(lastFiredAt = now, enabled = current.trigger.repeat != "once"))
            }
        }
    }

    internal fun claimScheduled(ctx: Context, w: Workflow, due: Long, now: Long): Boolean = synchronized(LOCK) {
        val current = get(ctx, w.id) ?: return@synchronized false
        if (!current.enabled || current.restoreEpoch != w.restoreEpoch || current.updatedAt != w.updatedAt ||
            current.lastFiredAt >= due || due > now) return@synchronized false
        saveAll(ctx, load(ctx).map {
            if (it.id == w.id) current.copy(lastFiredAt = now, enabled = current.trigger.repeat != "once") else it
        })
        true
    }

    /** 放到后台跑（手动点「跑一下」也走这里，切出 App 也不停）。 */
    fun enqueue(ctx: Context, id: String, trigger: String, input: String = "") {
        val w = get(ctx, id) ?: return
        if (!w.enabled && trigger != "manual") return
        enqueue(ctx, w, trigger, input)
    }

    private fun enqueue(ctx: Context, w: Workflow, trigger: String, input: String = "", due: Long = 0): androidx.work.Operation {
        val id = w.id
        val req = OneTimeWorkRequestBuilder<WorkflowWorker>()
            .addTag("workflow:$id")
            .setInputData(workDataOf("id" to id, "trigger" to trigger, "input" to input, "restoreEpoch" to w.restoreEpoch,
                "version" to w.updatedAt, "due" to due))
            .setConstraints(scheduledConstraints(ctx, trigger !in setOf("manual", "share") && w.steps.needsNetwork()))
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 5, java.util.concurrent.TimeUnit.MINUTES)
            .build()
        // 同一个工作流只排一份：上一次还没跑完，这次就不再排
        return WorkManager.getInstance(ctx).enqueueUniqueWork(queuedName("workflow:$id", w.restoreEpoch), ExistingWorkPolicy.KEEP, req)
    }

    /**
     * 真的跑一次：记运行记录，结果按 deliver 送到收件箱或通知；出错了发通知说哪一步错了。
     * [callTool] 在聊天里跑时用当前对话的工具（同一套确认）；后台跑时为空，用后台的工具，要确认的一律不做。
     */
    suspend fun run(
        ctx: Context, w: Workflow, trigger: String, input: JsonElement? = null,
        callTool: (suspend (String, JsonObject) -> String)? = null, executionId: String? = null, onStep: (WfStepLog) -> Unit = {},
    ): WfRun {
        running.update { it + w.id }
        try {
            val store = Store(ctx)
            val settings = withContext(Dispatchers.IO) { store.loadSettings() }
            val files = mutableListOf<GeneratedFile>()
            val host = AppWfHost(ctx, settings, w, callTool, files, managed = executionId != null && trigger != "test")
            val r = try {
                WorkflowEngine(host).run(w, trigger, input, onStep).let { if (executionId == null) it else it.copy(id = executionId) }
            } finally {
                host.release()
            }
            // 编辑器里试跑：不记运行记录，结果不另外送（步骤里自己发的通知、收件箱照常发）
            if (trigger != "test") withContext(Dispatchers.IO) {
                addRun(ctx, r)
                deliver(ctx, store, w, r, files)
                // 监控：这次没「停下」就是满足了，满足一次就关掉，不再查
                if (trigger == "schedule" && w.trigger.type == "schedule" && w.trigger.repeat == "watch" && r.status == "ok") {
                    stopCurrent(ctx, w)
                    Routines.notify(ctx, "wf_${w.id}_hit", "⚙ 「${w.name}」等到了", r.output.take(200).ifBlank { "监控的条件满足了，已经停止监控" }, open = openIntent(ctx, w))
                }
            }
            return r
        } finally {
            running.update { it - w.id }
        }
    }

    internal fun stopCurrent(ctx: Context, w: Workflow) = synchronized(LOCK) {
        val current = get(ctx, w.id)
        if (current != null && current.restoreEpoch == w.restoreEpoch && current.updatedAt == w.updatedAt && current.enabled)
            update(ctx, w.id) { it.copy(enabled = false) }
    }

    /** 点了工作流的通知：工作流页打开后直接展开这一个。 */
    val openRequest = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    internal fun openIntent(ctx: Context, w: Workflow) = android.content.Intent(ctx, com.jack.ai.MainActivity::class.java)
        .setAction(com.jack.ai.MainActivity.ACTION_OPEN_WORKFLOW).putExtra("wfId", w.id)
        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)

    private fun deliver(ctx: Context, store: Store, w: Workflow, r: WfRun, files: List<GeneratedFile>) {
        val bad = r.status == "failed" || r.status == "limit"
        if (bad) {
            Routines.notify(ctx, "wf_${w.id}", "⚙ 工作流「${w.name}」没跑完", r.error.take(200) + "\n点开看是哪一步", open = openIntent(ctx, w))
            return
        }
        // 自己写了「发到收件箱」「发通知」的步骤，就不再额外送一份
        val sent = r.steps.any { it.type == "message" || it.type == "notify" }
        if (sent && files.isEmpty()) return
        val text = (if (r.status == "stopped") "停下了：${r.error}\n\n" else "") + r.output.ifBlank { "跑完了，没有要说的结果。" }
        when (w.deliver) {
            "inbox" -> store.addInbox(InboxItem(w.id, convId(w.id), "⚙ ${w.name}", "工作流 · ${triggerLabel(r.trigger)}", text, files = files, work = true, answerId = r.id))
            "notify" -> Routines.notify(ctx, "wf_${w.id}", "⚙ ${w.name}", text.take(300), open = openIntent(ctx, w))
        }
    }

    fun triggerLabel(t: String) = when (t) {
        "schedule" -> "到点自动跑"; "chat" -> "在聊天里跑"; "test" -> "试跑"; "notify" -> "收到通知"; "share" -> "分享过来"; else -> "手动跑"
    }
}

/**
 * App 里的工作流本事。工具：聊天里跑时用对话的那套；后台跑时开一个后台工具会话，要确认的事一律不做（授权在第 6 步做）。
 * 模型用后台模型，花的钱记在统计页「后台 · 工作流 · 名字」，同时算进这次的花钱上限。
 */
private class AppWfHost(
    private val ctx: Context,
    private val settings: Settings,
    private val w: Workflow,
    private val callTool: (suspend (String, JsonObject) -> String)?,
    private val files: MutableList<GeneratedFile>,
    private val managed: Boolean,
) : WfHost {
    private val store = Store(ctx)
    private val conv by lazy { Conversation(id = Workflows.convId(w.id), title = "⚙ ${w.name}") }
    /** 正在跑的这一步保存时授权过：它要问用户的，照授权放行。 */
    @Volatile private var granted = false
    /** 这一步问过、没放行的那句（报错时告诉用户）。 */
    @Volatile private var refused: String? = null
    @Volatile private var stopped: String? = null

    override suspend fun blocked(): String? {
        if (!managed) return null
        return withContext(Dispatchers.IO) {
            val live = Workflows.get(ctx, w.id)
            when {
                // 一次性安排领取后会自动关闭，只有用户编辑/开关才改变 updatedAt。
                live == null || live.restoreEpoch != w.restoreEpoch || live.updatedAt != w.updatedAt ->
                    "工作流已变更、移除或无法读取，已停止执行，请核对已完成步骤。"
                // 原授权的时间、范围和步骤必须仍在；不能借用运行之后才增加的新授权。
                !live.grants.containsAll(w.grants) -> "工作流授权已撤销或变更，已停止执行，请核对已完成步骤。"
                else -> null
            }
        }
    }

    private val lazySession = lazy {
        val ui = object : com.jack.ai.tools.ToolUi {
            override fun started(label: String) {}
            override fun finished(label: String, record: SearchRecord) {}
            override fun attach(file: File) { files += GeneratedFile(file.name, file.path, mime(file.name), file.length()) }
            // 后台没人看着：保存时授权过的放行（付款、密码这类除外），别的一律不做
            override suspend fun confirm(title: String, body: String, action: String): Boolean {
                // 工具可能等待一段时间后才要求确认，不能只看进入本步骤时的快照。
                stopped = blocked()
                val ok = stopped == null && granted && !WfGrants.NEVER.containsMatchIn(title + body)
                if (!ok) refused = title
                return ok
            }
        }
        com.jack.ai.tools.ToolSession(com.jack.ai.tools.BackgroundToolHost(ctx), settings, conv, null, settings.allSkills().filter { it.enabled }, ui)
            .apply { interactive = false }
    }
    private val session by lazySession

    suspend fun release() {
        if (lazySession.isInitialized()) session.releaseBrowser()
    }

    override fun canRepeat(step: WfStep): Boolean = if (step.type == "tool")
        step.tool in setOf("read_file", "list_files", "get_goal", "query_trains") else super.canRepeat(step)

    override suspend fun tool(name: String, args: JsonObject, step: WfStep): String {
        callTool?.let { return it(name, args) }
        granted = WfGrants.allowed(w, step); refused = null; stopped = null
        val out = try { session.perform(name, args.toString()) } finally { granted = false }
        stopped?.let { throw IllegalStateException(it) }
        if (out.status != com.jack.ai.tools.ToolStatus.OK) {
            val why = out.text.lineSequence().firstOrNull().orEmpty().take(300)
            throw IllegalStateException(when {
                out.status != com.jack.ai.tools.ToolStatus.REJECTED -> why
                WfGrants.allowed(w, step) -> "这一步碰到了付款、密码这类，授权了也不做：${refused ?: why}"
                else -> "这一步要你确认（${refused ?: why}），后台跑时不做。在工作流页编辑后保存时同意授权，以后就不用问"
            })
        }
        return out.text
    }

    override suspend fun ai(prompt: String, system: String, json: Boolean): Pair<String, Double> {
        val ep = settings.backgroundEndpoint() ?: throw IllegalStateException("还没有设置能用的模型")
        var cost = 0.0
        val client = com.jack.ai.api.DeepSeekClient { e, p, h, c -> cost += store.addUsage(e, p, h, c, label = "后台 · 工作流 · ${w.name}") ?: 0.0 }
        val msgs = buildList {
            add(buildJsonObject { put("role", "system"); put("content", system.ifBlank { "你在帮用户跑一个固定的工作流「${w.name}」里的一步，没有人在线，不要提问，直接按要求给出结果。" }) })
            add(buildJsonObject { put("role", "user"); put("content", prompt.take(60_000)) })
        }
        val text = withContext(Dispatchers.IO) { client.complete(ep, msgs, maxTokens = 4000, jsonMode = json) }
        return text to cost
    }

    override suspend fun notify(title: String, body: String) = Routines.notify(ctx, "wf_${w.id}_${System.nanoTime() % 1000}", title, body)

    override suspend fun message(title: String, text: String) = withContext(Dispatchers.IO) {
        store.addInbox(InboxItem(w.id, Workflows.convId(w.id), "⚙ $title", "工作流", text, work = true))
    }

    override suspend fun file(name: String, text: String): String = withContext(Dispatchers.IO) {
        val safe = name.replace(Regex("""[\\/:*?"<>|\n\r\t]"""), "_").trim().ifBlank { "结果.txt" }.take(80)
        val f = File(Workflows.filesDir(ctx, w.id).apply { mkdirs() }, safe)
        writeWorkflowOutput(f, text)
        files += GeneratedFile(f.name, f.path, mime(f.name), f.length())
        f.path
    }

    override suspend fun code(code: String, vars: JsonObject): String {
        val m = PackManifest("workflow-code", "工作流代码", tools = listOf(PackToolSpec("main", "代码")))
        val r = PackRuntime.run(m, "export async function main(vars, kavi) {\n$code\n}", "main", vars, emptyMap(), NoPowers, 30_000)
        if (!r.ok) throw IllegalStateException(r.text)
        return r.text
    }

    private fun mime(n: String) = java.net.URLConnection.guessContentTypeFromName(n) ?: "text/plain"
}

/** 工作流里的代码只能算东西，联网、文件这些用别的步骤。 */
private object NoPowers : PackHost {
    override fun call(op: String, arg: JsonElement): JsonElement = throw IllegalStateException("工作流的「跑代码」只能算东西；联网、存文件用别的步骤")
    override suspend fun callAsync(op: String, arg: JsonElement): JsonElement =
        if (op == "sleep") JsonNull else throw IllegalStateException("工作流的「跑代码」只能算东西；联网、调模型用别的步骤")
}

/** 不能使用用户可能已有的同名 .tmp 文件做暂存，失败时原文件不动。 */
internal fun writeWorkflowOutput(target: File, text: String) {
    require(target.name != "." && target.name != "..") { "文件名无效" }
    val temp = File.createTempFile(".tmp-", ".part", target.parentFile)
    try {
        temp.outputStream().use { out -> out.write(text.toByteArray()); out.fd.sync() }
        java.nio.file.Files.move(temp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}

internal fun List<WfStep>.needsNetwork(): Boolean = any {
    it.type == "ai" || it.type == "tool" && it.tool !in setOf("read_file", "list_files", "get_goal") ||
        it.then.needsNetwork() || it.otherwise.needsNetwork() || it.steps.needsNetwork()
}

class WorkflowWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result =
        (applicationContext as com.jack.ai.KaviApp).replyEngine.withWorker {
            try {
                withContext(Dispatchers.IO) { runAdmitted() }
            } catch (_: java.io.IOException) {
                runCatching { Routines.notify(applicationContext, "wf-error-$id", "工作流存储失败", "请检查可用空间，再核对执行进度和用量。") }
                Result.retry()
            }
        }

    private suspend fun runAdmitted(): Result {
        val ctx = applicationContext
        val key = inputData.getString("id") ?: return Result.failure()
        val w = Workflows.get(ctx, key) ?: return Result.success()
        val trigger = inputData.getString("trigger") ?: "manual"
        val due = inputData.getLong("due", 0L)
        val revision = inputData.getLong("version", -1)
        if (!w.acceptsQueued(inputData.getString("restoreEpoch")) || revision != -1L && w.updatedAt != revision) return Result.success()
        val worker = id.toString()
        val journal = ScheduleJournal(ctx.noBackupFilesDir, "workflow", key, "${w.restoreEpoch}:${w.updatedAt}")
        val now = System.currentTimeMillis()
        val old = try { journal.read() } catch (_: Exception) {
            return review(w, trigger, null, "执行记录损坏")
        }
        when (old?.state(worker, now)) {
            ScheduledTicket.State.FINISHED -> return Result.success()
            ScheduledTicket.State.RECHECK -> {
                // 网络刚断、服务超时或进程退出后，不重做整条工作流（外部步骤可能已经生效）。
                val result = review(w, trigger, old, "上次的工作流中断")
                journal.finish(old)
                return result
            }
            else -> Unit
        }
        if (!w.enabled && trigger != "manual" && !(revision == -1L && trigger == "schedule" && w.trigger.repeat == "once"))
            return Result.success()
        if (revision == -1L && runAttemptCount > 0) return review(w, trigger, null, "旧任务缺少执行回执")
        if (trigger !in setOf("manual", "share")) {
            val policy = BackgroundPolicy.evaluate(ctx)
            if (!policy.allowLocal || w.steps.needsNetwork() && !policy.allowNetwork) return Result.retry()
        }
        if (trigger == "schedule" && due > 0) {
            if (w.lastFiredAt >= due) return Result.success()
            if (RecoveryPolicy.exitSince(ctx, due) == ExitKind.USER) return review(w, trigger, null, ExitKind.USER.label)
        }
        val ticket = journal.begin(worker, now, old) ?: return Result.success()
        if (trigger == "schedule" && due > 0 && !Workflows.claimScheduled(ctx, w, due, now)) {
            journal.finish(ticket)
            return Result.success()
        }
        val input = inputData.getString("input").orEmpty().takeIf { it.isNotBlank() }?.let { s ->
            if (s.startsWith("{")) WfTemplate.parseLoose(s) else JsonPrimitive(s)
        }
        val foreground = try {
            setForeground(scheduledForeground(ctx, id, key, now, "正在执行工作流", workflow = true))
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        var count = 0
        var cost = 0.0
        var lastProgress = 0L
        Workflows.run(ctx, w, trigger, input, executionId = worker) { step ->
            count++
            cost += step.costYuan
            if (step.type in setOf("tool", "message", "file", "ai", "notify") || count % 16 == 0)
                journal.progress(ticket, count, cost)
            val elapsed = android.os.SystemClock.elapsedRealtime()
            if (foreground && !isStopped && elapsed - lastProgress >= 1_000) {
                lastProgress = elapsed
                runCatching { setForegroundAsync(scheduledForeground(ctx, id, key, now, "已处理 $count 个步骤", workflow = true)) }
            }
        }
        journal.finish(ticket)
        return Result.success()
    }

    private fun review(w: Workflow, trigger: String, previous: ScheduledTicket?, why: String): Result {
        val ctx = applicationContext
        val text = "$why，记录到第 ${previous?.steps ?: 0} 步。请核对操作结果和用量，再决定是否重新执行。"
        val now = System.currentTimeMillis()
        val run = previous?.run ?: id.toString()
        if (Workflows.runs(ctx, w.id).none { it.id == run })
            Workflows.addRun(ctx, WfRun(id = run, workflowId = w.id, workflowName = w.name, trigger = trigger,
                startedAt = previous?.started ?: now, endedAt = now, status = "failed", error = text, costYuan = previous?.cost ?: 0.0))
        if (trigger != "manual" && w.enabled) Workflows.stopCurrent(ctx, w)
        Routines.notify(ctx, "wf_${w.id}", "工作流等待核对", text, open = Workflows.openIntent(ctx, w))
        return Result.failure()
    }
}
