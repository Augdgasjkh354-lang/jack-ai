package com.jack.ai.features

import android.app.Application
import android.net.Uri
import com.jack.ai.UiState
import com.jack.ai.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/** 导出单个对话，备份和恢复全部数据。 */
class BackupFeature(core: AppCore, private val knowledge: KnowledgeFeature) : Feature(core) {
    val exporting = MutableStateFlow(false)

    /** 把当前对话导出成文件，准备好后交给界面分享。 */
    fun exportChat(format: ChatExport.Format, image: ChatExport.ImageOptions = ChatExport.ImageOptions(), onReady: (File) -> Unit) {
        val conv = state.value.current?.takeIf { it.messages.isNotEmpty() } ?: return
        if (exporting.value) return
        exporting.value = true
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { ChatExport.export(app, conv, format, image) }
                onReady(file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // 长图太大时可能内存不够
                state.update { it.copy(toast = if (e is OutOfMemoryError) "对话太长，生成长图时内存不够，换成 PDF 试试" else "导出失败：${e.message}") }
            } finally {
                exporting.value = false
            }
        }
    }


    fun exportBackup(uri: Uri) {
        if (exporting.value || core.restoring.value) return
        exporting.value = true
        scope.launch {
            try {
                val msg = withContext(Dispatchers.IO) {
                    // 先在本机完整生成，归档失败时连目标流都不打开。
                    val backup = File.createTempFile("kavi-backup-", ".zip", app.cacheDir)
                    try {
                        withContext(ioSerial) {
                            core.flushConversations()
                            backup.outputStream().use { Backup.export(app, it) }
                        }
                        val expected = backup.inputStream().use(::digest)
                        app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                            backup.inputStream().use { it.copyTo(out) }
                        } ?: throw IOException("没法写入这个位置")
                        val verified = runCatching {
                            app.contentResolver.openInputStream(uri)?.use(::digest)?.contentEquals(expected) == true
                        }.getOrDefault(false)
                        if (verified) "备份已写入并通过读回校验"
                        else "备份已写入，但无法读回确认完整性，请保留你原有的备份"
                    } finally {
                        backup.delete()
                    }
                }
                state.update { it.copy(toast = msg) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.update { it.copy(toast = "备份失败：${e.message}") }
            } finally {
                exporting.value = false
            }
        }
    }

    private fun digest(input: InputStream): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return md.digest()
            md.update(buffer, 0, n)
        }
    }

    fun importBackup(uri: Uri) {
        if (exporting.value) {
            core.toast("请等备份导出结束，再恢复备份")
            return
        }
        scope.launch {
            val msg = try {
                core.withRestore {
                    val input = app.contentResolver.openInputStream(uri) ?: throw IOException("打不开这个文件")
                    val result = try {
                        Backup.import(app, input)
                    } catch (e: Exception) {
                        if (e is RestoreJournal.OutcomeUncertain || Backup.recoveryPending(app)) core.requireRestartAfterRestore()
                        throw e
                    } finally {
                        // 文档已完整读入；只读流关闭失败不能掩盖已提交的恢复。
                        runCatching { input.close() }
                    }
                    try {
                        val settings = store.loadSettings()
                        state.value = UiState(
                            conversations = store.loadConversations(),
                            projects = store.loadProjects().sortedByDescending { it.updatedAt },
                            settings = settings,
                            memories = store.loadMemories(),
                            dreams = store.loadDreams(),
                            routines = store.loadRoutines(),
                            library = store.loadLibrary(),
                            cards = store.loadCards(),
                        )
                        knowledge.resetIndex()
                        com.jack.ai.data.workflow.Workflows.reloadAfterRestore(app)
                        val copies = if (result.appCopies > 0) "；${result.appCopies} 个旧备份应用已恢复为独立副本" else ""
                        (if (result.settingsSaved) "已恢复备份；导入的自动任务已暂停，请检查后手动开启"
                        else "数据已恢复，但本机设置没能保存；导入的自动任务保持暂停") + copies
                    } catch (_: Exception) {
                        core.requireRestartAfterRestore()
                        "数据已写入，但未能重新载入；请先退出 Kavi 并重新打开"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "恢复失败：${e.message}"
            }
            // 图标刷新不参与文件提交。
            if (msg.startsWith("已恢复") || msg.startsWith("数据已恢复")) {
                val settings = state.value.settings
                runCatching { com.jack.ai.api.Net.apply(settings) }
                runCatching { com.jack.ai.a11y.KaviAccessibility.apply(settings) }
                runCatching { com.jack.ai.ui.AppIcon.ensure(app, settings.appIcon) }
            }
            state.update { it.copy(toast = msg) }
        }
    }
}
