package com.jack.ai.ui

import android.app.Application
import android.content.res.Configuration
import android.graphics.Color
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.jack.ai.data.ThemeMode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.io.File

@RunWith(RobolectricTestRunner::class)
class StudioRenderingTest {
    @Test fun draftUsesContainerWidthAndTransparentLocalAssetsWithoutDeviceAccess() {
        val web = WebView(ApplicationProvider.getApplicationContext<Application>())
        try {
            web.settings.useWideViewPort = true
            web.setBackgroundColor(Color.WHITE)
            web.configureMiniApp(installed = true)
            assertFalse(web.settings.useWideViewPort)
            assertEquals(Color.TRANSPARENT, shadowOf(web).backgroundColor)
            assertEquals(WebSettings.LOAD_NO_CACHE, web.settings.cacheMode)
            assertFalse(web.settings.allowFileAccess)
            assertFalse(web.settings.allowContentAccess)
            assertNull(shadowOf(web).getJavascriptInterface("KaviDevice"))
            assertEquals("image/svg+xml", miniAppMime(File("透明.SVG")))
            assertEquals("text/javascript", miniAppMime(File("scene.mjs")))
            assertEquals("application/wasm", miniAppMime(File("game.wasm")))
        } finally { web.destroy() }
    }

    @Test fun transparentBackdropFollowsKaviOverrideOrSystemNightBit() {
        val day = Configuration.UI_MODE_NIGHT_NO or Configuration.UI_MODE_TYPE_NORMAL
        val night = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL
        val light = studioBackdrop(ThemeMode.LIGHT, night)
        val dark = studioBackdrop(ThemeMode.DARK, day)
        assertNotEquals(light, dark)
        assertEquals(light, studioBackdrop(ThemeMode.SYSTEM, day))
        assertEquals(dark, studioBackdrop(ThemeMode.SYSTEM, night))
    }
}
