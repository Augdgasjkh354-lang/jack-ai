package com.jack.ai.data.background

import com.jack.ai.tools.TaskCheckpoint
import java.io.File
import kotlin.random.Random
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackgroundOvernightTest {
    @get:Rule val tmp = TemporaryFolder()

    /** 八小时是虚拟时间。模拟状态丢失后从磁盘重入，不等于杀过 Android 进程或实测过电耗。 */
    @Test fun interruptedRunsKeepReceiptsAndNeverBypassPowerOrStopPolicy() {
        val random = Random(6306)
        val minutes = 1..480
        val switches = minutes.shuffled(random).take(50).toSet()
        val interruptions = minutes.shuffled(random).take(100).toSet()
        val phases = List(100) { it % 5 }.shuffled(random)
        val prefs = BackgroundPrefs(autoResume = true, allowMetered = false)
        val start = System.currentTimeMillis() - 480 * 60_000L
        var changes = 0
        var stops = 0
        var allowed = 0
        val reenter = mutableListOf<() -> Unit>()
        for (minute in minutes) {
            if (minute in switches) changes++
            // 非计费网络 → 计费网络 → 断网。交错熄屏、低电、过热，另检查未知退出和用户停止。
            val s = BackgroundSignals(
                interactive = minute % 7 == 0, batteryPercent = if (minute % 11 == 0) 10 else 60,
                charging = false, powerSave = false, thermalStatus = if (minute % 19 == 0) 3 else 0,
                connected = changes % 3 != 2, metered = changes % 3 == 1,
            )
            val d = BackgroundPolicy.decide(prefs, s)
            assertTrue(d.wakeMillis in 0L..20 * 60_000L)
            if (s.interactive) assertEquals(0L, d.wakeMillis)
            if (!s.interactive && (minute % 11 == 0 || minute % 19 == 0)) {
                assertEquals(0L, d.wakeMillis)
                assertFalse(d.allowNetwork)
            }
            if (changes % 3 != 0) assertFalse(d.allowNetwork)
            if (!d.allowNetwork) assertFalse(d.mayResume)
            assertFalse(RecoveryPolicy.canResume(ExitKind.USER, d.mayResume))
            assertFalse(RecoveryPolicy.canResume(ExitKind.UNKNOWN, d.mayResume))
            assertEquals(d.mayResume, RecoveryPolicy.canResume(ExitKind.SYSTEM, d.mayResume))
            if (d.mayResume) allowed++
            if (minute !in interruptions) continue
            val phase = phases[stops]
            val run = "lane-${stops % 10}:run-${stops++}"
            val key = TaskCheckpoint.keyOf(run)
            val file = TaskCheckpoint.file(tmp.root, run)
            val at = start + minute * 60_000L
            val spent = minute / 100.0
            val call = buildJsonObject {
                put("role", "assistant")
                put("tool_calls", buildJsonArray { add(buildJsonObject {
                    put("id", run)
                    put("function", buildJsonObject { put("name", "send_email"); put("arguments", "{}") })
                }) })
            }
            val done = buildJsonObject { put("role", "tool"); put("tool_call_id", run); put("content", "ok") }
            val history = listOf(call, done)
            TaskCheckpoint.save(file, key, when (phase) {
                1 -> emptyList() // 请求已发，费用未知
                2, 3 -> listOf(call) // 不可逆操作没有结果
                else -> history
            }, spent, now = at, run = run, requesting = phase == 1)
            if (phase == 3) {
                // 结果提交写失败：不可把上次意图覆盖掉或当作新任务。
                assertTrue(File(file.path + ".tmp").mkdir())
                assertThrows(TaskCheckpoint.Blocked::class.java) {
                    TaskCheckpoint.save(file, key, history, spent, now = at, run = run)
                }
            }
            if (phase == 4) TaskCheckpoint.delivered(file, run)
            reenter += {
                fun read() = TaskCheckpoint.resume(TaskCheckpoint.file(tmp.root, run), key, run, null, null)
                when (phase) {
                    0 -> {
                        val saved = requireNotNull(read())
                        assertEquals(history, saved.messages)
                        assertEquals(spent, saved.spent, 0.0)
                        assertThrows(TaskCheckpoint.Blocked::class.java) { saved.guardReplay(call) }
                    }
                    4 -> assertThrows(TaskCheckpoint.Delivered::class.java) { read() }
                    else -> assertThrows(TaskCheckpoint.Blocked::class.java) { read() }
                }
                Unit
            }
        }
        assertTrue(allowed in 1 until minutes.last)
        assertEquals(50, changes)
        assertEquals(100, stops)
        reenter.shuffled(random).forEach { it() }
    }
}
