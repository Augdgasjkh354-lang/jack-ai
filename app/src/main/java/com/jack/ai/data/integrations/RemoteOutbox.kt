package com.jack.ai.data.integrations

import com.jack.ai.data.SafeFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** 站点已经领取的消息不会再下发。网络故障时只暂存最终回包，不重跑模型、工具、确认或上传。 */
internal class RemoteOutbox(
    root: File, url: String, key: String, private val connected: () -> Boolean, private val changed: () -> Unit,
) {
    private val dir = File(root, "remote-replies")
    private val prefix = MessageDigest.getInstance("SHA-256")
        .digest((url.trim().trimEnd('/') + "\n" + key).toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') } + "-"
    // 正文只在补发前短暂留在应用私有、不参与备份的目录。磁盘已满时仍可在本次连接内补发。
    private data class Pending(val at: Long, val fallback: JsonObject? = null)
    private val waiting = linkedMapOf<File, Pending>()
    val count: Int get() = synchronized(waiting) { waiting.size }

    init {
        for (f in dir.listFiles().orEmpty().sortedBy { it.lastModified() }) {
            val time = f.lastModified()
            if (expired(time)) f.delete()
            else if (f.name.startsWith(prefix) && f.extension == "json") waiting[f] = Pending(time)
        }
    }

    private fun expired(at: Long) = System.currentTimeMillis() - at > 24 * 60 * 60_000L

    fun finish(id: Long, payload: JsonObject, post: (JsonObject) -> Unit) {
        if (!connected()) return
        try {
            post(payload)
        } catch (e: IOException) {
            if (e is Rejected || !connected()) return
            defer(id, payload)
        }
    }

    internal fun defer(id: Long, payload: JsonObject) {
        if (!connected()) return
        val f = File(dir, "$prefix$id.json")
        val saved = runCatching { SafeFile.writeText(f, payload.toString()) }.isSuccess
        synchronized(waiting) { waiting[f] = Pending(System.currentTimeMillis(), if (saved) null else payload) }
        changed()
    }

    /** 用原消息编号更新同一条回答。只有同一连接取件成功后才补发，断网就等下一次。 */
    fun flush(post: (JsonObject) -> Unit) {
        for ((f, pending) in synchronized(waiting) { waiting.toList() }) {
            if (!connected()) return
            val payload = if (expired(pending.at)) null else pending.fallback ?: runCatching { Json.parseToJsonElement(f.readText()).jsonObject }.getOrNull()
            try {
                if (payload != null) post(payload)
            } catch (e: IOException) {
                if (e !is Rejected) return
            }
            f.delete()
            synchronized(waiting) { waiting.remove(f) }
            changed()
        }
    }

    /** 目标消息已删或站点明确拒绝了内容时，不再重复提交。 */
    class Rejected(code: Int) : IOException("站点返回 $code，未接收这条回答")
}
