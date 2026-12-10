package com.jack.ai.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyEngineTest {
    @Test fun newReplyWaitsForCleanupEvenIfQueuedReplyWasCancelled() = runBlocking {
        val engine = ReplyEngine(this)
        val started = CompletableDeferred<Unit>()
        val cleaning = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val resumed = CompletableDeferred<Unit>()
        val other = CompletableDeferred<Unit>()
        engine.launchReply("chat") {
            try {
                started.complete(Unit)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleaning.complete(Unit)
                    finishCleanup.await()
                }
            }
        }
        started.await()
        engine.jobs.getValue("chat").cancel()
        cleaning.await()
        engine.launchReply("chat") { error("排队的回答已被取消") }
        engine.jobs.getValue("chat").cancel()
        engine.launchReply("chat") { resumed.complete(Unit) }
        engine.launchReply("other") { other.complete(Unit) }

        try {
            other.await()
            assertFalse(resumed.isCompleted)
        } finally {
            finishCleanup.complete(Unit)
        }
        engine.jobs.getValue("chat").join()
        assertTrue(resumed.isCompleted)
        assertTrue(engine.jobs.isEmpty())
    }
}
