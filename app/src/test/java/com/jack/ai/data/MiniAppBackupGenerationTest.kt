package com.jack.ai.data

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MiniAppBackupGenerationTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun publish(studio: AppStudio, code: String) {
        studio.edit("main.js", code)
        studio.result(studio.revision, true, "合成检查")
        studio.publish(studio.revision)
    }

    @Test fun restoringAndUndoingReplaceOneAppGenerationWithoutMixingDraftAndSave() {
        val entry = MiniApps.start(app, "应用")
        val studio = AppStudio(entry)
        val original = File(entry.parentFile, "main.js").readText()
        studio.edit("main.js", "const draft = 1;")
        val save = MiniApps.data(entry)
        SafeFile.writeText(save, """{"level":1}""")
        val archive = ByteArrayOutputStream().also { Backup.export(app, it) }.toByteArray()

        publish(studio, "const release = 2;")
        val newer = studio.current
        assertTrue(newer > 0)
        SafeFile.writeText(save, """{"level":2}""")
        val unrelated = MiniApps.start(app, "备份后创建")

        assertEquals(0, Backup.import(app, archive.inputStream()).appCopies)
        assertEquals(0L, studio.current)
        assertEquals(original, File(studio.source().parentFile, "main.js").readText())
        assertEquals("const draft = 1;", studio.read("main.js"))
        assertEquals("""{"level":1}""", save.readText())
        assertTrue(unrelated.isFile)

        Backup.restoreRollback(app)
        assertEquals(newer, studio.current)
        assertEquals("const release = 2;", File(studio.source().parentFile, "main.js").readText())
        assertEquals("""{"level":2}""", save.readText())
        assertTrue(unrelated.isFile)
    }

    @Test fun legacyBackupDoesNotOverlayTheExistingAppWithTheSameId() {
        val entry = MiniApps.start(app, "设备应用")
        val studio = AppStudio(entry)
        publish(studio, "const current = 3;")
        val current = studio.current
        val path = "miniapps/${studio.home.name}"
        val archive = ByteArrayOutputStream().also { buffer ->
            ZipOutputStream(buffer).use { zip ->
                listOf("conversations.json" to "[]", "$path/entry" to "index.html",
                    "$path/web/index.html" to "旧包", "$path/developer" to "旧绑定").forEach { (name, content) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()

        assertEquals(1, Backup.import(app, archive.inputStream()).appCopies)
        assertEquals(current, studio.current)
        assertEquals("const current = 3;", File(studio.source().parentFile, "main.js").readText())
        val restored = MiniApps.list(app).single { it != entry }
        assertEquals("旧包", restored.readText())
        assertFalse(File(AppStudio(restored).home, "developer").exists())
        // 反悔不应清掉副本里恢复后新写入的进度。
        SafeFile.writeText(MiniApps.data(restored), """{"played":true}""")
        Backup.restoreRollback(app)
        assertEquals("""{"played":true}""", MiniApps.data(restored).readText())
    }
}
