package com.jack.ai.tools

import com.jack.ai.data.spaceOf
import android.content.Context
import android.net.Uri
import com.jack.ai.KaviApp
import com.jack.ai.api.DeepSeekClient
import com.jack.ai.chat.Agent
import com.jack.ai.chat.ContextSlim
import com.jack.ai.chat.PromptBuilder
import com.jack.ai.data.Attachment
import com.jack.ai.data.Attachments
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.InboxItem
import com.jack.ai.data.Spill
import com.jack.ai.data.integrations.RemoteApprovals
import com.jack.ai.data.integrations.RemoteClient
import com.jack.ai.data.integrations.RemoteFile
import com.jack.ai.data.integrations.RemoteMessage
import com.jack.ai.data.integrations.RemoteModels
import com.jack.ai.data.integrations.RemoteModes
import com.jack.ai.data.SkillIds
import com.jack.ai.data.isChat
import com.jack.ai.data.SearchRecord
import com.jack.ai.data.ThinkLevel
import com.jack.ai.data.ThinkStep
import com.jack.ai.data.activeSkills
import com.jack.ai.data.endpoint
import com.jack.ai.data.globalAllowed
import com.jack.ai.data.background.BackgroundPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 回一条从站点来的消息（用户在 iPhone、电脑上问的）：和手机上的 Chat 一样，记忆、文件、邮件、浏览器、技能都能用。
 * 每个站点对话对应 Kavi 的一个对话（id 是 remote-站点对话 id），存在 remote_convs.json；每轮答完再抄一份进收件箱，App 里能看到「📱」对话。
 * 回答边写边推到站点（一秒一次）；要确认的事在网页上问（十分钟没回就算不同意）；生成的文件传到站点。
 * 「操作其他 App」要用户在设置里单独允许远程用。
 */
object RemoteChat {
    internal enum class Outcome { DONE, FAILED, UNCERTAIN }

    internal suspend fun reply(ctx: Context, client: RemoteClient, m: RemoteMessage, approvals: RemoteApprovals,
                               waiting: (Boolean) -> Unit, progress: () -> Unit = {}) = coroutineScope {
        fun networkAllowed() = client.permitted() && BackgroundPolicy.evaluate(ctx).allowNetwork
        fun checkNextStep() {
            if (!networkAllowed()) throw java.io.IOException("设备后台条件不允许开始下一步。已做的操作请先核对，不会自动重做。")
        }
        if (!networkAllowed()) {
            client.reply(m.id, "设备后台条件不允许开始任务。本轮没有执行，请在条件恢复后重新发起。", emptyList(), emptyList(),
                "error", deferDelivery = true)
            return@coroutineScope Outcome.FAILED
        }
        fun missingFiles(): Outcome {
            client.reply(m.id, "附件未收齐，未调用模型或工具。请检查附件和可用存储后再发。",
                emptyList(), emptyList(), "error", deferDelivery = !networkAllowed())
            return Outcome.FAILED
        }
        if (client.hostTurn && !m.filesComplete) return@coroutineScope missingFiles()
        val replyEngine = (ctx.applicationContext as KaviApp).replyEngine
        val host = BackgroundToolHost(ctx)
        val store = host.store
        val catalog = RemoteModels(store.loadSettings())
        val s = catalog.forTurn(m.modelRef)
        if (s == null) {
            client.reply(m.id, "所选模型在手机上已不可用，请重新选择。", emptyList(), emptyList(), "error")
            return@coroutineScope Outcome.FAILED
        }
        val steps = java.util.concurrent.CopyOnWriteArrayList<String>()
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        val made = java.util.concurrent.CopyOnWriteArrayList<File>()
        val model = s.model
        val level = s.thinking
        val ep = s.endpoint(model)?.takeIf { it.apiKey.isNotBlank() }
        if (ep == null) {
            client.reply(m.id, "手机上的 Kavi 还没配好模型的 Key，到手机的 设置 里填好再来。", emptyList(), emptyList(), "error")
            return@coroutineScope Outcome.FAILED
        }
        if (m.modelRef != null && !ep.vision && m.files.any { it.isImage() }) {
            client.reply(m.id, "所选模型不能看图，请选择支持图片的模型。", emptyList(), emptyList(), "error")
            return@coroutineScope Outcome.FAILED
        }
        val convId = "remote-" + m.conv
        val stored = store.loadRemoteConvs().firstOrNull { it.id == convId }
        val resolved = RemoteModes.conversation(stored, m)
        if (resolved == null) {
            client.reply(m.id, "对话模式不匹配，请新建对话。", emptyList(), emptyList(), "error")
            return@coroutineScope Outcome.FAILED
        }
        var conv: Conversation = resolved
        // 站点消息编号在同一对话内固定。已落盘的轮次即使重连后再收到，也不能再次调用工具。
        fun turnId(role: String) = java.util.UUID.nameUUIDFromBytes("$convId/${m.id}/$role".toByteArray()).toString()
        val userId = turnId("user")
        val answerId = turnId("assistant")
        if (conv.messages.any { it.id == userId }) {
            if (conv.messages.none { it.id == answerId }) {
                client.reply(m.id, "上次执行中断，请核对已有结果后再决定是否重新发送。", emptyList(), emptyList(), "error")
            }
            return@coroutineScope Outcome.UNCERTAIN
        }
        val chat = conv.isChat()
        val wsDir = com.jack.ai.data.Workspace.dir(ctx, com.jack.ai.data.Workspace.key(conv))

        // 用户传的文件：取下来，和手机上发图、发文件一样处理
        val atts = m.files.mapNotNull { f ->
            checkNextStep()
            runCatching {
                // 文件名是网页端传来的：先清洗，免得 ../ 把文件写到 remote_in 之外（比如 shared_prefs）
                val local = File(ctx.cacheDir, "remote_in/${System.nanoTime()}/${com.jack.ai.data.Workspace.safeName(f.name)}")
                try {
                    client.download(f, local)
                    if (f.isImage()) Attachments.importImage(ctx, Uri.fromFile(local)) else Attachments.importFile(ctx, Uri.fromFile(local), keepOriginal = true)
                } finally {
                    local.delete()
                    local.parentFile?.delete()
                }
            }.onFailure {
                if (it is CancellationException) throw it
                notices += "文件「${f.name}」没取到：${it.message}"
            }.getOrNull()
        }
        if (client.hostTurn && atts.size != m.files.size) {
            // 仅清理本轮刚创建且尚未进入对话的临时副本，站点原件不动。
            atts.filter { it.path.isNotBlank() }.forEach {
                val f = File(it.path)
                f.delete()
                if (f.parentFile?.name == it.id) f.parentFile?.delete()
            }
            return@coroutineScope missingFiles()
        }
        val user = ChatMessage(id = userId, role = "user", content = m.text, attachments = atts)
        conv = conv.copy(messages = conv.messages + user, updatedAt = System.currentTimeMillis())
        saveConv(store, conv)

        val skills = s.activeSkills().filter { !chat || it.id == SkillIds.WEB }
        if (client.hostTurn) checkNextStep()
        val project: com.jack.ai.data.Project? = null
        fun tools(unlocked: Set<String>) = RemoteModes.tools(conv.remoteMode, s.remotePhone,
            PromptBuilder.toolSet(s, skills, conv, project, unlocked))
        val toolSet = tools(conv.skillTools)
        var offered = toolSet
        val thinking = level
        val thinkingOn = ep.deepseek && thinking.effort != null
        val memories = if (s.memoryEnabled && conv.globalAllowed(project)) store.loadMemories() else emptyList()
        val note = if (chat) {
            "【Remote Chat】{user} is on another device. Answer here. If a task needs actions, suggest opening a new Work conversation; do not claim to transfer it.\n"
        } else {
            runCatching { ContextNote.build(ctx, store, conv, skills.map { it.id }.toSet()) }.getOrDefault("") +
                (if (s.memoryEnabled) runCatching { com.jack.ai.data.memory.DeepRecall.note(ctx, s, m.text, s.spaceOf(conv)) }.getOrDefault("") else "") +
                "【Remote】{user} is asking from another device (iPhone or computer) through the Kavi remote site, not on this phone. " +
                "Files you create are sent to that device. Anything that needs confirmation is asked on that device." +
                (if (conv.work) " Ask questions in text. Do not promise automatic resumption or local goal tracking." else "") +
                (if (s.remotePhone) "" else " Operating other apps on the phone is turned off for remote use.") + "\n"
        }
        val input = PromptBuilder.Input(s, conv, project, memories, skills, vision = ep.vision, sendReasoning = thinkingOn,
            contextNote = com.jack.ai.data.Persona.fill(note, s), appVersion = com.jack.ai.data.appVersion(ctx))
        // 按当初一轮轮瘦身的样子重放一遍（和手机上的对话一样，见 ContextSlim.replay），追问时缓存照样命中
        val history = PromptBuilder.history(input, toolSet).also { h -> ContextSlim.replay(h) { Spill.save(wsDir, it) } }

        val session = ToolSession(host, s, conv, project, skills, object : ToolUi {
            override fun started(label: String) { steps += label }
            override fun finished(label: String, record: SearchRecord) {}
            override fun attach(file: File) { if (made.none { it.absolutePath == file.absolutePath }) made += file }
            override fun notice(text: String) { notices += text }
            override fun progress(text: String) { steps += text }
            override suspend fun confirm(title: String, body: String, action: String): Boolean {
                steps += "等你在这边确认：$title"
                return withContext(Dispatchers.IO) {
                    checkNextStep()
                    approvals.confirm({ client.ask(m.id, title, body, action) }, {
                        if (networkAllowed()) client.cancelAsk(it)
                    }, waiting) && store.stillConnected(s) && networkAllowed()
                }
            }
        })
        session.remote = true
        session.canSee = ep.vision
        session.modelName = model
        session.unlocked.addAll(conv.skillTools)
        // 花到上限先在网页上问一声，和手机上的 Chat、Work 一样（以前远程这边没有上限，工具调用又不限次数）
        val gate = SpendGate(s.workCostLimit) { spent, over ->
            session.ui.confirm(
                "这次已经花了 ¥%.2f".format(spent),
                "超过了设定的 ¥%.2f。继续的话，再多花 ¥%.2f 会再问你。".format(over, s.workCostLimit),
                "继续",
            )
        }

        val client2 = DeepSeekClient()
        val agent = Agent({ msgs, t ->
            checkNextStep()
            client2.stream(ep, msgs, thinking, s.temperature, t, avoidUncertainReplay = true)
        }, sendReasoning = thinkingOn, splitNotes = true)
        fun allSteps() = agent.notes.map { it.text } + steps
        // 一秒推一次（有变化才推）
        val pusher = launch(Dispatchers.IO) {
            var last = ""
            while (isActive) {
                delay(1000)
                val text = agent.content.toString()
                val st = allSteps()
                val sig = text.length.toString() + "|" + st.size
                if (sig != last && networkAllowed()) {
                    last = sig
                    if (text.isNotEmpty() || st.isNotEmpty()) progress()
                    runCatching { client.reply(m.id, text, st, emptyList(), "running") }
                }
            }
        }
        var actualKey: String? = null
        var error: String? = null
        var stopped = false
        try {
            withContext(Dispatchers.IO) {
                agent.run(
                    messages = history,
                    tools = toolSet,
                    maxRounds = { session.maxRounds },
                    maxToolCalls = { session.maxRounds },
                    execute = { name, args ->
                        checkNextStep()
                        if (!RemoteModes.canExecute(conv.remoteMode, offered, name)) "这个远程对话没有开放这项工具，请直接用文字回答。"
                        else if (conv.remoteMode == RemoteModes.WORK && name == "phone" &&
                            store.loadSettings().let { !it.remotePhone || !it.phoneApps.containsAll(s.phoneApps) }
                        ) "手机上的远程操作授权已变更，请停止操作。"
                        else replyEngine.execute(ctx, s, session, gate, name, args)
                    },
                    images = { session.takeImages() },
                    retool = { tools(session.unlocked.toSet()).also { offered = it } },
                    // 长任务压掉旧的大段工具结果（全文存进对话文件夹，要细看读回来）
                    slim = { msgs -> ContextSlim.slim(msgs) { Spill.save(wsDir, it) } },
                    onUsage = { ev ->
                        actualKey = (ev.endpoint ?: ep).key
                        store.addUsage(ev.endpoint ?: ep, ev.promptTokens, ev.cacheHit, ev.completionTokens, label = "远程", exact = ev.exactCost)
                            ?.let(gate::add)
                    },
                    avoidUncertainReplay = true,
                )
            }
        } catch (e: CancellationException) {
            stopped = true
        } catch (e: Exception) {
            error = ToolSession.errorText(e)
        } finally {
            pusher.cancel()
            session.releaseBrowser()
        }
        // 收尾：存对话、传文件、写最后一版回答（被停下也要写完）
        withContext(NonCancellable + Dispatchers.IO) {
            // 旧站点也能工作：等最后一次进度写完，不能让迟到的进度盖住最终回复。
            pusher.join()
            val uploaded = made.mapNotNull { f ->
                if (!store.stillConnected(s) || !networkAllowed()) null else runCatching { client.upload(f, ToolSession.mimeOf(f.name)) }.getOrNull()
            }
            if (uploaded.size < made.size) notices += "有 ${made.size - uploaded.size} 份文件未上传，请在手机端查看。"
            val content = agent.content.toString().ifBlank { agent.lastRound } +
                (if (stopped) "\n\n（已停止）" else "") +
                (if (notices.isNotEmpty()) "\n\n" + notices.joinToString("\n") { "ℹ️ $it" } else "")
            // 网页只有一块正文。手机端单独显示错误，今日回顾也能识别未完成的回答。
            val body = content + (error?.let { "\n\n出错了：$it" } ?: "")
            runCatching { client.reply(m.id, body.ifBlank { "（没有生成内容）" }, allSteps(), uploaded, if (error != null && agent.content.isBlank()) "error" else "done",
                actualKey?.let(catalog::receipt), deferDelivery = !networkAllowed()) }
            val files = made.map { GeneratedFile(it.name, it.absolutePath, ToolSession.mimeOf(it.name), it.length()) }
            val answer = ChatMessage(id = answerId, role = "assistant", content = body, reasoning = agent.reasoning.toString(), model = actualKey ?: model,
                trail = agent.trail.toList(), files = files, error = error, steps = allSteps().map { ThinkStep("note", it) },
                appVersion = com.jack.ai.data.appVersion(ctx))
            val latest = store.loadRemoteConvs().firstOrNull { it.id == convId } ?: conv
            saveConv(store, latest.copy(messages = latest.messages + answer, skillTools = latest.skillTools + session.unlocked, updatedAt = System.currentTimeMillis()))
            // App 里也能看到这一轮
            store.addInbox(InboxItem(routineId = "remote", convId = convId, title = conv.title, prompt = m.text,
                result = content, files = files, remote = true, answerId = answer.id, model = answer.model, error = error,
                work = conv.work, remoteMode = conv.remoteMode))
            withContext(Dispatchers.Main) {
                if (com.jack.ai.MainActivity.visible) (ctx.applicationContext as KaviApp).chatViewModel.mergeInbox()
            }
        }
        when {
            stopped -> Outcome.UNCERTAIN
            error != null -> Outcome.FAILED
            else -> Outcome.DONE
        }
    }

    private fun RemoteFile.isImage() = type.startsWith("image/") || Regex("\\.(png|jpe?g|gif|webp)$", RegexOption.IGNORE_CASE).containsMatchIn(name)

    private fun saveConv(store: com.jack.ai.data.Store, c: Conversation) = synchronized(this) {
        val list = store.loadRemoteConvs()
        store.saveRemoteConvs(if (list.any { it.id == c.id }) list.map { if (it.id == c.id) c else it } else list + c)
    }
}
