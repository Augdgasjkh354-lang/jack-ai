package com.jack.ai.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.ViewModelProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.jack.ai.ChatViewModel
import com.jack.ai.UiState
import com.jack.ai.data.MiniApps
import com.jack.ai.data.ThemeMode
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w400dp-h860dp")
class GamesScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun retiredGamesAreNotOfferedEvenOnAnExistingInstallation() {
        val ctx = rule.activity
        runCatching { WorkManager.initialize(ctx.applicationContext, Configuration.Builder().build()) }
        for ((title, marker) in listOf("风屿商行" to "wind-v1", "双柳浮生" to "shuangliu-life")) {
            val f = MiniApps.start(ctx, title)
            File(f.parentFile!!.parentFile, marker).createNewFile()
            File(f.parentFile, "manifest.json").writeText("""{"name":"$title","kind":"game","entry":"index.html"}""")
        }
        val vm = ViewModelProvider(ctx)[ChatViewModel::class.java]
        rule.setContent {
            JackTheme(ThemeMode.LIGHT, richFx = false) { GamesScreen(vm, UiState(), {}, {}) }
        }
        rule.onNodeWithText("和 Kavi 一起玩").assertExists()
        rule.onNodeWithText("风屿商行").assertDoesNotExist()
        rule.onNodeWithText("双柳浮生").assertDoesNotExist()
    }
}
