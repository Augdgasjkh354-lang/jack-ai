package com.jack.ai.data

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 小备份仍是原来的数组。大备份按完整对话分卷，旧版会在检查根 JSON 时拒绝，不能只恢复其他文件。 */
@OptIn(ExperimentalSerializationApi::class)
internal object ConversationArchive {
    private const val LIMIT = 200L * 1024 * 1024
    private const val MAGIC = "!KAVI-CONVERSATIONS/2"
    private val part = Regex("conversations/part-[1-9][0-9]*")
    private val json = Json { ignoreUnknownKeys = true }
    fun isEntry(name: String) = name == Store.LEGACY_CONVS || part.matches(name)

    fun write(store: Store, scratch: File, zip: ZipOutputStream) = store.withArchiveSource { root ->
        val legacy = File(root, Store.LEGACY_CONVS)
        require(!Files.isSymbolicLink(legacy.toPath())) { "旧对话文件不是普通文件，未备份" }
        require(!File(root, "${Store.LEGACY_CONVS}.bak").exists()) { "请先打开聊天，恢复旧对话后再备份" }
        if (legacy.exists()) {
            // 更新后尚未打开聊天：只在缓存拆旧数组，不在备份过程中改动原件。
            val temp = File(scratch, "conversations-${java.util.UUID.randomUUID()}")
            require(temp.mkdir())
            try {
                unpack(legacy, temp, restoring = false)
                pack(temp, zip)
            } finally {
                temp.deleteRecursively()
            }
        } else {
            pack(File(root, Store.CONV_DIR), zip)
        }
    }

    /** 锁内只留文件和排序键，不把全部聊天装进缓存。原文照搬，连当前版本不认识的字段也保留。 */
    internal fun pack(dir: File, zip: ZipOutputStream, limit: Long = LIMIT) {
        require(!Files.isSymbolicLink(dir.toPath())) { "对话目录异常，未备份" }
        val files = if (!dir.exists()) emptyList() else {
            val all = requireNotNull(dir.listFiles()) { "无法读取对话目录" }
            require(all.none { it.name.endsWith(".json.bak") }) { "请先打开聊天，恢复对话后再备份" }
            all.filter { it.name.endsWith(".json") }.map { file ->
                require(!Files.isSymbolicLink(file.toPath()) && file.isFile) { "对话文件异常，未备份" }
                require(file.length() <= limit - 2) { "单条对话太大，无法完整备份" }
                val chat = file.inputStream().buffered().use { decode(json.decodeFromStream(JsonObject.serializer(), it)) }
                require(Store.conversationName(chat.id) == file.name) { "对话编号和文件不符，未备份" }
                file to chat.updatedAt
            }.sortedByDescending { it.second }.map { it.first }
        }
        val split = 2 + files.sumOf { it.length() } + (files.size - 1).coerceAtLeast(0) > limit
        val hash = MessageDigest.getInstance("SHA-256")
        val out = if (split) DigestOutputStream(zip, hash) else zip
        var start = 0
        var count = 0
        do {
            ++count
            zip.putNextEntry(ZipEntry(if (split) "conversations/part-$count" else Store.LEGACY_CONVS))
            out.write('['.code)
            var size = 2L
            while (start < files.size) {
                val file = files[start]
                val length = file.length()
                val next = size + length + if (size > 2) 1 else 0
                if (next > limit) {
                    require(size > 2) { "备份时对话大小发生变化" }
                    break
                }
                if (size > 2) out.write(','.code)
                require(file.inputStream().use { it.copyTo(out) } == length) { "备份时对话发生变化" }
                size = next
                start++
            }
            out.write(']'.code)
            zip.closeEntry()
        } while (start < files.size)
        if (split) {
            zip.putNextEntry(ZipEntry(Store.LEGACY_CONVS))
            zip.write("$MAGIC $count ${hash.hex()}".toByteArray())
            zip.closeEntry()
        }
    }

    /** 只写全新的暂存目录。任一路径失败，调用方丢弃这一代，不触碰使用中的目录。 */
    fun stage(staging: File, destination: File): Boolean {
        val index = File(staging, Store.LEGACY_CONVS)
        val parts = File(staging, Store.CONV_DIR)
        if (!index.exists() && !parts.exists()) return false
        require(index.isFile && destination.mkdirs()) { "对话备份缺少索引或无法暂存" }
        if (!parts.exists()) {
            unpack(index, destination)
        } else {
            val count = requireNotNull(parts.list()).size
            require(count >= 2 && index.length() <= 128) { "对话分卷不完整" }
            val manifest = index.readText()
            require(manifest.startsWith("$MAGIC $count ")) { "对话分卷缺失或版本不支持" }
            val hash = MessageDigest.getInstance("SHA-256")
            for (i in 1..count) {
                require(unpack(File(parts, "part-$i"), destination, hash) > 0) { "对话分卷为空" }
            }
            require(manifest == "$MAGIC $count ${hash.hex()}") { "对话分卷校验失败" }
        }
        return true
    }

    private fun unpack(file: File, dest: File, hash: MessageDigest? = null, restoring: Boolean = true): Int {
        var count = 0
        file.inputStream().buffered().use { stream ->
            val input = if (hash == null) stream else DigestInputStream(stream, hash)
            json.decodeToSequence(input, JsonObject.serializer(), DecodeSequenceMode.ARRAY_WRAPPED).forEach { record ->
                val chat = decode(record)
                // 旧设备可能还在执行目标。换机后先暂停，等用户确认再继续；保留花费、进度和未知字段。
                val normalized = if (restoring && chat.goal?.status == "active") {
                    val goal = JsonObject(record.getValue("goal").jsonObject + ("status" to JsonPrimitive("paused")))
                    JsonObject(record + ("goal" to goal) + ("work" to JsonPrimitive(true)))
                } else record
                val target = File(dest, Store.conversationName(chat.id))
                require(target.createNewFile()) { "备份中有重复或冲突的对话编号" }
                target.outputStream().use { out ->
                    json.encodeToStream(JsonObject.serializer(), normalized, out)
                    out.fd.sync()
                }
                count++
            }
        }
        return count
    }

    private fun decode(record: JsonObject): Conversation {
        val id = record["id"] as? JsonPrimitive
        require(id?.isString == true && id.content.isNotBlank()) { "备份中的对话缺少编号" }
        return json.decodeFromJsonElement(Conversation.serializer(), record)
    }

    private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
}
