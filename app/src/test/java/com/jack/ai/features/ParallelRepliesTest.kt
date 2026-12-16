package com.jack.ai.features

import android.app.Application
import android.content.ContextWrapper
import com.jack.ai.WorkService
import com.jack.ai.KaviApp
import com.jack.ai.UiState
import com.jack.ai.data.Backup
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.Conversation
import com.jack.ai.data.Project
import com.jack.ai.data.Routines
import com.jack.ai.data.Store
import com.jack.ai.tools.BrowserLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 几个对话同时回答：确认弹窗排队、浏览器一个一个用、通知栏合成一条。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ParallelRepliesTest {
    @Test fun restoreFlushesQueuedConversationSaveBeforeReplacingFiles() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as KaviApp
        val core = AppCore(app, Store(app), this)
        val old = Conversation(id = "old", messages = listOf(ChatMessage(role = "user", content = "刚发")))
        val next = old.copy(id = "new")
        val source = object : ContextWrapper(app) {
            override fun getFilesDir() = File(app.cacheDir, "fixture-backup-source").apply { mkdirs() }
        }
        Store(source).saveConversations(listOf(next))
        val backup = ByteArrayOutputStream().also { Backup.export(source, it) }.toByteArray()
        core.state.value = UiState(conversations = listOf(old))
        core.persist()
        core.withRestore {
            assertEquals(listOf("old"), core.store.loadConversations().map { it.id })
            Backup.import(app, backup.inputStream())
            core.state.value = UiState(conversations = listOf(next))
        }
        assertEquals(listOf("new"), core.store.loadConversations().map { it.id })
    }

    @Test fun failedReloadKeepsOldStateOffDiskUntilRestart() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as KaviApp
        val next = Conversation(id = "restored", messages = listOf(ChatMessage(role = "user", content = "恢复")))
        coroutineScope {
            val core = AppCore(app, Store(app), this)
            core.withRestore {
                core.store.saveConversations(listOf(next))
                core.requireRestartAfterRestore()
            }
            core.persist()
            assertTrue(core.restoring.value)
            assertFalse(app.replyEngine.launchReply("new") { error("不能再用旧状态回答") })
        }
        assertEquals(listOf("restored"), Store(app).loadConversations().map { it.id })
    }

    @Test fun streamingPatchOnlyChangesTheLiveMessageInItsConversation() {
        val app = RuntimeEnvironment.getApplication() as Application
        val core = AppCore(app, Store(app), CoroutineScope(Dispatchers.Unconfined))
        val reply = ChatMessage(role = "assistant", content = "原文")
        val first = Conversation(id = "a", messages = listOf(reply))
        val second = Conversation(id = "b", messages = listOf(reply, ChatMessage(role = "user", content = "追问")))
        core.state.value = UiState(conversations = listOf(first, second))
        core.patchMessage("b", reply.id) { it.copy(content = "续写") }
        val after = core.state.value
        assertEquals("原文", second.messages.first().content)
        assertEquals(listOf(first, second.copy(messages = listOf(reply.copy(content = "续写"), second.messages.last()))), after.conversations)
        core.patchMessage("b", "已切走的分支") { error("不能补写已离开的消息") }
        core.patchMessage("已删除", reply.id) { error("不能补写已删除的对话") }
        assertTrue(after === core.state.value)
    }

    @Test
    fun confirmsQueueUpOneAtATime() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as Application
        val core = AppCore(app, Store(app), CoroutineScope(Dispatchers.Unconfined))
        val a = async { core.confirm("发邮件？", "A", "发送", convId = "a") }
        val b = async { core.confirm("删文件？", "B", "删除", convId = "b") }
        yield()
        // 先问先到的那个，后来的排在后面，不把前一个挤掉
        val first = core.state.value.confirm!!
        assertEquals("A", first.body)
        assertEquals(listOf("a", "b"), core.state.value.confirmations.map { it.convId })
        core.answerConfirm(first.id, true)
        assertTrue(withTimeout(1000) { a.await() })
        val second = core.state.value.confirm!!
        assertEquals("B", second.body)
        assertEquals("b", second.convId)
        core.answerConfirm(second.id, false)
        assertFalse(withTimeout(1000) { b.await() })
        assertNull(core.state.value.confirm)
    }

    @Test
    fun browserIsSharedByAtMostThreeReplies() = runBlocking {
        val owners = List(4) { Any() }
        // 第一个用用户眼前那页，再来两个各开后台标签页，第四个排队
        owners.take(3).forEach { assertTrue(BrowserLock.enter(it)) }
        assertTrue(BrowserLock.holds(owners[0]))
        assertFalse(BrowserLock.enter(owners[3]))
        // 等不到就超时，不会一直卡着（占着的都在用，不接手）
        assertFalse(BrowserLock.lock(owners[3], 50))
        val waiting = async(Dispatchers.Default) { BrowserLock.lock(owners[3], 5_000) }
        delay(50)
        BrowserLock.unlock(owners[0])
        assertTrue(waiting.await())
        assertTrue(BrowserLock.holds(owners[3]))
        // 不是自己占着的放不掉别人的
        BrowserLock.unlock(owners[0])
        assertTrue(BrowserLock.holds(owners[3]))
        owners.forEach { BrowserLock.unlock(it) }
        assertTrue(BrowserLock.enter(owners[0]))
        BrowserLock.unlock(owners[0])
        Unit
    }

    @Test
    fun notificationSummarisesParallelReplies() {
        val one = WorkService.summaryText(listOf("c1" to Triple("写周报", "联网搜索", false)))
        assertEquals("正在回答：写周报" to "联网搜索", one)
        val two = WorkService.summaryText(listOf("c1" to Triple("写周报", "联网搜索", false), "c2" to Triple("比价", "", true)))
        assertEquals("2 个在同时进行", two.first)
        assertEquals("写周报：联网搜索\n比价：进行中…", two.second)
        val state = UiState(conversations = listOf(Conversation(id = "a"), Conversation(id = "b", projectId = "x")),
            projects = listOf(Project("x", "隐私", isolated = true)))
        val rows = listOf("a" to Triple("周报", "保存", false), "b" to Triple("合同", "秘密查询", true))
        assertEquals("周报：保存\nWork：打开 Kavi 查看进度", WorkService.summaryText(rows, state::canPreviewTask).second)
        val locked = state.copy(settings = state.settings.copy(appLock = true))
        assertFalse(WorkService.summaryText(rows, locked::canPreviewTask).second.contains("周报"))
    }

    @Test fun confirmationNotificationKeepsTheDestinationAndHidesBothPreviews() {
        val app = RuntimeEnvironment.getApplication() as KaviApp
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val vm = app.chatViewModel
        vm._state.value = UiState(conversations = listOf(Conversation(id = "c", projectId = "p")),
            projects = listOf(Project(id = "p", name = "隐私", isolated = true)))
        Routines.notify(app, "confirm-c", "私密文件名", "私密正文", openChat = "c")
        val n = app.getSystemService(android.app.NotificationManager::class.java).activeNotifications
            .single { it.id == "confirm-c".hashCode() }.notification
        for (v in listOf(n, n.publicVersion)) {
            assertEquals("Kavi 等你确认", v.extras.getCharSequence(android.app.Notification.EXTRA_TITLE))
            assertEquals("打开 Kavi 查看详情", v.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        }
        assertEquals("c", org.robolectric.Shadows.shadowOf(n.contentIntent).savedIntent.getStringExtra("convId"))
    }
}
