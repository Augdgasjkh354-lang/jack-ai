package com.jack.ai.data.integrations

import com.jack.ai.data.Settings
import com.jack.ai.data.endpoint
import com.jack.ai.data.modelChoices
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.text.Normalizer

/** 只在手机上保留 key（含服务 id）；网页用稳定的短引用，不接收服务地址或凭据。 */
internal class RemoteModels(private val settings: Settings, signedIn: Boolean = ChatGptAuth.account != null) {
    private class Choice(val key: String, val label: String, val group: String, val vision: Boolean, val thinking: Boolean) {
        val ref = "m_" + MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(16)
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private val choices = settings.modelChoices().asSequence().distinctBy { it.key }
        .sortedByDescending { it.key == settings.model }.mapNotNull { m ->
            val ep = settings.endpoint(m.key) ?: return@mapNotNull null
            if (ep.model.isBlank() || ep.apiKey.isBlank() || ep.baseUrl.toHttpUrlOrNull() == null ||
                (ep.chatgpt && !signedIn)) return@mapNotNull null
            val providerId = m.key.takeIf { it.startsWith("c:") }?.drop(2)?.substringBefore(':')
            fun clean(text: String, limit: Int, fallback: String): String {
                val t = Normalizer.normalize(text.trim(), Normalizer.Form.NFKC)
                return if (t.length in 1..limit && allowed.matches(t) && !privateText.containsMatchIn(t) &&
                    (ep.chatgpt || !t.contains(ep.apiKey)) &&
                    (providerId == null || providerId.length < 8 || !t.contains(providerId))
                ) t else fallback
            }
            Choice(m.key, clean(m.label, 80, "自定义模型"), clean(m.group, 40, "自定义服务"), ep.vision, ep.reasoning)
        }.take(64).toList()

    fun capabilities() = buildJsonObject {
        put("version", 1)
        put("modes", buildJsonArray { add(JsonPrimitive(RemoteModes.CHAT)); add(JsonPrimitive(RemoteModes.WORK)) })
        put("defaultRef", choices.find { it.key == settings.model }?.let { JsonPrimitive(it.ref) } ?: JsonNull)
        put("models", buildJsonArray {
            choices.forEach { c -> add(buildJsonObject {
                put("ref", c.ref); put("label", c.label); put("providerLabel", c.group)
                put("vision", c.vision); put("thinking", c.thinking)
            }) }
        })
    }

    // 排到这轮时按最新目录核对。没选照旧；选了只用这个，不能悄悄换备用，也不改手机设置。
    fun forTurn(ref: String?): Settings? {
        if (ref == null) return settings
        val choice = choices.singleOrNull { it.ref == ref } ?: return null
        return settings.copy(model = choice.key, fallbackModels = emptyList())
    }

    fun receipt(key: String): Pair<String, String>? = choices.find { it.key == key }?.let { it.ref to it.label }

    private companion object {
        // 与站点的 safeLabel 保持一致，避免一个自定义名称让整个目录失效。
        val allowed = Regex("""[\p{L}\p{N}\p{M} ._+()/\[\]（）·:-]+""")
        val privateText = Regex("""(?i)(?:https?|wss?|ftp):|//|^/|(?:^|[^a-z0-9])(?:sk[-_]|gh[pousr]_|AIza|Bearer\b|api[-_ ]?key|token\b|secret\b)|[a-z0-9]{32}|\.[a-z]{2,}(?:\b|/)|\d+\.\d+\.\d+\.\d+""")
    }
}
