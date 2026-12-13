package com.jack.ai.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineStart
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyEngineTest {
    @Test fun restoreRejectsBusyEngineAndReleasesAdmissionsOnFailure() = runBlocking {
        val engine = ReplyEngine(this)
        engine.launchReply("old") { awaitCancellation() }
        assertTrue(runCatching { engine.withRestore { error("回答没停") } }.exceptionOrNull() is IOException)
        val old = engine.jobs.getValue("old")
        assertTrue(old.isActive)
        old.cancel()
        old.join()

        val restored = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val attempt = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                engine.withRestore {
                    restored.complete(Unit)
                    finish.await()
                    throw IOException("磁盘已满")
                }
            }
        }
        restored.await()
        val worker = async(start = CoroutineStart.UNDISPATCHED) {
            engine.withWorker {
                assertTrue(runCatching { engine.withRestore { error("后台还在运行") } }.exceptionOrNull() is IOException)
            }
        }
        try {
            assertFalse(worker.isCompleted)
            assertFalse(engine.launchReply("new") { error("不应启动") })
            assertTrue(runCatching { engine.withRestore { error("重复导入") } }.exceptionOrNull() is IOException)
        } finally {
            finish.complete(Unit)
        }
        assertTrue(attempt.await().exceptionOrNull() is IOException)
        worker.await()
        assertTrue(engine.launchReply("new") {})
    }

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
