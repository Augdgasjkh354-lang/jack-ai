package com.jack.ai.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DownloadsPublishTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun noPartialOrOverwritingTheUsersFilesEvenWithCollisionsAndLateCancellation() {
        val dir = temp.newFolder("project")
        val stage = temp.newFolder("stage")
        val a = Downloads.PendingFile(dir, "data.bin", stage)
        val b = Downloads.PendingFile(dir, "data.bin", stage)
        a.openAt(0).use { it.write(1) }
        b.openAt(0).use { it.write(3) }
        assertTrue(dir.list()!!.isEmpty())
        assertTrue(runCatching { a.openAt(2).close() }.exceptionOrNull() is IOException)
        a.openAt(1).use { it.write(2) }
        val user = File(dir, "data.bin").apply { writeText("keep") }
        val first = a.publish { it }
        val second = b.publish { it }
        a.discard(); b.discard()
        assertEquals("keep", user.readText())
        assertEquals("data(2).bin", first.name)
        assertEquals("data(3).bin", second.name)
        assertTrue(first.readBytes().contentEquals(byteArrayOf(1, 2)))
        assertTrue(second.readBytes().contentEquals(byteArrayOf(3)))
        assertTrue(stage.list()!!.isEmpty())
    }

    @Test
    fun failedPreparationOrAnotherCreatorCannotPublishOrEraseTheOtherFile() {
        val dir = temp.newFolder("project")
        val stage = temp.newFolder("stage")
        val a = Downloads.PendingFile(dir, "data.bin", stage)
        a.open(false).use { it.write(1) }
        val error = runCatching { a.publish<Unit> { throw IOException("synthetic URI failure") } }.exceptionOrNull()
        assertTrue(error is IOException)
        assertTrue(dir.list()!!.isEmpty())
        val b = Downloads.PendingFile(dir, "data.bin", stage)
        b.open(false).use { it.write(2) }
        val race = runCatching { b.publish { it.writeText("keep") } }.exceptionOrNull()
        assertTrue(race is IOException)
        assertEquals("keep", File(dir, "data.bin").readText())
        assertTrue(stage.list()!!.isEmpty())
    }
}
