package com.jack.ai.data.integrations

import com.jack.ai.data.SafeFile
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * 只存本机这条连接未明确结束的少量签收摘要，不存正文或可用令牌。
 * 下发→安全落盘→站点首次签收→执行前落盘。任一步结果不明都不能重跑模型或工具。
 */
internal class HostDelivery(root: File, url: String, key: String) {
    private val file = File(root, "host-receipts/" + digest(url.trim().trimEnd('/') + "\n" + key))

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun read(): MutableMap<Long, String> {
        val records = linkedMapOf<Long, String>()
        if (!file.exists()) return records
        if (file.length() > 64 * 1024) throw IOException("请核对未完成的主机签收")
        for (line in SafeFile.readText(file).lines().filter { it.isNotEmpty() }) {
            val id = line.substringBefore(':').toLong()
            val state = line.substringAfter(':')
            if (id !in 1..RemoteSequence.MAX || !record.matches(state) || records.put(id, state) != null)
                throw IOException("签收记录损坏，请核对任务")
        }
        return records
    }

    private fun write(records: Map<Long, String>) =
        SafeFile.writeText(file, records.entries.joinToString("\n") { "${it.key}:${it.value}" })

    /** 可重试同一份“尚未签收”请求，但只有服务端 first=true 的调用方能进入执行。 */
    fun prepare(id: Long, receipt: String): Boolean = synchronized(lock) {
        val records = read()
        val pending = "P" + digest(receipt)
        // 用户暂停后站点可撤销并重新发号；只有尚未开始的签收可以换号。
        val previous = records[id]
        if (previous == pending) return true
        if (previous != null && previous.first() != 'P') return false
        if (previous == null && records.size >= 256) throw IOException("主机待核对任务过多")
        records[id] = pending
        write(records)
        true
    }

    fun begin(id: Long, receipt: String): Boolean = synchronized(lock) {
        val records = read()
        val token = digest(receipt)
        if (records[id] != "P$token") return false
        records[id] = "R$token"
        write(records)
        true
    }

    // 回包和本地存档是两次独立提交，次序不固定。丢回包、拒收、超时、被杀或只完成一端都保留待核对。
    fun complete(id: Long) = commit(id, 'D')
    fun received(id: Long) = commit(id, 'A')

    private fun commit(id: Long, stage: Char) = synchronized(lock) {
        val records = read()
        val old = records[id] ?: return@synchronized
        when (old.first()) {
            'P', stage -> return@synchronized
            'R' -> records[id] = stage + old.substring(1)
            else -> records.remove(id)
        }
        write(records)
    }

    fun unresolved() = synchronized(lock) { read().size }

    private companion object {
        val lock = Any()
        val record = Regex("[PRDA][a-f0-9]{64}")
    }
}
