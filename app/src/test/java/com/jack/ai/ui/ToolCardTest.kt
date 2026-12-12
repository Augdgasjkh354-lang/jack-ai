package com.jack.ai.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

class ToolCardTest {
    @Test fun returningKeepsPositionButReopeningUsesRecency() {
        val old = listOf(File("a"), File("b"), File("c"))
        val recent = listOf(old[2], old[0], old[1])
        assertEquals(old, recent.keepToolOrder(old))
        assertEquals(recent, recent.keepToolOrder(emptyList()))
    }

    @Test fun additionsStayInRecentOrderAndDeletedEntriesDisappear() {
        val files = listOf("new", "other", "b", "a").map(::File)
        assertEquals(listOf("new", "other", "a", "b").map(::File),
            files.keepToolOrder(listOf("a", "deleted", "b").map(::File)))
    }
}
