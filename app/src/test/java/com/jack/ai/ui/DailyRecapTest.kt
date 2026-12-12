package com.jack.ai.ui

import com.jack.ai.UiState
import com.jack.ai.data.*
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class DailyRecapTest {
    private val zone = ZoneId.systemDefault()
    private val today = LocalDate.of(2026, 4, 15)
    private val start = today.atStartOfDay(zone).toInstant().toEpochMilli()
    private val now = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

    @Test fun countsReturnedAnswersAndFilesByLocalDayWithoutPrivateOrInFlightContent() {
        val file = GeneratedFile("秘密表格", "/秘密文件", "text/plain")
        val answer = ChatMessage(role = "assistant", content = "秘密正文", createdAt = start - 1)
        val work = Conversation(id = "w", title = "周报", work = true, projectId = "p", messages = listOf(
            answer, answer.copy(durationMs = 1, files = listOf(file)), answer.copy(createdAt = now, content = "", files = listOf(file)),
            answer.copy(createdAt = now, error = "失败"), answer.copy(createdAt = now, role = "user"),
            answer.copy(createdAt = now + 1), answer.copy(createdAt = now, content = "正在写")))
        val card = Flashcard(deck = "秘密卡组", front = "问题", back = "答案", due = now)
        val state = UiState(projects = listOf(Project(id = "p", name = "周报"), Project(id = "x", name = "小说", isolated = true)),
            conversations = listOf(work, work.copy(id = "1", projectId = "x"), work.copy(id = "2", projectId = "missing")),
            currentId = "1", streamingIds = setOf("w"), cards = listOf(card, card.copy(due = now + 1)))
        val recap = state.dailyRecap(emptyList(), now)
        assertEquals(DailyRecap.Chat("w", "周报", "Work", now, 2, 1), recap.chats.single())
        assertEquals(1, recap.fileCount)
        assertEquals(1, recap.due)
        assertFalse(recap.toString().contains("秘密"))
    }

    @Test fun todayFilesUseTheLatestAnswerAndRecheckTheSourceBeforeOpening() {
        val file = GeneratedFile("周报.pdf", "/a/周报.pdf", "application/pdf")
        val other = file.copy(path = "/b/周报.pdf")
        val project = Project(id = "p", name = "周报")
        val old = ChatMessage(id = "old", role = "assistant", createdAt = now - 1, files = listOf(file, other))
        val recent = old.copy(id = "recent", createdAt = now, files = listOf(file))
        val chat = Conversation(id = "w", projectId = "p", messages = listOf(old, recent))
        val state = UiState(projects = listOf(project), conversations = listOf(chat))
        val sources = state.dailyRecap(emptyList(), now).files
        assertEquals(listOf("recent", "old"), sources.map { it.messageId })
        assertEquals(listOf(file, other), sources.map { it.resolve(state) })
        val ref = sources.first()
        fun changed(vararg files: GeneratedFile) =
            state.copy(conversations = listOf(chat.copy(messages = listOf(recent.copy(files = files.toList())))))
        assertEquals(file, ref.resolve(changed(other, file)))
        assertNull(ref.resolve(changed(other)))
        assertNull(ref.resolve(state.copy(conversations = listOf(chat.copy(messages = listOf(old))))))
        assertNull(ref.resolve(state.copy(projects = listOf(project.copy(isolated = true)))))
    }

    @Test fun distinguishesTodaysNextPlansAndLastRunsAndLeavesOldTitlesInTheOriginalList() {
        val r = Routine(id = "a", title = "周报", kind = "task", hour = 15, minute = 0, repeat = "daily",
            sourceProjects = emptySet(), convId = "result")
        val last = RunRecord(routineId = "a", title = "秘密旧名称", kind = "task", status = "ok", startedAt = now - 1000, note = "秘密记录")
        val logs = listOf(last.copy(status = "failed"), last, last.copy(routineId = "x"), last.copy(routineId = "gone"))
        val result = Conversation(id = "result", messages = listOf(ChatMessage(role = "assistant", content = "秘密", createdAt = now)))
        val state = UiState(projects = listOf(Project(id = "p", name = "隐私", isolated = true)), conversations = listOf(result),
            routines = listOf(r, r.copy(id = "x", title = "秘密任务", sourceProjects = setOf("p"), convId = "private"),
                r.copy(id = "old", hour = 13, title = "秘密安排", sourceProjects = null),
                r.copy(id = "expired", hour = 11), r.copy(id = "off", enabled = false), r.copy(id = "poll", kind = "watch")))
        val recap = state.dailyRecap(logs, now)
        assertEquals(listOf("定时任务", "周报"), recap.upcoming.map { it.title })
        assertEquals(DailyRecap.Event("周报", now - 1000, "完成", "result"), recap.runs.single())
        assertTrue(recap.chats.isEmpty())
        assertFalse(recap.toString().contains("秘密"))
    }
}
