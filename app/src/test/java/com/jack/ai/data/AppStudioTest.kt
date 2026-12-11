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
    }
}
