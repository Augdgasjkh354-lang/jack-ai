package com.jack.ai.data

import android.content.Context
import android.content.ContextWrapper
import org.junit.Assert.assertArrayEquals
import androidx.test.core.app.ApplicationProvider
import android.app.Application
import com.jack.ai.features.AppCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** 换签名要卸载重装，全靠备份：后来加的事实库、我的模板、网站备忘这些也要能带过去。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupRoundTripTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Test fun newerStoresSurviveExportAndImport() {
        val dir = ctx.filesDir
        Store(ctx).saveConversations(listOf(Conversation(title = "t")))
        val files = mapOf(
            "facts/facts.json" to "[]",
            "style_templates.json" to "[{\"name\":\"公司模板\"}]",
            "site_notes.json" to "[]",
            "recipients.json" to "[\"a@b.com\"]",
            "memories_versions/1.json" to "[]",
            // 以前手写清单漏掉的
            "workflows.json" to "[]",
            "skill_files/abc/ref/notes.md" to "资料",
            "readlater/1a.md" to "稍后读",
            "tables/成本.corrupt-2026.csv" to "成本",
            "fonts/.tmp-myfont.ttf" to "字体",
            "miniapps/a/web/样例.corrupt-2.html" to "网页",
            "skill_files/abc/资料.prev" to "技能",
        )
        // 不该带走的：沙箱、断点、向量、临时文件
        val skipped = listOf("sandbox/rootfs/bin/sh", "checkpoints/w1.json", "memory_vectors.bin", "projects.json.prev", "workspaces/c1/.cache/t.png",
            "tables/成本.csv.tmp", "workspaces/c1/.src/报告.json.tmp", "workspaces/c1/.tmp-报告.docx")
        skipped.forEach { File(dir, it).apply { parentFile?.mkdirs(); writeText("x") } }
        files.forEach { (n, t) -> File(dir, n).apply { parentFile?.mkdirs(); writeText(t) } }
        val out = ByteArrayOutputStream()
        Backup.export(ctx, out)
        val names = java.util.zip.ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { z -> generateSequence { z.nextEntry?.name }.toList() }
        skipped.forEach { assertTrue("不该备份 $it", it !in names) }
        files.keys.forEach { File(dir, it).delete() }
        Backup.import(ctx, ByteArrayInputStream(out.toByteArray()))
        files.forEach { (n, t) -> assertTrue(n, File(dir, n).exists()); assertEquals(n, t, File(dir, n).readText()) }
    }

    @Test fun projectFilesAndEmptyFoldersSurviveMovingToAnotherDevice() {
        val src = Workspace.dir(ctx, "p_probe")
        val destination = object : ContextWrapper(ctx) {
            override fun getFilesDir() = File(ctx.cacheDir, "second-device").apply { mkdirs() }
        }
        val d9 = (1..9).joinToString("/") { "d$it" }
        val names = listOf("$d9/notes.txt", "$d9/d10/notes.txt", "草稿.tmp", "合同.prev",
            "目录.tmp/资料.corrupt-2026", "src/.cache/data", ".src/合同.prev.json",
            (1..125).joinToString("/") { "d" } + "/边界")
        val bytes = names.mapIndexed { i, n -> n to byteArrayOf(i.toByte(), 0, -1) }.toMap()
        bytes.forEach { (name, value) -> File(src, name).apply { parentFile!!.mkdirs(); writeBytes(value) } }
        assertTrue(File(src, "空目录.prev").mkdirs())
        val zip = ByteArrayOutputStream().also { Backup.export(ctx, it) }.toByteArray()
        val entries = java.util.zip.ZipInputStream(zip.inputStream()).use { z -> generateSequence { z.nextEntry?.name }.toSet() }
        names.forEach { assertTrue(it, "workspaces/p_probe/$it" in entries) }
        assertTrue("workspaces/p_probe/空目录.prev/" in entries)
        assertTrue("kavi-backup-paths.json" in entries)
        val restored = Workspace.dir(destination, "p_probe")
        val conflict = File(restored, "空目录.prev").apply { parentFile!!.mkdirs(); writeText("保留原件") }
        assertThrows(IllegalArgumentException::class.java) { Backup.import(destination, zip.inputStream()) }
        assertEquals("保留原件", conflict.readText())
        assertTrue(conflict.delete())
        Backup.import(destination, zip.inputStream())
        assertFalse(File(destination.filesDir, "kavi-backup-paths.json").exists())
        bytes.forEach { (name, value) -> assertArrayEquals(name, value, File(restored, name).readBytes()) }
        val late = File(restored, "空目录.prev/后来写的")
        late.writeText("保留")
        Backup.restoreRollback(destination)
        assertEquals("保留", late.readText())
    }

    @Test fun unsupportedPathsAbortInsteadOfPartiallyBackingUpOrRestoring() {
        val dir = Workspace.dir(ctx, "p_probe")
        val deep = (1..126).joinToString("/") { "d" } + "/太深"
        val file = File(dir, deep).apply { parentFile!!.mkdirs(); writeText("必须保留") }
        assertThrows(IllegalArgumentException::class.java) { Backup.export(ctx, ByteArrayOutputStream()) }
        assertEquals("必须保留", file.readText())
        val before = File(dir, "原件").apply { writeText("保留") }
        for (bad in listOf("workspaces/p_probe/$deep", "workspaces/p_probe/错误" + "字".repeat(84),
                "workspaces/p_probe/../文件", "kavi-backup-paths.json", ".kavi-restore-active/文件")) {
            val zip = ByteArrayOutputStream().also { out ->
                java.util.zip.ZipOutputStream(out).use { z ->
                    for ((path, text) in mapOf("projects.json" to "[]", "workspaces/p_probe/原件" to "新", bad to "未知")) {
                        z.putNextEntry(java.util.zip.ZipEntry(path)); z.write(text.toByteArray()); z.closeEntry()
                    }
                }
            }.toByteArray()
            assertThrows(Exception::class.java) { Backup.import(ctx, zip.inputStream()) }
            assertEquals("保留", before.readText())
        }
    }

    @Test fun truncatedOrWrongSchemaBackupNeverReplacesOriginalFiles() {
        val original = Project(name = "原项目")
        val store = Store(ctx)
        store.saveProjects(listOf(original))
        fun zip(projects: String): ByteArray = ByteArrayOutputStream().also { b ->
            java.util.zip.ZipOutputStream(b).use {
                it.putNextEntry(java.util.zip.ZipEntry("projects.json"))
                it.write(projects.toByteArray())
                it.closeEntry()
            }
        }.toByteArray()
        val complete = zip("[]")
        val crcBroken = ByteArrayOutputStream().also { b ->
            java.util.zip.ZipOutputStream(b).use { z ->
                val bytes = "[]".toByteArray()
                z.putNextEntry(java.util.zip.ZipEntry("projects.json").apply {
                    method = java.util.zip.ZipEntry.STORED
                    size = bytes.size.toLong()
                    crc = java.util.zip.CRC32().apply { update(bytes) }.value
                })
                z.write(bytes)
                z.closeEntry()
            }
        }.toByteArray().also { bytes ->
            val position = bytes.indices.first { bytes[it] == '['.code.toByte() && bytes.getOrNull(it + 1) == ']'.code.toByte() }
            bytes[position] = '{'.code.toByte()
            bytes[position + 1] = '}'.code.toByte()
        }
        for (broken in listOf(complete.copyOf(complete.size - 22), zip("{}"), crcBroken)) {
            assertThrows(Exception::class.java) { Backup.import(ctx, broken.inputStream()) }
            assertEquals(listOf(original), store.loadProjects())
        }
    }

    @Test fun restorePausesAutomationsAndKeepsCredentialsBoundToOriginalEndpoint() {
        val store = Store(ctx)
        val before = store.loadSettings().copy(appLock = true, providers =
            listOf(Provider(id = "p", name = "之前", baseUrl = "https://model.invalid", apiKey = "test-key")))
        store.saveSettings(before)
        val prefs = """{
            "appLock":{"t":"b","v":false},
            "themeMode":{"t":"s","v":"DARK"},
            "providers":{"t":"s","v":"[{\"id\":\"p\",\"name\":\"其他\",\"baseUrl\":\"https://other.invalid\",\"apiKey\":\"backup-key\"}]"}
        }"""
        val routines = """[{"id":"r","title":"定时","hour":8,"minute":0,"lastRunAt":42,"matched":"已发现结果"}]"""
        val zip = ByteArrayOutputStream().also { b ->
            java.util.zip.ZipOutputStream(b).use { z ->
                mapOf("prefs.json" to prefs, "routines.json" to routines).forEach { (path, body) ->
                    z.putNextEntry(java.util.zip.ZipEntry(path)); z.write(body.toByteArray()); z.closeEntry()
                }
            }
        }.toByteArray()
        Backup.import(ctx, zip.inputStream())
        assertTrue(store.loadSettings().appLock)
        assertEquals(ThemeMode.DARK, store.loadSettings().themeMode)
        assertEquals("", store.loadSettings().providers.single().apiKey)
        val routine = store.loadRoutines().single()
        assertFalse(routine.enabled)
        assertEquals(42L, routine.lastRunAt)
        assertEquals("已发现结果", routine.matched)
        assertTrue(routine.restoreEpoch.isNotEmpty())
        Backup.import(ctx, zip.inputStream())
        assertFalse(store.loadRoutines().single().restoreEpoch == routine.restoreEpoch)
    }

    @Test fun failedFlushRemainsDirtyForNextBackupAttempt() {
        val store = Store(ctx)
        val scope = CoroutineScope(Job().apply { cancel() })
        val core = AppCore(ctx as Application, store, scope)
        val local = Conversation(id = "pending-save", title = "内存里还没有保存",
            messages = listOf(ChatMessage(role = "user", content = "草稿已发送")))
        core.state.value = core.state.value.copy(conversations = listOf(local))
        // 不启动延迟协程，但保留 persist 标出的待保存状态。
        core.persist()
        val obstructed = File(ctx.filesDir, "conversations/pending-save.json.tmp")
        obstructed.mkdirs()
        File(obstructed, "not-empty").writeText("simulate unavailable temporary file")
        assertThrows(java.io.IOException::class.java) { core.flushConversations() }
        assertTrue(store.loadConversations().none { it.id == local.id })
        obstructed.deleteRecursively()
        core.flushConversations()
        assertEquals(local, store.loadConversation(local.id))
    }
    @Test fun alarmGenerationsHaveDistinctAndroidIntentIdentity() {
        val old = android.content.Intent("com.jack.ai.ROUTINE")
            .setData(restoreAlarmIdentity("routine", "r", "")).putExtra("restoreEpoch", "")
        val new = android.content.Intent("com.jack.ai.ROUTINE")
            .setData(restoreAlarmIdentity("routine", "r", "new")).putExtra("restoreEpoch", "new")
        assertFalse(old.filterEquals(new))
        val next = android.content.Intent(new).setData(restoreAlarmIdentity("routine", "r", "another"))
        assertFalse(new.filterEquals(next))
    }
}
