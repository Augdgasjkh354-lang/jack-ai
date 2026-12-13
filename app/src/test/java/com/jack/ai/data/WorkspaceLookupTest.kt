package com.jack.ai.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class WorkspaceLookupTest {
    @Test fun lookupKeepsExactCaseAheadOfNewerFilesAndNeverLoosensAttachmentMatches() {
        val root = Files.createTempDirectory("lookup").toFile()
        try {
            fun add(name: String, time: Long) = File(root, name).apply {
                writeText("x")
                check(setLastModified(time))
            }
            val exact = add("报告.Pdf", 1_000_000)
            val folded = add("报告.PDF", 2_000_000)
            val loose = add("报告.docx", 3_000_000)
            add(".hidden", 4_000_000)
            File(root, "报告.txt").mkdir()
            assertEquals(listOf(loose, folded, exact), Workspace.files(root))
            assertEquals(exact, Workspace.findExact(root, " folder/报告.Pdf "))
            assertEquals(folded, Workspace.find(root, "报告.pdf"))
            assertEquals(loose, Workspace.find(root, "报告.txt"))
            assertNull(Workspace.findExact(root, "报告.txt"))
            assertNull(Workspace.findExact(root, ".hidden"))
        } finally { root.deleteRecursively() }
    }
}
