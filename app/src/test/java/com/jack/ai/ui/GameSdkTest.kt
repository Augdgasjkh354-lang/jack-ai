package com.jack.ai.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jack.ai.data.AppStudio
import com.jack.ai.data.MiniApps
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GameSdkTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()

    private fun optedIn() = MiniApps.start(ctx, "SDK fixture").apply {
        writeText("""<!doctype html><html><head><meta name="kavi-sdk" content="1"></head><body></body></html>""")
    }

    @Test fun sdkOnlyLoadsInOptedInIndependentApps() {
        val file = optedIn()
        val marker = "window.KaviGame=Object.freeze("
        assertTrue(runtimePage(ctx, file, true, false).contains(marker))
        assertFalse(runtimePage(ctx, file, false, false).contains(marker))
        assertFalse(runtimePage(ctx, MiniApps.ledger(ctx), true, false).contains(marker))
    }

    @Test fun updateKeepsEntryAndSave() {
        val file = optedIn()
        val studio = AppStudio(file)
        val progress = MiniApps.data(file).apply { parentFile!!.mkdirs(); writeText("42") }
        studio.edit("main.js", "console.log('test')")
        val (token, trial) = studio.preview(ctx)
        assertTrue(trial.isFile)
        studio.result(token, true, "通过")
        studio.publish(token)
        assertTrue(file in MiniApps.list(ctx))
        assertEquals("42", progress.readText())
        assertTrue(runtimePage(ctx, file, true, false).contains("window.KaviGame=Object.freeze("))
    }
}
