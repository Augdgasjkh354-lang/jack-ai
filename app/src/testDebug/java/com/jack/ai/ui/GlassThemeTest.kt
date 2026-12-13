package com.jack.ai.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.jack.ai.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h640dp")
class GlassThemeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun primaryButtonsKeepEveryAccentAndReadableInk() {
        var mode by mutableStateOf(ThemeMode.LIGHT)
        var accent by mutableStateOf(ACCENTS.first())
        var fill = Color.Transparent
        var ink = Color.Transparent
        rule.setContent {
            JackTheme(mode, accent.id) {
                fill = MaterialTheme.colorScheme.primary
                ink = MaterialTheme.colorScheme.onPrimary
            }
        }
        for (m in listOf(ThemeMode.LIGHT, ThemeMode.DARK)) for (a in ACCENTS) {
            rule.runOnIdle { mode = m; accent = a }
            rule.runOnIdle {
                assertEquals(Color((if (m == ThemeMode.LIGHT) a.light else a.dark).first), fill)
                val x = fill.luminance() + 0.05f
                val y = ink.luminance() + 0.05f
                assertTrue("${a.id} / $m", maxOf(x, y) / minOf(x, y) >= 4.5f)
            }
        }
    }

    @Test
    fun largeTextModeTabsExposeTheSelectionAndOnlySwitchOnce() {
        var selected by mutableStateOf(0)
        var changes = 0
        rule.setContent {
            JackTheme(ThemeMode.DARK, fontScale = 2f, richFx = false) {
                GlassTabs(listOf("Chat", "Work"), selected) { selected = it; changes++ }
            }
        }
        rule.onNodeWithText("Chat").assertIsSelected()
        rule.onNodeWithText("Work").assertIsNotSelected().performClick()
        rule.onNodeWithText("Work").assertIsSelected().performClick()
        rule.onNodeWithText("Chat").assertIsNotSelected()
        assertEquals(1, changes)
    }

    @Test
    fun ambientClockLimitsUpdatesAndStopsInPowerSave() {
        var saving by mutableStateOf(false)
        lateinit var clock: State<Float>
        rule.mainClock.autoAdvance = false
        rule.setContent {
            CompositionLocalProvider(LocalPowerSave provides saving) { clock = rememberFxClock(richFx()) }
        }
        rule.mainClock.advanceTimeBy(100)
        val samples = List(63) { rule.mainClock.advanceTimeByFrame(); clock.value }
        assertTrue(samples.distinct().size in 28..33)
        assertTrue(samples.last() - samples.first() in 0.92f..1.08f)
        saving = true
        rule.mainClock.advanceTimeBy(100)
        val stopped = clock.value
        rule.mainClock.advanceTimeBy(500)
        assertEquals(stopped, clock.value)
    }
}
