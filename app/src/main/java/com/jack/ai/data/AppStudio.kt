package com.jack.ai.data

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/** 正式入口及数据位置固定，版本只切换代码。所有草稿操作和切换按序执行。 */
class AppStudio(val entry: File) {
    val home = entry.parentFile!!.parentFile!!
    private val pointer = File(home, "current")
    private val releases = File(home, "versions")
    private val saves = File(home, "savepoints")
    private val draft = File(home, "draft")
    private val report = File(home, "check.txt")
    private val stamp = File(home, "revision")
    private val passed = File(home, "passed")
    val chat = File(home, "developer")
    val current get() = pointer.takeIf { it.isFile }?.readText()?.toLongOrNull() ?: 0L
    val revision get() = stamp.takeIf { it.isFile }?.readText().orEmpty()
    val ready get() = draft.isDirectory && revision.isNotEmpty() && passed.takeIf { it.isFile }?.readText() == revision
    val log get() = report.takeIf { it.isFile }?.readText() ?: "尚未运行检查"
    fun source(version: Long = current) = if (version == 0L) entry else File(releases, "$version/${entry.name}")
    fun versions() = (releases.listFiles().orEmpty().mapNotNull { it.name.toLongOrNull() } + 0L)
        .filter { source(it).isFile }.sortedDescending()
    private fun code(root: File) = root.walkTopDown().onEnter { it == root || !it.name.startsWith(".") }
        .filter { it.isFile && !it.name.startsWith(".") }
    private fun copy(from: File, to: File) {
        for (f in code(from)) f.copyTo(File(to, f.relativeTo(from).path))
    }
    private fun invalidate() {
        SafeFile.writeText(stamp, UUID.randomUUID().toString())
        report.delete()
    }
    fun prepare() = synchronized(lock) {
        requireWritable()
        if (!draft.isDirectory) {
            check(source().isFile) { "正在使用的版本缺少入口，请恢复历史版本" }
            val temp = File(home, ".draft-${UUID.randomUUID()}")
            try {
                copy(source().parentFile!!, temp)
                invalidate()
                check(temp.renameTo(draft))
            } finally { temp.deleteRecursively() }
        }
    }
    /** 只查看版本和存档时，列出正式版文件即可，不必把素材复制到草稿。 */
    fun files(prepareDraft: Boolean = true) = synchronized(lock) {
        if (prepareDraft) prepare()
        val root = if (draft.isDirectory) draft else {
            check(source().isFile) { "正在使用的版本缺少入口，请恢复历史版本" }
            source().parentFile!!
        }
        code(root).map { it.relativeTo(root).path }.sorted().toList()
    }
    fun summary(): String = synchronized(lock) {
        val list = files()
        buildString {
            appendLine("共 ${list.size} 个文件")
            list.take(160).forEach { path ->
                val f = File(draft, path)
                appendLine("$path · ${f.length()} 字节")
            }
            val html = File(draft, entry.name).readText().take(32000)
            val links = Regex("""(?:src|href)=["']([^"']+)["']""").findAll(html).take(20).joinToString { it.groupValues[1].take(120) }
            if (links.isNotBlank()) appendLine("入口引用：$links")
        }
    }
    private fun resolve(path: String): File {
        require(path.split('/').all { it.isNotBlank() && !it.startsWith(".") } &&
            Backup.included("miniapps/id/versions/1/$path")) { "请用应用内的相对路径" }
        val file = File(draft, path).canonicalFile
        require(file.path.startsWith(draft.canonicalPath + "/"))
        require(file.extension.lowercase() in setOf("html","js","mjs","css","json","txt","md","svg","csv","xml","glsl")) { "只支持文本源码" }
        return file
    }
    fun read(path: String, start: Int = 0) = synchronized(lock) {
        prepare()
        val f = resolve(path)
        require(f.length() <= 4_000_000) { "请拆分过大的源码文件" }
        f.readText().drop(start.coerceAtLeast(0)).take(16000)
    }
    fun edit(path: String, text: String, old: String? = null) = synchronized(lock) {
        prepare()
        val f = resolve(path)
        require(f.length() <= 4_000_000)
        val output = if (old == null) text else {
            val src = f.readText()
            require(old.isNotEmpty() && src.indexOf(old) >= 0 && src.indexOf(old) == src.lastIndexOf(old)) { "原文须唯一匹配" }
            src.replaceFirst(old, text)
        }
        require(output.toByteArray().size <= 4_000_000) { "请拆分过大的源码文件" }
        invalidate()
        SafeFile.writeText(f, output)
    }
    fun preview(ctx: Context) = synchronized(lock) {
        prepare()
        val root = File(ctx.cacheDir, "miniapps/${UUID.randomUUID()}/web")
        try {
            copy(draft, root)
            revision to File(root, entry.name)
        } catch (e: Exception) { root.parentFile!!.deleteRecursively(); throw e }
    }
    fun result(token: String, ok: Boolean, message: String) = synchronized(lock) {
        requireWritable()
        check(revision == token && draft.exists()) { "检查期间草稿有变动，请重新检查" }
        SafeFile.writeText(passed, if (ok) token else "")
        SafeFile.writeText(report, message.take(4000))
    }
    fun discard() = synchronized(lock) {
        requireWritable()
        invalidate()
        check(draft.deleteRecursively())
    }
    // 只增加缺失字段，旧值与未知字段原样保留。下次正常保存才写回磁盘。
    fun migrate(json: String, version: Long = current): String {
        val manifest = File(source(version).parentFile, "manifest.json")
        if (!manifest.isFile || manifest.length() !in 1..65536) return json
        val defaults = JSONObject(manifest.readText()).optJSONObject("dataDefaults") ?: return json
        val state = if (json.isEmpty()) JSONObject() else JSONObject(json)
        for (key in defaults.keys()) if (!state.has(key)) state.put(key, defaults.get(key))
        return state.toString()
    }
    fun publish(token: String) = synchronized(lock) {
        requireWritable()
        check(home !in opened) { "请先关闭正在运行的正式应用" }
        check(ready && token == revision) { "草稿已改变，请重新检查和试用" }
        val id = maxOf(System.currentTimeMillis(), versions().first() + 1)
        val target = source(id).parentFile!!
        require(File(draft, entry.name).isFile) { "入口不存在" }
        val temp = File(releases, ".new-$id")
        try {
            copy(draft, temp)
            check(temp.renameTo(target))
            try { switch(id) } catch (e: Exception) {
                if (current != id) target.deleteRecursively()
                throw e
            }
        } finally { temp.deleteRecursively() }
    }
    fun switch(id: Long) = synchronized(lock) {
        requireWritable()
        require(id in versions() && source(id).isFile)
        check(home !in opened) { "请先关闭正在运行的正式应用" }
        val data = MiniApps.data(entry)
        val raw = if (data.isFile) data.readText() else ""
        require(migrate(raw, id).length <= AppSnapshot.MAX_CHARS) { "升级后的存档过大，请先精简数据" }
        keep(raw)
        val previous = current
        SafeFile.writeText(pointer, id.toString())
        try {
            discard()
        } catch (e: Exception) {
            SafeFile.writeText(pointer, previous.toString())
            throw e
        }
        prune()
    }

    /** 版本只切代码，找回进度是独立操作。副本放在应用目录，网页访问不到，整机备份会带走。 */
    internal data class SavePoint(val at: Long, val version: Long, val digest: String) {
        val name get() = "$at-$version-$digest.json"
    }

    internal fun savePoints(): List<SavePoint> = synchronized(lock) {
        saves.listFiles().orEmpty().mapNotNull { file ->
            val parts = file.nameWithoutExtension.split('-')
            if (parts.size != 3 || file.extension != "json" || !file.isFile) return@mapNotNull null
            SavePoint(parts[0].toLongOrNull() ?: return@mapNotNull null,
                parts[1].toLongOrNull() ?: return@mapNotNull null, parts[2])
        }.sortedByDescending { it.at }
    }

    private fun digest(raw: String) = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun keep(raw: String) {
        if (raw.isEmpty()) return
        val points = savePoints()
        val hash = digest(raw)
        if (points.firstOrNull()?.digest == hash) return
        val at = maxOf(System.currentTimeMillis(), (points.firstOrNull()?.at ?: 0L) + 1)
        SafeFile.writeText(File(saves, SavePoint(at, current, hash).name), raw)
    }

    // 写完新进度才清理，磁盘写满时仍能从原副本恢复。
    private fun prune() {
        savePoints().drop(3).forEach { File(saves, it.name).delete() }
    }

    internal fun keepSave() = synchronized(lock) {
        requireWritable()
        check(home !in opened) { "请先关闭正在运行的正式应用" }
        val file = MiniApps.data(entry)
        check(file.isFile && file.length() > 0) { "应用还没有写入存档" }
        keep(SafeFile.readText(file))
        prune()
    }

    internal fun restoreSave(point: SavePoint) = synchronized(lock) {
        requireWritable()
        check(home !in opened) { "请先关闭正在运行的正式应用" }
        check(point in savePoints()) { "这份存档已移除" }
        val saved = File(saves, point.name)
        check(saved.length() in 1..AppSnapshot.MAX_CHARS * 3L) { "存档大小异常" }
        val raw = SafeFile.readText(saved)
        check(raw.length <= AppSnapshot.MAX_CHARS && digest(raw) == point.digest) { "存档副本已损坏，当前进度没有改动" }
        // 副本本身完整，不代表当前程序能读它，先按实际打开时的规则试读。
        val migrated = try { migrate(raw) } catch (_: org.json.JSONException) {
            error("当前版本不能读取这份存档，请先恢复兼容的程序版本")
        }
        check(migrated.length <= AppSnapshot.MAX_CHARS) { "这份存档在当前版本中太大，现有进度没有改动" }
        val target = MiniApps.data(entry)
        if (target.isFile) keep(SafeFile.readText(target))
        SafeFile.writeText(target, raw)
        prune()
    }

    internal fun remove() = synchronized(lock) {
        requireWritable()
        check(home !in opened) { "请先关闭正在运行的正式应用" }
        home.deleteRecursively()
    }

    fun running(open: Boolean): Boolean = synchronized(lock) {
        if (open && archiving) return@synchronized false
        val n = (opened[home] ?: 0) + if (open) 1 else -1
        if (n <= 0) opened.remove(home) else opened[home] = n
        true
    }

    companion object {
        private val lock = Any()
        private val opened = mutableMapOf<File, Int>()

        private var archiving = false
        private var installing = 0

        private fun requireWritable() {
            check(!archiving) { "正在备份或恢复工作室应用，请稍后再试" }
        }

        internal fun <T> archive(block: () -> T): T {
            synchronized(lock) {
                requireWritable()
                check(opened.isEmpty() && installing == 0) { "请先关闭正在运行的应用，或等应用安装完再备份和恢复" }
                archiving = true
            }
            // 压缩、刷盘可能很久，界面打开应用时立即拿到清楚的拒绝，不在主线程等文件锁。
            try { return block() } finally { synchronized(lock) { archiving = false } }
        }

        internal fun <T> install(block: () -> T): T {
            synchronized(lock) { requireWritable(); installing++ }
            try { return block() } finally { synchronized(lock) { installing-- } }
        }

        fun bound(ctx: Context, conversation: String): AppStudio? {
            val home = MiniApps.root(ctx).listFiles().orEmpty().firstOrNull {
                File(it, "developer").takeIf(File::isFile)?.readText() == conversation
            } ?: return null
            val name = File(home, "entry").readText()
            val f = File(home, "web/$name")
            require(f.name == name && f.isFile)
            return AppStudio(f)
        }
    }
}
