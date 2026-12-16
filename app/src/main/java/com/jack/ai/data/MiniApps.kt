package com.jack.ai.data

import android.content.Context
import com.jack.ai.data.games.GameFiles
import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream
import org.json.JSONObject

/** 独立副本的 UUID 永不复用。程序、存档、最近使用时间分开，随全量备份走。 */
object MiniApps {
    private const val WIND_MARKER = "wind-v1"
    private const val SHUANGLIU_MARKER = "shuangliu-life"

    fun root(c: Context) = File(c.filesDir, "miniapps")
    fun preview(c: Context, f: File) = f.parentFile?.parentFile?.parentFile == File(c.cacheDir, "miniapps")
    fun installed(c: Context, f: File) = f.parentFile?.parentFile?.parentFile == root(c) || preview(c, f)
    fun data(f: File) = File(f.parentFile, ".appdata/${f.name}.json")
    private fun manifest(f: File): JSONObject? {
        if (f.parentFile?.parentFile?.parentFile?.name != "miniapps") return null
        val file = File(AppStudio(f).source().parentFile, "manifest.json")
        return if (file.length() in 1..65536) runCatching { JSONObject(file.readText()) }.getOrNull() else null
    }
    fun title(f: File) = manifest(f)?.optString("name")?.take(50)?.takeIf { it.isNotBlank() } ?: f.nameWithoutExtension
    fun landscape(f: File) = manifest(f)?.optString("orientation") == "landscape"
    fun game(f: File) = manifest(f)?.optString("kind") == "game" || f.bufferedReader().use {
        val b = CharArray(4096)
        GameFiles.isGame(String(b, 0, it.read(b).coerceAtLeast(0)))
    }
    fun visible(c: Context, f: File): Boolean {
        val key = f.parentFile?.name ?: return false
        return !key.startsWith("p_") || Store(c).loadProjects().any { "p_" + it.id == key && !it.isolated }
    }
    fun recent(f: File) = File(f.parentFile, ".appdata/${f.name}.opened")
    fun list(c: Context): List<File> {
        val hidden = Store(c).loadProjects().filter { it.isolated }.map { "p_" + it.id }.toSet()
        val old = Workspace.root(c).listFiles().orEmpty().filter { it.isDirectory && it.name !in hidden }
            // 最后统一排序，先排除非网页附件，避免逐个目录对所有文件再排序。
            .flatMap { dir -> dir.listFiles().orEmpty().filter { f ->
                !f.name.startsWith(".") && f.extension.equals("html", true) && f.isFile && !com.jack.ai.data.design.DesignTemplates.isSource(f)
            } }
        return byRecent(savedEntries(c) + old)
    }

    private fun savedEntries(c: Context, marker: String? = null) =
        root(c).listFiles().orEmpty().mapNotNull { dir ->
            if (marker != null && !File(dir, marker).isFile) return@mapNotNull null
            val name = File(dir, "entry")
            if (name.length() !in 1..512) null else runCatching {
                val entry = name.readText()
                File(dir, "web/$entry").takeIf { entry == it.name && it.isFile && it.extension.equals("html", true) }
            }.getOrNull()
        }

    /** 先取一次时间；排序比较时不再反复访问文件系统。 */
    private fun byRecent(files: List<File>) = files.map { Triple(it, recent(it).lastModified(), it.lastModified()) }
        .sortedWith(compareByDescending<Triple<File, Long, Long>> { it.second }.thenByDescending { it.third })
        .map { it.first }

    private fun create(c: Context, block: (File) -> File): File = AppStudio.install {
        val dir = File(root(c), UUID.randomUUID().toString())
        val web = File(dir, "web")
        web.mkdirs()
        try {
            val f = block(web)
            require(f.isFile && f.parentFile == web && f.extension.equals("html", true)) { "入口必须是根目录的 HTML" }
            File(dir, "entry").writeText(f.name)
            f
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    fun copy(c: Context, source: File) = create(c) { web ->
        require(visible(c, source))
        val f = source.copyTo(File(web, source.name))
        File(web.parentFile, "copy").createNewFile()
        if (data(source).exists()) SafeFile.writeText(data(f), SafeFile.readText(data(source)))
        f
    }

    fun start(c: Context, title: String) = create(c) { web ->
        File(web, "manifest.json").writeText(JSONObject().put("name", title).put("entry", "index.html").toString())
        File(web, "style.css").writeText("body{font:16px system-ui;padding:20px}")
        File(web, "main.js").writeText("document.querySelector('h1').textContent='从工作室开始制作应用'")
        File(web, "index.html").apply {
            writeText("""<!doctype html><html lang="zh"><head><meta charset="utf-8"><link rel="stylesheet" href="style.css"><script defer src="main.js"></script></head><body><h1></h1></body></html>""")
        }
    }

    fun isWind(f: File) = File(f.parentFile!!.parentFile, WIND_MARKER).isFile

    internal fun isBundledGame(f: File) =
        isWind(f) || File(f.parentFile!!.parentFile, SHUANGLIU_MARKER).isFile

    /** 仅信任 APK 随附的首版。导入、检查、试用或改版后的代码没有模型权限。 */
    fun originalWind(f: File) = isWind(f) && AppStudio(f).current == 0L

    fun wind(c: Context): File = openBundledGame(c, "wind", WIND_MARKER)

    fun shuangliu(c: Context): File = openBundledGame(c, "shuangliu", SHUANGLIU_MARKER)

    @Synchronized private fun openBundledGame(c: Context, folder: String, marker: String): File {
        // 入口只认这个游戏的安装标记，不拿同名的导入副本或别的游戏替代。
        byRecent(savedEntries(c, marker)).firstOrNull()?.let { return it }
        return create(c) { web ->
            val assets = "games/$folder"
            for (name in c.assets.list(assets).orEmpty()) {
                c.assets.open("$assets/$name").use { src -> File(web, name).outputStream().use { src.copyTo(it) } }
            }
            File(web.parentFile, marker).createNewFile()
            File(web, "index.html")
        }
    }

    fun ledger(c: Context) = create(c) { web ->
        for (name in listOf("index.html", "ledger.js", "ledger.css", "manifest.json")) {
            c.assets.open("ledger/$name").use { src -> File(web, name).outputStream().use { src.copyTo(it) } }
        }
        File(web, "index.html")
    }

    fun importZip(c: Context, uri: android.net.Uri) = create(c) { web ->
        ZipInputStream(requireNotNull(c.contentResolver.openInputStream(uri))).use { zip ->
            var left = 128L * 1024 * 1024
            var count = 0
            val buf = ByteArray(32768)
            while (true) {
                val e = zip.nextEntry ?: break
                require(++count <= 2048 && Backup.included("miniapps/id/web/" + e.name.trimEnd('/')) && e.name.split('/').none { it.startsWith(".") }) { "包内文件太多或路径不合法" }
                if (e.isDirectory) continue
                val out = File(web, e.name).canonicalFile
                require(out.path.startsWith(web.canonicalPath + "/") && !out.exists())
                out.parentFile!!.mkdirs()
                out.outputStream().use { dst ->
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        left -= n
                        require(left >= 0) { "解压后不能超过 128 MB" }
                        dst.write(buf, 0, n)
                    }
                }
            }
        }
        val manifest = File(web, "manifest.json")
        require(manifest.length() in 1..65536) { "根目录需要 manifest.json" }
        val entry = JSONObject(manifest.readText()).optString("entry", "index.html")
        require(entry == Workspace.safeName(entry))
        File(web, entry)
    }
}

/** 必须先读再写。另一窗口提交后拒绝旧快照，不能靠最后退出者决定进度。 */
internal class AppSnapshot(private val file: File) {
    private var revision: String? = null
    private var closed = false

    fun close() = synchronized(lock) { closed = true; revision = null }
    fun unreadable() = synchronized(lock) { revision = null }
    fun read(transform: (String) -> String = { it }): String = synchronized(lock) {
        check(!closed)
        // 迁移失败不能把空白状态当成已读，随后自动保存会覆盖原进度。
        revision = null
        val raw = current()
        transform(raw).also { revision = raw }
    }
    fun write(json: String) = synchronized(lock) {
        require(json.length <= MAX_CHARS) { "存档过大" }
        checkNotNull(revision) { "存档未能读取，请先恢复原存档" }
        check(revision == current()) { "另一窗口已保存，请重新打开" }
        SafeFile.writeText(file, json)
        revision = json
    }
    private fun current() = if (file.exists()) SafeFile.readText(file) else ""
    companion object {
        const val MAX_CHARS = 8_000_000
        private val lock = Any()
    }
}
