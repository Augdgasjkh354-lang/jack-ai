package com.jack.ai.tools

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

    data class Saved(val messages: List<JsonObject>, val spent: Double)

    fun file(dir: File, id: String) = File(File(dir, "checkpoints"), "${id.replace(Regex("[^\\w-]"), "_")}.json")

    /** 同一个任务、同样的指令才接着做（改过指令就从头来）。 */
    fun keyOf(prompt: String) = prompt.hashCode().toString()

    /**
     * [run]：是哪一次执行（WorkManager 的任务编号，重试、进程重启都不变；目标用目标编号）。
     * 同一次执行的断点不看新旧，隔几天也接着做；对不上的（别的一次、或没给）才按 [MAX_AGE_MS] 判断过没过期。
     */
    fun save(f: File, key: String, messages: List<JsonObject>, spent: Double, now: Long = System.currentTimeMillis(), run: String? = null) {
        runCatching {
            f.parentFile?.mkdirs()
            val o = buildJsonObject {
                put("key", key); put("at", now); put("spent", spent)
                if (run != null) put("run", run)
                put("messages", JsonArray(messages))
            }
            val tmp = File(f.path + ".tmp")
            tmp.writeText(o.toString())
            tmp.renameTo(f)
        }
    }

    /** 读断点：先补齐结果不明的调用，第一次工具执行中断也要保留；仅有提示词的不接。 */
    fun load(f: File, key: String, now: Long = System.currentTimeMillis(), run: String? = null): Saved? {
        if (!f.isFile) return null
        val o = runCatching { Json.parseToJsonElement(f.readText()).jsonObject }.getOrNull() ?: return null
        fun s(k: String) = (o[k] as? JsonPrimitive)?.content
        if (s("key") != key) return null
        val at = s("at")?.toLongOrNull() ?: return null
        // 同一次执行：关机一晚、断网几天后 WorkManager 才重跑，也接着做（从头做会把发过的邮件、提交过的表再做一遍）
        val sameRun = run != null && s("run") == run
        if (!sameRun && (now - at > MAX_AGE_MS || at > now)) return null
        val msgs = runCatching { (o["messages"] as JsonArray).map { it.jsonObject } }.getOrNull() ?: return null
        val repaired = repair(msgs)
        if (repaired.none { (it["role"] as? JsonPrimitive)?.content == "tool" }) return null
        return Saved(repaired, s("spent")?.toDoubleOrNull() ?: 0.0)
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
