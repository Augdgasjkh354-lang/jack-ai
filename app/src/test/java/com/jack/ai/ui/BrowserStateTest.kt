package com.jack.ai.ui

import com.jack.ai.api.BrowserDownload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BrowserStateTest {
    private val b = JackBrowser
    private val original = b.tabs.toList()
    private val index = b.current
    private val a = JackBrowser.Tab(7)
    private val other = JackBrowser.Tab(9)

    init {
        b.tabs.clear()
        b.tabs.addAll(listOf(a, other))
        b.current = 0
    }

    @After fun restore() {
        b.tabs.clear()
        b.tabs.addAll(original)
        b.current = index
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
    }

    @Test fun onlyTaskTabsWithStableNumbers() {
        b.tabs.add(JackBrowser.Tab(10, incognito = true))
        b.tabs.add(JackBrowser.Tab(11, account = 1))
        a.address = "https://example.com/?secret=1"
        assertEquals(listOf(a), b.taskTabs(setOf(7, 10)))
        assertFalse(b.tabList(setOf(7)).contains("secret"))
        b.tabs.remove(a)
        assertTrue(b.tabList(setOf(9)).startsWith("10. "))
    }

    @Test fun lateConfirmationCannotClearAnotherDownload() {
        val p = BrowserDownload.Pending("https://example.com/a", "a", "", 0, "", "", tab = a.id)
        a.pending = p.copy()
        other.pending = p.copy(tab = other.id)
        assertFalse(b.dismissDownload(p))
        assertTrue(b.dismissDownload(a.pending!!))
        assertNull(a.pending)
        assertNotNull(other.pending)
    }

    @Test fun thumbnailBudgetKeepsLatestAndMostRecentlyUsedWithoutRecycling() {
        val old = JackBrowser.Tab(11).apply { usedAt = 1L; restore = "https://example.com/" }
        b.tabs.add(old)
        a.usedAt = 0L
        other.usedAt = 2L
        b.tabs.forEach { it.thumb = android.graphics.Bitmap.createBitmap(16, 16, android.graphics.Bitmap.Config.RGB_565) }
        val previous = old.thumb!!
        b.trimThumbnails(a, previous.allocationByteCount * 2)
        assertNotNull(a.thumb)
        assertNotNull(other.thumb)
        assertNull(old.thumb)
        assertFalse(previous.isRecycled)
        assertEquals("https://example.com/", old.restore)
    }

    @Test fun navigationReleasesOldWaitAndTranslation() {
        val done = CompletableDeferred<Unit>()
        val job = Job()
        a.translation = job
        a.pageDone = done
        val previous = a.navigation
        a.invalidateLoad()
        assertTrue(done.isCompleted)
        assertTrue(job.isCancelled)
        assertNotEquals(previous, a.navigation)
    }
}
