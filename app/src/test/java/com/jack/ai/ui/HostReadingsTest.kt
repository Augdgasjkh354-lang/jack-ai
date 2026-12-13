package com.jack.ai.ui

import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.Goal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class HostReadingsTest {
    @Test fun onlySameOriginCanReuseTheRemoteCredential() {
        assertEquals("https://test.invalid/", remoteOrigin("https://TEST.invalid:443/old/"))
        assertEquals("https://test.invalid:8443/", remoteOrigin("https://test.invalid:8443/"))
        assertNull(remoteOrigin("https://test.invalid@new.invalid/"))
        assertNull(remoteOrigin("https://test.invalid/?from=phone"))
        assertNull(remoteOrigin("https://test.invalid/#key"))
        assertNull(remoteOrigin(""))
    }

    @Test fun unknownCapacityIsNotADiskFullWarning() {
        assertNull(hostAvailable(0, 0))
        assertNull(hostAvailable(100, -1))
        assertNull(hostAvailable(100, 101))
        assertEquals(0L, hostAvailable(100, 0))
    }

    @Test fun dailyCountsIgnoreLocalMessagesAndReuseOnlyCurrentSnapshots() {
        val sample = listOf(
            Conversation(id = "local", messages = listOf(ChatMessage(role = "assistant", createdAt = 12))),
            Conversation(id = "remote-a", goal = Goal("示例", emptyList(), "blocked"), messages = listOf(
                ChatMessage(role = "assistant", createdAt = 9),
                ChatMessage(role = "user", createdAt = 10),
                ChatMessage(role = "assistant", createdAt = 10, error = "示例"),
                ChatMessage(role = "assistant", createdAt = 15),
            )),
        )
        val cache = HostAnswerCache()
        val first = cache.read(sample, 12, 10)
        assertEquals(HostAnswerCache.Counts(1, 1, 1), first)
        assertSame(first, cache.read(sample, 14, 10))
        assertEquals(2, cache.read(sample, 15, 10).today)
        assertEquals(1, cache.read(sample, 13, 10).today)
        assertEquals(0, cache.read(sample, 25, 20).today)
        assertEquals(0, cache.read(emptyList(), 25, 20).blocked)
    }
}
