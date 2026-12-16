package com.jack.ai.data

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** 应用的程序指针、版本、草稿、存档必须按同一代恢复。只声明独立安装的 UUID 目录。 */
internal object MiniAppArchive {
    const val INDEX = "kavi-backup-miniapps.json"
    const val MAX_INDEX = 16 * 1024 * 1024
    private const val HEADER = "!KAVI-MINIAPP-DIRECTORIES/1\n"
    private val format = MapSerializer(String.serializer(), ListSerializer(String.serializer()))

    private fun id(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

    private fun group(paths: Collection<String>) = paths.asSequence().mapNotNull { path ->
        val parts = path.split('/', limit = 3)
        if (parts.size == 3 && parts[0] == "miniapps" && id(parts[1])) parts[1] to parts[2] else null
    }.groupBy({ it.first }, { it.second })

    fun write(root: File, paths: Collection<String>): String? {
        val apps = group(paths).filterValues { "entry" in it }.toSortedMap()
        apps.forEach { (key, files) -> checkLayout(File(root, "miniapps/$key"), files.toSet()) }
        return if (apps.isEmpty()) null else HEADER + Json.encodeToString(format, apps.mapValues { it.value.sorted() })
    }

    data class Staged(val consumed: Set<String>, val entries: Map<String, Boolean>, val copied: Int)

    fun stage(archive: File, incoming: File, live: File, paths: Set<String>): Staged {
        val homes = group(paths)
        val index = File(archive, INDEX)
        val inventory = if (!index.isFile) emptyMap() else {
            val text = index.readText()
            require(text.startsWith(HEADER)) { "应用备份清单版本不支持" }
            Json.decodeFromString(format, text.removePrefix(HEADER)).also { manifest ->
                require(manifest.isNotEmpty() && manifest.keys.all(::id)) { "应用备份清单不合法" }
                require(manifest.keys == homes.filterValues { "entry" in it }.keys) { "应用备份清单缺少应用" }
                for ((key, files) in manifest) {
                    require(files.size == files.toSet().size && files.toSet() == homes[key]?.toSet()) { "应用备份缺少文件或包含意外文件" }
                }
            }
        }
        val consumed = linkedSetOf<String>()
        val entries = linkedMapOf<String, Boolean>()
        var copied = 0
        homes.forEach { (key, files) ->
            val path = "miniapps/$key"
            val original = File(live, path)
            // 没有入口的旧文件按原格式兼容；有同名应用时不能把残缺内容盖进正式版本。
            if ("entry" !in files) {
                require(!original.exists()) { "旧备份缺少应用入口，不能覆盖现有应用" }
                return@forEach
            }
            val home = File(archive, path)
            checkLayout(home, files.toSet())
            val destination = if (key !in inventory && original.exists()) {
                // 旧备份不证明目录完整：用新 ID 安装副本，不修改正在使用的应用、存档或快捷方式。
                val fresh = generateSequence { UUID.randomUUID().toString() }
                    .map { "miniapps/$it" }.first { it !in entries && !File(live, it).exists() }
                if (File(home, "developer").exists() && !File(home, "developer").delete())
                    throw IOException("无法解绑旧应用副本的开发对话")
                copied++
                fresh
            } else path
            val target = File(incoming, destination)
            target.parentFile?.mkdirs()
            if (!home.renameTo(target)) throw IOException("无法准备应用的完整版本")
            entries[destination] = true
            files.forEach { consumed += "$path/$it" }
        }
        consumed += INDEX
        return Staged(consumed, entries, copied)
    }

    private fun checkLayout(home: File, files: Set<String>) {
        val marker = File(home, "entry")
        require(marker.length() in 1..512) { "备份应用缺少合法入口" }
        val entry = marker.readText()
        require(entry == Workspace.safeName(entry) && entry.endsWith(".html", ignoreCase = true) && "web/$entry" in files) {
            "应用原版入口缺失，不能完整恢复"
        }
        if ("current" in files) {
            val pointer = File(home, "current")
            val version = pointer.takeIf { it.length() in 1..20 }?.readText()?.toLongOrNull()
            require(version != null && version >= 0 && (version == 0L || "versions/$version/$entry" in files)) {
                "应用当前版本不完整"
            }
        }
    }
}
