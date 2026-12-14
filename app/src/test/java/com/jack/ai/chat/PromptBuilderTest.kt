package com.jack.ai.chat

import com.jack.ai.api.ResponsesApi
import com.jack.ai.data.Attachment
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.MemoryItem
import com.jack.ai.data.Project
import com.jack.ai.data.isolatedIn
import com.jack.ai.data.Settings
import com.jack.ai.data.SkillIds
import com.jack.ai.data.activeSkills
import com.jack.ai.tools.RemoteChat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptBuilderTest {
    private val settings = Settings(apiKey = "k", userName = "Jack")
    private val memories = listOf(MemoryItem(text = "喜欢简短的回答"))

    private fun user(text: String, vararg atts: Attachment) = ChatMessage(role = "user", content = text, attachments = atts.toList())
    private fun bot(text: String, trail: List<String> = emptyList(), reasoning: String = "", error: String? = null) =
        ChatMessage(role = "assistant", content = text, trail = trail, reasoning = reasoning, error = error)

    private fun input(
        conv: Conversation,
        project: Project? = null,
        sendReasoning: Boolean = false,
        extra: String? = null,
        now: Long = 1_760_000_000_000,
        s: Settings = settings,
    ) = PromptBuilder.Input(s, conv, project, memories, s.activeSkills(), vision = false, sendReasoning = sendReasoning,
        extraUser = extra, now = now)

    private fun JsonObject.role() = this["role"]!!.jsonPrimitive.content
    private fun JsonObject.textContent(): String = when (val c = this["content"]) {
        is JsonPrimitive -> c.content
        is JsonArray -> c.joinToString("\n") { (it as JsonObject)["text"]?.jsonPrimitive?.content.orEmpty() }
        else -> ""
    }

    private fun tools(conv: Conversation, project: Project? = null, s: Settings = settings) =
        PromptBuilder.toolSet(s, s.activeSkills(), conv, project)

    private fun tool(conv: Conversation, name: String, s: Settings = settings, project: Project? = null) =
        tools(conv, project, s)!!.map { it.jsonObject["function"]!!.jsonObject }.firstOrNull { it["name"]!!.jsonPrimitive.content == name }

    private fun toolNames(conv: Conversation, project: Project? = null, s: Settings = settings) =
        tools(conv, project, s)!!.map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content }

    // ---------- 缓存：系统提示词不随时间和新消息变化 ----------

    @Test
    fun systemPromptIsStableAcrossTimeAndNewMessages() {
        val c1 = Conversation(messages = listOf(user("你好")))
        val c2 = c1.copy(messages = c1.messages + bot("你好呀") + user("今天几号"))
        val a = PromptBuilder.history(input(c1, now = 1_760_000_000_000), tools(c1))[0]
        val b = PromptBuilder.history(input(c2, now = 1_760_090_000_000), tools(c2))[0]
        assertEquals("system", a.role())
        assertEquals(a, b)
        assertFalse(a.textContent().contains("Current time: "))
    }

    @Test
    fun systemPromptIsSharedAcrossConversations() {
        // 每个对话自己的东西（最近的对话、对话记忆、人设）不进系统提示词，放在第一条用户消息前面，
        // 这样系统提示词和接在后面的工具说明在新对话的第一条消息就能命中缓存
        val c1 = Conversation(messages = listOf(user("你好")), recap = "昨天聊了XQZ租房", systemPrompt = "你是猫")
        val c2 = Conversation(messages = listOf(user("做张图")), recap = "前天聊了做饭")
        val h1 = PromptBuilder.history(input(c1).copy(chatMemory = "- 预算 3000"), tools(c1))
        val h2 = PromptBuilder.history(input(c2), tools(c2))
        assertEquals(h1[0], h2[0])
        assertFalse(h1[0].textContent().contains("XQZ"))
        val first = h1.first { it.role() == "user" }.textContent()
        assertTrue(first, first.contains("昨天聊了XQZ租房") && first.contains("预算 3000") && first.contains("你是猫") && first.trimEnd().endsWith("你好"))
    }

    @Test
    fun newMemoriesDontChangeTheSystemPrompt() {
        // 存了新的长期记忆、工作记忆以后开的新对话：系统提示词（和后面的工具说明）一字不差，记忆在第一条消息前面的背景里
        val c = Conversation(work = true, messages = listOf(user("你好")))
        val before = PromptBuilder.history(input(c), tools(c))
        val after = PromptBuilder.history(input(c).copy(memories = memories + MemoryItem(text = "养了一只叫 QZX 的猫"), workMemory = "- 做 PPT 先问页数 WKM"), tools(c))
        assertEquals(before[0], after[0])
        assertFalse(after[0].textContent().contains("QZX"))
        val first = after.first { it.role() == "user" }.textContent()
        assertTrue(first, first.contains("QZX") && first.contains("WKM") && first.contains("喜欢简短的回答"))
    }

    @Test
    fun savedContextStaysIdenticalInLaterRequests() {
        val first = user("你好").copy(contextPrefix = "【Current time: first】\n【文件】a\n")
        val one = Conversation(messages = listOf(first))
        val two = one.copy(messages = one.messages + bot("你好") + user("下一句"))
        val before = PromptBuilder.history(input(one), tools(one)).first { it.role() == "user" }
        val after = PromptBuilder.history(input(two, now = 1_760_090_000_000), tools(two)).first { it.role() == "user" }
        assertEquals(before, after)
        assertTrue(before.textContent().contains("【文件】a"))
    }

    @Test
    fun remoteChatKeepsTheWirePrefixAcrossReloadAndFollowups() {
        val base = Conversation(id = "remote-test", remoteMode = "chat")
        fun remoteUser(text: String, at: Long) = user(text).copy(contextPrefix = RemoteChat.turnPrefix(base, at))
        fun history(conv: Conversation, at: Long) = PromptBuilder.history(
            input(conv, now = at).copy(remoteTurnNote = ""), tools(conv),
        )
        val at = 1_760_000_000_000
        val c1 = base.copy(messages = listOf(remoteUser("第一问", at)))
        val c2 = c1.copy(messages = c1.messages + bot("第一答", listOf(trailCall, trailResult)) + remoteUser("第二问", at + 60_000))
        val loaded = Json.decodeFromString(Conversation.serializer(), Json.encodeToString(Conversation.serializer(), c2))
        val c3 = loaded.copy(messages = loaded.messages + bot("第二答") + remoteUser("第三问", at + 120_000))
        val h1 = history(c1, at)
        val h2 = history(loaded, at + 60_000)
        val h3 = history(c3, at + 120_000)
        assertEquals(h1, h2.take(h1.size))
        assertEquals(h2, h3.take(h2.size))
        val firstWire = ResponsesApi.convert(h2).second
        assertEquals(5, firstWire.size) // user、工具调用及结果、assistant、user
        assertEquals(firstWire, ResponsesApi.convert(h3).second.take(firstWire.size))
        assertTrue(h3.last().textContent().contains(PromptBuilder.timeNote(at + 120_000)))
    }

    @Test
    fun remoteWorkKeepsOnlySafeHistoryAndAddsFreshNotesAfterTheRequest() {
        val base = Conversation(id = "remote-work-test", remoteMode = "work", work = true)
        val at = 1_760_000_000_000
        val legacy = user("旧版消息")
        val prior = bot("旧版回答").copy(appVersion = 1)
        val newNote = "【Conversation folder】new.txt"
        val retired = "【Also remembered】old note\n【Conversation folder】old.txt\nOperating other apps on the phone is turned off"
        val stable = RemoteChat.turnPrefix(base, at)
        val attachment = Attachment(kind = "image", name = "sample.png", path = "sample.png")
        for (withImage in listOf(false, true)) {
            val previous = user("原问题", *if (withImage) arrayOf(attachment) else emptyArray()).copy(contextPrefix = stable)
            val c1 = base.copy(messages = listOf(legacy, prior, previous))
            val h1 = PromptBuilder.history(
                input(c1).copy(remoteTurnNote = retired, appVersion = 2, vision = withImage, imageUrl = { "data:image/png;base64,AA==" }),
                tools(c1),
            )
            val next = user("追问").copy(contextPrefix = RemoteChat.turnPrefix(base, at + 60_000))
            val c2 = c1.copy(messages = c1.messages + bot("本轮回复").copy(appVersion = 2) + next)
            val h2 = PromptBuilder.history(
                input(c2).copy(remoteTurnNote = newNote, appVersion = 2, vision = withImage, imageUrl = { "data:image/png;base64,AA==" }),
                tools(c2),
            )
            assertEquals(h1[1], h2[1]) // 老记录不补写时间或说明
            assertFalse(h2[1].textContent().contains("Current time:"))
            val sent = h1.last()
            val replayed = h2.filter { it.role() == "user" }[1]
            assertTrue(sent.textContent().contains(retired))
            assertTrue(sent.textContent().contains("The app was just updated"))
            assertTrue(replayed.textContent().contains(stable.trim()))
            assertFalse(h2.any { it.textContent().contains("old.txt") || it.textContent().contains("old note") ||
                it.textContent().contains("turned off") || it.textContent().contains("The app was just updated") })
            assertTrue(h2.last().textContent().endsWith(newNote))
            if (withImage) {
                assertEquals(replayed["content"]!!.jsonArray.toList(), sent["content"]!!.jsonArray.dropLast(1))
            } else {
                assertTrue(sent.textContent().startsWith(replayed.textContent() + "\n\n"))
            }
        }
    }

    @Test
    fun stableSectionsComeBeforeChangingOnes() {
        val conv = Conversation(work = true, summary = "之前聊了旅行计划", summaryUntilId = "x")
        val project = Project(name = "小说", instructions = "主角叫阿明")
        val sys = PromptBuilder.systemPrompt(settings, conv, project, tools(conv, project), memories, settings.activeSkills())
        val order = listOf("【Developer instructions", "personal settings】", "【Skills】", "【Long-term memories about", "【Current project: 小说】", "【Summary of the earlier conversation】")
            .map { sys.indexOf(it) }
        order.forEach { assertTrue("缺少某个段落：$order", it >= 0) }
        assertEquals(order.sorted(), order)
    }

    @Test
    fun pluginsAndSkillsAreListedSeparately() {
        val conv = Conversation(work = true)
        val sys = PromptBuilder.systemPrompt(settings, conv, null, tools(conv), memories, settings.activeSkills())
        val plugins = sys.substring(sys.indexOf("【Plugins】"), sys.indexOf("【Skills】"))
        val skills = sys.substring(sys.indexOf("【Skills】")).substringBefore("【What you can do】")
        // 带工具的在插件里，做法在技能里，各在各的清单
        assertTrue(plugins, "- Word 文档:" in plugins && "- 表格:" in plugins)
        assertFalse(skills, "Word 文档" in skills || "- 表格" in skills)
        assertTrue(skills, "- 合同挑坑" in skills && "- 销售:" in skills && "- 小红书运营" in skills)
        // 合并掉的不再单独出现
        assertFalse(sys, "销售：参谋" in sys || "- 浏览器流程" in sys)
    }

    // ---------- 当前时间加在最后一条用户消息上 ----------

    @Test
    fun timeIsStampedOnLastUserMessageOnly() {
        val conv = Conversation(messages = listOf(user("第一句"), bot("回答"), user("第二句")))
        val list = PromptBuilder.history(input(conv), tools(conv))
        val users = list.filter { it.role() == "user" }
        assertFalse(users[0].textContent().contains("Current time"))
        assertTrue(users[1].textContent().startsWith("【Current time: "))
        assertTrue(users[1].textContent().endsWith("第二句"))
    }

    @Test
    fun extraUserMessageGetsTheTimestamp() {
        val conv = Conversation(messages = listOf(user("问题"), bot("回答")))
        val list = PromptBuilder.history(input(conv, extra = "请复核"), tools(conv))
        assertTrue(list.last().textContent().startsWith("【Current time: "))
        assertTrue(list.last().textContent().endsWith("请复核"))
        assertFalse(list.first { it.role() == "user" }.textContent().contains("Current time"))
    }

    @Test
    fun timestampWorksWithImageMessages() {
        val list = mutableListOf(JsonObject(mapOf("role" to JsonPrimitive("user"), "content" to JsonArray(listOf(
            JsonObject(mapOf("type" to JsonPrimitive("text"), "text" to JsonPrimitive("看图"))),
        )))))
        PromptBuilder.stampLastUser(list, 0)
        val parts = list[0]["content"] as JsonArray
        assertEquals(2, parts.size)
        assertTrue((parts[0] as JsonObject)["text"]!!.jsonPrimitive.content.startsWith("【Current time: "))
    }

    // ---------- 历史消息 ----------

    @Test
    fun failedRepliesAreSkippedAndSummaryHidesOldMessages() {
        val old = user("很久以前")
        val conv = Conversation(
            messages = listOf(old, bot("旧回答"), user("出错那次"), bot("", error = "网络失败"), user("现在")),
            summary = "提要", summaryUntilId = old.id,
        )
        val texts = PromptBuilder.history(input(conv), tools(conv)).drop(1).map { it.textContent() }
        assertFalse(texts.any { it.contains("很久以前") })
        assertTrue(texts.any { it.contains("旧回答") })
        assertFalse(texts.any { it.contains("网络失败") })
    }

    private val trailCall = """{"role":"assistant","content":null,"tool_calls":[{"id":"1","type":"function","function":{"name":"web_search","arguments":"{}"}}]}"""
    private val trailResult = """{"role":"tool","tool_call_id":"1","content":"结果"}"""

    @Test
    fun toolTrailIsReplayedUnlessFlat() {
        val conv = Conversation(messages = listOf(user("搜一下"), bot("搜到了", trail = listOf(trailCall, trailResult)), user("谢谢")))
        val full = PromptBuilder.history(input(conv), tools(conv))
        assertEquals(1, full.count { it.role() == "tool" })
        val flat = PromptBuilder.history(input(conv), tools(conv), flat = true)
        assertEquals(0, flat.count { it.role() == "tool" })
        val noTools = PromptBuilder.history(input(conv), null)
        assertEquals(0, noTools.count { it.role() == "tool" })
    }

    @Test
    fun interruptedTrailIsNotReplayed() {
        // 工具跑到一半被停止：有调用没结果，原样发回会报 400，只发最终回答
        val conv = Conversation(messages = listOf(user("搜一下"), bot("我先搜", trail = listOf(trailCall)), user("继续")))
        val list = PromptBuilder.history(input(conv), tools(conv))
        assertEquals(0, list.count { it["tool_calls"] != null })
        assertTrue(list.any { it.role() == "assistant" && it.textContent() == "我先搜" })
    }

    @Test
    fun thinkingModeDropsTrailWithoutReasoning() {
        // DeepSeek 开思考时，旧的工具回合缺思考内容会报 400，所以不发
        val conv = Conversation(messages = listOf(user("搜一下"), bot("搜到了", trail = listOf(trailCall, trailResult)), user("再说说")))
        val list = PromptBuilder.history(input(conv, sendReasoning = true), tools(conv))
        assertEquals(0, list.count { it.role() == "tool" })
    }

    @Test
    fun reasoningIsStrippedWhenNotSendingIt() {
        val call = """{"role":"assistant","content":null,"reasoning_content":"想一想","tool_calls":[]}"""
        val conv = Conversation(messages = listOf(user("问"), bot("答", trail = listOf(call, trailResult), reasoning = "想一想"), user("再问")))
        val off = PromptBuilder.history(input(conv), tools(conv))
        assertTrue(off.none { "reasoning_content" in it })
        val on = PromptBuilder.history(input(conv, sendReasoning = true), tools(conv))
        assertTrue(on.any { "reasoning_content" in it && it["tool_calls"] != null })
        assertTrue(on.any { it.role() == "assistant" && it.textContent() == "答" && "reasoning_content" in it })
    }

    // ---------- 用户消息 ----------

    @Test
    fun filesAreInlinedAndImagesExplainedWhenModelCannotSee() {
        val file = Attachment(kind = "file", name = "合同.txt", text = "第一条：甲方……")
        val img = Attachment(kind = "image", name = "a.jpg", path = "/x/a.jpg")
        val m = PromptBuilder.userMessage(user("看看", file, img), imagesOk = false)
        val t = m.textContent()
        assertTrue(t.contains("【File: 合同.txt】\n第一条：甲方……\n【End of file】"))
        assertTrue(t.contains("1 image(s) were sent, but the current model can't see images"))
        assertTrue(t.endsWith("看看"))
    }

    @Test
    fun imagesBecomeMultipartWhenModelCanSee() {
        val img = Attachment(kind = "image", name = "a.jpg", path = "/x/a.jpg")
        val m = PromptBuilder.userMessage(user("", img), imagesOk = true, imageUrl = { "data:image/jpeg;base64,AAA" })
        val parts = m["content"] as JsonArray
        assertEquals("image_url", (parts[0] as JsonObject)["type"]!!.jsonPrimitive.content)
        assertEquals("Please look at the image.", (parts[1] as JsonObject)["text"]!!.jsonPrimitive.content)
    }

    @Test
    fun uploadedImagesAreSentById() {
        val a = Attachment(kind = "image", name = "a.jpg", path = "/x/a.jpg")
        val b = Attachment(kind = "image", name = "b.jpg", path = "/x/b.jpg")
        val m = PromptBuilder.userMessage(user("", a, b), imagesOk = true, imageUrl = { "data:image/jpeg;base64,AAA" },
            fileIds = mapOf("/x/a.jpg" to "file-api-1"))
        val parts = m["content"] as JsonArray
        assertEquals("file", (parts[0] as JsonObject)["type"]!!.jsonPrimitive.content)
        assertEquals("file-api-1", (parts[0] as JsonObject)["file_id"]!!.jsonPrimitive.content)
        assertEquals("image_url", (parts[1] as JsonObject)["type"]!!.jsonPrimitive.content)
    }

    // ---------- 工具列表 ----------

    @Test
    fun toolsFollowSettingsAndState() {
        // 日历是按需出现的技能：这个对话打开过它才带它的工具
        val conv = Conversation(work = true, skillTools = SkillIds.ON_DEMAND)
        val names = toolNames(conv)
        assertTrue("save_memory" in names)
        assertTrue("web_search" in names) // 没有 Tavily Key，但有 DeepSeek Key 也能联网
        assertTrue("search_my_data" in names)
        assertTrue("add_calendar_event" in names)

        // 本对话记忆随时能存，关了全局记忆工具也在
        assertTrue("save_memory" in toolNames(conv, s = settings.copy(memoryEnabled = false)))
        assertTrue("web_search" in toolNames(conv, s = settings.copy(tavilyKey = "t")))
        assertFalse("add_calendar_event" in toolNames(conv, s = settings.copy(disabledSkills = setOf(SkillIds.CALENDAR))))
    }

    // ---------- 项目资料 ----------

    @Test
    fun bigProjectFilesAreSearchedNotInlined() {
        val small = Attachment(kind = "file", name = "大纲.md", text = "第一章：出发")
        val big = Attachment(kind = "file", name = "全文.txt", text = "字".repeat(PromptBuilder.PROJECT_INLINE_CHARS + 1))
        val project = Project(name = "小说", files = listOf(small, big))
        val conv = Conversation(projectId = project.id)
        val sys = PromptBuilder.systemPrompt(settings, conv, project, tools(conv, project), memories, settings.activeSkills())
        assertTrue(sys.contains("第一章：出发"))
        assertTrue(sys.contains("《全文.txt》"))
        assertFalse(sys.contains("字".repeat(1000)))
    }

    @Test
    fun contextBreakdownNamesTheParts() {
        val conv = Conversation(messages = listOf(user("你好"), bot("你好呀")))
        val parts = PromptBuilder.contextBreakdown(settings, conv, null, memories, settings.activeSkills()).toMap()
        assertNotNull(parts["工具说明"])
        assertNotNull(parts["固定说明"])
        assertNotNull(parts["长期记忆"])
        assertNotNull(parts["聊天记录"])
        assertTrue(parts["工具说明"]!! > 1000)
    }

    @Test
    fun chatAndWorkGetDifferentSetups() {
        // 两边都带全局记忆；做事经验、分身工具只给 Work，Chat 不带「转成做事模式」的规矩
        val chat = Conversation()
        val c = PromptBuilder.systemPrompt(settings, chat, null, tools(chat), memories, settings.activeSkills(),
            workMemory = "- 报告用 Word 交")
        assertTrue(c.contains("喜欢简短的回答"))
        assertFalse(c.contains("【How you've been lately】"))
        assertFalse(c.contains("【Lessons from past tasks】") || c.contains("报告用 Word 交"))
        assertFalse("delegate_tasks" in toolNames(chat))
        assertFalse(c.contains("switch into task mode"))
        val work = Conversation(work = true)
        val w = PromptBuilder.systemPrompt(settings, work, null, tools(work), memories, settings.activeSkills(),
            workMemory = "- 报告用 Word 交")
        assertTrue(w.contains("喜欢简短的回答"))
        assertTrue(w.contains("【Lessons from past tasks】") && w.contains("报告用 Word 交"))
        assertTrue(w.contains("- work (lessons from past tasks"))
        assertTrue("delegate_tasks" in toolNames(work))
        // 任务清单（update_plan）停用了：不给工具，也不教列清单
        assertFalse("update_plan" in toolNames(chat) || "update_plan" in toolNames(work))
        assertFalse(c.contains("update_plan") || w.contains("update_plan"))
        // 隐私项目里不用做事经验
        val sealed = Project(name = "日记本", isolated = true)
        val w2 = Conversation(work = true, projectId = sealed.id)
        assertFalse(PromptBuilder.systemPrompt(settings, w2, sealed, tools(w2, sealed), memories, settings.activeSkills(), workMemory = "- 报告用 Word 交").contains("报告用 Word 交"))
    }

    @Test
    fun chatTalksLikeAFriendAndSkipsCardRules() {
        val chat = Conversation()
        val c = PromptBuilder.systemPrompt(settings, chat, null, tools(chat), memories, settings.activeSkills())
        // Chat：口语的说话方式和示范；卡片只用来问要不要交给 Work，填表式的两段规矩不带
        assertTrue(c.contains("talk the way a friend texts back"))
        // 不放示范对话：会被照抄、让回答千篇一律
        assertFalse(c.contains("Like this") || c.contains("今天好累啊"))
        // 默认说话方式（两边都有）：不用「不是…而是」、一次最多一个问题；替用户写的东西按场合写；记忆怎么用
        listOf("rather than what it isn't", "at most one question", "not for things you write for", "【Using what you remember】", "something you simply know").forEach { k ->
            assertTrue(k, c.contains(k))
        }
        assertFalse(c.contains("【Asking with cards】") || c.contains("【Business help】"))
        val ask = tool(chat, "ask_user")!!.toString()
        assertTrue(ask, ask.contains("交给 Work") && !ask.contains("修改方向"))
        // Work 照旧
        val work = Conversation(work = true)
        val w = PromptBuilder.systemPrompt(settings, work, null, tools(work), memories, settings.activeSkills())
        assertFalse(w.contains("talk the way a friend texts back"))
        assertTrue(w.contains("at most one question") && w.contains("not for things you write for") && w.contains("【Using what you remember】"))
        assertTrue(w.contains("【Asking with cards】") && w.contains("【Business help】"))
        assertTrue(tool(work, "ask_user")!!.toString().contains("修改方向"))
    }

    @Test
    fun backgroundTasksUseTheWorkPrompt() {
        val s2 = settings.copy(developerPrompt = "其他规则", workDeveloperPrompt = "WORK规则")
        val chat = Conversation()
        val bg = Conversation(work = true, ownLife = true)
        val inbox = Conversation(id = com.jack.ai.data.INBOX_ID)
        val chatSys = PromptBuilder.systemPrompt(s2, chat, null, tools(chat), memories, s2.activeSkills())
        val bgSys = PromptBuilder.systemPrompt(s2, bg, null, tools(bg), memories, s2.activeSkills())
        val inboxSys = PromptBuilder.systemPrompt(s2, inbox, null, tools(inbox), memories, s2.activeSkills())
        // Chat 用自己的原则，Work（和后台任务）用 Work 的，收件箱这类照旧用 developerPrompt
        assertTrue(com.jack.ai.data.CHAT_PRINCIPLES.lines().first() in chatSys && "WORK规则" !in chatSys && "其他规则" !in chatSys)
        assertTrue("WORK规则" in bgSys && "其他规则" !in bgSys && "Principles (fixed)" !in bgSys)
        assertTrue("其他规则" in inboxSys && "WORK规则" !in inboxSys)
        assertFalse("update_plan" in bgSys || "update_plan" in chatSys)
    }

    @Test
    fun chatAndWorkHaveTheirOwnPrompts() {
        val chat = Conversation()
        val work = Conversation(work = true)
        val c = PromptBuilder.systemPrompt(settings, chat, null, tools(chat), memories, settings.activeSkills())
        val w = PromptBuilder.systemPrompt(settings, work, null, tools(work), memories, settings.activeSkills())
        // Chat：没有做事的原则、大活规矩和做事经验；Work 都有
        assertFalse(c, "Working principles" in c || "Work mode" in c || "switch into task mode" in c || "- work (lessons" in c)
        assertTrue("Principles (fixed)" in c)
        assertTrue("Working principles" in w && "Work mode" in w && "- work (lessons" in w)
        assertFalse("\"work\"" in tool(chat, "save_memory").toString())
        assertTrue("\"work\"" in tool(work, "save_memory").toString())
        // Chat 不再讲结束对话的规矩、不单独说名字、不主动存记忆、不提每轮的最近和文件清单
        listOf("【Ending a conversation】", "You're talking with someone named", "Don't wait for", "【Recently】", "listed before the latest message").forEach { k ->
            assertFalse(k, c.contains(k))
        }
        assertTrue(c.contains("background review") && c.contains("where = files"))
        assertTrue(w.contains("【Recently】") && w.contains("listed before the latest message"))
        // 两种模式的开头各自固定：同一模式不同对话一字不差（缓存跨对话命中）
        val chat2 = Conversation(messages = listOf(user("别的对话")))
        assertEquals(c, PromptBuilder.systemPrompt(settings, chat2, null, tools(chat2), memories, settings.activeSkills()))
    }

    @Test
    fun tokenEstimate() {
        assertEquals(6, PromptBuilder.estTokens("一二三四五六七八九十"))
        assertEquals(3, PromptBuilder.estTokens("abcdefghij"))
    }

    // ---------- 三层记忆 ----------

    @Test
    fun chatAndProjectMemoryComeAfterGlobalAndBeforeSummary() {
        val project = Project(name = "小说")
        val conv = Conversation(projectId = project.id, summary = "提要", summaryUntilId = "x")
        val sys = PromptBuilder.systemPrompt(settings, conv, project, tools(conv, project), memories, settings.activeSkills(),
            chatMemory = "- 主角叫阿明", projectMemory = "- 故事发生在 1990 年")
        val order = listOf("【Long-term memories about", "【Project memory】", "【This conversation's memory】", "【Summary of the earlier conversation】").map { sys.indexOf(it) }
        order.forEach { assertTrue("缺少某段：$order", it >= 0) }
        assertEquals(order.sorted(), order)
        assertTrue(sys.contains("主角叫阿明"))
        assertTrue(sys.contains("故事发生在 1990 年"))
        assertTrue(sys.contains("对话记忆-"))
    }

    @Test
    fun chatCanOptOutOfGlobalMemory() {
        val conv = Conversation(useGlobalMemory = false)
        val sys = PromptBuilder.systemPrompt(settings, conv, null, tools(conv), memories, settings.activeSkills(), chatMemory = "- 只在这里")
        assertFalse(sys.contains("喜欢简短的回答"))
        assertTrue(sys.contains("don't use scope global"))
        assertTrue(sys.contains("只在这里"))
        assertTrue(sys.contains("「记忆.md」"))
    }

    @Test
    fun memoryRulesMatchWhereWeAre() {
        val plain = PromptBuilder.memoryRules(Conversation(), inProject = false, globalOn = true)
        assertTrue(plain.contains("chat (this conversation's memory)"))
        assertTrue(plain.contains("global (global memory)"))
        assertTrue(plain.contains("don't use scope project"))
        assertFalse(PromptBuilder.memoryRules(Conversation(), inProject = true, globalOn = true).contains("don't use scope project"))
    }

    @Test
    fun memoryRulesAreStableSoCacheHolds() {
        // 规则只跟对话类型有关，存了新记忆也不变
        val conv = Conversation()
        val a = PromptBuilder.systemPrompt(settings, conv, null, tools(conv), memories, settings.activeSkills())
        val b = PromptBuilder.systemPrompt(settings, conv, null, tools(conv), memories, settings.activeSkills(), chatMemory = "- 新的一条")
        assertTrue(b.startsWith(a.substringBefore("personal settings】")))
    }

    @Test
    fun mailToolsOnlyWhenAccountIsReady() {
        val conv = Conversation(work = true, skillTools = SkillIds.ON_DEMAND)
        assertFalse("send_email" in toolNames(conv))
        val half = settings.copy(mails = listOfNotNull(com.jack.ai.data.mailPresetFor("jack@163.com")))
        assertFalse("send_email" in toolNames(conv, s = half))
        val ready = settings.copy(mails = listOf(com.jack.ai.data.mailPresetFor("jack@163.com")!!.copy(password = "code")))
        assertTrue(listOf("list_emails", "read_email", "send_email", "manage_emails").all { it in toolNames(conv, s = ready) })
    }

    @Test
    fun toolsAreConsolidated() {
        val all = toolNames(Conversation(work = true, skillTools = SkillIds.ON_DEMAND))
        // 合并掉的旧工具一个都不发
        listOf("list_files", "list_tables", "create_table", "delete_table", "list_routines", "create_reminder", "set_alarm",
            "search_chats", "list_library", "create_word", "create_pdf", "run_js").forEach { assertFalse(it, it in all) }
        listOf("create_document", "search_my_data", "schedule", "cancel_schedule", "edit_table", "run_python").forEach { assertTrue(it, it in all) }
        // 工具数量不再卡紧（Jack：有用的工具尽管加），只防一下哪里出错把工具重复加了很多遍
        assertTrue("技能全开时工具不该超过 500 个，现在 ${all.size} 个", all.size <= 500)
        assertFalse("phone_files" in all)
        // 关了 Python，算数就用 run_js
        assertTrue("run_js" in toolNames(Conversation(), s = settings.copy(disabledSkills = setOf(SkillIds.PYTHON))))
    }

    @Test
    fun documentFormatFollowsSkills() {
        fun formats(s: Settings) = tool(Conversation(work = true, skillTools = SkillIds.ON_DEMAND), "create_document", s)!!["parameters"]!!.jsonObject["properties"]!!
            .jsonObject["format"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("word", "pdf"), formats(settings))
        assertEquals(listOf("pdf"), formats(settings.copy(disabledSkills = setOf(SkillIds.WORD))))
        assertNull(tool(Conversation(work = true, skillTools = SkillIds.ON_DEMAND), "create_document", settings.copy(disabledSkills = setOf(SkillIds.WORD, SkillIds.PDF))))
    }

    @Test
    fun toolListNeverChangesWithinOrAcrossConversations() {
        // 工具说明一变，DeepSeek 的缓存就从开头附近断掉；所以 Work 里开着的技能的工具一开始就全带着，用过什么都不变
        // （Chat 开局只带联网，打开的技能记进对话，之后每轮都带着，也不再变）
        val fresh = tools(Conversation(work = true))
        listOf("read_file", "web_search", "save_memory", "github", "browser", "create_ppt", "design", "create_chart").forEach { n ->
            assertTrue(n, fresh!!.any { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content == n })
        }
        assertEquals(fresh, tools(Conversation(work = true, skillTools = setOf(SkillIds.GITHUB, SkillIds.DESIGN, SkillIds.PHONE_FULL))))
        val sys = PromptBuilder.systemPrompt(settings, Conversation(work = true), null, fresh, memories, settings.activeSkills())
        assertFalse(sys.contains("(open first)"))
    }

    @Test
    fun contextNoteGoesOnLastUserMessageOnly() {
        val conv = Conversation(messages = listOf(user("第一句"), bot("好"), user("第二句")))
        val input = PromptBuilder.Input(settings, conv, null, memories, settings.activeSkills(), vision = false, sendReasoning = false,
            contextNote = "【Tables】「记账」3 rows: 日期, 金额\n")
        val hist = PromptBuilder.history(input, tools(conv))
        val users = hist.filter { it["role"]!!.jsonPrimitive.content == "user" }.map { it["content"]!!.jsonPrimitive.content }
        assertFalse(users.first().contains("【Tables】"))
        assertTrue(users.last().contains("【Tables】「记账」") && users.last().endsWith("第二句"))
        // 清单不进系统提示词，免得缓存失效
        assertFalse(hist.first()["content"]!!.jsonPrimitive.content.contains("「记账」"))
    }

    // ---------- 缓存：不同对话的开头尽量一样 ----------

    @Test
    fun toolListIsTheSameAcrossConversations() {
        val project = Project(name = "小说", files = listOf(Attachment(kind = "file", name = "全文.txt",
            text = "字".repeat(PromptBuilder.PROJECT_INLINE_CHARS + 1))))
        val plain = tools(Conversation())
        assertEquals(plain, tools(Conversation(summary = "提要")))
        assertEquals(plain, tools(Conversation(systemPrompt = "你是一只猫"), project))
    }

    @Test
    fun sharedPartsComeBeforeConversationParts() {
        val journal = "- 报告用 Word 交"
        val plain = PromptBuilder.systemPrompt(settings, Conversation(), null, tools(Conversation()), memories, settings.activeSkills(), workMemory = journal)
        val project = Project(name = "小说", instructions = "写悬疑")
        val special = Conversation(systemPrompt = "你是一只猫", projectId = project.id)
        val other = PromptBuilder.systemPrompt(settings, special, project, tools(special), memories, settings.activeSkills(),
            chatMemory = "- 主角叫阿明", workMemory = journal)
        // 有人设、在项目里的对话，开头到做事经验为止都和普通对话一字不差
        val shared = plain.substring(0, plain.indexOf(journal) + journal.length)
        assertTrue(other.startsWith(shared))
        assertTrue(other.indexOf("【Persona for this conversation】") > other.indexOf(journal))
        assertTrue(other.indexOf("【Current project") > other.indexOf(journal))
    }

    @Test
    fun updateNoteShowsOnceAfterAppUpdate() {
        val old = Conversation(messages = listOf(user("你好"), bot("你好呀"), user("再试试读 PDF")))
        assertTrue(PromptBuilder.updateNote(old, appVersion = 46).contains("The app was just updated"))
        // 上一条回答已经是新版写的，就不再提醒
        val fresh = old.copy(messages = listOf(user("你好"), bot("你好呀").copy(appVersion = 46), user("再试试")))
        assertEquals("", PromptBuilder.updateNote(fresh, appVersion = 46))
        // 新对话、不知道版本号都不提醒
        assertEquals("", PromptBuilder.updateNote(Conversation(messages = listOf(user("你好"))), appVersion = 46))
        assertEquals("", PromptBuilder.updateNote(old, appVersion = 0))
    }
    @Test
    fun saveNoteOnlyInInbox() {
        assertFalse("save_note" in toolNames(Conversation()))
        assertTrue("save_note" in toolNames(Conversation(id = com.jack.ai.data.INBOX_ID)))
    }

    @Test
    fun missingImageIsSaidNotDropped() {
        val m = com.jack.ai.data.ChatMessage(role = "user", content = "看看这个",
            attachments = listOf(com.jack.ai.data.Attachment(kind = "image", name = "截图.jpg", path = "/gone/截图.jpg")))
        val out = PromptBuilder.userMessage(m, imagesOk = true, imageUrl = { null }).toString()
        assertTrue(out, out.contains("「截图.jpg」 can't be found"))
        val ok = PromptBuilder.userMessage(m, imagesOk = true, imageUrl = { "data:image/jpeg;base64,AAAA" }).toString()
        assertTrue(ok.contains("image_url")); assertFalse(ok.contains("can't be found"))
    }

    @Test
    fun videoAttachmentPointsToWatchVideo() {
        val m = com.jack.ai.data.ChatMessage(role = "user", content = "这个视频拍得怎么样",
            attachments = listOf(com.jack.ai.data.Attachment(kind = "file", name = "VID_01.mp4", path = "/ws/VID_01.mp4")))
        val out = PromptBuilder.userMessage(m, imagesOk = true, imageUrl = { null }).toString()
        assertTrue(out, out.contains("【Video: VID_01.mp4】") && out.contains("watch_video"))
        assertTrue("watch_video" in tool(Conversation(work = true), "convert_file", settings)!!.toString())
    }

    @Test
    fun compressedPartSaysWhatIsMissing() {
        val msgs = (1..6).map { com.jack.ai.data.ChatMessage(id = "m$it", role = if (it % 2 == 1) "user" else "assistant", content = "第 $it 条", createdAt = 1_700_000_000_000L + it * 60_000L) }
        val conv = Conversation(messages = msgs, summary = "聊了报价", summaryUntilId = "m4")
        assertTrue(PromptBuilder.compressedScope(conv).contains("the earlier 4 messages"))
        assertEquals("", PromptBuilder.compressedScope(Conversation(messages = msgs)))
    }

    @Test
    fun phoneToolIsAlwaysTheFullOne() {
        val s = settings.copy(phoneApps = listOf("com.tencent.mm"))
        assertTrue(tool(Conversation(work = true), "phone", s)!!.toString().contains("\"collect\""))
        // Chat 里不能操作手机
        assertNull(tool(Conversation(), "phone", s))
    }

    @Test
    fun noFreeTimeToolsAndEndConversationInChats() {
        val names = toolNames(Conversation())
        listOf("free_time", "my_savings", "own_history", "update_self").forEach { assertFalse(it in names) }
        assertTrue("end_conversation" in names)
    }
}
