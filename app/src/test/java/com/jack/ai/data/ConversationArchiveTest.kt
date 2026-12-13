package com.jack.ai.data

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ConversationArchiveTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun splitArchivesPreserveGoalProgressAndRejectDamagedOrMissingParts() {
        val source = temp.newFolder()
        val goal = Goal("查资料", listOf("整理"), spent = 3.2, progress = listOf("第一步完成"), inRound = true)
        val first = Conversation(id = "a", updatedAt = 2, work = true, goal = goal)
        val second = Conversation(id = "b", updatedAt = 1, title = "第二条")
        val sizes = listOf(first, second).map {
            File(source, "${it.id}.json").apply { writeText(Json.encodeToString(Conversation.serializer(), it)) }.length()
        }
        val archive = temp.newFile()
        val limit = sizes.max() + 2
        ZipOutputStream(archive.outputStream()).use { ConversationArchive.pack(source, it, limit) }
        val extracted = temp.newFolder()
        ZipFile(archive).use { zip ->
            zip.entries().asSequence().forEach { entry ->
                assertTrue(ConversationArchive.isEntry(entry.name))
                assertTrue(entry.size <= limit)
                val f = File(extracted, entry.name)
                f.parentFile!!.mkdirs()
                zip.getInputStream(entry).use { input -> f.outputStream().use { input.copyTo(it) } }
            }
        }
        assertTrue(runCatching { Json.parseToJsonElement(File(extracted, Store.LEGACY_CONVS).readText()) }.isFailure)
        val dest = File(temp.root, "restored")
        assertTrue(ConversationArchive.stage(extracted, dest))
        assertEquals(first.copy(goal = goal.copy(status = "paused")), Json.decodeFromString(Conversation.serializer(), File(dest, "a.json").readText()))
        assertEquals(second, Json.decodeFromString(Conversation.serializer(), File(dest, "b.json").readText()))
        val last = File(extracted, "conversations/part-2")
        last.writeText(last.readText().replace("第二条", "被篡改"))
        assertThrows(IllegalArgumentException::class.java) { ConversationArchive.stage(extracted, File(temp.root, "changed")) }
        assertTrue(last.delete())
        assertThrows(IllegalArgumentException::class.java) { ConversationArchive.stage(extracted, File(temp.root, "missing")) }
    }

    @Test fun legacyEmptyArrayIsExplicitAndIdsMustNotCollideOnDisk() {
        val staging = temp.newFolder()
        assertFalse(ConversationArchive.stage(staging, File(temp.root, "absent")))
        val file = File(staging, Store.LEGACY_CONVS)
        file.writeText("[]")
        val empty = File(temp.root, "empty")
        assertTrue(ConversationArchive.stage(staging, empty))
        assertTrue(empty.list()!!.isEmpty())
        listOf("""[{"id":"a"},{"id":"a"}]""", """[{"id":"/"},{"id":"x2f"}]""", "[{}]", """[{"id":"a"}""").forEachIndexed { i, bad ->
            file.writeText(bad)
            assertThrows(IllegalArgumentException::class.java) { ConversationArchive.stage(staging, File(temp.root, "invalid$i")) }
        }
    }
}
