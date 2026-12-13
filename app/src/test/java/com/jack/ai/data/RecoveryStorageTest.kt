package com.jack.ai.data

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RecoveryStorageTest {
    @Test fun replyCheckpointCannotResurrectAnOldGoalOrOverwriteAnEncodedName() {
        val store = Store(RuntimeEnvironment.getApplication())
        val old = Conversation(id = "x2e", title = "保留", goal = Goal("任务", emptyList()), work = true)
        store.saveConversations(listOf(old))
        val paused = store.changeGoal(old.id, null) { it!!.update("paused") }!!
        val msg = ChatMessage(role = "assistant", replyStage = "request", content = "未完成")
        store.saveReplySnapshot(old.copy(messages = listOf(msg)))
        assertEquals(paused.copy(messages = listOf(msg)), store.loadConversation(old.id))
        assertThrows(IOException::class.java) { store.saveReplySnapshot(old.copy(id = ".", title = "覆盖")) }
        assertEquals("保留", store.loadConversation(old.id)!!.title)
        assertNull(store.loadConversation("."))
    }

    @Test fun duplicatesBeforeInboxDrainDoNotOverwriteTheFirstResultOrCrossConversations() {
        val store = Store(RuntimeEnvironment.getApplication())
        val row = InboxItem("routine", "c1", "任务", "", "已有结果", answerId = "receipt")
        store.addInbox(row)
        store.addInbox(row.copy(result = "迟到的重复结果"))
        store.addInbox(row.copy(convId = "c2"))
        val inbox = store.takeInbox()
        assertEquals(listOf("c1", "c2"), inbox.map { it.convId })
        assertTrue(inbox.all { it.result == "已有结果" })
        assertTrue(store.takeInbox().isEmpty())
    }
}
