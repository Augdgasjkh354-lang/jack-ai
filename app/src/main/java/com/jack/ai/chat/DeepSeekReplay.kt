package com.jack.ai.chat

import com.jack.ai.data.ChatMessage
import com.jack.ai.data.DEFAULT_BASE_URL
import com.jack.ai.data.DeepSeekReplayEnd
import com.jack.ai.data.Endpoint
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.security.MessageDigest

/** 展示用的思考会合并多步；DeepSeek 要回传的是最后一步自己的正文和思考。 */
internal object DeepSeekReplay {
    /** 只重放可确定的官方 DeepSeek 路由；开启备用模型后请按原有兼容方式构建历史。 */
    fun scope(ep: Endpoint): String? {
        if (!ep.deepseek || ep.chatgpt || ep.fallbacks.isNotEmpty()) return null
        val base = ep.baseUrl.trimEnd('/')
        if (base != DEFAULT_BASE_URL && base != "$DEFAULT_BASE_URL/v1") return null
        return "$base/chat/completions#${ep.model}"
    }

    fun capture(
        scope: String?,
        terminal: JsonObject?,
        content: String,
        reasoning: String,
        trail: List<String>,
        trimmedDisplay: Boolean = false,
    ): DeepSeekReplayEnd? {
        if (scope == null || terminal == null) return null
        val exactContent = terminal.text("content")?.takeIf { it.isNotBlank() } ?: return null
        val exactReasoning = terminal.text("reasoning_content")?.takeIf { it.isNotEmpty() } ?: return null
        val storedSuffix = if (trimmedDisplay) exactContent.trimEnd() else exactContent
        if (!content.endsWith(storedSuffix) || !reasoning.endsWith(exactReasoning)) return null
        val trailing = exactContent.substring(storedSuffix.length)
        if (trailing.length > 64) return null
        val start = content.length - storedSuffix.length
        val reasonStart = reasoning.length - exactReasoning.length
        return DeepSeekReplayEnd(scope, start, reasonStart, trailing, fingerprint(content, reasoning, start, reasonStart, trailing, trail))
    }

    fun message(m: ChatMessage, scope: String): JsonObject? {
        val end = m.deepSeekReplayEnd?.takeIf { it.scope == scope } ?: return null
        if (end.contentStart !in m.content.indices || end.reasoningStart !in m.reasoning.indices ||
            end.trailingWhitespace.length > 64 || end.trailingWhitespace.any { !it.isWhitespace() }
        ) return null
        if (end.fingerprint != fingerprint(m.content, m.reasoning, end.contentStart, end.reasoningStart, end.trailingWhitespace, m.trail)) return null
        return buildJsonObject {
            put("role", "assistant")
            put("content", m.content.substring(end.contentStart) + end.trailingWhitespace)
            put("reasoning_content", m.reasoning.substring(end.reasoningStart))
        }
    }

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun fingerprint(content: String, reasoning: String, start: Int, reasonStart: Int, trailing: String, trail: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(part: String) {
            val bytes = part.toByteArray(Charsets.UTF_8)
            digest.update(bytes.size.toString().toByteArray(Charsets.UTF_8))
            digest.update(0.toByte())
            digest.update(bytes)
        }
        listOf(content, reasoning, start.toString(), reasonStart.toString(), trailing, trail.size.toString()).forEach(::add)
        trail.forEach(::add)
        return digest.digest().take(16).joinToString("") { "%02x".format(it) }
    }
}
