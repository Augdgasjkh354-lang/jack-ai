package com.jack.ai.data.background

import android.os.PowerManager
import org.junit.Assert.*
import org.junit.Test

class BackgroundPolicyTest {
    private val normal = BackgroundSignals(false, 75, false, false, null, true, false)
    private val prefs = BackgroundPrefs(autoResume = true)

    @Test fun wakeIsBoundedAndRequiresScreenOff() {
        val leases = BackgroundMode.entries.map { mode ->
            val config = prefs.copy(mode = mode)
            assertEquals(0L, BackgroundPolicy.decide(config, normal.copy(interactive = true)).wakeMillis)
            BackgroundPolicy.decide(config, normal).wakeMillis
        }
        assertTrue(leases.zipWithNext().all { (a, b) -> a in 1 until b && b <= 20 * 60_000L })
        assertFalse(BackgroundPolicy.decide(prefs.copy(screenOff = false), normal).mayResume)
        assertFalse(BackgroundPolicy.decide(BackgroundPrefs(), normal).mayResume)
    }

    @Test fun continuousStillBacksOffForPowerAndHeat() {
        val config = prefs.copy(mode = BackgroundMode.CONTINUOUS)
        val low = normal.copy(batteryPercent = config.lowBatteryPercent)
        val hot = normal.copy(charging = true, thermalStatus = PowerManager.THERMAL_STATUS_SEVERE)
        listOf(low, hot, normal.copy(powerSave = true)).forEach {
            val decision = BackgroundPolicy.decide(config, it)
            assertEquals(0L, decision.wakeMillis)
            assertFalse(decision.mayResume || decision.allowNetwork || decision.allowLocal)
            assertNotNull(decision.reason)
        }
        assertTrue(BackgroundPolicy.decide(config, low.copy(charging = true)).mayResume)
    }

    @Test fun noNetworkOrAmbiguousChargesDoNotBlockLocalWork() {
        val config = prefs.copy(allowMetered = false)
        listOf(normal.copy(connected = false), normal.copy(connected = null),
            normal.copy(metered = true), normal.copy(metered = null)).forEach {
            val decision = BackgroundPolicy.decide(config, it)
            assertFalse(decision.mayResume || decision.allowNetwork)
            assertTrue(decision.allowLocal && decision.wakeMillis > 0)
        }
        assertTrue(BackgroundPolicy.decide(config, normal).mayResume)
    }
}
