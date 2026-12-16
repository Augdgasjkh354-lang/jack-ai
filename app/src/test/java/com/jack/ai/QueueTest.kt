package com.jack.ai

import android.app.Application
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** 排队的消息：撤回、按顺序取、对话没在回答时不排。 */
@RunWith(RobolectricTestRunner::class)
class QueueTest {
    @Test fun burstTailAppearsWithoutAnotherPacketAndCannotOverwriteAStop() {
        val main = shadowOf(Looper.getMainLooper())
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        var text = "首"
        val seen = mutableListOf<String>()
        var ticks = 0
        val updates = ReplyTextUpdates(scope, { seen += text }, { ticks++ })
        updates.changed()
        main.idleFor(Duration.ofMillis(10))
        text += "段"
        updates.changed()
        main.idleFor(Duration.ofMillis(30))
        text += "末尾"
        updates.changed()
        assertEquals(listOf("首"), seen)
        // 上游沉默，尾段仍在首包后的同一个窗口发布，不按最后一包重新计时。
        main.idleFor(Duration.ofMillis(20))
        assertEquals(listOf("首", "首段末尾"), seen)
        text += "。"
        updates.changed()
        updates.flush()
        text = "已停止"
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf("首", "首段末尾", "首段末尾。"), seen)
        assertEquals(2, ticks)
        scope.cancel()
    }

    private fun vm(): ChatViewModel {
        val app = RuntimeEnvironment.getApplication() as Application
        runCatching { androidx.work.WorkManager.initialize(app, androidx.work.Configuration.Builder().build()) }
        return ChatViewModel(app)
    }

    @Test fun notBusyDoesNotQueue() {
        val vm = vm()
        vm._state.update { it.copy(currentId = "c1") }
        assertFalse(vm.queue("顺便算一下 9 月"))
        assertNull(vm.state.value.queued["c1"])
    }

    @Test fun returningToWorkCannotDiscardPendingFilesOrOpenAStaleProjectLink() {
        val vm = vm()
        val file = com.jack.ai.data.Attachment(kind = "file", name = "笔记")
        val chats = listOf(com.jack.ai.data.Conversation(id = "a"), com.jack.ai.data.Conversation(id = "b"))
        val project = com.jack.ai.data.Project(id = "p", name = "项目")
        vm._state.update { it.copy(conversations = chats, currentId = "a", projects = listOf(project), pending = listOf(file)) }
        assertFalse(vm.openSavedConversation("b"))
        assertFalse(vm.startProjectChat("p"))
        assertEquals(true, vm.openSavedConversation("a"))
        assertEquals(listOf(file), vm.state.value.pending)
        vm._state.update { it.copy(pending = emptyList()) }
        assertFalse(vm.openSavedConversation("b", "old-project"))
        assertFalse(vm.openSavedConversation("removed"))
        assertEquals("a", vm.state.value.currentId)
        assertEquals(true, vm.openSavedConversation("b"))
        assertEquals("b", vm.state.value.currentId)
        assertFalse(vm.startProjectChat("old-project"))
        assertEquals(true, vm.startProjectChat("p"))
        assertEquals("p", vm.state.value.currentProjectId)
    }

    @Test fun takesInOrderAndUndoRemovesOne() {
        val vm = vm()
        vm._state.update { it.copy(queued = mapOf("c1" to listOf("a", "b", "c"), "c2" to listOf("x"))) }
        assertEquals("b", vm.unqueue("c1", 1))
        assertEquals(listOf("a", "c"), vm.state.value.queued["c1"])
        assertEquals("a", vm.takeQueued("c1"))
        assertEquals("c", vm.takeQueued("c1"))
        // 取空了就把这个对话从表里拿掉；别的对话不受影响
        assertFalse("c1" in vm.state.value.queued)
        assertNull(vm.takeQueued("c1"))
        assertNull(vm.unqueue("c2", 5))
        assertEquals(listOf("x"), vm.state.value.queued["c2"])
    }
}
