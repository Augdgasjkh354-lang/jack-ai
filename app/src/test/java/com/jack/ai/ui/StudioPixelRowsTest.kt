package com.jack.ai.ui

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class StudioPixelRowsTest {
    @Test fun cropSkipsPaddingAndReusesStorageWithoutTrailingPixels() {
        // 3×3 像素，每行 12 字节 + 4 字节填充，最后一行只有有效数据。
        val src = ByteBuffer.allocateDirect(46)
        repeat(46) { src.put(it.toByte()) }
        src.flip()
        src.position(2)
        val rows = StudioPixelRows()
        val first = rows.read(src, 16, StudioFrameRect(1, 1, 2, 2))
        assertArrayEquals(((22..29) + (38..45)).map { it.toByte() }.toByteArray(), ByteArray(first.remaining()).also { first.get(it) })
        val second = rows.read(src, 16, StudioFrameRect(0, 0, 1, 2))
        assertSame(first, second)
        assertEquals(8, second.remaining())
        assertEquals(2, src.position())
        assertEquals(46, src.limit())
    }

    @Test fun contiguousRowsUseTheImageBufferAndExcludeRowsOutsideTheRegion() {
        val src = ByteBuffer.allocate(48)
        val pixels = StudioPixelRows().read(src, 12, StudioFrameRect(0, 1, 3, 2))
        assertSame(src.array(), pixels.array())
        assertEquals(12, pixels.arrayOffset())
        assertEquals(24, pixels.remaining())
    }
}
