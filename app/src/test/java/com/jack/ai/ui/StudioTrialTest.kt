package com.jack.ai.ui

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jack.ai.data.AppStudio
import com.jack.ai.data.MiniApps
import com.jack.ai.data.SafeFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
class StudioTrialTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private val studio = AppStudio(MiniApps.start(ctx, "预览"))
    private val frame = StudioVisualResult(listOf("sample"), "授权帧")

    private fun open(): StudioTrial.Session {
        SafeFile.writeText(studio.chat, "dev")
        val (token, page) = studio.preview(ctx)
        studio.result(token, true, "通过")
        StudioTrial.open(ctx, studio, token, page)
        return checkNotNull(StudioTrial.session(page))
    }

    @Test fun onlyAnApprovedPreviewReachesItsOwnConversationOnce() {
        val session = open()
        assertNull(StudioTrial.session(studio.entry))
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, studio, "dev") }
        StudioTrial.approve(session, frame)
        StudioTrial.close(session.page)
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, studio, "other") }
        val other = AppStudio(MiniApps.start(ctx, "别的应用"))
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, other, "dev") }
        assertSame(frame, StudioTrial.take(ctx, studio, "dev"))
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, studio, "dev") }
        assertFalse(MiniApps.data(studio.entry).exists())
        assertEquals("通过", studio.log)
    }

    @Test fun staleRevokedAndExpiredFramesAreNotReusable() {
        val stale = open()
        val current = open()
        assertThrows(IllegalStateException::class.java) { StudioTrial.approve(stale, frame) }
        StudioTrial.approve(current, frame)
        StudioTrial.revoke(studio)
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, studio, "dev") }
        StudioTrial.approve(open(), frame)
        studio.edit("main.js", "change()")
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, studio, "dev") }
        StudioTrial.approve(open(), frame)
        SafeFile.writeText(studio.chat, "replacement")
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, studio, "dev") }
        StudioTrial.approve(open(), frame)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(5))
        assertThrows(IllegalStateException::class.java) { StudioTrial.take(ctx, studio, "dev") }
    }
}
