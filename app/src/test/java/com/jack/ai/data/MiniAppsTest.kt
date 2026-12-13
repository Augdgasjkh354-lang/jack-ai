package com.jack.ai.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jack.ai.ui.AppRecords
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class MiniAppsTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()

    @Test fun staleWindowCannotOverwriteNewSave() {
        val file = File(ctx.filesDir, "进度.json")
        val old = AppSnapshot(file)
        val current = AppSnapshot(file)
        old.read()
        current.read()
        current.write("42")
        assertTrue(runCatching { old.write("1") }.isFailure)
        assertEquals("42", old.read())
    }

    @Test fun failedMigrationAndClosedWindowsCannotAutosaveEmptyState() {
        val file = File(ctx.filesDir, "存档.json").apply { writeText("[1,2]") }
        val snapshot = AppSnapshot(file)
        snapshot.read()
        assertTrue(runCatching { snapshot.read { JSONObject(it).toString() } }.isFailure)
        assertTrue(runCatching { snapshot.write("{}") }.isFailure)
        assertEquals("[1,2]", snapshot.read())
        snapshot.close()
        assertTrue(runCatching { snapshot.write("{}") }.isFailure)
        assertEquals("[1,2]", file.readText())
    }

    @Test fun copySurvivesChatRemovalWithProgressAndPin() {
        val dir = Workspace.dir(ctx, "example").apply { mkdirs() }
        val original = File(dir, "游戏.html").apply { writeText("<head></head>") }
        SafeFile.writeText(MiniApps.data(original), "123")
        val copy = MiniApps.copy(ctx, original)
        val rel = PinnedPages.rel(ctx, copy)
        dir.deleteRecursively()
        assertEquals(copy, PinnedPages.file(ctx, rel))
        assertEquals("123", MiniApps.data(copy).readText())
        assertTrue(copy in MiniApps.list(ctx))
    }

    @Test fun windFindsTheMostRecentInstalledCopyWithoutUsingChatGames() {
        val wind = MiniApps.wind(ctx)
        val second = MiniApps.start(ctx, "另一份")
        File(second.parentFile!!.parentFile, "wind-v1").createNewFile()
        val chat = File(Workspace.dir(ctx, "other").apply { mkdirs() }, "index.html").apply { writeText("game") }
        listOf(wind, second, chat).forEachIndexed { i, file ->
            MiniApps.recent(file).apply { parentFile!!.mkdirs(); createNewFile(); setLastModified((i + 1) * 10000L) }
        }
        assertEquals(listOf(chat, second, wind), MiniApps.list(ctx).filter { it in listOf(chat, second, wind) })
        assertEquals(second, MiniApps.wind(ctx))
    }

    @Test fun recordsArePagedAndPersistAfterClose() {
        val ledger = MiniApps.ledger(ctx)
        val dir = ledger.parentFile!!.parentFile!!
        val file = File(dir, "records.db")
        val db = AppRecords(file)
        repeat(31) { db.request("add", 0, "记录", 100) }
        db.close()
        val backup = java.io.ByteArrayOutputStream()
        Backup.export(ctx, backup)
        dir.deleteRecursively()
        Backup.import(ctx, backup.toByteArray().inputStream())
        assertTrue(ledger in MiniApps.list(ctx))
        assertTrue(File(ledger.parentFile, "ledger.js").isFile)
        val opened = AppRecords(file)
        val result = JSONObject(opened.request("list", 30, "", 0))
        assertEquals(3100L, result.getLong("total"))
        assertEquals(1, result.getJSONArray("rows").length())
        opened.close()
    }
}
