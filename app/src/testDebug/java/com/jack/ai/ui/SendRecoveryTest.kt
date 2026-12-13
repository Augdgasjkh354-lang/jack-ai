package com.jack.ai.ui

import android.app.Application
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.input.ImeAction
import com.jack.ai.ChatViewModel
import com.jack.ai.data.Quota
import com.jack.ai.data.Store
import com.jack.ai.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SendRecoveryTest {
    @get:Rule val rule = createComposeRule()

    @Test fun blockedSendKeepsDraftAndUsageActionAfterConsumingNotice() {
        val app = RuntimeEnvironment.getApplication() as Application
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        val store = Store(app)
        store.saveSettings(store.loadSettings().copy(quotaFiveHours = 1L, bizStarts = false, tourAsked = true))
        Quota.add(app, 1L)
        val vm = ChatViewModel(app)
        val opened = mutableListOf<String>()
        rule.setContent {
            val state by vm.state.collectAsState()
            JackTheme(ThemeMode.LIGHT, richFx = false) {
                ChatScreen(vm, state, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, onOpenSettingsPage = { opened += it })
            }
        }
        rule.onNode(hasSetTextAction() and hasImeAction(ImeAction.Default)).performTextInput("保留草稿")
        rule.onNodeWithContentDescription("发送").performClick()
        rule.mainClock.advanceTimeBy(1000)
        rule.runOnIdle {
            assertEquals(null, vm.state.value.toastGo)
            assertTrue(vm.state.value.conversations.isEmpty())
            assertTrue(opened.isEmpty())
        }
        rule.onNodeWithText("保留草稿").assertIsDisplayed()
        rule.onNodeWithText("去看看").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(listOf("USAGE"), opened) }
    }
}
