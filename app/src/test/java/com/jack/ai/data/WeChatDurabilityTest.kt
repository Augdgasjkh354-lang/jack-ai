package com.jack.ai.data

import android.app.Application
import android.content.ContextWrapper
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class WeChatDurabilityTest {
    @Test fun aClaimSurvivesRestartAndAnOldBackupNeverReplaysIt() {
        val app = RuntimeEnvironment.getApplication()
        val early = WeChatMsg("合成甲", "第一条", 10)
        val late = WeChatMsg("合成乙", "第二条", 20)
        val store = Store(app)
        assertTrue(store.addWeChat(early))
        val first = checkNotNull(store.claimWeChat())
        assertTrue(store.addWeChat(late))
        assertFalse(store.addWeChat(early))

        val reopened = Store(app)
        assertEquals(first, reopened.claimWeChat())
        reopened.finishWeChat("另一个批次")
        assertEquals(first, reopened.claimWeChat())

        val zip = ByteArrayOutputStream().also { Backup.export(app, it) }.toByteArray()
        val dest = object : ContextWrapper(app) {
            override fun getFilesDir() = File(app.cacheDir, "wechat-restore-fixture").apply { mkdirs() }
        }
        Backup.import(dest, zip.inputStream())
        assertEquals(first.copy(reviewOnly = true), Store(dest).claimWeChat())
        reopened.finishWeChat(first.id)
        val second = checkNotNull(reopened.claimWeChat())
        assertNotEquals(first.id, second.id)
        assertEquals(listOf(late), second.messages)
    }
}
