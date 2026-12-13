package com.jack.ai.tools

import com.jack.ai.data.SafeFile
import com.jack.ai.data.GeneratedFile
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * 后台任务的断点：每做完一轮工具就把对话存一份。任务半路被系统杀掉（省电、内存不够、App 被划掉），
 * WorkManager 重跑时从断点接着做，不用从头来。做完就删。
 */
object TaskCheckpoint {
    /** 超过这么久的断点不接（多半是上一次的同一个定时任务，情况早变了）。 */
    const val MAX_AGE_MS = 6 * 3600_000L

    const val RESUME_NOTE = "（这个任务上次做到一半被系统打断了，上面是已经做完的步骤。接着把剩下的做完：已经成功的步骤别重做，" +
        "尤其是发送、提交、下单、删除这类；浏览器的网页没了，要用就重新打开。）"

    /** 做到一半被杀的那一步：可能做了、也可能没做。思路来自 Mika「结果不明，不自动重复操作」，Apache-2.0。 */
    const val UNKNOWN = "（任务在这一步做到一半时被系统打断，结果不明：可能已经做了，也可能没做。发送、提交、下单、删除、付款这类往外做的事，" +
        "先查清楚有没有做成（看已发送、订单、对话记录、网页上的状态），确认没做过才做；查不清就别做，在结果里写明这一步需要用户确认。只读的步骤重做就行。）"

    data class Saved(
        val messages: List<JsonObject>,
        val spent: Double,
        val files: List<GeneratedFile> = emptyList(),
        val requesting: Boolean = false,
        val answer: String? = null,
        val roundId: String? = null,
    ) {
        /** 断点里已有的外发、追加类操作，不因模型换了调用编号或 JSON 字段顺序就再做一次。 */
        fun guardReplay(next: JsonObject) {
            val requested = effects(next).toSet()
            if (requested.isNotEmpty() && messages.any { msg -> effects(msg).any { it in requested } })
                throw Blocked("这一步与上次的操作相同，已停止自动执行。请核对记录后手动处理。")
        }

        private fun effects(msg: JsonObject) = (msg["tool_calls"] as? JsonArray).orEmpty().mapNotNull {
            val fn = (it as? JsonObject)?.get("function") as? JsonObject ?: return@mapNotNull null
            val name = (fn["name"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            if (name !in guarded) return@mapNotNull null
            val args = (fn["arguments"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            name to runCatching { Json.parseToJsonElement(args) }.getOrElse { JsonPrimitive(args) }
        }
    }

    private val guarded = setOf("send_email", "add_calendar_event", "add_rows", "create_reminder", "create_task", "set_alarm")

    class Blocked(message: String, cause: Exception? = null) : Exception(message, cause)
    class Delivered : Exception()

    const val UNCONFIRMED_REQUEST = "上次模型请求是否完成或计费还不确定，已停止自动重发。请核对用量和已有结果后手动处理。"
    private const val UNREADABLE = "无法确认上次的任务进度，已停止自动执行。请检查存储和操作记录后手动处理。"
    internal const val UNCERTAIN = "上次操作的结果不明，已停止自动执行。请先核对发送、提交等记录，再手动处理。"

    fun file(dir: File, id: String): File {
        // UUID 和旧版目标路径不变。其他编号不能简单替换成下划线，否则不同任务会串用进度。
        val folder = File(dir, "checkpoints")
        val name = id.replace(Regex("[^\\w-]"), "_")
        if (name == id) return File(folder, "$id.json")
        val distinct = File(folder, "special.${keyOf(id)}.json")
        if (!distinct.exists() && File(folder, "$name.json").exists()) throw Blocked(UNREADABLE)
        return distinct
    }

    fun keyOf(prompt: String) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(prompt.toByteArray()).joinToString("") { "%02x".format(it) }

    // 只对明确无需联网的内置工具放宽断网限制。脚本、浏览器、自定义工具可能访问网络，不能假定离线。
    private val local = setOf("get_goal", "update_goal", "read_file", "list_files", "list_tables", "query_table",
        "list_routines", "list_library", "file_history", "work_note", "update_plan")
    internal fun permitted(policy: com.jack.ai.data.background.BackgroundDecision, tool: String?): Boolean =
        if (tool in local) policy.allowLocal else policy.allowNetwork

    /** 必须先落盘才准执行工具。写入失败保留原断点，不让上层把异常当成网络错误重试。 */
    @Synchronized
    private fun write(f: File, o: JsonObject) {
        try {
            SafeFile.writeText(f, o.toString())
        } catch (e: Exception) {
            throw Blocked("任务进度保存失败，已停止自动执行。请检查剩余空间并核对已完成的操作。", e)
        }
    }

    fun save(
        f: File, key: String, messages: List<JsonObject>, spent: Double, now: Long = System.currentTimeMillis(),
        run: String? = null, requesting: Boolean = false, files: List<GeneratedFile> = emptyList(),
        answer: String? = null, roundId: String? = null,
    ) {
        write(f, buildJsonObject {
            put("key", key); put("at", now); put("spent", spent)
            if (run != null) put("run", run)
            if (requesting) put("requesting", true)
            if (answer != null) put("answer", answer)
            if (roundId != null) put("round", roundId)
            if (files.isNotEmpty()) put("files", Json.encodeToJsonElement(ListSerializer(GeneratedFile.serializer()), files))
            put("messages", JsonArray(messages))
        })
    }

    /** 收件箱写完后只留本次执行的回执，避免系统在 Worker 返回之前杀进程导致从头重跑。 */
    fun delivered(f: File, run: String) = write(f, buildJsonObject { put("delivered", run) })

    /** 只给调度层判断是否仅需交付；真正读取时仍须核对任务指令和执行号。 */
    fun completed(f: File, runId: String): Boolean {
        if (!f.exists()) return false
        return runCatching {
            val o = Json.parseToJsonElement(f.readText()).jsonObject
            o["delivered"] == JsonPrimitive(runId) ||
                (o["run"] == JsonPrimitive(runId) && o["answer"] is JsonPrimitive && o["requesting"] == null)
        }.getOrDefault(false)
    }

    /** 只读工具可重查。其余缺结果时，不靠模型自行判断是否重试。 */
    private val repeatable = setOf("use_skill", "read_file", "get_goal", "web_search", "read_webpage")

    fun resume(f: File, key: String, run: String?, legacyPrompt: String?, legacyRun: String?): Saved? {
        val saved = load(f, key, run = run, legacyPrompt = legacyPrompt, legacyRun = legacyRun) ?: return null
        if (saved.requesting) throw Blocked(UNCONFIRMED_REQUEST)
        val last = saved.messages.indexOfLast { it["role"] == JsonPrimitive("assistant") && it["tool_calls"] != null }
        if (last < 0) return saved
        val calls = saved.messages[last]["tool_calls"] as? JsonArray ?: throw Blocked(UNREADABLE)
        val results = saved.messages.drop(last + 1).takeWhile { it["role"] == JsonPrimitive("tool") }
        for ((i, item) in calls.withIndex()) {
            val call = item as? JsonObject ?: throw Blocked(UNREADABLE)
            val name = ((call["function"] as? JsonObject)?.get("name") as? JsonPrimitive)?.content
            val result = results.getOrNull(i)
            if (name !in repeatable && (call["id"] == null || result?.get("tool_call_id") != call["id"] ||
                    result?.get("content") !is JsonPrimitive || result["content"] == JsonPrimitive(UNKNOWN))) throw Blocked(UNCERTAIN)
        }
        return saved
    }

    /** 有明确执行编号时不串用另一次任务。旧版定时任务的 run 误存成任务编号，迁移时同时核对原文。 */
    fun load(f: File, key: String, now: Long = System.currentTimeMillis(), run: String? = null,
             legacyPrompt: String? = null, legacyRun: String? = null): Saved? {
        if (!f.exists()) return null
        val o = try { Json.parseToJsonElement(f.readText()).jsonObject } catch (e: Exception) { throw Blocked(UNREADABLE, e) }
        fun s(k: String) = (o[k] as? JsonPrimitive)?.content
        s("delivered")?.let { if (it == run) throw Delivered() else return null }
        val storedKey = s("key") ?: throw Blocked(UNREADABLE)
        val old = legacyPrompt != null && storedKey == legacyPrompt.hashCode().toString()
        val savedRun = s("run")
        val sameRun = run != null && (savedRun == run || (old && savedRun != null && savedRun == legacyRun))
        if (run != null && savedRun != null && !sameRun) return null
        if (storedKey != key && !old) {
            if (sameRun) throw Blocked(UNREADABLE)
            return null
        }
        val at = s("at")?.toLongOrNull() ?: throw Blocked(UNREADABLE)
        // 旧的前台目标没有 run，但 key 本身就是目标编号。
        if (!sameRun && run != key && (now - at > MAX_AGE_MS || at > now)) return null
        val msgs = try { (o["messages"] as JsonArray).map { it.jsonObject } } catch (e: Exception) { throw Blocked(UNREADABLE, e) }
        if (old && ((msgs.getOrNull(1)?.get("content") as? JsonPrimitive)?.content?.endsWith(legacyPrompt!!) != true))
            throw Blocked(UNREADABLE)
        val requesting = when (o["requesting"]) {
            null, JsonPrimitive(false) -> false
            JsonPrimitive(true) -> true
            else -> throw Blocked(UNREADABLE)
        }
        val answer = o["answer"]?.let { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: throw Blocked(UNREADABLE) }
        val files = try {
            o["files"]?.let { Json.decodeFromJsonElement(ListSerializer(GeneratedFile.serializer()), it) }.orEmpty()
        } catch (e: Exception) { throw Blocked(UNREADABLE, e) }
        val spent = s("spent")?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: throw Blocked(UNREADABLE)
        val repaired = repair(msgs)
        if (repaired.none { (it["role"] as? JsonPrimitive)?.content == "tool" }) {
            if (msgs.any { it["tool_calls"] != null }) throw Blocked(UNREADABLE)
            // 第一次请求可能已计费但还没调工具。本人核实后清掉请求栅栏，也不能丢失该次花费和文件。
            if (!requesting && answer == null && !(sameRun && (spent > 0 || files.isNotEmpty()))) return null
        }
        return Saved(repaired, spent, files, requesting, answer, s("round"))
    }

    fun clear(f: File) { f.delete() }

    /** 上次用 use_skill 打开过的技能名。 */
    fun skillsUsed(msgs: List<JsonObject>): List<String> = msgs.flatMapIndexed { i, m ->
        (m["tool_calls"] as? JsonArray).orEmpty().mapNotNull { c ->
            val call = c as? JsonObject ?: return@mapNotNull null
            val fn = call["function"] as? JsonObject ?: return@mapNotNull null
            if ((fn["name"] as? JsonPrimitive)?.content != "use_skill") return@mapNotNull null
            // 同一编号可能在下一轮复用，只看紧跟这次调用的结果。未知的不算已打开。
            val id = call["id"] as? JsonPrimitive ?: return@mapNotNull null
            val result = msgs.listIterator(i + 1).asSequence()
                .takeWhile { (it["role"] as? JsonPrimitive)?.content == "tool" }
                .firstOrNull { it["tool_call_id"] == id }?.get("content") as? JsonPrimitive
            if (result?.isString != true || result.content == UNKNOWN) return@mapNotNull null
            runCatching { (Json.parseToJsonElement((fn["arguments"] as JsonPrimitive).content).jsonObject["name"] as JsonPrimitive).content }.getOrNull()
        }
    }.distinct()

    /** 中断时缺结果的调用补「结果不明」，不能推断操作一定成功或一定没做。 */
    internal fun repair(msgs: List<JsonObject>): List<JsonObject> {
        val i = msgs.indexOfLast { (it["role"] as? JsonPrimitive)?.content == "assistant" && it["tool_calls"] != null }
        if (i < 0) return msgs
        val ids = runCatching { (msgs[i]["tool_calls"] as JsonArray).map { (it.jsonObject["id"] as JsonPrimitive).content } }.getOrDefault(emptyList())
        val done = msgs.drop(i + 1).mapNotNull { (it["tool_call_id"] as? JsonPrimitive)?.content }.toSet()
        val missing = ids.filter { it !in done }
        return msgs + missing.map { id -> buildJsonObject { put("role", "tool"); put("tool_call_id", id); put("content", UNKNOWN) } }
    }
}
