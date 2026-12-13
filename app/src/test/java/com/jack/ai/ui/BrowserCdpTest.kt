package com.jack.ai.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserCdpTest {
    @Test fun screenshotCoordinatesFollowCssViewport() {
        assertEquals(250.0, BrowserCdpCoords.fromScreenshot(180f, 1440, 1000f), 0.001)
        assertEquals(150.0, BrowserCdpCoords.fromScreenshot(150f, 300, 300f), 0.001)
    }

    @Test fun navigationKeysHaveRealKeyCodes() {
        assertEquals(13, BrowserCdpKeys.named("ENTER")?.codePoint)
        assertEquals(8, BrowserCdpKeys.named("backspace")?.codePoint)
        assertEquals(9, BrowserCdpKeys.named("tab")?.codePoint)
        assertNull(BrowserCdpKeys.named("not-a-key"))
    }

    @Test fun failedInputOnlyFallsBackBeforePageMayChange() {
        assertEquals(BrowserCdp.Outcome.FALLBACK, BrowserCdp.failureOutcome(false))
        assertEquals(BrowserCdp.Outcome.UNCERTAIN, BrowserCdp.failureOutcome(true))
        assertEquals(BrowserCdp.Outcome.UNCERTAIN, BrowserCdp.failureOutcome(false, visitActive = false))
    }

    @Test fun hiddenTaskCannotBorrowAnActiveWindowOrResumeAnInvalidatedClick() {
        val visits = BrowserVisits()
        val click = visits.begin(true)
        val read = visits.begin(false)
        assertFalse(visits.valid(read))
        assertFalse(visits.valid(visits.begin(true, parent = read)))
        assertTrue(visits.valid(click))
        visits.revoke()
        val fresh = visits.begin(true)
        assertFalse(visits.valid(click))
        assertFalse(visits.valid(visits.begin(true, parent = click)))
        assertFalse(visits.end(click))
        assertTrue(visits.valid(fresh))
        assertTrue(visits.end(fresh))
    }

    @Test fun queueWaitCannotGrantInputToARequestFromBeforeLockOrStartedInBackground() {
        val visits = BrowserVisits()
        val queued = visits.window
        assertTrue(visits.end(visits.begin(true, requested = queued)))
        visits.revoke()
        assertFalse(visits.valid(visits.begin(true, requested = queued)))
        assertFalse(visits.valid(visits.begin(true, requested = null)))
        assertTrue(visits.valid(visits.begin(true, requested = visits.window)))
    }

    @Test fun inputNeedsAnExplicitBooleanAckBeforeAnyFollowUp() {
        assertNull(BrowserCdp.scriptInputError("""{"ok":true}"""))
        assertEquals("改页", BrowserCdp.scriptInputError("""{"err":"改页"}"""))
        listOf("", "null", "{}", "[]", "{", """{"ok":"true"}""", """{"ok":false}""",
            """{"ok":true,"err":null}""").forEach { reply ->
            assertEquals(reply, BrowserCdp.CHECK_FIRST, BrowserCdp.scriptInputError(reply))
        }
    }

    @Test fun nestedAndConcurrentActionsOnlyCloseDebuggingOnLastActiveExit() {
        val visits = BrowserVisits()
        val first = visits.begin(true)
        val second = visits.begin(true)
        val nested = visits.begin(true, parent = first)
        assertTrue(visits.valid(nested))
        assertFalse(visits.end(nested))
        assertFalse(visits.end(first))
        assertFalse(visits.end(first))
        assertTrue(visits.valid(second))
        assertTrue(visits.end(second))
        assertFalse(visits.valid(second))
    }
}
