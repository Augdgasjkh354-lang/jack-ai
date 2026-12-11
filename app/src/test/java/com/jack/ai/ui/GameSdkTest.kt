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

    @Test fun sdkOnlyLoadsInOptedInIndependentApps() {
        val file = MiniApps.wind(ctx)
        val marker = "window.KaviGame=Object.freeze("
        assertTrue(runtimePage(ctx, file, true, false).contains(marker))
        assertFalse(runtimePage(ctx, file, false, false).contains(marker))
        assertFalse(runtimePage(ctx, MiniApps.ledger(ctx), true, false).contains(marker))
    }

    @Test fun updateKeepsEntryAndSaveButNeverInheritsBuiltinModelAccess() {
        val file = MiniApps.wind(ctx)
        assertTrue(MiniApps.originalWind(file))
        val studio = AppStudio(file)
        val progress = MiniApps.data(file).apply { parentFile!!.mkdirs(); writeText("42") }
        studio.edit("trade.js", "console.log('test')")
        val (token, trial) = studio.preview(ctx)
        assertFalse(MiniApps.originalWind(trial))
        studio.result(token, true, "通过")
        studio.publish(token)
        assertEquals(file, MiniApps.wind(ctx))
        assertEquals("42", progress.readText())
        assertFalse(MiniApps.originalWind(file))
        studio.switch(0)
        assertTrue(MiniApps.originalWind(file))
    }
}
