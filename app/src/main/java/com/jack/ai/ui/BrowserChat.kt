package com.jack.ai.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jack.ai.api.DeepSeekClient
import com.jack.ai.chat.Agent
import com.jack.ai.data.Conversation
import com.jack.ai.data.SearchRecord
import com.jack.ai.data.SkillIds
import com.jack.ai.data.SkillTools
import com.jack.ai.data.Store
import com.jack.ai.data.ThinkLevel
import com.jack.ai.data.activeSkills
import com.jack.ai.data.allSkills
import com.jack.ai.data.backgroundEndpoint
import com.jack.ai.data.endpoint
import com.jack.ai.tools.BackgroundToolHost
import com.jack.ai.tools.ToolSession
import com.jack.ai.tools.ToolUi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 浏览器里的 Kavi：在浏览器底部拉出来的小聊天框，问的就是正在看的这一页，也能顺手操作这一页。
 * 聊天不进对话列表（点「转到聊天」才带过去）；关掉 App 就没了。
 */
object BrowserChat {
    /** 一条消息：user 是用户说的，kavi 是回答；steps 是这次回答里做过的操作。 */
    data class Line(val role: String, val text: String, val steps: List<String> = emptyList(), val error: String? = null,
                    /** 这次回答存下的文件（表格、走势图……），点了能打开。 */
                    val files: List<File> = emptyList())

    /** 要用户确认的操作（下单、提交……）：界面弹窗，点了把结果交回来。 */
    class Ask(val title: String, val body: String, val action: String, val answer: CompletableDeferred<Boolean>)

    val lines = mutableStateListOf<Line>()
    /** 聊天框开着没有（放这里，离开浏览器再回来还开着）。 */
    var open by mutableStateOf(false)
    /** 不跟着浏览器页走：离开浏览器（切到别的 App）它接着做，做完发通知。 */
    private val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)
    var busy by mutableStateOf(false)
    var progress by mutableStateOf<String?>(null)
    var asking by mutableStateOf<Ask?>(null)

    /** 发给模型的历史（不含系统提示）。 */
    private val history = mutableListOf<JsonObject>()
    /** 上次把哪一页的正文给了模型：换了页才再给。 */
    private var pageSent = ""
    private var job: Job? = null
    private var turn = 0L
    private var profile = 0

    // 隐身和分身不沿用其他身份的小窗对话。
    fun changedTab(t: JackBrowser.Tab) {
        val next = if (t.incognito) -1 else t.account
        if (profile != next) {
            clear()
            open = false
            profile = next
        }
    }

    /** 历史最多留几条（太长了贵，也慢）。 */
    private const val MAX_HISTORY = 40

    /** App 不在眼前时发通知，点开回到浏览器、聊天框开着。 */
    private fun notifyUser(ctx: Context, title: String, text: String) {
        val i = android.content.Intent(ctx, BrowserActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        open = true
        com.jack.ai.data.Routines.notify(ctx, "browser-chat", title, text.take(300), open = i)
    }

    fun clear() {
        stop()
        lines.clear(); history.clear(); pageSent = ""
    }

    fun stop() {
        if (busy) patchLast(turn) { it.copy(text = it.text.ifBlank { "（停下了）" }) }
        turn++
        job?.cancel(); job = null
        asking?.answer?.complete(false); asking = null
        busy = false; progress = null
    }

    /** 整段聊天转成文字（转到主聊天用）。 */
    fun transcript(): String = lines.joinToString("\n\n") { (if (it.role == "user") "我：" else "Kavi：") + it.text }

    fun send(ctx: Context, text: String) {
        val q = text.trim()
        if (q.isEmpty() || busy) return
        changedTab(JackBrowser.tab)
        val id = ++turn
        val source = JackBrowser.tab
        lines += Line("user", q)
        lines += Line("kavi", "")
        busy = true
        lateinit var me: Job
        me = scope.launch {
            try {
                answer(ctx.applicationContext, q, id, source)
                if (id == turn && !source.incognito && !JackBrowser.userViewing) notifyUser(ctx.applicationContext, "浏览器里的 Kavi 做完了", lines.lastOrNull()?.text.orEmpty().ifBlank { "回来看看结果" })
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { patchLast(id) { it.copy(error = ToolSession.errorText(e)) } }
            finally {
                // 停下后马上又发了一句：新的那次已经接手，别把它的状态清掉
                if (job === me) { busy = false; progress = null; job = null }
            }
        }
        job = me
    }

    private fun patchLast(id: Long, f: (Line) -> Line) {
        if (id != turn) return
        val i = lines.lastIndex
        if (i >= 0 && lines[i].role == "kavi") lines[i] = f(lines[i])
    }

    private suspend fun answer(ctx: Context, q: String, id: Long, source: JackBrowser.Tab) {
        val store = Store(ctx)
        val s = withContext(Dispatchers.IO) { store.loadSettings() }
        val ep = s.endpoint(s.chatModel.ifBlank { s.model })?.takeIf { it.apiKey.isNotBlank() } ?: s.backgroundEndpoint()
            ?: run { patchLast(id) { it.copy(error = "还没有填 API Key，到设置里填好再来。") }; return }
        val active = s.activeSkills()
        val skills = active.filter { it.id == SkillIds.BROWSER || it.id == SkillIds.FLOWS || it.id == SkillIds.WEB }
            .ifEmpty { s.allSkills().filter { it.id == SkillIds.BROWSER } }
        val browserRules = s.allSkills().firstOrNull { it.id == SkillIds.BROWSER }?.instructions.orEmpty()
        val web = skills.any { it.id == SkillIds.WEB }
        val tools = JsonArray(listOfNotNull(SkillTools.BROWSER, SkillTools.WEB_SEARCH.takeIf { web }, SkillTools.READ_WEBPAGE.takeIf { web }))

        // 换了一页：把这一页的正文带上（只带一次，同一页接着问不重复发）
        val b = JackBrowser
        val url = source.address
        val body = if (source === b.tab && url.isNotEmpty()) {
            runCatching { b.pageText(ctx) }.getOrNull().orEmpty().substringAfter("\n\n").take(8000)
        } else ""
        if (id != turn) return
        if (source !== b.tab || source.address != url) {
            patchLast(id) { it.copy(error = "页面已经切换，请在目标页面重新提问") }
            return
        }
        val snapshot = "${source.id}\n$url\n${source.title}\n$body"
        val page = when {
            url.isEmpty() || snapshot == pageSent -> ""
            body.isBlank() -> "【Page being viewed】${source.title}\n$url\n(no readable text)\n\n"
            else -> "【Page being viewed】${source.title}\n$url\nStart of the main text:\n$body\n\n"
        }
        val question = buildJsonObject { put("role", "user"); put("content", page + q) }

        // 浏览器里的小窗口也是 Kavi：「你是谁」、名字、保密照旧，做事只讲浏览器
        val system = com.jack.ai.data.Persona.fill(
            com.jack.ai.data.KaviSelf.text(s) + com.jack.ai.data.Persona.nameLine(s).let { if (it.isEmpty()) "" else "\n\n$it" } + "\n\n" +
                com.jack.ai.data.CONFIDENTIAL_PROMPT + "\n\n" +
                "{User} is browsing in the Kavi browser and talking to you through a small panel at the bottom, so keep answers short and reply in the language {user} writes in. " +
                "If the question is about this page, answer from the page text you were given; if that's not enough, read more with browser extract or read. " +
                "If {user} wants something done on the page (click, fill in, find, compare prices, save a flow), do it with the browser tool; {user} can watch you work. " +
                (if (web) "Use web_search for information beyond the page. " else "") + "\n\nHow to use the browser:\n",
            s,
        ) + browserRules
        val messages = mutableListOf(buildJsonObject { put("role", "system"); put("content", system) }).apply { addAll(history); add(question) }

        val steps = mutableListOf<String>()
        val conv = Conversation(id = "browser-chat", title = "浏览器里的 Kavi")
        val session = ToolSession(BackgroundToolHost(ctx), s, conv, null, skills, object : ToolUi {
            override fun started(label: String) { if (id == turn) progress = label }
            override fun finished(label: String, record: SearchRecord) {
                steps += label + (record.error?.let { "（出错）" } ?: "")
                patchLast(id) { it.copy(steps = steps.toList()) }
            }
            override fun attach(file: File) { patchLast(id) { it.copy(files = it.files.filterNot { f -> f.path == file.path } + file) } }
            override suspend fun confirm(title: String, body: String, action: String): Boolean {
                val d = CompletableDeferred<Boolean>()
                if (!source.incognito && !JackBrowser.userViewing) notifyUser(ctx, "Kavi 需要你确认", title)
                withContext(Dispatchers.Main) { if (id == turn) asking = Ask(title, body, action, d) else d.complete(false) }
                return try { d.await() } finally { withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) { if (asking?.answer === d) asking = null } }
            }
        })
        session.canSee = ep.vision
        session.browserVisible = true
        val client = DeepSeekClient()
        val agent = Agent({ msgs, t -> client.stream(ep, msgs, ThinkLevel.OFF, s.temperature, t) })
        var last = 0L
        try {
            agent.run(
                messages = messages,
                tools = tools,
                maxRounds = { session.maxRounds },
                execute = { name, args -> session.execute(name, args) },
                onText = {
                    val now = System.currentTimeMillis()
                    if (now - last > 80) { last = now; val c = agent.content.toString(); patchLast(id) { it.copy(text = c) } }
                },
                onUsage = { ev -> runCatching { store.addUsage(ev.endpoint ?: ep, ev.promptTokens, ev.cacheHit, ev.completionTokens, exact = ev.exactCost) } },
                images = { session.takeImages() },
            )
        } finally {
            session.releaseBrowser()
        }
        if (id != turn) return
        pageSent = if (body.isBlank()) "" else snapshot
        val reply = agent.lastRound.trim().ifBlank { agent.content.toString().trim() }
        patchLast(id) { it.copy(text = agent.content.toString().trim().ifBlank { reply.ifBlank { "（没有回答）" } }) }
        // 留下这次的往来，太长就从头裁掉（只在用户消息那里裁，工具调用和结果不拆开）
        history.clear()
        // 截图（图片消息）不留着：每轮都重发太贵，换成一句话
        history += messages.drop(1).map { m ->
            if ((m["role"] as? JsonPrimitive)?.content == "user" && m["content"] is JsonArray)
                buildJsonObject { put("role", "user"); put("content", "（这里原来是网页截图）") } else m
        }
        while (history.size > MAX_HISTORY) {
            val next = history.drop(1).indexOfFirst { (it["role"] as? JsonPrimitive)?.content == "user" }
            if (next < 0) break
            repeat(next + 1) { history.removeAt(0) }
        }
    }
}
