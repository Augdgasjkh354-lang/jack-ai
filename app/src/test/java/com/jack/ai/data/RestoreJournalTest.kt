package com.jack.ai.data

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RestoreJournalTest {
    @get:Rule val temporary = TemporaryFolder()
    private class Interrupted : Error()

    @Test fun freshProcessRecoversEveryPreCommitBoundaryAndCanRecoverTwice() {
        for (cut in 1..5) {
            val root = temporary.newFolder()
            File(root, "projects.json").writeText("old project")
            File(root, "conversations/old.json").apply { parentFile?.mkdirs(); writeText("old chat") }
            val tx = RestoreJournal(root)
            val staged = tx.prepare()
            File(staged, "projects.json").writeText("new project")
            File(staged, "conversations/new.json").apply { parentFile?.mkdirs(); writeText("new chat") }
            File(staged, "artifact.txt").writeText("new")
            var moves = 0
            assertThrows(Interrupted::class.java) {
                tx.commit(linkedMapOf("projects.json" to true, "conversations" to true, "artifact.txt" to true)) {
                    if (++moves == cut) throw Interrupted()
                }
            }
            repeat(2) { RestoreJournal(root).recover() }
            assertEquals("old project", File(root, "projects.json").readText())
            assertEquals("old chat", File(root, "conversations/old.json").readText())
            assertFalse(File(root, "conversations/new.json").exists())
            assertFalse(File(root, "artifact.txt").exists())
        }
    }

    @Test fun wrongFileKindDoesNotDisplaceExistingDirectory() {
        val root = temporary.newFolder()
        val old = File(root, "workspaces/keep.txt").apply { parentFile?.mkdirs(); writeText("keep") }
        val tx = RestoreJournal(root)
        File(tx.prepare(), "workspaces").writeText("not a directory")
        assertThrows(IllegalArgumentException::class.java) { tx.commit(mapOf("workspaces" to true)) }
        assertEquals("keep", old.readText())
        assertFalse(tx.recoveryPending())
    }

    @Test fun committedChangesAndUndoRestoreDeletionAndNewFilePresence() {
        val root = temporary.newFolder()
        File(root, "obsolete").writeText("old")
        val tx = RestoreJournal(root)
        File(tx.prepare(), "generated").writeText("new")
        tx.commit(linkedMapOf("obsolete" to false, "generated" to true))
        RestoreJournal(root).recover()
        assertEquals("new", File(root, "generated").readText())
        assertFalse(File(root, "obsolete").exists())
        assertEquals(2, RestoreJournal(root).undo())
        assertEquals("old", File(root, "obsolete").readText())
        assertFalse(File(root, "generated").exists())
    }
}
