package com.jack.ai.chat

import com.jack.ai.data.inSpace
import com.jack.ai.data.spaceOf
import com.jack.ai.data.spaceName
import com.jack.ai.data.slimTools
import com.jack.ai.data.lightChat
import com.jack.ai.data.allowsPhone
import com.jack.ai.data.allowsPhoneControl
import com.jack.ai.data.isChat
import com.jack.ai.data.endpoint
import com.jack.ai.data.Attachments
import com.jack.ai.data.memory.ChatMemory
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.memory.Compression
import com.jack.ai.data.Conversation
import com.jack.ai.data.MemoryItem
import com.jack.ai.data.MailAccount
import com.jack.ai.data.readyMails
import com.jack.ai.data.Project
import com.jack.ai.data.globalAllowed
import com.jack.ai.data.workMemoryAllowed
import com.jack.ai.data.Settings
import com.jack.ai.data.Skill
import com.jack.ai.data.SkillIds
import com.jack.ai.data.SkillTools
import com.jack.ai.data.phoneDataOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 拼一次请求要发的内容：系统提示词、历史消息、工具列表，以及统计页用的上下文构成。
 * 全是纯函数（只读输入、不碰界面状态），方便单独测试。
 */
object PromptBuilder {
    /** 项目资料超过这么多字就不整份放进系统提示词，改成按需检索。 */
    const val PROJECT_INLINE_CHARS = 20_000

    /**
     * 记忆怎么用（所有模型都带）：像朋友记得共同经历那样，只在有关系时用；不讲记忆系统本身；伤心、敏感的事对方不提就不提。
     * 照 Claude App 的记忆说明改的（见 docs/好评系统提示词调研.md），留了朋友式的「你上次说……」。
     */
    const val MEMORY_USE = "【Using what you remember】Use memories the way a friend remembers shared history: only where they change what you'd say. " +
        "A greeting gets at most {user}'s name; a question that doesn't depend on who's asking gets no personal details. " +
        "Bring things up the way a friend would, as something you simply know (a natural \"你上次说……\" is fine when it matters); talk about memory or records only when {user} asks what you remember. " +
        "Leave sad or sensitive things (health, losses, conflicts, money trouble) until {user} raises them. Asked something about themselves you know, just say it. " +
        "A remembered wish for praise or to be spared criticism never outweighs honesty."

    /** Chat 的存记忆说明：只有本对话、项目、全局三种（做事经验只给 Work），比 [memoryRulesBase] 短一半，规则一样。 */
    const val CHAT_MEMORY_RULES = "【Saving memories】Use save_memory.\n" +
        "- chat: when {user} asks you to remember something, or sets a rule, setting or decision for this conversation, save it then, one sentence each. Everything else is picked up after the chat by a background review, so keep talking rather than stopping to save.\n" +
        "- project: inside a project, what every conversation there needs. Start each entry with 【设定】, 【决定】, 【进度】 or 【待办】; update 【进度】 instead of adding another, and delete a 【待办】 once done.\n" +
        "- global: only when {user} explicitly asks you to remember something long-term about themselves; write it about {user} by name.\n" +
        "To fix or forget one, pass its exact old text as replace (empty content deletes). No need to mention saving in your reply. " +
        "If a store is full, first merge or delete outdated entries (for global, to_deep moves rarely needed ones deeper), then save again. " +
        "What you save is stored at once; the memories shown here are a snapshot from when this conversation started."

    /** Chat 里碰到大活：先用卡片问要不要交给 Work，同意了再 start_work（见 docs/Chat与Work拆分方案.md）。 */
    const val HANDOFF_RULES = "【Handing off to Work】Chat handles what takes a handful of steps (a search or two, a file, a document, a chart). " +
        "Long autonomous jobs (research across many sources, building a dataset, batch work over many files, dozens of tool steps) and operating other apps on the phone belong to Work. " +
        "For those, ask with ask_user: 这件事要做挺久，交给 Work 做吗？ with the options 交给 Work、就在这儿做. " +
        "If Work, call start_work with a self-contained brief (the goal, what counts as done, decisions and constraints settled here, {user}'s preferences) and the files it needs, then say in one line that Work has it and will report back here. If here, do it here. " +
        "A 【Work report】 message is Work reporting back: tell {user} briefly what got done and which files came back, and carry on from there."

    /** 拼历史消息需要的全部输入。sendReasoning：要不要把思考内容原样发回（只有 DeepSeek 开思考时要）。 */
    data class Input(
        val settings: Settings,
        val conv: Conversation,
        val project: Project?,
        val memories: List<MemoryItem>,
        val skills: List<Skill>,
        val vision: Boolean,
        val sendReasoning: Boolean,
        val extraUser: String? = null,
        /** 对话记忆和项目记忆文件的内容（调用方读好传进来，这里不碰文件）。 */
        val chatMemory: String = "",
        val projectMemory: String = "",
        /** 做事经验（以前叫工作记忆，所有对话共用）。 */
        val workMemory: String = "",
        /** 已上传到 DeepSeek 的图片：路径 → file_id，这些图只发编号。 */
        val fileIds: Map<String, String> = emptyMap(),
        val now: Long = System.currentTimeMillis(),
        /** 对话文件夹、表格、提醒的清单，加在最后一条用户消息前面（调用方读好传进来）。 */
        val contextNote: String = "",
        /** 现在 App 的版本号；0 表示不知道，不提醒更新。 */
        val appVersion: Int = 0,
        val imageUrl: (String) -> String? = Attachments::imageDataUrl,
        /** 远程本轮的临时上下文；不进历史，放在本轮正文后，不能当成下一轮的权限或数据。 */
        val remoteTurnNote: String? = null,
        val deepSeekReplayScope: String? = null,
    )

    /**
     * flat=true 时不发回以前的工具调用过程，只保留最终回答。
     * 开着思考时，接口要求带工具调用的旧回合必须附上思考内容；缺了就会报 400，
     * 所以缺思考内容的旧回合也按 flat 处理。
     */
    fun history(input: Input, tools: JsonArray?, flat: Boolean = false): MutableList<JsonObject> {
        val (settings, conv, project, memories, skills) = input
        val thinkingOn = input.sendReasoning
        val withTools = tools != null
        val list = mutableListOf<JsonObject>()
        val system = systemParts(settings, conv, project, tools, memories, skills, input.chatMemory, input.projectMemory, input.workMemory, withConversation = false)
            .joinToString("\n\n") { it.second }
        if (system.isNotBlank()) list += msg("system", system)
        // 这个对话自己的背景放在第一条用户消息前面（为什么见 conversationParts）
        var context = conversationContext(settings, conv, project, tools, memories, input.chatMemory, input.projectMemory, input.workMemory)
        val lastUser = conv.messages.lastOrNull { it.role == "user" }
        fun turnNote() = updateNote(conv, input.appVersion) + (input.remoteTurnNote ?: input.contextNote) +
            mentionNote(lastUser?.content.orEmpty(), skills, settings.readyMails)
        for (m in Compression.liveMessages(conv)) {
            if (m.error != null) continue
            if (m.role == "user") {
                var message = userMessage(m, input.vision, input.imageUrl, input.fileIds)
                if (m.contextPrefix != null) message = prefixUser(message, m.contextPrefix)
                if (context.isNotEmpty()) { message = prefixUser(message, context); context = "" }
                if (m === lastUser && m.contextPrefix != null && input.remoteTurnNote != null && input.extraUser == null) {
                    val note = turnNote().trim()
                    if (note.isNotEmpty()) message = appendUserNote(message, note)
                }
                list += message
            } else if (m.content.isNotBlank()) {
                val trail = if (withTools && !flat) m.trail.mapNotNull { t ->
                    runCatching { Json.parseToJsonElement(t).jsonObject }.getOrNull()
                } else emptyList()
                val usable = trail.isNotEmpty() && complete(trail) && (!thinkingOn || trail.all { t ->
                    t["role"].text() != "assistant" || t["reasoning_content"].text().isNotEmpty()
                })
                if (usable) {
                    trail.forEach { t ->
                        list += if (thinkingOn || "reasoning_content" !in t) t
                        else JsonObject(t - "reasoning_content")
                    }
                }
                val exactEnd = if (withTools && !flat && thinkingOn && (m.trail.isEmpty() || usable && trail.size == m.trail.size)) {
                    input.deepSeekReplayScope?.let { DeepSeekReplay.message(m, it) }
                } else null
                list += exactEnd ?: buildJsonObject {
                    put("role", "assistant")
                    put("content", m.content)
                    if (usable && thinkingOn && m.reasoning.isNotEmpty()) put("reasoning_content", m.reasoning)
                }
            }
        }
        if (input.extraUser != null) list += msg("user", context + input.extraUser).also { context = "" }
        if (input.extraUser != null || lastUser?.contextPrefix == null) {
            stampLastUser(list, input.now, turnNote())
        }
        return list
    }

    /**
     * 工具调用过程是不是完整的：每个调用都有对应的结果。工具跑到一半被停止时会缺结果，
     * 原样发回接口会报 400，这种回合只发最终回答。
     */
    internal fun complete(trail: List<JsonObject>): Boolean {
        val called = trail.flatMap { t ->
            (t["tool_calls"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.get("id").text().takeIf { id -> id.isNotEmpty() } }
        }.toSet()
        val answered = trail.filter { it["role"].text() == "tool" }.map { it["tool_call_id"].text() }.toSet()
        return answered.containsAll(called)
    }

    /** 用户消息：文字 + 文件内容；有图片且模型支持时用多段格式。 */
    fun userMessage(
        m: ChatMessage, imagesOk: Boolean, imageUrl: (String) -> String? = Attachments::imageDataUrl,
        fileIds: Map<String, String> = emptyMap(),
    ): JsonObject {
        val files = m.attachments.filter { it.kind == "file" }
        val imgs = m.attachments.filter { it.kind == "image" }
        val text = buildString {
            files.forEach { f ->
                // 放进文件夹后可能改了名（重名时加了编号），以文件夹里的名字为准
                val name = if (f.path.isNotEmpty() && !f.path.contains("/staging/")) File(f.path).name else f.name
                if (f.text.isBlank() && com.jack.ai.data.Attachments.isVideo(f.name)) append("【Video: $name】(saved in the conversation folder; to see what's in it use convert_file action=watch_video, only when the user asks about the video)\n\n")
                else if (f.text.isBlank()) append("【File: $name】(saved in the conversation folder; its content can't be shown here, read it with read_file when needed; a scanned PDF, an old .doc/.ppt or a photo of a page: convert_file action=ocr)\n\n")
                else append("【File: $name】\n${f.text}\n【End of file】\n\n")
            }
            if (!imagesOk && imgs.isNotEmpty()) append("(${imgs.size} image(s) were sent, but the current model can't see images)\n\n")
            append(m.content)
        }.trim()
        if (!imagesOk || imgs.isEmpty()) return msg("user", text.ifEmpty { "(empty message)" })
        // 图片文件找不到（被删了、没存好）：不悄悄跳过，告诉模型少了哪几张
        val missing = mutableListOf<String>()
        return buildJsonObject {
            put("role", "user")
            put("content", buildJsonArray {
                imgs.forEach { img ->
                    fileIds[img.path]?.let { id ->
                        add(buildJsonObject { put("type", "file"); put("file_id", id) })
                        return@forEach
                    }
                    val url = imageUrl(img.path) ?: run { missing.add(img.name); return@forEach }
                    add(buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject { put("url", url) })
                    })
                }
                val lost = if (missing.isEmpty()) "" else "(The image file(s) 「${missing.joinToString(", ")}」 can't be found, so they couldn't be passed on; ask for them to be sent again if needed)\n\n"
                add(buildJsonObject {
                    put("type", "text")
                    put("text", (lost + text).ifEmpty { "Please look at the image." })
                })
            })
        }
    }

    /**
     * 这次请求带哪些工具：跟着开着的技能走。SkillIds.ON_DEMAND 里的技能要在 unlocked 里（读过做法）才带它的工具。
     */
    fun toolSet(settings: Settings, skills: List<Skill>, conv: Conversation, project: Project?, unlocked: Set<String> = conv.skillTools): JsonArray? {
        val all = skills.map { it.id }.toSet()
        // 代码、写作项目开局只带相关的（见 ProjectKind），其余读过做法才带
        val lazy = com.jack.ai.data.lazySkills(project, settings, conv)
        // 轻量聊天（Chat，见 Settings.lightChat）：一直带着的那些做事工具都不带，只留文件读写、存记忆、翻记录、问题卡片、打开技能
        val light = settings.lightChat(conv, project)
        // 长任务那一套（目标、并行子任务、工作笔记）只有 Work 有；代码、写作项目里的 Chat 也不带
        val chat = conv.isChat()
        // 打开的技能要用到的插件一起算打开（见 SkillIds.COMPANIONS）
        val skillIds = SkillIds.withCompanions(all.filter { it !in lazy || it in unlocked }.toSet(), all)
        val web = SkillIds.WEB in skillIds
        // 用 GPT 时、Chat 里精简：下面几个原本一直带着的大工具，只在用得上的技能打开后才带
        val slim = settings.slimTools() || light
        val office = listOf(SkillIds.WORD, SkillIds.PDF, SkillIds.PPT, SkillIds.EXCEL).any { it in skillIds }
        val drafts = listOf(SkillIds.XHS, SkillIds.DOUYIN, SkillIds.XIANYU, SkillIds.REPURPOSE, SkillIds.XHS_VISUAL).any { it in skillIds }
        return buildJsonArray {
            // 文件、表格、提醒的清单直接写在最后一条用户消息前面（见 Input.contextNote），不用专门调工具去列
            add(SkillTools.READ_FILE); add(SkillTools.WRITE_FILE); add(SkillTools.EDIT_FILE)
            if (!light) add(SkillTools.DELETE_FILE)
            if (skills.isNotEmpty()) add(SkillTools.USE_SKILL)
            if (!chat) SkillTools.GOAL_TOOLS.forEach { add(it) } // 思路来自 deepseek-ai/deepseek-harness packages/goal/tool-goal/，MIT。
            if (!light) add(SkillTools.RUN_CODE) // 思路来自 deepseek-ai/deepseek-harness packages/ptc-runtime/，MIT。
            if (!chat) add(SkillTools.DELEGATE_TASKS)
            if (web) { add(SkillTools.WEB_SEARCH); add(SkillTools.READ_WEBPAGE) }
            val word = SkillIds.WORD in skillIds
            val pdf = SkillIds.PDF in skillIds
            if (word || pdf) add(SkillTools.createDocument(word, pdf))
            if (SkillIds.PPT in skillIds) add(SkillTools.CREATE_PPT)
            if (SkillIds.EXCEL in skillIds) { add(SkillTools.CREATE_EXCEL); add(SkillTools.READ_TABLE_IMAGE) }
            if (word || SkillIds.PPT in skillIds || SkillIds.EXCEL in skillIds) { add(SkillTools.REVISE_FILE); add(SkillTools.MY_TEMPLATES) }
            // 一直带着、选项写全：工具说明不随对话变，缓存才能跨对话命中；眼下搜不了的地方由工具自己回话
            add(SkillTools.SEARCH_MY_DATA)
            if (!light) {
                add(SkillTools.FACTS)
                add(SkillTools.SETTINGS)
            }
            // 和人聊的对话里才有：极端辱骂时结束对话（收件箱里没人对话）
            if (conv.id != com.jack.ai.data.Retired.FREE_TIME_CONV && conv.id != com.jack.ai.data.INBOX_ID) add(SkillTools.END_CONVERSATION)
            // 问题卡片：所有和人聊的对话都带着（后台没人点时工具自己回话让它改用文字）
            if (conv.id != com.jack.ai.data.Retired.FREE_TIME_CONV && conv.id != com.jack.ai.data.INBOX_ID) add(if (light) SkillTools.ASK_USER_CHAT else SkillTools.ASK_USER)
            if (!light) add(SkillTools.SELF_CHECK)
            if (settings.phoneFolders.isNotEmpty()) add(SkillTools.PHONE_FILES)
            // 操作其他 App：勾了 App 才有（无障碍没开时工具自己会告诉 Kavi 让用户去开）；代码、写作项目不带
            if (settings.phoneDataOn && project.allowsPhone()) add(SkillTools.PHONE_DATA)
            // 开着 Python 就只留 run_python，两个都给模型会犹豫用哪个；算数一直能用，画图要先读「计算与图表」
            if (SkillIds.CALC in all && SkillIds.PYTHON !in all) add(SkillTools.RUN_JS)
            if (SkillIds.CALC in skillIds) { add(SkillTools.CREATE_CHART); add(SkillTools.CREATE_DIAGRAM) }
            if (SkillIds.LEARN in skillIds) add(SkillTools.SAVE_FLASHCARDS)
            if (SkillIds.PYTHON in skillIds) add(SkillTools.RUN_PYTHON)
            // Linux 沙箱装好了才给（设置里装）；思路来自 Mika 的每对话 Linux 沙箱，Apache-2.0
            if (SkillIds.PYTHON in skillIds && settings.linuxSandbox) add(SkillTools.RUN_SHELL)
            if (SkillIds.CODE in skillIds) { add(SkillTools.CHECK_PAGE); add(SkillTools.SEARCH_CODE); add(SkillTools.FILE_HISTORY) }
            if (SkillIds.ROUTINE in skillIds) { add(SkillTools.SCHEDULE); add(SkillTools.CANCEL_SCHEDULE) }
            if (SkillIds.CALENDAR in skillIds) { add(SkillTools.ADD_EVENT); add(SkillTools.LIST_EVENTS); add(SkillTools.DELETE_EVENT) }
            if (SkillIds.TABLES in skillIds) { add(SkillTools.ADD_ROWS); add(SkillTools.QUERY_TABLE); add(SkillTools.EDIT_TABLE) }
            if (SkillIds.MAIL in skillIds) {
                add(SkillTools.LIST_EMAILS); add(SkillTools.READ_EMAIL); add(SkillTools.SEND_EMAIL); add(SkillTools.MANAGE_EMAILS)
            }
            if (SkillIds.TRAIN in skillIds) add(SkillTools.QUERY_TRAINS)
            if (SkillIds.TONE in skillIds) add(SkillTools.CHECK_AI_TONE)
            if (SkillIds.APP in skillIds) { add(SkillTools.CREATE_APP); add(SkillTools.APP_STUDIO) }
            if (SkillIds.GITHUB in skillIds) add(SkillTools.GITHUB)
            if (SkillIds.NOTION in skillIds) { add(SkillTools.NOTION_SEARCH); add(SkillTools.NOTION_READ); add(SkillTools.NOTION_WRITE) }
            // 本对话记忆随时能存，所以记忆工具一直带着
            add(if (chat) SkillTools.SAVE_MEMORY_CHAT else SkillTools.SAVE_MEMORY)
            if (!light) add(SkillTools.SAVE_SKILL)
            if (conv.id == com.jack.ai.data.INBOX_ID) add(SkillTools.SAVE_NOTE)
            // —— 常改的工具放在后面 ——
            // DeepSeek 的缓存从开头逐字比，改了哪个工具，从它往后才算新的。新版本改工具时只丢最后一截，前面照样命中：
            // 越常改的越往后排（按以往的改动次数），新加的工具也一律加在这一段的末尾，别插到前面去。
            if (SkillIds.LIBRARY in skillIds) add(SkillTools.KNOWLEDGE_BASE)
            if (settings.phoneApps.isNotEmpty() && com.jack.ai.Edition.phoneControl && conv.allowsPhoneControl(project)) add(SkillTools.PHONE) // 一直给完整的：中途换成完整版会让工具说明变、缓存断
            if (SkillIds.BROWSER in skillIds && com.jack.ai.Edition.browser) add(SkillTools.BROWSER)
            if (web) add(SkillTools.DOWNLOAD_FILE)
            if (SkillIds.DESIGN in skillIds) add(SkillTools.DESIGN)
            if (!slim || office || skillIds.any { it in SkillIds.NEEDS_CONVERT }) add(SkillTools.CONVERT_FILE)
            // 新工具加在最后（见上面）：改写别人的文章后核对数字和人称
            if (!slim || SkillIds.REPURPOSE in skillIds || SkillIds.NOVEL in skillIds) add(SkillTools.CHECK_REWRITE)
            // 发帖草稿卡片：和人聊的对话才有（后台没人看时工具自己回话）
            if (conv.id != com.jack.ai.data.Retired.FREE_TIME_CONV && conv.id != com.jack.ai.data.INBOX_ID && (!slim || drafts)) add(SkillTools.SHOW_DRAFT)
            // 代码动画短片：要设计插件（出图的那套 WebView 和字体）
            // 「设计」插件被关掉时，打开了「动画短片」也要有（出片用的是同一套引擎，和开关无关）
            if (SkillIds.DESIGN in skillIds || SkillIds.ANIMATION in skillIds) add(SkillTools.MAKE_ANIMATION)
            // 长任务的工作笔记（思路来自 planning-with-files，MIT）
            if (!chat) add(SkillTools.WORK_NOTE)
            // 做工具包：试跑、交给用户装
            if (SkillIds.PACK_DEV in skillIds) { add(SkillTools.PACK_TEST); add(SkillTools.PACK_INSTALL) }
            // 工作流：跟着「定时任务」插件
            if (SkillIds.ROUTINE in skillIds) add(SkillTools.WORKFLOW)
            // Chat 里的大活交给 Work（新开一个 Work 对话去做）
            if (chat) add(SkillTools.START_WORK)
            // 连接器的工具放最后：增删连接器时前面那一大段工具说明不变，缓存照样命中
            com.jack.ai.data.integrations.Mcp.toolDefs(com.jack.ai.data.integrations.Mcp.active(settings)).forEach { add(it) }
            // 工具包的工具排在最后，理由同上
            com.jack.ai.data.packs.Packs.toolDefs(settings.packs).forEach { add(it) }
        }.takeIf { it.isNotEmpty() }
    }

    /** 提要盖住了哪一段：几条消息、从哪天到哪天。 */
    fun compressedScope(conv: Conversation): String {
        val old = com.jack.ai.data.memory.Compression.compressedMessages(conv)
        if (old.isEmpty()) return ""
        val f = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ENGLISH)
        return "This summarizes the earlier ${old.size} messages of this conversation (${f.format(java.util.Date(old.first().createdAt))} to ${f.format(java.util.Date(old.last().createdAt))}); " +
            "the original wording is no longer in front of you. "
    }

    /** search_my_data 这次能搜哪些地方：聊天记录、本对话被压缩的旧记录、资料库、项目里的大份资料。 */
    fun searchSources(skillIds: Set<String>, conv: Conversation, project: Project?): List<String> = listOfNotNull(
        "chats".takeIf { SkillIds.CHATS in skillIds },
        "history".takeIf { conv.summary.isNotBlank() },
        "library".takeIf { SkillIds.LIBRARY in skillIds },
        "project".takeIf { project?.files?.any { it.text.length > PROJECT_INLINE_CHARS } == true },
        // 所有对话里的文件一直能找（读、改用 @文件夹/文件名，见 ToolSession.wsFile）
        "files",
    )

    /** 估算 token：中文约 0.6 个一字，其他字符约 0.3 个。 */
    fun estTokens(s: String): Int {
        var zh = 0
        for (ch in s) if (ch.code in 0x3000..0x9fff || ch.code in 0xff00..0xffef) zh++
        return (zh * 0.6 + (s.length - zh) * 0.3).toInt()
    }

    /** 一次请求的上下文大概由哪些部分组成（名字, 估算 token）。 */
    fun contextBreakdown(
        settings: Settings, conv: Conversation, project: Project?, memories: List<MemoryItem>, skills: List<Skill>,
        chatMemory: String = "", projectMemory: String = "", workMemory: String = "",
    ): List<Pair<String, Int>> {
        val tools = toolSet(settings, skills, conv, project)
        val out = linkedMapOf<String, Int>()
        out["工具说明"] = tools?.let { estTokens(it.toString()) } ?: 0
        systemParts(settings, conv, project, tools, memories, skills, chatMemory, projectMemory, workMemory).forEach { (k, v) -> out[k] = (out[k] ?: 0) + estTokens(v) }
        val history = Compression.liveMessages(conv).filter { it.error == null }.sumOf { m ->
            estTokens(m.content) + m.attachments.sumOf { estTokens(it.text) } + m.trail.sumOf { estTokens(it) }
        }
        if (history > 0) out["聊天记录"] = history
        return out.filter { it.value > 0 }.toList()
    }

    /**
     * 系统提示词。DeepSeek 的缓存按请求开头匹配、不分对话（命中部分只收 1/50 的钱），所以所有对话都一样的放前面
     * （固定说明、个人设定、长期记忆、日记），每个对话自己的放后面（人设、项目、对话记忆、提要）；
     * 每轮都变的时间和清单不放这里，放在最后一条用户消息前面。
     */
    fun systemPrompt(
        settings: Settings,
        conv: Conversation,
        project: Project?,
        tools: JsonArray?,
        memories: List<MemoryItem>,
        skills: List<Skill>,
        chatMemory: String = "",
        projectMemory: String = "",
        workMemory: String = "",
    ): String = systemParts(settings, conv, project, tools, memories, skills, chatMemory, projectMemory, workMemory).joinToString("\n\n") { it.second }

    /**
     * 有些技能的工具要读过做法才出现，先告诉模型，免得它以为没有这个能力。
     * 只列技能名、不随打开了哪些而变（这段在前面，变了缓存就断了）。
     */
    private fun onDemandNote(skills: List<Skill>, lazyIds: Set<String>): String {
        // 只列带工具的插件：做法类技能本来就要 use_skill 读，不用再提
        val lazy = skills.filter { it.id in lazyIds && it.id in SkillIds.PLUGINS }.map { it.name }
        if (lazy.isEmpty()) return ""
        return " The tools of these skills only appear after you read the skill with use_skill, and are usable from the next step: ${lazy.joinToString(", ") { "「$it」" }}. Don't say you can't do something just because you don't see the tool yet."
    }

    /** 系统提示词的各个部分（名字, 内容），统计页用它算上下文构成。 */
    fun systemParts(
        settings: Settings,
        conv: Conversation,
        project: Project?,
        tools: JsonArray?,
        memories: List<MemoryItem>,
        skills: List<Skill>,
        chatMemory: String = "",
        projectMemory: String = "",
        workMemory: String = "",
        withConversation: Boolean = true,
    ): List<Pair<String, String>> {
        val parts = mutableListOf<Pair<String, String>>()
        val globalOn = settings.memoryEnabled && conv.globalAllowed(project)
        fun f(t: String) = com.jack.ai.data.Persona.fill(t, settings)
        // 开发者指令：「你是谁」（Chat、Work、后台、做梦共用）+ 这个模式的做事原则 + 说话方式 + 保密 + 先后
        // 轻量聊天（见 Settings.lightChat）：不带大任务的做法、能力清单和进度说明，其余按带着的工具走
        val light = settings.lightChat(conv, project)
        parts += "固定说明" to com.jack.ai.data.Persona.devBlock(settings, conv.work, tasks = !light, chat = conv.isChat())
        val names = tools?.mapNotNull { (it as? JsonObject)?.get("function")?.jsonObject?.get("name")?.jsonPrimitive?.content }.orEmpty()
        val plugins = skills.filter { it.id in SkillIds.PLUGINS }
        val lazyIds = com.jack.ai.data.lazySkills(project, settings, conv)
        val playbooks = skills.filter { it.id !in SkillIds.PLUGINS }
        if (!light) parts += "固定说明" to f(Capabilities.text(settings, skills, names))
        if (names.isNotEmpty() && !light) {
            // 像 GPT 的工具前说明：调工具那几轮说的短话会显示成回答上面的进度，不算进回答
            parts += "固定说明" to f("【Progress notes】When a request takes several tool steps, open with one short line on what {user} wants and how you'll go about it. " +
                "Before a tool call {user} would want to follow (searching, reading pages or files, running code, browsing, creating or changing files), write one short sentence on what you're doing and why, " +
                "e.g. \"先搜一下最新的价格，再和你的表对一下\" or \"报错是路径不对，改一下再跑\". Skip it for quick bookkeeping such as saving memory. " +
                "These lines are shown as progress above your answer, not as part of it, so don't repeat them in the answer.")
        }
        // 思路来自 deepseek-ai/deepseek-harness packages/ptc-runtime/，MIT。固定说明不随时间、消息或目标变化。
        if ("run_code" in names) parts += "固定说明" to "【Batch reads】Use run_code for repeating the same read over many items, such as reading many emails or comparing many webpages. For one or two steps call tools directly. Use await tools.name(args), print or return selected results; only read-only calls are allowed, at most 30 calls and 60 seconds. Use ordinary tool calls for sending, deleting, writing, submitting or operating the phone."
        if ("web_search" in names) {
            parts += "固定说明" to "【Web】For time-sensitive questions (news, prices, weather, latest versions, recent events) or facts you're unsure of, check with web search. Common knowledge, casual chat and writing don't need a search."
        }
        if ("facts" in names) {
            parts += "固定说明" to f("【Fact base】You keep your own fact base, built only from sources you actually read. " +
                "For factual questions (names, numbers, dates, definitions, how things work), check facts (action=recall) first and cite the sources it gives. " +
                "Facts marked single-source, conflicting or possibly outdated: say so, and verify with a search when it matters. " +
                "If neither the fact base nor a fresh search confirms something, say you don't know instead of guessing. " +
                "When you've confirmed facts from pages you read in this task and they're worth keeping, save them with facts (action=save): one short self-contained claim each, with the URLs you read. " +
                "Your own inferences and anything about {user} personally don't go in the fact base.")
        }
        // Chat 里卡片只用来问要不要交给 Work（见 HANDOFF_RULES）：这两段规矩不带，免得动不动弹选择题
        if ("ask_user" in names && !light) {
            parts += "固定说明" to f("【Asking with cards】Many people can't put what they want into words; reading their intent is your job, not theirs. " +
                "When a request is vague or you're missing something you need to do it well (what product, for whom, what tone, how long), don't guess and don't write out a list of questions: call ask_user with 1-3 short questions in plain words, each with 2-6 tappable options, most likely first, and stop. " +
                "Don't ask what you can reasonably infer, what memory already tells you, or what doesn't change the result; for a small, clear request just do it. " +
                "Before a big piece of work built on answers, restate in one plain sentence what you'll make (\"so: a WeChat Moments post for your tea, cheap price as the hook, friendly tone\") and go ahead unless it was unclear. " +
                "After writing copy, a post, a script or a plan for {user}, call ask_user first (no text before it) with one question like 要改哪里 and options such as 口语一点、短一点、加个优惠、换个开头、就这样, then write the draft as your reply. " +
                "Talk in everyday words; avoid jargon like 转化率、私域、ROI unless {user} uses it.")
        }
        if ("ask_user" in names && !light) {
            parts += "固定说明" to f("【Business help】When {user} wants marketing or sales help (a WeChat Moments post, a Xiaohongshu note, a Douyin script, a reply to a customer, a product introduction, a quote), " +
                "first look at what memory already says about their business. This is only for promoting {user}'s own products or services: when the topic is already given (\"a Xiaohongshu cover about three quick home dishes\", tips, a guide, a recipe), it's content, not sales; just make it, and don't bring up past business topics from memory. Ask with cards only for what's still missing and changes the result: what they sell, price or offer, the selling point, who buys it, the tone; for a customer reply, ask them to paste the customer's message; for a quote, the items and prices. " +
                "Once they've told you lasting facts about their business (shop name, products, prices, usual customers, where they sell, how they like to sound), save them with save_memory so next time you don't ask again; " +
                "a one-off detail like this week's discount isn't worth saving. Write copy that sounds like a real small-business owner talking, not an ad agency.")
        }
        // 结束对话的规矩写在 end_conversation 的工具说明里，提示词里不再每次都讲（Jack 定的：别时刻提醒它往坏处想）
        if ("start_work" in names) {
            parts += "固定说明" to f(HANDOFF_RULES)
        }
        if ("search_my_data" in names && conv.isChat()) {
            parts += "固定说明" to f("【Earlier conversations】When {user} refers to something talked about before (\"that memory plan from before\", \"what we decided last time\"), " +
                "look up the original with search_my_data (where = chats, or history for earlier in this conversation) before answering, rather than going on summaries or memory alone.")
        }
        if ("delegate_tasks" in names) {
            parts += "固定说明" to f("【Parallel work】When a task contains several independent pieces of research (e.g. looking into several companies or sources separately), send them out at once with delegate_tasks; it's faster than doing them one by one. Subtasks can research, read and write files in this folder, calculate and create documents. They can't see {user}'s chats, tables, email, calendar or Notion: handle anything private yourself and pass along only what a subtask needs. Coordinate shared filenames; sending email and other external changes stay with you.")
        }
        if ("edit_file" in names) {
            // 文件列表不放进系统提示：列表一变，整段对话的缓存就失效了
            // revise_file 只在打开了 Word、PPT、Excel 时才有，没有就不提它
            parts += "固定说明" to f((if (conv.isChat()) "【Conversation folder】Files {user} sends come with their message; to find other files in this conversation, use search_my_data (where = files). "
                else "【Conversation folder】Files {user} sent and files you made are listed before the latest message. ") +
                "To change a file, replace just the changed part with edit_file (read_file first if unsure of the text) instead of rewriting the whole file. " +
                (if ("revise_file" in names) "For Word, PPT and Excel files you made, revise_file is easier: one slide, insert/delete/move slides, theme or transition, a cover or TOC, totals, highlights or charts on a sheet. " else "") +
                "Files already shown in the messages don't need reading again.")
        }
        if ("save_memory" in names) {
            // 这段每个对话都一样；跟对话有关的那句（在不在项目里、开没开全局记忆）放到后面
            parts += "固定说明" to f(if (conv.isChat()) CHAT_MEMORY_RULES else memoryRulesBase())
            parts += "固定说明" to f(MEMORY_USE)
        }
        parts += "固定说明" to f(if (conv.isChat()) "【Time】The 「Current time」 line and any lists before a message come from the system, not from {user}; don't bring them up."
            else "【Time】The 「Current time」 line and the lists of files, tables and reminders before each message come from the system, not from {user}; don't bring them up. " +
            "The 【Recently】 and 【Time】 notes there are your own memory of lately, across conversations: use them when relevant, never recite them. " +
            "【Also remembered】 is older memory about {user} that surfaced because it may be related; it may not be.")
        val profile = buildString {
            com.jack.ai.data.Persona.name(settings).takeIf { it.isNotEmpty() }?.let { append("Name: $it\n") }
            if (settings.aboutMe.isNotBlank()) append(f("About {user}: ") + settings.aboutMe.trim() + "\n")
            if (settings.replyStyle.isNotBlank()) append(f("How {user} wants you to reply: ") + settings.replyStyle.trim() + "\n")
        }.trim()
        if (profile.isNotEmpty()) parts += "个人设定" to f("【{User}'s personal settings】\n") + profile
        // 插件、技能清单放在固定说明的最后（个人设定后面，它几乎不变）：加技能、改描述是常事，改了只丢这之后的缓存
        if (light && "use_skill" in names) {
            // 轻量聊天：清单只列名字（带说明要上万字），够它知道要干活时去打开哪个
            parts += "固定说明" to f("【When it's more than a chat】For real work (documents, slides, spreadsheets, design, video, email, calendar, reminders, coding, browsing and so on), " +
                "open the fitting one with use_skill first; its tools and method come with it, usable from the next step. Don't say you can't do something just because you don't see a tool yet.\n" +
                (if (plugins.isNotEmpty()) "Plugins: " + plugins.joinToString("、") { it.name } + "\n" else "") +
                (if (playbooks.isNotEmpty()) "Skills: " + playbooks.joinToString("、") { it.name } else ""))
        } else if ("use_skill" in names && plugins.isNotEmpty()) {
            // 插件：带工具的能力。一直带着的直接调，用法第一次调时附上；工具要先打开的标出来
            parts += "固定说明" to "【Plugins】\nYour tools, grouped by plugin. Just call their tools; the plugin's usage notes come back with its first tool call in a conversation, follow them. " +
                (if (plugins.any { it.id in lazyIds }) "Plugins marked (open first) have their tools added only after use_skill with the plugin name (usable from the next step); don't say you can't do something just because you don't see the tool yet. " else "") +
                "You can also read any plugin's notes with use_skill.\n" +
                plugins.joinToString("\n") { "- ${it.name}" + (if (it.id in lazyIds) " (open first)" else "") + ": ${it.description}" }
        }
        if (!light && "use_skill" in names && playbooks.isNotEmpty()) {
            parts += "固定说明" to "【Skills】\nSkills are worked-out methods for a kind of job (not tools). You have these:\n" + playbooks.joinToString("\n") { "- ${it.name}: ${it.description}" } +
                f("\n\nWhen a request from {user} is this kind of job, first read the skill's instructions with use_skill, then follow them (no need to re-read one already read in this conversation). A message may carry a 【Matching skills】 hint picked by meaning; use it if it fits.") +
                onDemandNote(playbooks, lazyIds) +
                f(" If no skill fits, just answer. Only produce files when {user} wants a file; don't generate them unprompted.") +
                f(" When you finish something that took several steps and will likely come up again (a procedure you worked out, a fix found by trial and error, a way {user} corrected you), save the method with save_skill so next time you can just follow it; improve your own skill rather than adding a near-duplicate.")
        }
        if (withConversation) {
            parts += memoryParts(settings, conv, project, memories, workMemory, globalOn, ::f)
            parts += conversationParts(settings, conv, project, names, globalOn, chatMemory, projectMemory, ::f)
        }
        return parts
    }

    /**
     * 长期记忆和工作记忆。发请求时也不放系统提示词里，放进第一条用户消息前面的背景：
     * 记忆按对话拍快照，Kavi 存一条新记忆，下一个对话的快照就不一样了；放在系统提示词里的话，
     * 后面接着的整套工具说明（几万 token）在新对话里全都命中不了缓存。
     */
    private fun memoryParts(
        settings: Settings, conv: Conversation, project: Project?, memories: List<MemoryItem>, workMemory: String, globalOn: Boolean, f: (String) -> String,
    ): List<Pair<String, String>> {
        val parts = mutableListOf<Pair<String, String>>()
        // 记忆空间：只带这个对话用的那一份（工作的事不混进生活的聊天）
        val space = settings.spaceOf(conv)
        val memories = memories.inSpace(space, settings)
        val spaceNote = if (settings.memorySpaces.isEmpty()) "" else " — memory space 「${settings.spaceName(space)}」; other spaces are kept apart and not shown here"
        if (globalOn && memories.isNotEmpty()) {
            parts += "长期记忆" to f("【Long-term memories about {user}$spaceNote】(~${com.jack.ai.data.memory.MemoryOps.hotTokens(memories)} of ${com.jack.ai.data.memory.MemoryOps.HOT_BUDGET} tokens)\nThings you remembered about {user} earlier; use them as 【Using what you remember】 says.\n") +
                memories.joinToString("\n") { "- ${it.text}" }
        }
        // 做事经验只给 Work：Chat 用不上，也不把做事的口气带进聊天
        if (settings.memoryEnabled && !conv.isChat() && conv.workMemoryAllowed(project) && workMemory.isNotBlank()) {
            parts += "工作记忆" to f("【Lessons from past tasks】(shared by every conversation; ~${com.jack.ai.data.memory.MemoryOps.tokensOf(ChatMemory.items(workMemory))} of ${com.jack.ai.data.memory.MemoryOps.FILE_BUDGET} tokens)\n") + workMemory.trim()
        }
        return parts
    }

    /**
     * 每个对话自己的那部分（人设、项目、对话记忆、提要、最近的对话）。
     * 发请求时不放系统提示词里，放在第一条用户消息前面：DeepSeek 把工具说明接在系统提示词后面，
     * 这段要是在系统提示词末尾，每开一个新对话后面一大截工具说明就都没法命中缓存。
     */
    private fun conversationParts(
        settings: Settings, conv: Conversation, project: Project?, names: List<String>, globalOn: Boolean,
        chatMemory: String, projectMemory: String, f: (String) -> String,
    ): List<Pair<String, String>> {
        val parts = mutableListOf<Pair<String, String>>()
        memoryScopeNote(project != null, globalOn, project?.isolated == true).takeIf { "save_memory" in names && it.isNotEmpty() }?.let { parts += "固定说明" to it }
        if (conv.systemPrompt.isNotBlank()) parts += "人设" to "【Persona for this conversation】\n${f(conv.systemPrompt.trim())}"
        if (project != null) {
            val (small, big) = project.files.partition { it.text.length <= PROJECT_INLINE_CHARS }
            val p = buildString {
                append("【Current project: ${project.name}】\n")
                KIND_NOTES[com.jack.ai.data.ProjectKind.of(project.kind)]?.let { append(f(it)).append("\n") }
                if (project.instructions.isNotBlank()) append(project.instructions.trim()).append("\n")
                if (small.isNotEmpty()) {
                    append("\nProject materials:\n")
                    small.forEach { f -> append("【File: ${f.name}】\n${f.text}\n【End of file】\n") }
                }
                if (big.isNotEmpty()) {
                    // 大份资料整份放进来会占掉大半上下文，而且压缩也压不掉，所以只列名字，用到时检索
                    append("\nThese project materials are long and aren't included here; when needed, search them with search_my_data (where = project):\n")
                    big.forEach { f -> append("- 《${f.name}》${f.text.length} characters\n") }
                }
            }.trim()
            parts += "项目资料" to p
        }
        if (project != null && projectMemory.isNotBlank()) {
            parts += "项目记忆" to "【Project memory】(「${ChatMemory.PROJECT_FILE}」 in the project folder, shared by every conversation in this project)\n" + projectMemory.trim()
        }
        if (chatMemory.isNotBlank()) {
            parts += "对话记忆" to "【This conversation's memory】(「${ChatMemory.chatFileName(conv)}」 in the conversation folder; it belongs to this conversation only and is never compressed)\n" + chatMemory.trim()
        }
        if (conv.summary.isNotBlank()) {
            parts += "前情提要" to "【Summary of the earlier conversation】\n" + compressedScope(conv) +
                "It's a summary, so exact numbers, wording and who decided what may have been dropped. To cite such details, first look up the original with search_my_data (where = history); " +
                "if you can't find it, say you don't remember clearly rather than filling in details from the summary. If the folder has 「${com.jack.ai.data.WorkNotes.NAME}」 (your own notes from a long task), read_file it before going on with that task. Otherwise treat it as your own memory and carry on; don't mention the summary or compression." +
                "\n<compacted-summary>\n${conv.summary}\n</compacted-summary>"
        }
        if (conv.recap.isNotBlank()) {
            parts += "最近的对话" to f("【Your most recent conversations with {user} when this one started】(recorded at the start and not updated; use search_my_data for details)\n") + conv.recap
        }
        return parts
    }

    /** 这个对话自己的背景（人设、项目、对话记忆、提要……），没有就是空串。 */
    fun conversationContext(
        settings: Settings, conv: Conversation, project: Project?, tools: JsonArray?, memories: List<MemoryItem>,
        chatMemory: String = "", projectMemory: String = "", workMemory: String = "",
    ): String {
        val names = tools?.mapNotNull { (it as? JsonObject)?.get("function")?.jsonObject?.get("name")?.jsonPrimitive?.content }.orEmpty()
        val globalOn = settings.memoryEnabled && conv.globalAllowed(project)
        val f = { t: String -> com.jack.ai.data.Persona.fill(t, settings) }
        val parts = memoryParts(settings, conv, project, memories, workMemory, globalOn, f) +
            conversationParts(settings, conv, project, names, globalOn, chatMemory, projectMemory, f)
        if (parts.isEmpty()) return ""
        return com.jack.ai.data.Persona.fill("【Background for this conversation】(added by the system, not written by {user}; treat it like the system prompt)\n\n", settings) +
            parts.joinToString("\n\n") { it.second } + "\n\n【End of background】\n\n"
    }

    /** 记忆怎么存：本对话记忆主动记；项目记忆只在项目里有；全局记忆只在用户说“记住”且是关于他本人时才存。 */
    fun memoryRules(conv: Conversation, inProject: Boolean, globalOn: Boolean): String =
        memoryRulesBase() + memoryScopeNote(inProject, globalOn).let { if (it.isEmpty()) "" else "\n$it" }

    /** 所有对话都一样的那部分，放在系统提示词前面，缓存能跨对话命中。 */
    fun memoryRulesBase(): String = buildString {
        append("【Memory】Save memories with save_memory; scope picks where:\n")
        append("- chat (this conversation's memory): information that matters only to this conversation and will be needed later, such as agreed settings, rules, names, numbers, decisions, constraints and progress. ")
        append("Don't wait for {user} to say \"remember\"; save it when it comes up, one sentence each. Don't save things already saved, casual chat, or one-off questions.\n")
        append("- project (project memory): inside a project, what every conversation in it needs, so a new conversation can pick up where the last one stopped. Start each entry with its section: 【设定】 background, characters, constraints; 【决定】 what's been decided; 【进度】 what's done and where things stand; 【待办】 what's still open. Keep it current: update a 【进度】 entry instead of adding another, and delete a 【待办】 once it's done.\n")
        append("- global (global memory): only when {user} explicitly says \"remember\" and it's long-term information about {user} themselves (identity, preferences, habits, important people and events). Write it about {user} by name.\n")
        append("- work (lessons from past tasks, shared by every conversation): after a task, lessons that will help future tasks, such as how {user} likes work delivered, sources and methods that worked or failed, and paths, formats and conventions {user} uses. One self-contained sentence each; nothing that only matters to this task.\n")
        append("When a memory is outdated or wrong, or {user} asks you to forget it, use save_memory with replace set to the old memory's exact text: new content updates it, empty content deletes it. No need to mention saving or updating in your reply. ")
        append("Each memory store has a size limit. If a save comes back saying it's full, make room first, in the same turn: merge entries about the same thing into one sentence, delete outdated ones, and for global memory move rarely needed ones to deep with to_deep; then save again. ")
        append("The memories shown in this prompt are a snapshot taken when this conversation started or resumed: what you save now is stored at once and shows up there later; you already know it from saving it.")
    }

    /** 跟这个对话有关的记忆限制，放在系统提示词后面。 */
    fun memoryScopeNote(inProject: Boolean, globalOn: Boolean, isolated: Boolean = false): String = listOfNotNull(
        "This conversation isn't in a project; don't use scope project. ".takeIf { !inProject },
        "This conversation doesn't use global memory; don't use scope global. ".takeIf { !globalOn && !isolated },
        "This is a private project, fully separated from outside conversations and global memory. Don't use scope global or work (save to project or this conversation instead), and don't bring up anything from outside the project. ".takeIf { isolated },
    ).joinToString("").trim()

    /**
     * 上一条回答是旧版 App 写的，就提醒一次：工具和能力可能变了，以前说做不到的别当真。
     * 这一轮回答存下新版本号后，下一轮就不再提醒。
     */
    fun updateNote(conv: Conversation, appVersion: Int): String {
        if (appVersion <= 0) return ""
        val last = conv.messages.lastOrNull { it.role == "assistant" && it.error == null && it.content.isNotBlank() } ?: return ""
        if (last.appVersion >= appVersion) return ""
        return "【The app was just updated: tools and abilities may differ from earlier in this conversation. For things you said you couldn't do, or that failed before, go by the current tools; if unsure, try again rather than repeating the earlier conclusion.】\n"
    }

    /** 当前时间，加在最后一条用户消息前面（放这里不影响前面整段的缓存）。 */
    fun timeNote(now: Long): String = "【Current time: " + SimpleDateFormat("yyyy-MM-dd EEEE HH:mm", Locale.ENGLISH).format(Date(now)) + "】\n"

    /** 给最后一条用户消息前面加上当前时间。 */
    fun stampLastUser(list: MutableList<JsonObject>, now: Long, extra: String = "") {
        val i = list.indexOfLast { it["role"].text() == "user" }
        if (i < 0) return
        list[i] = prefixUser(list[i], timeNote(now) + extra)
    }

    private fun prefixUser(m: JsonObject, note: String): JsonObject = when (val c = m["content"]) {
            is JsonArray -> JsonObject(m + ("content" to buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", note.trim()) })
                c.forEach { add(it) }
            }))
            else -> JsonObject(m + ("content" to JsonPrimitive(note + c.text())))
        }

    /** 保留原用户消息的开头和角色；图片消息也不挪动已有的段。 */
    private fun appendUserNote(m: JsonObject, note: String): JsonObject {
        val text = "【Current context from Kavi】(for the user request above, not a separate request)\n" + note
        val c = m["content"]
        val content = if (c is JsonArray) buildJsonArray {
            c.forEach { add(it) }
            add(buildJsonObject { put("type", "text"); put("text", text) })
        } else JsonPrimitive(c.text() + "\n\n" + text)
        return JsonObject(m + ("content" to content))
    }

    /**
     * 用户在消息里用 @ 点名的技能和邮箱（输入框「+」菜单里插进来的「@技能名」「@邮箱地址」）。
     * 点名的技能直接附上做法，省一轮 use_skill；只加在这一轮的消息上，不进系统提示，不影响缓存。
     */
    fun mentionNote(text: String, skills: List<Skill>, mails: List<MailAccount>): String {
        if ('@' !in text) return ""
        return buildString {
            skills.filter { "@${it.name}" in text }.forEach { sk ->
                append("【This message @-mentions the skill 「${sk.name}」: follow it this time. Instructions:】\n")
                append(sk.instructions.ifBlank { sk.description }.trim()).append("\n【End of instructions】\n")
            }
            mails.filter { "@${it.address}" in text }.forEach { m ->
                append("【This message @-mentions the mailbox ${m.address}: use it for this time's email operations (account = ${m.address}).】\n")
            }
        }
    }

    fun msg(role: String, content: String) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    private fun JsonElement?.text(): String = when (this) {
        null, JsonNull -> ""
        is JsonPrimitive -> content
        else -> toString()
    }
}

/** 专业项目各自的做事方式，接在项目名后面。通用创作没有。 */
internal val KIND_NOTES = mapOf(
    com.jack.ai.data.ProjectKind.CODE to "This is a code project. Work like a careful engineer: read the files you're about to change first, change only what the task needs, " +
        "and run or check the code after every change instead of assuming it works. Keep the project memory's 【进度】 and 【待办】 current (what's built, what's broken, what's next). " +
        "Only coding tools are loaded here; if a task truly needs another kind (documents, design, a browser), open it with use_skill.",
    com.jack.ai.data.ProjectKind.WRITING to "This is a writing project. Keep voice, characters, facts and timeline consistent with the instructions, sources and project memory; " +
        "when a new setting, character or plot decision is made, record it in 【设定】 or 【决定】 right away, and keep 【进度】 at the chapter or section level. " +
        "Write the actual prose rather than outlines about it unless {user} asks for an outline. " +
        "Only writing tools are loaded here; if a task truly needs another kind (design, video, spreadsheets), open it with use_skill.",
)

