package com.jack.ai.tools

import android.app.Application
import android.content.ContextWrapper
import com.jack.ai.data.Attachment
import com.jack.ai.data.Backup
import com.jack.ai.data.Workspace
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
class RemoteAttachmentPublicationTest {
    @Test fun binaryOriginalJoinsTheConversationAndSurvivesBackupRoundTrip() {
        val app = RuntimeEnvironment.getApplication()
        val name = "扫描件.pdf"
        val original = ByteArray(4096) { (it xor 0x16).toByte() }
        val ws = Workspace.dir(app, "remote-offline-fixture").apply { mkdirs() }
        File(ws, name).writeText("已有文件")
        val staged = File(app.filesDir, "staging/attachment/$name").apply {
            parentFile!!.mkdirs()
            writeBytes(original)
        }

        val attachment = RemoteChat.publishRemoteOriginal(Attachment(kind = "file", name = name, path = staged.path), ws)
        val published = File(attachment.path)
        assertNotEquals(name, published.name)
        assertEquals("已有文件", File(ws, name).readText())
        assertArrayEquals(original, published.readBytes())
        assertFalse(staged.exists())

        val archive = ByteArrayOutputStream().also { Backup.export(app, it) }.toByteArray()
        val dest = object : ContextWrapper(app) {
            override fun getFilesDir() = File(app.cacheDir, "restore-remote-fixture").apply { mkdirs() }
        }
        Backup.import(dest, archive.inputStream())
        assertArrayEquals(original, File(Workspace.dir(dest, ws.name), published.name).readBytes())
    }
}
