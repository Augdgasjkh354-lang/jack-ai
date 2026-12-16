package com.jack.ai.data.browser

import android.app.Application
import android.os.BatteryManager
import android.os.Looper
import com.jack.ai.api.BrowserDownload
import com.jack.ai.api.BrowserQueue.State
import com.jack.ai.data.Downloads
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BrowserDownloadsTest {
    private fun item(i: Int, privateTab: Int? = null): BrowserDownloads.Task {
        val p = BrowserDownload.Pending("blob:example/$i", "文件$i", "", -1, "", "", tab = privateTab ?: 1)
        return BrowserDownloads.Task(privateTab != null, "测试", "", p, { _, _ -> error("不应开始下载") }, {})
    }

    @Test fun blockedQueueRetainsOnlyRecentRowsAndDoesNotEvictActiveTransfers() {
        val q = BrowserDownloads
        val running = item(-1).apply { state = State.RUNNING }
        val paused = item(-2).apply { state = State.PAUSED }
        try {
            q.tasks.addAll(listOf(running, paused))
            val batch = List(256) { item(it) }
            q.tasks.addAll(batch)
            assertTrue(q.needsPage(1))
            q.interruptBackground("token=fake") { it !== running }
            assertEquals(listOf(running, paused), q.tasks.toList())
            assertEquals(1, q.active)
            assertTrue(batch.all { it.state == State.FAILED && it.result.isCompleted })
            assertEquals("token=fake", runCatching { runBlocking { batch.first().result.await() } }.exceptionOrNull()?.message)
            assertEquals(48, q.failedCount)
            assertEquals("文件255", q.finished(null, true).first().name)
            assertTrue(q.finished(null, true).none { "token" in it.message })
            q.dismiss(q.finished(null, false).first())
            assertEquals(47, q.failedCount)
            q.cancel(paused)
            q.cancel(running)
            assertFalse(q.needsPage(1))
            assertEquals(47, q.failedCount)
        } finally {
            q.tasks.clear()
            q.finished(null, true).forEach(q::dismiss)
        }
    }

    @Test fun closedPrivateTabDoesNotLeaveHistoryOrResurrectLateResults() {
        val q = BrowserDownloads
        val first = item(1, 7)
        val late = item(2, 7)
        val other = item(3, 8)
        try {
            q.tasks.addAll(listOf(first, late, other))
            q.interruptBackground("设备过热") { it !== late }
            assertEquals("文件1", q.finished(7, true).single().name)
            assertTrue(q.finished(null, true).isEmpty())
            q.closePrivateTab(7)
            q.interruptBackground("设备过热")
            assertTrue(q.finished(7, true).isEmpty())
            assertEquals("文件3", q.finished(8, true).single().name)
            assertTrue(late.result.isCompleted)
            assertTrue(q.tasks.isEmpty())
            assertEquals(0, q.failedCount)
        } finally {
            q.tasks.clear()
            q.closePrivateTab(7)
            q.closePrivateTab(8)
        }
    }

    @Test fun cancellationSettlesEvenIfCleanupFailsAndCallerIsAlreadyCancelled() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(BatteryManager::class.java)).setIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY, 90)
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val sink = object : BrowserDownload.Sink {
            override fun open(append: Boolean): ByteArrayOutputStream {
                opened.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return ByteArrayOutputStream()
            }
            override fun discard() { throw IOException("模拟清理失败") }
        }
        val p = BrowserDownload.Pending("data:text/plain,hello", "hello.txt", "text/plain", 5, "", "")
        val task = BrowserDownloads.enqueueDirect(app, p, null, "", { _, _ -> Downloads.Target(sink) { error("不应发布") } })
        try {
            assertTrue(opened.await(5, TimeUnit.SECONDS))
            BrowserDownloads.cancel(task)
        } finally {
            release.countDown()
        }
        runBlocking {
            withTimeout(5000) {
                while (!task.result.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(1) }
            }
        }
        assertTrue(task.result.isCancelled)
        assertEquals(State.CANCELLED, task.state)
        assertFalse(task in BrowserDownloads.tasks)
    }
}
