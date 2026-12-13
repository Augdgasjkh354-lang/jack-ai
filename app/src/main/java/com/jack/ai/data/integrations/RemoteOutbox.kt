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
    private data class Pending(val at: Long, val fallback: JsonObject? = null, val conflict: Boolean = false)
    private val waiting = linkedMapOf<File, Pending>()
    // 只在本机登记/清理时互斥；一条回包的网络请求不能阻止另一条结果先落盘。
    private val posting = mutableSetOf<File>()
    private val journal = Any()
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

    /** 主机先留下最终回包再尝试发送。发出后进程被杀也只补同一份结果，不重新执行任务。 */
    internal fun finishHost(id: Long, payload: JsonObject, post: (JsonObject) -> Unit) {
        val file = File(dir, "$prefix$id.json")
        val pending = stage(file, payload) ?: return
        deliver(file, pending, post, payload)
    }

    internal fun defer(id: Long, payload: JsonObject) {
        stage(File(dir, "$prefix$id.json"), payload)
    }

    private fun stage(file: File, payload: JsonObject): Pending? {
        if (!connected()) return null
        val pending = synchronized(journal) {
            val saved = runCatching { SafeFile.writeText(file, payload.toString()) }.isSuccess
            Pending(System.currentTimeMillis(), if (saved) null else payload).also {
                synchronized(waiting) { waiting[file] = it }
            }
        }
        changed()
        return pending
    }

    /** 用原消息编号更新同一条回答。只有同一连接取件成功后才补发，断网就等下一次。 */
    fun flush(post: (JsonObject) -> Unit) {
        for ((file, pending) in synchronized(waiting) { waiting.toList() }) {
            if (!deliver(file, pending, post)) return
        }
    }

    private fun deliver(file: File, pending: Pending, post: (JsonObject) -> Unit, fresh: JsonObject? = null): Boolean {
        if (!connected()) return false
        synchronized(waiting) {
            if (waiting[file] !== pending || !posting.add(file)) return true
        }
        try {
            if (!expired(pending.at)) {
                if (pending.conflict) return true
                // 暂时无法读取不等于送达或过期，不能因此删除唯一的回包。
                val payload = fresh ?: pending.fallback ?: synchronized(journal) {
                    if (synchronized(waiting) { waiting[file] !== pending }) return true
                    runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
                } ?: return true
                if (!connected()) return false
                try {
                    post(payload)
                } catch (_: Conflict) {
                    synchronized(waiting) {
                        if (waiting[file] === pending) waiting[file] = pending.copy(conflict = true)
                    }
                    return true
                } catch (e: IOException) {
                    if (e !is Rejected) return false
                }
            }
            synchronized(journal) {
                synchronized(waiting) {
                    // 同编号的新终稿即使在上一份回执返回前入队，也不能被旧回执清除。
                    if (waiting[file] !== pending) return true
                    waiting.remove(file)
                }
                file.delete()
            }
            changed()
            return true
        } finally {
            synchronized(waiting) { posting.remove(file) }
        }
    }

    /** 目标消息已删或站点明确拒绝了内容时，不再重复提交。 */
    class Rejected(code: Int) : IOException("站点返回 $code，未接收这条回答")

    /** 仅保留至既有隐私期限；同一连接内不拿冲突终稿反复覆盖站点。 */
    class Conflict : IOException("站点已有不同结果，请核对终稿")
}
