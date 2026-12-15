package com.jack.ai.tools

import com.jack.ai.ui.StudioCaptureAt
import com.jack.ai.ui.StudioFrameRect
import com.jack.ai.ui.StudioVisualRegion
import com.jack.ai.ui.studioFrameRect
import com.jack.ai.ui.studioScriptWrapper
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StudioVisualTest {
    @Test fun oldCheckAndBoundedMultiFrameOptions() {
        fun opts(json: String) = studioVisualOptions(Json.parseToJsonElement(json).jsonObject)
        assertNull(opts("""{"action":"check","script":"return true"}"""))
        val shot = requireNotNull(opts("""{"screenshot":true,"frames":4,"wait_ms":0,"interval_ms":300,"orientation":"landscape","region":{"x":10,"y":20,"width":80,"height":120}}"""))
        assertEquals(4, shot.frames)
        assertEquals(0L, shot.waitMs)
        assertEquals(300L, shot.intervalMs)
        assertEquals(true, shot.landscape)
        assertEquals(StudioVisualRegion(10, 20, 80, 120), shot.region)
        assertThrows(IllegalArgumentException::class.java) { opts("""{"frames":8}""") }
        assertThrows(IllegalArgumentException::class.java) { opts("""{"screenshot":false,"orientation":"landscape"}""") }
        assertThrows(IllegalArgumentException::class.java) { opts("""{"wait_ms":"500"}""") }
    }

    @Test fun captureMarkerIsOptInAndOldScriptIsUnchanged() {
        fun opts(s: String) = studioVisualOptions(Json.parseToJsonElement(s).jsonObject)
        assertEquals(StudioCaptureAt.AFTER_SCRIPT, opts("""{"screenshot":true}""")?.captureAt)
        assertEquals(StudioCaptureAt.SCRIPT_START, opts("""{"capture_at":"script_start"}""")?.captureAt)
        assertEquals(StudioCaptureAt.SCRIPT_MARKER, opts("""{"capture_at":"script_marker"}""")?.captureAt)
        assertThrows(IllegalStateException::class.java) { opts("""{"capture_at":"tomorrow"}""") }
        val script = "studioCapture(); return true"
        val instrumented = studioScriptWrapper(script, marker = true)
        assertTrue(instrumented.startsWith("window.__jackStudioMark=false;"))
        assertTrue(instrumented.indexOf("const studioCapture=") in 0 until instrumented.indexOf(script))
        assertFalse(studioScriptWrapper("return true").contains("__jackStudioMark"))
    }

    @Test fun regionUsesActualCssViewportAndCannotExtendOutsideIt() {
        assertEquals(
            StudioFrameRect(20, 40, 160, 240),
            studioFrameRect(1720, 824, 860.0, 412.0, StudioVisualRegion(10, 20, 80, 120)),
        )
        assertEquals(
            StudioFrameRect(860, 821, 2, 3),
            studioFrameRect(862, 824, 431.0, 400.0, StudioVisualRegion(430, 399, 1, 1)),
        )
        assertThrows(IllegalArgumentException::class.java) {
            studioFrameRect(824, 1720, 412.0, 860.0, StudioVisualRegion(400, 0, 13, 99))
        }
        assertThrows(IllegalArgumentException::class.java) {
            studioFrameRect(824, 1720, 412.0, 860.0, StudioVisualRegion(Int.MAX_VALUE, 0, 99, 99))
        }
    }
}
