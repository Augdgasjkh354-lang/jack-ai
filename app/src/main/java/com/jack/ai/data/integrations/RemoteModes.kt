package com.jack.ai.data.integrations

import com.jack.ai.data.Conversation
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 来源始终是 remote-；只有新建时能选模式。旧对话不能被补传一个模式悄悄升级。 */
internal object RemoteModes {
    const val CHAT = "chat"
    const val WORK = "work"

    fun conversation(stored: Conversation?, message: RemoteMessage): Conversation? {
        val mode = message.mode
        if (mode != null && mode != CHAT && mode != WORK) return null
        if (stored != null) return stored.takeIf { it.remoteMode == mode && it.work == (mode == WORK) }
        return Conversation(id = "remote-" + message.conv, remoteMode = mode, work = mode == WORK,
            title = message.text.replace(Regex("\\s+"), " ").take(30).ifBlank { "远程对话" })
    }

    // 远程没有本地目标、跳转和卡片。Chat 只能用手机已开启的只读联网工具。
    private val localOnly = setOf("create_goal", "get_goal", "update_goal", "start_work", "ask_user", "show_draft", "end_conversation")
    private val readOnly = setOf("web_search", "read_webpage")

    private fun name(tool: kotlinx.serialization.json.JsonElement) =
        (((tool as? JsonObject)?.get("function") as? JsonObject)?.get("name") as? JsonPrimitive)?.content.orEmpty()

    fun tools(mode: String?, phone: Boolean, all: JsonArray?): JsonArray? {
        if (mode == null && phone) return all
        val allowed = all?.filter { tool ->
            val n = name(tool)
            when (mode) {
                CHAT -> n in readOnly
                WORK -> n.isNotEmpty() && n !in localOnly && (phone || n != "phone")
                null -> n != "phone"
                else -> false
            }
        } ?: return null
        return if (mode != null && allowed.isEmpty()) null else JsonArray(allowed)
    }

    /** 不只改提示词：执行时也按这轮实际给模型的工具核对，旧记录里出现过不算授权。 */
    fun canExecute(mode: String?, offered: JsonArray?, tool: String): Boolean =
        mode == null || offered?.any { name(it) == tool } == true
}

/** 换站点或密钥后另建。上报暂时失败时，已接任务答完前仍要能收停止和确认。 */
internal class RemoteModeLease {
    @Volatile private var until = 0L
    private val pending = java.util.concurrent.atomic.AtomicInteger()

    fun advertised(supported: Boolean, now: Long) { until = if (supported) now + 120_000L else 0L }
    fun enabled(now: Long): Boolean {
        val expiry = until
        return expiry > 0L && (now < expiry || pending.get() > 0)
    }
    fun started() { pending.incrementAndGet() }
    fun finished() { pending.decrementAndGet() }
}
