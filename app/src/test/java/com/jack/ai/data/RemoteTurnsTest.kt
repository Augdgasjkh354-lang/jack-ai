package com.jack.ai.data

import com.jack.ai.data.integrations.RemoteApprovals
import com.jack.ai.data.integrations.RemoteLoad
import com.jack.ai.data.integrations.RemoteMessage
import com.jack.ai.data.integrations.RemoteTurns
import com.jack.ai.features.withInbox
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RemoteTurnsTest {
    @Test fun duplicateAndStoppedTurnsNeverRunAndOthersKeepOrder() = runBlocking {
        val calls = mutableListOf<String>()
        val release = CompletableDeferred<Unit>()
        val turns = RemoteTurns(this) {}
        for (id in listOf(1L, 2L, 3L, 2L, 4L)) {
            turns.submit(RemoteMessage(id, "c", "", emptyList(), mode = "work"), { calls += "停$id" }) { waiting ->
                calls += "答$id"
                if (id == 1L) { waiting(true); release.await(); waiting(false) }
            }
        }
        yield()
        assertEquals(RemoteLoad(busy = true, waiting = true, queued = 3, mode = "work"), turns.load)
        turns.stop(2)
        yield()
        release.complete(Unit)
        coroutineContext.job.children.toList().joinAll()
        assertEquals(listOf("答1", "停2", "答3", "答4"), calls)
        assertEquals(RemoteLoad(), turns.load)
    }

    @Test fun cancelledAndExpiredRequestsCannotConsumeLaterDecisions() = runBlocking {
        val approvals = RemoteApprovals()
        val revoked = mutableListOf<String>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { approvals.confirm({ "a" }, { revoked += it }) {} }
        first.cancelAndJoin()
        assertFalse(approvals.answered("a", true))
        val expired = RemoteApprovals(0)
        assertFalse(expired.confirm({ "b" }, { revoked += it }) {})
        assertFalse(expired.answered("b", true))
        val next = async(start = CoroutineStart.UNDISPATCHED) { approvals.confirm({ "c" }, { revoked += it }) {} }
        assertTrue(approvals.answered("c", true))
        assertTrue(next.await())
        assertEquals(listOf("a", "b"), revoked)
    }

    @Test fun inboxReplaysRetainActualModelModeAndOneAnswer() {
        val chat = InboxItem("remote", "remote-c", "对话", "问", "答", remote = true, remoteMode = "chat", model = "custom")
        val work = chat.copy(convId = "remote-w", answerId = "a2", remoteMode = "work", work = true, error = "网络中断")
        val initial = listOf(Conversation(id = work.convId))
        val once = initial.withInbox(listOf(chat, work), 10)
        assertEquals(once, once.withInbox(listOf(chat, work), 11))
        assertTrue(once.single { it.id == chat.convId }.isChat())
        val w = once.single { it.id == work.convId }
        assertTrue(w.work)
        assertEquals("work", w.remoteMode)
        assertEquals(listOf("问", "答"), w.messages.map { it.content })
        assertEquals("custom", w.messages.last().model)
        assertEquals("网络中断", w.messages.last().error)
    }
}
