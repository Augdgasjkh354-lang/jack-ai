package com.jack.ai.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class AppStudioTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private val studio = AppStudio(MiniApps.start(ctx, "测试"))

    @Test fun previewAndRollbackPreserveLiveData() {
        val data = MiniApps.data(studio.entry)
        SafeFile.writeText(data, """{"score":42}""")
        studio.edit("main.js", "new()")
        studio.edit("manifest.json", """{"entry":"index.html","dataDefaults":{"score":0,"level":1}}""")
        val (token, preview) = studio.preview(ctx)
        assertFalse(MiniApps.data(preview).exists())
        assertTrue(MiniApps.preview(ctx, preview))
        assertNotEquals("new()", File(studio.entry.parentFile, "main.js").readText())
        studio.result(token, true, "通过")
        studio.publish(token)
        assertEquals("new()", File(studio.source().parentFile, "main.js").readText())
        val state = JSONObject(studio.migrate(data.readText()))
        assertEquals(42, state.getInt("score"))
        assertEquals(1, state.getInt("level"))
        SafeFile.writeText(data, """{"score":99,"level":2}""")
        studio.switch(0)
        assertEquals(studio.entry, studio.source())
        assertEquals(99, JSONObject(data.readText()).getInt("score"))
        val first = studio.savePoints().last()
        studio.restoreSave(first)
        assertEquals(42, JSONObject(data.readText()).getInt("score"))
        assertEquals(0L, studio.current)
        studio.restoreSave(studio.savePoints().first())
        assertEquals(99, JSONObject(data.readText()).getInt("score"))
    }

    @Test fun bothGameSlotsSurviveBackupAndCannotBeReplacedFromAnotherAppOrWhileRunning() {
        assertTrue("index.html" in studio.files(prepareDraft = false))
        assertFalse(File(studio.home, "draft").exists())
        val data = MiniApps.data(studio.entry)
        val original = """{"kaviSlots":{"1":{"state":{"score":18}},"2":{"state":{"score":40}}},"settings":true}"""
        SafeFile.writeText(data, original)
        studio.keepSave()
        studio.keepSave()
        val saved = studio.savePoints().single()
        val other = AppStudio(MiniApps.start(ctx, "另一个游戏"))
        assertTrue(runCatching { other.restoreSave(saved) }.isFailure)
        SafeFile.writeText(data, """{"kaviSlots":{}}""")
        val backup = java.io.ByteArrayOutputStream()
        Backup.export(ctx, backup)
        assertTrue(studio.remove())
        Backup.import(ctx, backup.toByteArray().inputStream())
        studio.running(true)
        try {
            assertTrue(runCatching { studio.restoreSave(saved) }.isFailure)
            assertTrue(runCatching { studio.remove() }.isFailure)
        } finally { studio.running(false) }
        studio.restoreSave(saved)
        assertEquals(original, data.readText())
        repeat(4) { SafeFile.writeText(data, it.toString()); studio.keepSave() }
        assertEquals(3, studio.savePoints().size)
        val newest = studio.savePoints().first()
        File(studio.home, "savepoints/${newest.name}").writeText("123")
        assertTrue(runCatching { studio.restoreSave(newest) }.isFailure)
        assertEquals("3", data.readText())
    }

    @Test fun staleChecksAndCrossDirectoryWritesAreRejected() {
        studio.edit("lib/test.js", "x")
        val token = studio.revision
        studio.result(token, true, "通过")
        studio.edit("lib/test.js", "y", "x")
        assertFalse(studio.ready)
        assertTrue(runCatching { studio.result(token, true, "旧结果") }.isFailure)
        assertTrue(runCatching { studio.publish(token) }.isFailure)
        assertTrue(runCatching { studio.edit("../web/index.html", "x") }.isFailure)
        assertTrue(runCatching { studio.edit(".appdata/save.json", "x") }.isFailure)
        assertEquals(0L, studio.current)
    }

    @Test fun incompatibleMigrationDoesNotReplaceCurrentProgram() {
        SafeFile.writeText(MiniApps.data(studio.entry), "[1,2]")
        studio.edit("manifest.json", """{"dataDefaults":{"level":1}}""")
        val token = studio.revision
        studio.result(token, true, "通过")
        assertTrue(runCatching { studio.publish(token) }.isFailure)
        assertEquals(listOf(0L), studio.versions())
        assertEquals("[1,2]", MiniApps.data(studio.entry).readText())
        studio.keepSave()
        val old = studio.savePoints().single()
        SafeFile.writeText(MiniApps.data(studio.entry), """{"level":3}""")
        studio.publish(token)
        assertTrue(runCatching { studio.restoreSave(old) }.isFailure)
        assertEquals("""{"level":3}""", MiniApps.data(studio.entry).readText())
        studio.switch(0)
        studio.restoreSave(old)
        assertEquals("[1,2]", MiniApps.data(studio.entry).readText())
    }
}
