package com.jack.ai

import android.app.ApplicationExitInfo
import com.jack.ai.api.ApiException
import com.jack.ai.api.StreamEvent
import com.jack.ai.api.safeToResend
import com.jack.ai.chat.Agent
import com.jack.ai.data.ChatMessage
import com.jack.ai.data.GeneratedFile
import com.jack.ai.data.Goal
import com.jack.ai.data.PlanItem
import com.jack.ai.data.SearchRecord
import com.jack.ai.data.background.ExitKind
import com.jack.ai.data.background.RecoveryPolicy
import com.jack.ai.tools.TaskCheckpoint
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** 只用合成数据和本地磁盘。这里的断流、进程退出及时间推进不是设备实测。 */
class RecoveryBoundaryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val file = GeneratedFile("sample.txt", "sample.txt", "text/plain", 4)

    @Test fun interruptedFifthRoundCanSettleOnlyOnceAndCannotStartASixth() {
        val initial = Goal("报告", emptyList(), autoRounds = 4, spent = 0.75, budgetBase = 0.5)
        val started = initial.beginRound(100)
        assertEquals(5, started.autoRounds)
        assertTrue(started.canContinue)
        val resumed = started.beginRound(200)
        assertEquals(started.roundId, resumed.roundId)
        assertEquals(5, resumed.autoRounds)
        assertSame(resumed, resumed.settle("late-from-another-run", 99.0, "旧结果"))
        val settled = resumed.settle(started.roundId, 0.125, "完成")
        assertFalse(settled.canContinue)
        assertEquals(0.875, settled.spent, 0.0)
        assertEquals(0.375, settled.currentSpend, 0.0)
        assertEquals(listOf("完成"), settled.progress)
        assertSame(settled, settled.settle(started.roundId, 0.125, "重复"))
    }

    @Test fun explicitResumeCanOpenANewCapButKeepsAllBilledCosts() {
        val pending = Goal("工作", emptyList(), spent = 2.0).beginRound(100).update("blocked")
        val f = TaskCheckpoint.file(tmp.root, "goal")
        val messages = listOf(buildJsonObject { put("role", "user"); put("content", "工作") })
        // 第一次请求已收费，但尚未执行工具。用户核实后，仅解除 requesting 栅栏。
        TaskCheckpoint.save(f, pending.id, messages, 0.75, run = pending.id, requesting = true, roundId = pending.roundId)
        val saved = TaskCheckpoint.load(f, pending.id, run = pending.id)!!
        TaskCheckpoint.save(f, pending.id, saved.messages, saved.spent, run = pending.id, roundId = saved.roundId)
        val restored = TaskCheckpoint.resume(f, pending.id, pending.id, null, null)!!
        assertEquals(2.75, pending.budgetSpend(restored.spent), 0.0)
        val ack = pending.manualContinue(restored.spent).beginRound(200)
        assertEquals(pending.roundId, ack.roundId)
        assertEquals(0.0, ack.budgetSpend(restored.spent), 0.0)
        val settled = ack.settle(ack.roundId, restored.spent + 0.25, "完成")
        assertEquals(3.0, settled.spent, 0.0)
        assertEquals(0.25, settled.currentSpend, 0.0)
        assertNotEquals(settled.roundId, settled.beginRound(300).roundId)
    }

    @Test fun requestFenceAndCompletedReceiptOutliveTheSixHourLegacyWindow() {
        val f = TaskCheckpoint.file(tmp.root, "r")
        val messages = listOf(buildJsonObject { put("role", "user"); put("content", "报告") })
        TaskCheckpoint.save(f, "key", messages, 0.125, now = 1L, run = "run", requesting = true, files = listOf(file))
        assertFalse(TaskCheckpoint.completed(f, "run"))
        val error = assertThrows(TaskCheckpoint.Blocked::class.java) {
            TaskCheckpoint.resume(f, "key", "run", null, null)
        }
        assertEquals(TaskCheckpoint.UNCONFIRMED_REQUEST, error.message)
        assertEquals(0.125, TaskCheckpoint.load(f, "key", now = 8 * 3600_000L, run = "run")!!.spent, 0.0)
        TaskCheckpoint.save(f, "key", messages, 0.125, now = 2L, run = "run", files = listOf(file),
            answer = "报告已保存", roundId = "round")
        assertTrue(TaskCheckpoint.completed(f, "run"))
        assertFalse(TaskCheckpoint.completed(f, "other"))
        val result = TaskCheckpoint.resume(f, "key", "run", null, null)!!
        assertEquals("报告已保存", result.answer)
        assertEquals("round", result.roundId)
        assertEquals(listOf(file), result.files)
        assertNull(TaskCheckpoint.resume(f, "key", "other", null, null))
        TaskCheckpoint.delivered(f, "run")
        assertTrue(TaskCheckpoint.completed(f, "run"))
        assertThrows(TaskCheckpoint.Delivered::class.java) { TaskCheckpoint.resume(f, "key", "run", null, null) }
    }

    @Test fun disconnectedBilledStreamKeepsVisibleTextAndIsNotRetried() = runBlocking {
        var billed = 0.0
        var attempts = 0
        val agent = Agent({ _, _ -> flow {
            attempts++
            emit(StreamEvent.Text("", "半份报告"))
            emit(StreamEvent.Usage(100, 12, exactCost = 0.125))
            throw IOException("synthetic disconnect")
        } })
        val error = runCatching {
            agent.run(mutableListOf(), null, { 2 }, { _, _ -> error("no tools") },
                onUsage = { billed += it.exactCost!! }, avoidUncertainReplay = true)
        }.exceptionOrNull()
        assertTrue(error is TaskCheckpoint.Blocked)
        assertEquals(1, attempts)
        assertEquals(0.125, billed, 0.0)
        assertEquals("半份报告", agent.content.toString())
        assertTrue(safeToResend(UnknownHostException()))
        assertTrue(safeToResend(ApiException("rate limited", 429)))
        assertFalse(safeToResend(SocketTimeoutException()))
        assertFalse(safeToResend(ApiException("gateway", 503)))
    }

    @Test fun existingRepliesAreNotGuessedAndInterruptedToolsRequireReview() {
        val original = ChatMessage(role = "assistant", content = "半份报告", cost = 0.125, tokens = 112,
            trail = listOf("tool-result"), plan = listOf(PlanItem("整理", "doing")), files = listOf(file),
            searches = listOf(SearchRecord("生成文件", pending = true)))
        assertSame(original, original.recoverReply(ExitKind.SYSTEM))
        val interrupted = original.copy(replyStage = "tool").recoverReply(ExitKind.USER)
        assertEquals("review", interrupted.replyStage)
        assertFalse(interrupted.searches.single().pending)
        assertTrue(interrupted.error!!.contains(ExitKind.USER.label))
        assertEquals(original, interrupted.copy(error = null, replyStage = "", searches = original.searches))
        assertSame(interrupted, interrupted.recoverReply(ExitKind.SYSTEM))
        assertEquals("interrupted", original.copy(replyStage = "paused").recoverReply(ExitKind.SYSTEM).replyStage)
    }

    @Test fun exitReasonAndOptInAreBothRequired() {
        assertEquals(ExitKind.SYSTEM, RecoveryPolicy.classify(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals(ExitKind.USER, RecoveryPolicy.classify(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertEquals(ExitKind.UPGRADE, RecoveryPolicy.classify(ApplicationExitInfo.REASON_PACKAGE_UPDATED))
        assertEquals(ExitKind.UNKNOWN, RecoveryPolicy.classify(ApplicationExitInfo.REASON_CRASH))
        for (exit in ExitKind.entries) {
            assertFalse(RecoveryPolicy.canResume(exit, false))
            assertEquals(exit == ExitKind.SYSTEM, RecoveryPolicy.canResume(exit, true))
        }
    }
}
