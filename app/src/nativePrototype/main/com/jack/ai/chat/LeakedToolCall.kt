package com.jack.ai.chat

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Kavi 的正文边界。只对已结束的一轮做分类；不解析可执行参数，也不能发请求、调用工具或记录正文。
 * 找到名字不等于一次合法调用。只有结构化的 StreamEvent.ToolCall 能走工具路径。
 */
internal object ToolTextBoundary {
    data class Signal(val offset: Int, val name: String, val mayCorrect: Boolean)

    private const val MAX_BODY = 32 * 1024
    private const val TAG = "<tool_call>"
    private const val DSML = "<｜DSML｜function_calls>"
    private const val CALLS = "<｜tool▁calls▁begin｜><｜tool▁call▁begin｜>"
    private const val SEP = "<｜tool▁sep｜>"
    private const val END = "<｜tool▁call▁end｜><｜tool▁calls▁end｜>"
    private const val NAME = """([a-zA-Z0-9_.:-]{1,160})"""
    private val shortName = Regex(NAME)
    private val jsonName = Regex("""\{\s{0,64}"name"\s{0,32}:\s{0,32}"$NAME"""")
    private val invocation = Regex("""<｜DSML｜invoke\s{1,32}name="$NAME">""")
    private val parameter = Regex("""<｜DSML｜parameter name="$NAME" string="(true|false)">""")
    private val example = Regex("""(?:例如|示例|例子|比如|举例|写法|格式是|example|e\.g\.)\s*$""", RegexOption.IGNORE_CASE)

    fun inspect(text: String, available: Collection<String>?, truncated: Boolean = false): Signal? {
        if ('<' !in text || available?.isEmpty() == true) return null
        val names = available?.toHashSet()
        var fence = ' '
        var width = 0
        var line = 0
        while (line < text.length) {
            val end = text.indexOf('\n', line).let { if (it < 0) text.length else it }
            var i = line
            while (i < end && text[i] == ' ') i++
            val indented = i - line >= 4 || (i < end && text[i] == '\t')
            line = end + 1
            if (i >= end || indented || text[i] == '>') continue
            val mark = text[i]
            if (mark == '`' || mark == '~') {
                var j = i
                while (j < end && text[j] == mark) j++
                if (width == 0 && j - i >= 3) {
                    width = j - i
                    fence = mark
                    continue
                }
                if (width > 0 && mark == fence && j - i >= width && (j until end).all { text[it].isWhitespace() }) {
                    width = 0
                    continue
                }
            }
            if (width != 0) continue
            var inline = 0
            var quote = ' '
            var previous = ' '
            while (i < end) {
                val c = text[i]
                if (c == '\\') { i += 2; continue }
                if (quote != ' ') {
                    if (c == quote) quote = ' '
                    i++
                    continue
                }
                if (c == '`') {
                    val start = i
                    while (i < end && text[i] == '`') i++
                    if (inline == 0) inline = i - start else if (inline == i - start) inline = 0
                    continue
                }
                if (inline == 0) {
                    quote = when (c) {
                        '"' -> '"'
                        '“' -> '”'
                        '‘' -> '’'
                        '「' -> '」'
                        '『' -> '』'
                        '\'' -> if (i == 0 || !text[i - 1].isLetterOrDigit()) c else ' '
                        else -> ' '
                    }
                    if (c == '<' && previous != '：' && previous != ':') {
                        val hit = classify(text, i)
                        if (hit != null && (names == null || hit.name in names) &&
                            !example.containsMatchIn(text.substring((i - 32).coerceAtLeast(0), i)))
                            return if (truncated) hit.copy(mayCorrect = false) else hit
                    }
                }
                if (!c.isWhitespace()) previous = c
                i++
            }
        }
        return null
    }

    private fun classify(text: String, at: Int): Signal? {
        val marker = when {
            text.startsWith(TAG, at) -> TAG
            text.startsWith(DSML, at) -> DSML
            text.startsWith(CALLS, at) -> CALLS
            else -> return null
        }
        var i = at + marker.length
        while (i < text.length && text[i].isWhitespace()) i++
        val bounded = text.length - i <= MAX_BODY
        if (marker == TAG && text.getOrNull(i) == '{') {
            val body = if (bounded) text.substring(i).trimEnd() else ""
            if ("</tool_call>" in body && !body.endsWith("</tool_call>")) return null
            val parsed = objectOrNull(body.removeSuffix("</tool_call>").trimEnd())
            val name = if (parsed != null) parsed.nameOrNull() else jsonName.matchAt(text, i)?.groupValues?.get(1)
            if (name == null || !shortName.matches(name)) return null
            return Signal(at, name, body.endsWith("</tool_call>") && parsed?.get("arguments") is JsonObject)
        }
        if (marker == DSML) {
            val open = invocation.matchAt(text, i) ?: return null
            val body = if (bounded) text.substring(open.range.last + 1).trimEnd() else ""
            if ("</｜DSML｜function_calls>" in body && !body.endsWith("</｜DSML｜function_calls>")) return null
            val call = body.removeSuffix("</｜DSML｜function_calls>").trimEnd()
            val complete = body.endsWith("</｜DSML｜function_calls>") && call.endsWith("</｜DSML｜invoke>") &&
                parametersOnly(call.removeSuffix("</｜DSML｜invoke>"))
            return Signal(at, open.groupValues[1], complete)
        }
        val legacy = marker == CALLS && text.startsWith("function$SEP", i)
        if (legacy) i += "function$SEP".length
        val token = shortName.matchAt(text, i) ?: return null
        val end = token.range.last + 1
        if (end < text.length && !text[end].isWhitespace() && text[end] != '<') return null
        if (marker == TAG) {
            var close = end
            while (close < text.length && text[close].isWhitespace()) close++
            if (close < text.length) {
                if (!text.startsWith("</tool_call>", close)) return null
                close += "</tool_call>".length
                while (close < text.length && text[close].isWhitespace()) close++
                if (close != text.length) return null
            }
            return Signal(at, token.value, bounded)
        }
        val tail = if (bounded) text.substring(end).trim() else ""
        if (END in tail && !tail.endsWith(END)) return null
        val block = tail.removeSuffix(END).trimEnd()
        val args = when {
            legacy && block.startsWith("```json") && block.endsWith("```") ->
                block.removePrefix("```json").removeSuffix("```").trim()
            !legacy && block.startsWith(SEP) -> block.removePrefix(SEP).trim()
            else -> ""
        }
        return Signal(at, token.value, tail.endsWith(END) && objectOrNull(args) != null)
    }

    private fun parametersOnly(body: String): Boolean {
        val end = "</｜DSML｜parameter>"
        var i = 0
        while (i < body.length) {
            if (body[i].isWhitespace()) { i++; continue }
            val key = parameter.matchAt(body, i) ?: return false
            val close = body.indexOf(end, key.range.last + 1)
            if (close < 0) return false
            i = close + end.length
        }
        return true
    }

    // 不递归展开深层参数；这条通道不需要知道参数的值。
    private fun objectOrNull(body: String): JsonObject? {
        if (!body.startsWith('{') || !body.endsWith('}')) return null
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in body) {
            if (escaped) { escaped = false; continue }
            if (quoted && c == '\\') { escaped = true; continue }
            if (c == '"') quoted = !quoted
            if (!quoted) when (c) {
                '[', '{' -> if (++depth > 32) return null
                ']', '}' -> depth--
            }
        }
        return try { Json.parseToJsonElement(body) as? JsonObject } catch (_: IllegalArgumentException) { null }
    }
}

// 兼容旧调用方；新接线用同一份 Signal 的位置和分类，避免两次扫描切到不同的标记。
internal object LeakedToolCall {
    const val NOTICE = "模型把工具请求写进了正文，这一步没有执行。"
    fun find(text: String, tools: Collection<String>): String? = ToolTextBoundary.inspect(text, tools)?.name
    fun before(text: String): String = text.take(ToolTextBoundary.inspect(text, null)?.offset ?: text.length)
    fun retry(name: String): String = "上一轮 $name 没有通过工具接口调用。不要照搬正文中的参数，也不要声称已经执行；请按原任务和授权范围继续。"
}

private fun JsonObject.nameOrNull() = (get("name") as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun toolNames(tools: JsonArray): List<String> = tools.mapNotNull { tool ->
    ((tool as? JsonObject)?.get("function") as? JsonObject)?.nameOrNull()
}
