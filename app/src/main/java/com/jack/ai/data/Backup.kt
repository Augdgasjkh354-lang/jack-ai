package com.jack.ai.data

import android.content.Context
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import com.jack.ai.data.workflow.Workflow
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.CRC32
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** 把聊天、项目、记忆、梦、用量、设置、图片和生成的文件打包成一个 zip，换手机时再导入。 */
object Backup {
    /**
     * 整个数据目录都备份，只排除下面这些（以前是手写清单，后来加的手机流程、技能资料、稍后读这些没人记得补，换手机就悄悄丢了）：
     * - 能重新生成或下载的：向量、下载的设计字体、Python 运行时、Linux 沙箱；
     * - 只在这台手机上有意义的：做到一半的断点、闪退记录、待发送的附件、上次恢复留的反悔副本；
     * - 工具包：代码和数据都不带（它的登记表连同 Key 不在备份里，带过去也用不了）；
     * - 对话：手机上一个对话一个文件，小备份保留 conversations.json；大型备份用分片，旧设备需升级后恢复。原始拆分文件和旧副本不直接打包。
     * Key、密码在 shared_prefs 和 noBackupFilesDir 里，不在这个目录，本来就不会进来。
     */
    private val SKIP_TOP = setOf(
        "sandbox", "chaquopy", "staging", "checkpoints", "crash_reports", "crash.txt", "last-restore-rollback",
        "library_vectors", "design-fonts", "packs", "pack_data", "pack_store", "test_pack",
        Store.CONV_DIR, "${Store.LEGACY_CONVS}.migrated", RestoreJournal.NEXT, RestoreJournal.ACTIVE, RestoreJournal.DISCARD,
    )
    private const val MAX_ENTRY = 200L * 1024 * 1024
    private const val RESERVE = 64L * 1024 * 1024
    private const val MAX_ENTRIES = 250_000
    private val folderRoots = setOf(
        "workspaces", "attachments", "facts", "miniapps", "skill_files",
        "memories_versions", "readlater", "workflow_runs", "project_files",
    )
    private val VECTORS = Regex(".*_vectors(-.*)?\\.bin")

    /** 这个相对路径（用 / 分隔）进不进备份。导出、导入用同一条规矩（纯函数，单测）。 */
    internal fun included(relative: String): Boolean {
        if (relative.isEmpty() || '\\' in relative) return false
        val parts = relative.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." } || parts.size > 12) return false
        val top = parts[0]
        if (top in SKIP_TOP) return false
        if (parts.size == 1 && (VECTORS.matches(top) || top.endsWith(".json.bak") || top.endsWith(".json.new"))) return false
        // 对话文件夹里的图片缩略图缓存
        if (top == "workspaces" && ".cache" in parts) return false
        val name = parts.last()
        // 写到一半的临时文件、存储层自己留的旧副本和坏文件
        return !(name.startsWith(".tmp-") || name.endsWith(".tmp") || name.endsWith(".prev") || ".corrupt-" in name)
    }

    fun export(ctx: Context, out: OutputStream) = Store(ctx).locked {
        val dir = ctx.filesDir
        val stream = object : ZipOutputStream(out.buffered()) {
            var count = 0
            override fun putNextEntry(e: ZipEntry) {
                require(++count <= MAX_ENTRIES) { "文件数超过备份恢复范围，备份没有写出" }
                super.putNextEntry(e)
            }
        }
        stream.use { zip ->
            fun put(name: String, bytes: ByteArray) {
                require(bytes.size <= MAX_ENTRY) { "备份设置超过单文件恢复上限" }
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            // 文件边读边写，大文件不整个进内存
            fun put(name: String, f: File) {
                val length = f.length()
                val modified = f.lastModified()
                require(length <= MAX_ENTRY) { "文件「$name」超过单文件恢复上限，备份没有写出" }
                zip.putNextEntry(ZipEntry(name))
                val copied = f.inputStream().use { transfer(it, MAX_ENTRY, "文件「$name」超过单文件恢复上限") { b, n -> zip.write(b, 0, n) } }
                require(copied == length && modified == f.lastModified() && f.length() == length) {
                    "文件「$name」在备份时变化，请等写入结束后再试"
                }
                zip.closeEntry()
            }
            val store = Store(ctx)
            put("prefs.json", store.exportPrefs().toByteArray())
            ConversationArchive.write(store, ctx.cacheDir, zip)
            dir.walkTopDown().onEnter { d ->
                d == dir || (!Files.isSymbolicLink(d.toPath()) && included(d.relativeTo(dir).invariantSeparatorsPath))
            }.filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                .forEach { f ->
                    val rel = f.relativeTo(dir).invariantSeparatorsPath
                    // 上面已经单独写过的两个
                    if (rel != Store.LEGACY_CONVS && rel != "prefs.json" && included(rel)) put(rel, f)
                }
        }
    }

    /** 应用启动时在加载数据与任务前调用；失败则不足以安全地打开部分恢复的数据。 */
    fun recover(ctx: Context) {
        val dir = ctx.filesDir
        if (listOf(RestoreJournal.ACTIVE, RestoreJournal.DISCARD, RestoreJournal.NEXT).any { File(dir, it).exists() })
            Store(ctx).locked {
                val journal = RestoreJournal(dir)
                journal.recover()
                // 上次可能在解压或校验时被杀，尚未发布的暂存不应一直占空间。
                runCatching { journal.abandonStaging() }
            }
    }

    fun recoveryPending(ctx: Context) = RestoreJournal(ctx.filesDir).recoveryPending()

    data class RestoreResult(val files: Int, val settingsSaved: Boolean)

    /** 先校验完整 ZIP（含目录和 CRC）并解析会话，才替换正在使用的数据。 */
    fun import(ctx: Context, input: InputStream): RestoreResult = Store(ctx).locked {
        val root = ctx.filesDir
        val journal = RestoreJournal(root)
        val incoming = journal.prepare()
        val working = checkNotNull(incoming.parentFile)
        val archive = File(working, "archive").apply { mkdir() }
        val packed = File(working, "archive.zip")
        val maxTotal = (root.usableSpace / 2 - RESERVE).coerceAtLeast(0)
        val store = Store(ctx)
        try {
            // 流式 ZipInputStream 会把某些缺失尾目录的包当成结束；ZipFile 必须先读到尾目录。
            packed.outputStream().use { out ->
                transfer(input, maxTotal + RESERVE, "手机剩余空间不够准备这个备份") { b, n -> out.write(b, 0, n) }
            }
            val paths = extract(packed, archive, maxTotal)
            if (!packed.delete()) throw IOException("无法清理压缩暂存文件")
            val applyPrefs = File(archive, "prefs.json").takeIf { it.isFile }?.readText()?.let(store::preparePrefsImport)
            val entries = linkedMapOf<String, Boolean>()
            val chats = ConversationArchive.stage(archive, File(incoming, Store.CONV_DIR))
            require(chats || paths.any { '/' !in it && it.endsWith(".json") }) { "这不是 Kavi 的备份文件" }
            for (name in paths) {
                if (name == "prefs.json" || ConversationArchive.isEntry(name)) continue
                val file = File(archive, name)
                if (name == "routines.json" || name == "workflows.json") pauseRestoredAutomations(file, name)
                val target = File(incoming, name)
                target.parentFile?.mkdirs()
                if (!file.renameTo(target)) throw IOException("无法准备恢复文件")
                entries[name] = true
                // AtomicFile 不能在首次读取时用本机残留的 .bak 覆盖已提交的新数据。
                if ('/' !in name && name.endsWith(".json"))
                    for (suffix in listOf(".bak", ".new", ".prev", ".tmp", ".prev.tmp")) {
                        val sibling = name + suffix
                        if (File(root, sibling).exists()) entries[sibling] = false
                    }
            }
            if (chats) {
                entries[Store.CONV_DIR] = true
                // 旧数组必须一起撤下，不能让启动迁移再次覆盖刚恢复的会话。
                for (suffix in listOf("", ".new", ".bak", ".prev", ".migrated", ".tmp", ".prev.tmp")) {
                    val name = Store.LEGACY_CONVS + suffix
                    if (File(root, name).exists()) entries[name] = false
                }
            }
            if (entries.isNotEmpty()) journal.commit(entries)
            store.invalidateConversations()
            // 设置不参与文件事务；不带走本机凭据、授权及安全开关。
            val settingsSaved = try { applyPrefs?.invoke(); true } catch (_: Exception) { false }
            RestoreResult(paths.size, settingsSaved)
        } finally {
            journal.abandonStaging()
        }
    }

    private fun extract(packed: File, archive: File, maxTotal: Long): Set<String> {
        var size = 0L
        val paths = linkedSetOf<String>()
        ZipFile(packed).use { zip ->
            require(zip.size() <= MAX_ENTRIES) { "备份的文件数太多" }
            val all = zip.entries()
            while (all.hasMoreElements()) {
                val entry = all.nextElement()
                val name = entry.name
                if (entry.isDirectory) continue
                require(name !in folderRoots) { "备份不能把数据目录变成单个文件" }
                require(!name.startsWith("${Store.CONV_DIR}/") || ConversationArchive.isEntry(name)) { "备份会话分片格式不受支持" }
                if (!(ConversationArchive.isEntry(name) || included(name))) continue
                require(paths.add(name)) { "备份里有重名文件" }
                require(entry.size in 0..MAX_ENTRY) { "备份里的「$name」超过单文件恢复上限" }
                require(entry.size <= maxTotal - size) { "手机剩余空间不够恢复这个备份" }
                val target = File(archive, name)
                target.parentFile?.mkdirs()
                val crc = CRC32()
                val actual = zip.getInputStream(entry).use { from ->
                    target.outputStream().use { to ->
                        transfer(from, entry.size, "备份文件长度不符") { b, n -> crc.update(b, 0, n); to.write(b, 0, n) }
                    }
                }
                require(actual == entry.size && crc.value == entry.crc) { "备份的文件不完整或校验失败" }
                size += actual
                if ('/' !in name && name.endsWith(".json") && !ConversationArchive.isEntry(name)) {
                    validateDataJson(name, target)
                }
            }
        }
        return paths
    }

    private fun validateDataJson(name: String, file: File) {
        val json = Json { ignoreUnknownKeys = true }
        val text = file.readText()
        when (name) {
            "prefs.json" -> require(json.parseToJsonElement(text) is JsonObject) { "备份的设置格式不对" }
            "projects.json" -> json.decodeFromString(ListSerializer(Project.serializer()), text)
            "memories.json" -> json.decodeFromString(ListSerializer(MemoryItem.serializer()), text)
            "dreams.json" -> json.decodeFromString(ListSerializer(DreamEntry.serializer()), text)
            "library.json" -> json.decodeFromString(ListSerializer(LibraryDoc.serializer()), text)
            "flashcards.json" -> json.decodeFromString(ListSerializer(Flashcard.serializer()), text)
            "remote_convs.json" -> json.decodeFromString(ListSerializer(Conversation.serializer()), text)
            else -> json.parseToJsonElement(text)
        }
    }

    private fun pauseRestoredAutomations(file: File, name: String) {
        val json = Json { ignoreUnknownKeys = true }
        val text = file.readText()
        // 先按当前业务格式验证，随后保留包括未来字段在内的其他内容。
        if (name == "routines.json") json.decodeFromString(ListSerializer(Routine.serializer()), text)
        else json.decodeFromString(ListSerializer(Workflow.serializer()), text)
        val parsed = json.parseToJsonElement(text) as JsonArray
        // 恢复前系统队列里可能已有同编号的任务；新的代号必须不同，旧票据不能跑新定义。
        val epoch = java.util.UUID.randomUUID().toString()
        val paused = JsonArray(parsed.map { row ->
            val values = (row as JsonObject).toMutableMap()
            values["enabled"] = JsonPrimitive(false)
            values["restoreEpoch"] = JsonPrimitive(epoch)
            // 导入不等于批准在本机自动执行外部操作，启用后仍须重新授权。
            if (name == "workflows.json") values["grants"] = JsonArray(emptyList())
            JsonObject(values)
        })
        file.writeText(paused.toString())
    }

    private inline fun transfer(input: InputStream, max: Long, error: String, write: (ByteArray, Int) -> Unit): Long {
        var size = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return size
            size += n
            require(size <= max) { error }
            write(buffer, n)
        }
    }

    /** 反悔支持新的事务副本；旧版本留下的副本仍可读。 */
    fun restoreRollback(ctx: Context): Int = Store(ctx).locked {
        val dir = ctx.filesDir
        val journal = RestoreJournal(dir)
        journal.recover()
        if (journal.hasCommittedPlan()) {
            val count = journal.undo()
            Store(ctx).invalidateConversations()
            return@locked count
        }
        val old = File(dir, RestoreJournal.LAST)
        if (!old.isDirectory) return@locked 0
        val staging = journal.prepare()
        try {
            val entries = linkedMapOf<String, Boolean>()
            for (file in old.walkTopDown().filter { it.isFile }) {
                val name = file.relativeTo(old).invariantSeparatorsPath
                if (!included(name) || name == "prefs.json" || ConversationArchive.isEntry(name)) continue
                file.copyTo(File(staging, name))
                entries[name] = true
            }
            if (ConversationArchive.stage(old, File(staging, Store.CONV_DIR))) {
                entries[Store.CONV_DIR] = true
                entries[Store.LEGACY_CONVS] = false
            }
            if (entries.isNotEmpty()) journal.commit(entries)
            Store(ctx).invalidateConversations()
            entries.size
        } finally {
            journal.abandonStaging()
        }
    }
}
