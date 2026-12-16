package com.jack.ai.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE

/** 恢复先准备、再提交。判定依据是同一文件系统里的持久记录，不靠进程内变量。调用方持存储锁。 */
internal class RestoreJournal(private val root: File) {
    companion object {
        const val NEXT = ".kavi-restore-next"
        const val ACTIVE = ".kavi-restore-active"
        const val DISCARD = ".kavi-restore-discard"
        const val LAST = "last-restore-rollback"
        private const val PLAN = ".plan.json"
        private const val COMMITTED = ".committed"
    }

    class OutcomeUncertain(cause: Exception) : IOException("恢复结果需要重新检查，请退出并重新打开 Kavi", cause)

    @Serializable
    private data class Entry(val path: String, val existed: Boolean, val put: Boolean)

    private val next = File(root, NEXT)
    private val active = File(root, ACTIVE)
    private val discard = File(root, DISCARD)
    private val last = File(root, LAST)

    /** 只有未发布的工作区可直接删除。 */
    fun prepare(): File {
        recover()
        if (active.exists()) throw IOException("上次恢复的副本尚未整理完成")
        erase(next)
        mkdir(discard)
        // 意外遇到磁盘耗尽时，回退不应还要分配这些目录。
        mkdir(File(next, "before"))
        mkdir(File(next, "discard"))
        return File(next, "incoming").also(::mkdir)
    }

    fun abandonStaging() = erase(next)

    /**
     * entries 的布尔值表示替换（暂存文件或目录存在）或删除。可同时交换整个对话目录与普通文件。
     * afterMove 仅用于断点测试；进程强杀不会走 catch，下次启动从日志处理。
     */
    fun commit(entries: Map<String, Boolean>, afterMove: (() -> Unit)? = null) {
        val paths = entries.keys
        val plan = entries.map { (path, put) ->
            checkPath(path)
            val parts = path.split('/')
            require((1 until parts.size).none { parts.take(it).joinToString("/") in paths }) { "备份的目录与文件冲突" }
            val target = File(root, path)
            val incoming = File(File(next, "incoming"), path)
            if (put) {
                require(incoming.exists()) { "恢复暂存内容不完整" }
                require(!target.exists() || target.isDirectory == incoming.isDirectory) { "备份不能把文件和目录互换" }
            }
            Entry(path, target.exists(), put)
        }
        require(plan.isNotEmpty()) { "没有可恢复的数据" }
        seal(File(next, "incoming"))
        marker(File(next, PLAN), Json.encodeToString(kotlinx.serialization.builtins.ListSerializer(Entry.serializer()), plan))
        move(next, active)
        try {
            plan.forEachIndexed { i, entry ->
                val target = File(root, entry.path)
                if (entry.existed) {
                    move(target, File(active, "before/$i"))
                    afterMove?.invoke()
                }
                if (entry.put) {
                    move(File(active, "incoming/${entry.path}"), target)
                    afterMove?.invoke()
                }
            }
            marker(File(active, COMMITTED))
            afterMove?.invoke()
        } catch (failure: Exception) {
            // 提交标记存在则新数据已成为权威；发布旧副本失败可在下次启动补齐。
            val marked = File(active, COMMITTED).isFile
            var rolledBack = false
            try {
                recover()
                rolledBack = !recoveryPending()
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
            }
            if (marked || !rolledBack) throw OutcomeUncertain(failure)
            throw failure
        }
        // 归档上一次副本不影响已提交的数据，失败时保留 active 供下次整理。
        try { finish() } catch (_: IOException) { }
    }

    /** 进程中断后先还原原文件，确认提交的才保留新数据。重复运行安全。 */
    fun recover() {
        if (active.exists()) {
            if (File(active, COMMITTED).isFile) {
                try { finish() } catch (_: IOException) { }
            } else {
                readPlan(active).withIndex().toList().asReversed().forEach { (i, entry) ->
                    val target = File(root, entry.path)
                    val old = File(active, "before/$i")
                    if (old.exists() || !entry.existed) {
                        if (target.exists()) move(target, File(active, "discard/$i"))
                        if (old.exists()) move(old, target)
                    }
                }
                move(active, File(discard, "finished-${System.nanoTime()}"))
            }
        }
        // 至此有效状态已经完整；仅仅清理旧暂存失败不影响读写。
        runCatching { erase(discard) }
    }

    fun recoveryPending() = active.exists() && !File(active, COMMITTED).isFile

    fun hasCommittedPlan() = File(last, PLAN).isFile && File(last, COMMITTED).isFile

    /** 反悔本身也必须能中断恢复；复制旧文件进新事务，避免先毁掉目前唯一的反悔点。 */
    fun undo(): Int {
        val staging = prepare()
        try {
            if (!hasCommittedPlan()) return 0
            val plan = readPlan(last)
            val entries = linkedMapOf<String, Boolean>()
            plan.forEachIndexed { i, entry ->
                if (entry.existed) {
                    val old = File(last, "before/$i")
                    if (!old.exists()) throw IOException("恢复前副本不完整")
                    val into = File(staging, entry.path)
                    if (old.isDirectory) {
                        if (!old.copyRecursively(into)) throw IOException("无法准备恢复前副本")
                    } else old.copyTo(into)
                }
                // 导入新建的目录可能已经有了新内容（尤其是应用或存档）；反悔不能连带删除。
                if (!entry.existed && (entry.path.startsWith("workspaces/") || entry.path.startsWith("miniapps/"))) {
                    val current = File(root, entry.path)
                    if (current.isDirectory && current.list()?.isEmpty() != true) return@forEachIndexed
                }
                entries[entry.path] = entry.existed
            }
            if (entries.isNotEmpty()) commit(entries)
            return entries.size
        } finally {
            abandonStaging()
        }
    }

    private fun finish() {
        // 留下此前的副本直到提交点；删除后中断仍能凭 active 找回新一代旧数据。
        erase(last)
        move(active, last)
    }

    private fun readPlan(at: File): List<Entry> =
        Json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Entry.serializer()), File(at, PLAN).readText())
            .onEach { checkPath(it.path) }

    fun checkPath(path: String) {
        val parts = path.split('/')
        require(parts.none { it.isEmpty() || it == "." || it == ".." || '\\' in it }) { "无效的备份文件名" }
        require(parts.first() !in setOf(NEXT, ACTIVE, DISCARD, LAST)) { "无效的备份文件名" }
        var file = root
        for (part in parts) {
            file = File(file, part)
            require(!Files.isSymbolicLink(file.toPath())) { "恢复路径不能经过符号链接" }
        }
    }

    private fun marker(file: File, text: String = "") {
        val tmp = File(file.parentFile, ".tmp-${file.name}")
        FileOutputStream(tmp).use { out -> out.write(text.toByteArray()); out.fd.sync() }
        move(tmp, file)
    }

    private fun seal(dir: File) {
        dir.walkBottomUp().forEach { f ->
            if (f.isDirectory) syncDir(f)
            else FileChannel.open(f.toPath(), WRITE).use { it.force(true) }
        }
    }

    private fun move(from: File, to: File) {
        val sourceParent = checkNotNull(from.parentFile)
        val targetParent = checkNotNull(to.parentFile)
        mkdir(targetParent)
        Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
        syncDir(targetParent)
        if (sourceParent != targetParent) syncDir(sourceParent)
    }

    private fun mkdir(dir: File) {
        if (dir.isDirectory) return
        mkdir(checkNotNull(dir.parentFile))
        if (!dir.mkdir()) throw IOException("不能准备恢复目录")
        syncDir(checkNotNull(dir.parentFile))
    }

    private fun erase(file: File) {
        if (file.exists() && !file.deleteRecursively()) throw IOException("无法整理旧的恢复暂存文件")
    }

    private fun syncDir(dir: File) = FileChannel.open(dir.toPath(), READ).use { it.force(true) }
}
