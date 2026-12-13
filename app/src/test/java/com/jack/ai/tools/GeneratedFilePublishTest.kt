package com.jack.ai.tools

import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeneratedFilePublishTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun failedWriteOrCancelledPublishPreservesPreviousGeneration() {
        val file = temp.newFile("result.docx").apply { writeText("original") }
        assertThrows(IOException::class.java) {
            publishGeneratedFile(file) { it.write("half a ZIP".toByteArray()); throw IOException("synthetic disk full") }
        }
        assertThrows(IllegalStateException::class.java) {
            publishGeneratedFile(file, beforePublish = { error("synthetic cancellation before commit") }) { it.write(byteArrayOf(1)) }
        }
        assertEquals("original", file.readText())
        assertEquals(listOf("result.docx"), temp.root.list()!!.toList())
    }

    @Test fun writerCanCloseZipAndAtomicPublishReplacesExistingFile() {
        val file = temp.newFile("result.docx").apply { writeText("original") }
        publishGeneratedFile(file) { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("word/document.xml"))
                zip.write("new document".toByteArray())
                zip.closeEntry()
            }
        }
        ZipFile(file).use { zip ->
            assertEquals("new document", zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().use { it.readText() })
        }
        assertEquals(listOf("result.docx"), temp.root.list()!!.toList())
    }
}
