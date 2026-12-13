package com.jack.ai.tools

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class WriteFenceTest {
    @Test fun dispatchedWriteTimeoutStopsInsteadOfReturningRetryText() = runBlocking {
        var dispatched = 0
        val e = runCatching {
            ToolTimeout.run("send_email", 150) {
                ToolTimeout.dispatchMarker().invoke()
                dispatched++
                awaitCancellation()
            }
        }.exceptionOrNull()
        assertEquals(1, dispatched)
        assertTrue(e is TaskCheckpoint.Blocked)
        assertEquals(TaskCheckpoint.UNCERTAIN, e?.message)
    }

    @Test fun onlyAmbiguousTransportAfterDispatchIsBlocked() = runBlocking {
        assertEquals("缺少收件人", ToolTimeout.run("send_email") {
            ToolTimeout.checkWriteFailure(SocketTimeoutException("before dispatch"))
            "缺少收件人"
        })
        val e = runCatching {
            ToolTimeout.run("send_email") {
                ToolTimeout.dispatchMarker().invoke()
                ToolTimeout.checkWriteFailure(UnknownHostException("not connected"))
                ToolTimeout.checkWriteFailure(IllegalArgumentException("validation"))
                ToolTimeout.checkWriteFailure(Exception("translated", SocketTimeoutException("lost ack")))
                "不得继续"
            }
        }.exceptionOrNull()
        assertTrue(e is TaskCheckpoint.Blocked)
        assertEquals("lost ack", e?.cause?.cause?.message)
    }
}
