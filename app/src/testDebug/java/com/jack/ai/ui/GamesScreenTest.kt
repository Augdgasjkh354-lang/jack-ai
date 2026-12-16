package com.jack.ai.ui

import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import com.jack.ai.ChatViewModel
import com.jack.ai.UiState
import com.jack.ai.data.MiniApps
import com.jack.ai.data.ThemeMode
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp")
class GamesScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun opensBundledShuangliuAndKeepsOtherSavesSeparate() {
        val ctx = rule.activity
        val wind = MiniApps.wind(ctx)
        val first = MiniApps.start(ctx, "折柳簿")
        fun save(file: File, data: String) = AppBridge(file, {}, {}).let { bridge ->
            assertEquals("", bridge.load())
            assertTrue(bridge.save(data))
            bridge.close()
        }
        save(wind, """{"cargo":4}""")
        save(first, """{"game":"zheliubu"}""")
        val launch = AtomicReference<Intent>()
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
                ) {
                    launch.set(contract.createIntent(ctx, input))
                }
            }
        }
        // 测试 Activity 不跑生产启动流程，和其他界面测试一样，在建 ViewModel 前初始化调度。
        runCatching {
            androidx.work.WorkManager.initialize(ctx.applicationContext, androidx.work.Configuration.Builder().build())
        }
        val vm = ViewModelProvider(ctx)[ChatViewModel::class.java]
        rule.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                JackTheme(ThemeMode.LIGHT, richFx = false) { GamesScreen(vm, UiState(), {}, {}) }
            }
        }
        rule.onNodeWithText("风屿商行").assertExists()
        rule.onNodeWithText("双柳浮生").performClick()
        rule.waitUntil(5_000) { launch.get() != null }
        val intent = launch.get()
        assertEquals(MiniAppViewActivity::class.java.name, intent.component?.className)
        val entry = File(requireNotNull(intent.getStringExtra("path")))
        assertEquals("双柳浮生", MiniApps.title(entry))
        assertTrue(MiniApps.installed(ctx, entry) && MiniApps.game(entry) && MiniApps.isBundledGame(entry))
        assertFalse(MiniApps.originalWind(entry))
        assertNotEquals(wind.parentFile, entry.parentFile)
        assertNotEquals(first.parentFile, entry.parentFile)
        assertTrue(runtimePage(ctx, entry, true, false).contains("script src=\"view.js\""))
        val progress = """{"game":"shuangliu-life","v":1}"""
        save(entry, progress)
        assertEquals(entry, MiniApps.shuangliu(ctx))
        AppBridge(entry, {}, {}).let { assertEquals(progress, it.load()); it.close() }
        assertEquals("""{"cargo":4}""", MiniApps.data(wind).readText())
        assertEquals("""{"game":"zheliubu"}""", MiniApps.data(first).readText())
    }
}
