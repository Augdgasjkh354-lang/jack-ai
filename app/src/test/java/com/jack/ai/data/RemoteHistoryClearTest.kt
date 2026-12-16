package com.jack.ai.data

import android.app.Application
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RemoteHistoryClearTest {
    @Test fun clearingThePhonePreservesOnlyReplayReceiptsAndRefusesOldWriters() {
        val app = RuntimeEnvironment.getApplication()
        val store = Store(app)
        val oldUserId = "old-remote-turn"
        val secret = "旧正文不能出现在回执里"
        val epoch = checkNotNull(store.admitRemoteHistory(oldUserId))
        val remote = Conversation(id = "remote-1", messages = listOf(ChatMessage(id = oldUserId, role = "user", content = secret)))
        val row = InboxItem("remote", remote.id, secret, secret, secret, remote = true)
        assertTrue(store.writeRemoteHistory(epoch, remote, row))
        store.addInbox(InboxItem("schedule", "local", "普通结果", "", "其他任务不应删除"))

        store.clearRemoteHistory()
        val reopened = Store(app)
        assertTrue(reopened.loadRemoteConvs().isEmpty())
        assertFalse(reopened.writeRemoteHistory(epoch, remote, row))
        assertNull(reopened.admitRemoteHistory(oldUserId))
        assertNotNull(reopened.admitRemoteHistory("new-remote-turn"))
        assertEquals(listOf("local"), reopened.takeInbox().map { it.convId })
        assertFalse(File(app.noBackupFilesDir, "remote-history-fence.json").readText().contains(secret))
    }
}
