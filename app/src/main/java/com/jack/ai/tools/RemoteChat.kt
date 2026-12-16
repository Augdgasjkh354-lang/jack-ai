package com.jack.ai.tools

import com.jack.ai.data.spaceOf
import android.content.Context
import android.net.Uri
import com.jack.ai.KaviApp
import com.jack.ai.api.DeepSeekClient
import com.jack.ai.chat.Agent
import com.jack.ai.chat.ContextSlim
import com.jack.ai.chat.DeepSeekReplay
import com.jack.ai.chat.PromptBuilder
import com.jack.ai.data.Attachment
import com.jack.ai.data.Attachments
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.InboxItem
import com.jack.ai.data.Quota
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
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * 回一条从站点来的消息（用户在 iPhone、电脑上问的）：和手机上的 Chat 一样，记忆、文件、邮件、浏览器、技能都能用。
 * 每个站点对话对应 Kavi 的一个对话（id 是 remote-站点对话 id），存在 remote_convs.json；每轮答完再抄一份进收件箱，App 里能看到「📱」对话。
 * 回答边写边推到站点（一秒一次）；要确认的事在网页上问（十分钟没回就算不同意）；生成的文件传到站点。
 * 「操作其他 App」要用户在设置里单独允许远程用。
 */
object RemoteChat {
    internal suspend fun reply(ctx: Context, client: RemoteClient, m: RemoteMessage, approvals: RemoteApprovals,
                               waiting: (Boolean) -> Unit, progress: () -> Unit = {}) = coroutineScope {
        fun networkAllowed() = BackgroundPolicy.evaluate(ctx).allowNetwork
        fun checkNextStep() {
            if (!networkAllowed()) throw java.io.IOException("设备后台条件不允许开始下一步。已做的操作请先核对，不会自动重做。")
        }
        if (!networkAllowed()) {
            client.reply(m.id, "设备后台条件不允许开始任务。本轮没有执行，请在条件恢复后重新发起。", emptyList(), emptyList(),
                "error", deferDelivery = true)
            return@coroutineScope
        }
        val replyEngine = (ctx.applicationContext as KaviApp).replyEngine
        val host = BackgroundToolHost(ctx)
        val store = host.store
        val settings = store.loadSettings()
        Quota.blocked(ctx, settings)?.let {
            client.reply(m.id, Quota.message(it), emptyList(), emptyList(), "error", deferDelivery = !networkAllowed())
            return@coroutineScope
        }
        val catalog = RemoteModels(settings)
        val s = catalog.forTurn(m.modelRef)
        if (s == null) {
            client.reply(m.id, "所选模型在手机上已不可用，请重新选择。", emptyList(), emptyList(), "error")
            return@coroutineScope
        }
        val steps = java.util.concurrent.CopyOnWriteArrayList<String>()
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        val made = java.util.concurrent.CopyOnWriteArrayList<File>()
        val model = s.model
        val level = s.thinking
        val ep = s.endpoint(model)?.takeIf { it.apiKey.isNotBlank() }
        if (ep == null) {
            client.reply(m.id, "手机上的 Kavi 还没配好模型的 Key，到手机的 设置 里填好再来。", emptyList(), emptyList(), "error")
            return@coroutineScope
        }
        if (m.modelRef != null && !ep.vision && m.files.any { it.isImage() }) {
            client.reply(m.id, "所选模型不能看图，请选择支持图片的模型。", emptyList(), emptyList(), "error")
            return@coroutineScope
        }
        val convId = "remote-" + m.conv
        val stored = store.loadRemoteConvs().firstOrNull { it.id == convId }
        val resolved = RemoteModes.conversation(stored, m)
        if (resolved == null) {
            client.reply(m.id, "对话模式不匹配，请新建对话。", emptyList(), emptyList(), "error")
            return@coroutineScope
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
            return@coroutineScope
        }
        val chat = conv.isChat()
        val wsDir = com.jack.ai.data.Workspace.dir(ctx, com.jack.ai.data.Workspace.key(conv))

        // 用户传的文件：取下来，和手机上发图、发文件一样处理
        val atts = m.files.mapNotNull { f ->
            checkNextStep()
            runCatching {
                // 文件名是网页端传来的：先清洗，免得 ../ 把文件写到 remote_in 之外（比如 shared_prefs）
                val scratch = File(ctx.cacheDir, "remote_in/${java.util.UUID.randomUUID()}")
                try {
                    val local = client.download(f, File(scratch, com.jack.ai.data.Workspace.safeName(f.name)))
                    if (f.isImage()) Attachments.importImage(ctx, Uri.fromFile(local))
                    else publishRemoteOriginal(Attachments.importFile(ctx, Uri.fromFile(local), keepOriginal = true), wsDir)
                } finally {
                    scratch.deleteRecursively()
                }
            }.onFailure { notices += "文件「${f.name}」没取到：${it.message}" }.getOrNull()
        }
        val now = System.currentTimeMillis()
        val user = ChatMessage(id = userId, role = "user", content = m.text, attachments = atts,
            createdAt = now, contextPrefix = turnPrefix(conv, now))
        conv = conv.copy(messages = conv.messages + user, updatedAt = now)
        saveConv(store, conv)

        val skills = s.activeSkills().filter { !chat || it.id == SkillIds.WEB }
        val project: com.jack.ai.data.Project? = null
        fun tools(unlocked: Set<String>) = RemoteModes.tools(conv.remoteMode, s.remotePhone,
            PromptBuilder.toolSet(s, skills, conv, project, unlocked))
        val toolSet = tools(conv.skillTools)
        var offered = toolSet
        val thinking = level
        val thinkingOn = ep.deepseek && thinking.effort != null
        val replayScope = if (thinkingOn) DeepSeekReplay.scope(ep) else null
        val memories = if (s.memoryEnabled && conv.globalAllowed(project)) store.loadMemories() else emptyList()
        // 时钟和固定的远程渠道说明随用户消息保存；文件、回忆和权限状态只反映当前这一轮。
        val note = if (chat) "" else {
            runCatching { ContextNote.build(ctx, store, conv, skills.map { it.id }.toSet()) }.getOrDefault("") +
                (if (s.memoryEnabled) runCatching { com.jack.ai.data.memory.DeepRecall.note(ctx, s, m.text, s.spaceOf(conv)) }.getOrDefault("") else "") +
                (if (s.remotePhone) "" else "【Remote phone control】Operating other apps on the phone is turned off for remote use.\n")
        }
        val input = PromptBuilder.Input(s, conv, project, memories, skills, vision = ep.vision, sendReasoning = thinkingOn,
            remoteTurnNote = com.jack.ai.data.Persona.fill(note, s), appVersion = com.jack.ai.data.appVersion(ctx),
            deepSeekReplayScope = replayScope)
        // 按旧轮次当时的样子重放瘦身后的工具结果（见 ContextSlim.replay）。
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
        var lastRequestHadTools = false
        var terminal: kotlinx.serialization.json.JsonObject? = null
        val agent = Agent({ msgs, t ->
            checkNextStep()
            lastRequestHadTools = !t.isNullOrEmpty()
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
                    beforeRequest = { _, _ -> Quota.requireAvailable(ctx, store.loadSettings()) },
                    onFinish = { end ->
                        if (replayScope != null && lastRequestHadTools && agent.terminalUnmodified && !agent.truncated) terminal = end
                    },
                    images = { session.takeImages() },
                    retool = { tools(session.unlocked.toSet()).also { offered = it } },
                    // 长任务压掉旧的大段工具结果（全文存进对话文件夹，要细看读回来）
                    slim = { msgs -> ContextSlim.slim(msgs) { Spill.save(wsDir, it) } },
                    onUsage = { ev ->
                        actualKey = (ev.endpoint ?: ep).key
                        store.addUsage(ev.endpoint ?: ep, ev.promptTokens, ev.cacheHit, ev.completionTokens,
                            label = "远程", prefix = ev.prefix.orEmpty(), exact = ev.exactCost, sessionKey = convId)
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
            val content = agent.content.toString().ifBlank { agent.lastRound } +
                (if (stopped) "\n\n（已停止）" else "") +
                (if (notices.isNotEmpty()) "\n\n" + notices.joinToString("\n") { "ℹ️ $it" } else "")
            val body = content + (error?.let { "\n\n出错了：$it" } ?: "")
            val files = made.map { GeneratedFile(it.name, it.absolutePath, ToolSession.mimeOf(it.name), it.length()) }
            val reasoning = agent.reasoning.toString()
            val trail = agent.trail.toList()
            val finalSteps = allSteps()
            val exactEnd = if (error == null && !stopped && notices.isEmpty()) DeepSeekReplay.capture(replayScope, terminal, body, reasoning, trail) else null
            val answer = ChatMessage(id = answerId, role = "assistant", content = body, reasoning = reasoning, model = actualKey ?: model,
                trail = trail, files = files, error = error, steps = finalSteps.map { ThinkStep("note", it) },
                appVersion = com.jack.ai.data.appVersion(ctx), deepSeekReplayEnd = exactEnd)
            // 最后一次进度上传或文件上传可能长期阻塞，先在手机保存可核对的终态。
            val warning = runCatching {
                val latest = store.loadRemoteConvs().firstOrNull { it.id == convId } ?: conv
                saveConv(store, latest.copy(messages = latest.messages + answer, skillTools = latest.skillTools + session.unlocked,
                    updatedAt = System.currentTimeMillis()))
                store.addInbox(InboxItem(routineId = "remote", convId = convId, title = conv.title, prompt = m.text,
                    result = content, files = files, remote = true, answerId = answer.id, model = answer.model, error = error,
                    work = conv.work, remoteMode = conv.remoteMode))
            }.exceptionOrNull()?.let { "手机端未能完整保存这条回答，请先保留网页结果。" }
            // 旧站点也能工作：等最后一次进度写完，不能让迟到的进度盖住最终回复。
            pusher.join()
            val uploaded = made.mapNotNull { f ->
                if (!store.stillConnected(s) || !networkAllowed()) null else runCatching { client.upload(f, ToolSession.mimeOf(f.name)) }.getOrNull()
            }
            val warnings = listOfNotNull(warning,
                "有 ${made.size - uploaded.size} 份文件未上传，请在手机端查看。".takeIf { uploaded.size < made.size })
            val remoteBody = body.ifBlank { "（没有生成内容）" } +
                warnings.joinToString("") { "\n\nℹ️ $it" }
            runCatching { client.reply(m.id, remoteBody, finalSteps, uploaded, if (error != null && agent.content.isBlank()) "error" else "done",
                actualKey?.let(catalog::receipt), deferDelivery = !networkAllowed()) }
            withContext(Dispatchers.Main) {
                if (com.jack.ai.MainActivity.visible) (ctx.applicationContext as KaviApp).chatViewModel.mergeInbox()
            }
        }
    }

    /** 只持久化不随授权、设置或文件变化的渠道信息。旧记录不补写。 */
    internal fun turnPrefix(conv: Conversation, now: Long): String = PromptBuilder.timeNote(now) + if (conv.isChat()) {
        "【Remote Chat】The user is on another device. Answer here. If a task needs actions, suggest opening a new Work conversation; do not claim to transfer it.\n"
    } else {
        "【Remote】The user is asking from another device (iPhone or computer) through the Kavi remote site, not on this phone. " +
            "Files you create are sent to that device. Anything that needs confirmation is asked on that device." +
            (if (conv.work) " Ask questions in text. Do not promise automatic resumption or local goal tracking." else "") + "\n"
    }

    /** 收下原件再保存这条消息：暂存目录不会随备份走，也不属于模型可读的对话文件夹。 */
    internal fun publishRemoteOriginal(attachment: Attachment, dir: File): Attachment {
        if (attachment.path.isBlank()) return attachment // 大文件按导入约定只保留可提取的文本。
        val temp = File(attachment.path)
        if (!temp.isFile) throw java.io.IOException("文件原件未能保存")
        FileChannel.open(temp.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
        val saved = synchronized(com.jack.ai.data.Workspace) {
            val out = com.jack.ai.data.Workspace.uniqueFile(dir, attachment.name)
            Files.createLink(out.toPath(), temp.toPath()) // 同一卷，若同名被占不会覆盖。
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
            out
        }
        temp.delete()
        temp.parentFile?.delete()
        return attachment.copy(path = saved.absolutePath)
    }

    private fun RemoteFile.isImage() = type.startsWith("image/") || Regex("\\.(png|jpe?g|gif|webp)$", RegexOption.IGNORE_CASE).containsMatchIn(name)

    private fun saveConv(store: com.jack.ai.data.Store, c: Conversation) = synchronized(this) {
        val list = store.loadRemoteConvs()
        store.saveRemoteConvs(if (list.any { it.id == c.id }) list.map { if (it.id == c.id) c else it } else list + c)
    }
}
