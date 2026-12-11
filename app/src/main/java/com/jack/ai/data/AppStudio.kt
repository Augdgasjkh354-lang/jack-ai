package com.jack.ai.data

import android.content.Context
import java.io.File
import java.util.UUID
import org.json.JSONObject

/** 正式入口及数据位置固定，版本只切换代码。所有草稿操作和切换按序执行。 */
class AppStudio(val entry: File) {
    val home = entry.parentFile!!.parentFile!!
    private val pointer = File(home, "current")
    private val releases = File(home, "versions")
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
    fun versions() = (releases.listFiles().orEmpty().mapNotNull { it.name.toLongOrNull() } + 0L).sortedDescending()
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
        if (!draft.isDirectory) {
            val temp = File(home, ".draft-${UUID.randomUUID()}")
            try {
                copy(source().parentFile!!, temp)
                invalidate()
                check(temp.renameTo(draft))
            } finally { temp.deleteRecursively() }
        }
    }
    fun files() = synchronized(lock) {
        prepare()
        code(draft).map { it.relativeTo(draft).path }.sorted().toList()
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
        check(revision == token && draft.exists()) { "检查期间草稿有变动，请重新检查" }
        SafeFile.writeText(passed, if (ok) token else "")
        SafeFile.writeText(report, message.take(4000))
    }
    fun discard() = synchronized(lock) {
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
        require(id in versions() && source(id).isFile)
        check(home !in opened) { "请先关闭正在运行的正式应用" }
        val data = MiniApps.data(entry)
        migrate(if (data.exists()) data.readText() else "", id)
        SafeFile.writeText(pointer, id.toString())
        discard()
    }
    fun running(open: Boolean) = synchronized(lock) {
        val n = (opened[home] ?: 0) + if (open) 1 else -1
        if (n <= 0) opened.remove(home) else opened[home] = n
    }

    companion object {
        private val lock = Any()
        private val opened = mutableMapOf<File, Int>()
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
