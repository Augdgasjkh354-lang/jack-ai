package com.jack.ai.ui

import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageRunTest {
    @Test
    fun groupedRowsKeepSearchAndReadingAnchorsWhenSummaryMoves() {
        val messages = listOf(1L, 2L, 600_002L, 600_003L, 600_004L).mapIndexed { i, at ->
            ChatMessage(id = "m$i", role = if (i % 2 == 0) "user" else "assistant", createdAt = at)
        }
        for (summary in listOf(null, "m1", "m2", "m4", "removed")) {
            val conv = Conversation(messages = messages, summaryUntilId = summary)
            val keys = mutableListOf<String>()
            forEachMessageRun(conv) { first, count, time, divider ->
                if (time) keys += "t" + messages[first].id
                repeat(count) { keys += messages[first + it].id }
                if (divider) keys += "summary-divider"
            }
            assertEquals(messages.map { it.id }, keys.filter { it.startsWith("m") })
            assertEquals(listOf("tm0", "tm2"), keys.filter { it.startsWith("t") })
            assertEquals(if (messages.any { it.id == summary }) 1 else 0, keys.count { it == "summary-divider" })
            keys.forEachIndexed { i, key -> assertEquals(i, messageItemIndex(conv, key, separators = true)) }
        }
    }
}
