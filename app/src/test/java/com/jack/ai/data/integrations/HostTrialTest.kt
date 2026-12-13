package com.jack.ai.data.integrations

import com.jack.ai.data.background.ExitKind
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipInputStream

class HostTrialTest {
    @get:Rule val folder = TemporaryFolder()
    private val vitals = TrialVitals(TrialNetwork.WIFI, mapOf(TrialMetric.BATTERY to 72))
    private val wall = 1790000000000L

    @Test fun missingIntervalsAndRebootsNeverBecomeScreenOrOnlineTime() {
        val log = HostTrialLog(folder.root)
        assertFalse(log.start(31, 0, 4, wall, true, vitals))
        assertTrue(log.start(30, 0, 4, wall, true, vitals))
        log.observe(30_000, wall + 30_000, true, pulse = true, latency = 113) { vitals }
        log.observe(60_000, wall - 60_000, true, pulse = false, latency = 300) { vitals }
        val recovered = HostTrialLog(folder.root)
        recovered.reopen(600_000, 4, wall + 600_000) { ExitKind.SYSTEM }
        recovered.observe(610_000, wall + 610_000, true, pulse = true, latency = 152) { vitals }
        recovered.observe(620_000, wall + 620_000, true, pulse = true, latency = 77) { vitals }
        val s = recovered.summary(620_000)!!
        assertEquals(70_000L, s.screenOffMs)
        assertEquals(580_000L, s.maxGapMs)
        assertEquals(1, s.restarts)
        assertEquals(3, s.successes)
        assertEquals(4, s.attempts)
        assertEquals(152L, s.p95Ms)
        assertEquals(1, s.history.count { "时间发生跳变" in it })
        val rebooted = HostTrialLog(folder.root)
        rebooted.reopen(1_000_000, 5, wall + 1_000_000) { error("跨启动周期不猜退出原因") }
        val cut = rebooted.summary(1_000_000)!!
        assertFalse(cut.running)
        assertEquals(600_000L, cut.elapsedMs)
        assertTrue(cut.lastEvent.contains("中断"))
    }

    @Test fun exportIsBoundedAndExcludesLogsAndLateProbes() {
        val log = HostTrialLog(folder.root)
        assertTrue(log.start(30, 0, 7, wall, true, vitals))
        log.observe(500, wall + 500, true, HostTrialEvent.USER_STOP) { vitals }
        assertFalse(log.active(600))
        File(folder.root, "private").writeText("secret-key cookie https://private/ 消息正文")
        assertTrue(log.start(30, 1000, 7, wall + 1000, true, vitals))
        log.observe(1500, wall + 1500, true, probe = true, queuedAt = 490) { vitals }
        repeat(1500) { i ->
            val at = (i + 2) * 1000L
            log.observe(at, wall + at, true, HostTrialEvent.NETWORK, pulse = true, latency = 500, probe = i % 2 == 0) { vitals }
        }
        log.pending(1_501_000, 2)
        log.observe(1_801_001, wall + 1_801_001, true, pulse = true, latency = 50, probe = true) { vitals }
        val s = log.summary(3_000_000)!!
        assertFalse(s.running)
        assertEquals(1_800_000L, s.elapsedMs)
        assertEquals(1_500_000L, s.screenOffMs)
        assertEquals(1500, s.attempts)
        assertEquals(300_000L, s.maxGapMs)
        val bytes = log.archive(3_000_000)!!
        assertTrue(bytes.size in 1 until 10_000_000)
        val files = mutableMapOf<String, String>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val next = zip.nextEntry ?: break
                files[next.name] = String(zip.readBytes())
            }
        }
        assertEquals(setOf("report.txt", "events.csv", "resources.csv", "pickup-latency.csv"), files.keys)
        assertTrue(files.getValue("events.csv").trim().lines().size <= 65)
        assertTrue("750 / 1500" in files.getValue("report.txt"))
        assertTrue("台账待核对数：2" in files.getValue("report.txt"))
        assertTrue("未独立核验 1800000 ms" in files.getValue("report.txt"))
        for (secret in listOf("secret-key", "cookie", "https://", "消息正文", wall.toString(), folder.root.path)) {
            assertTrue(files.values.none { secret in it })
        }
    }

    @Test fun failedCheckpointsLeavePriorStateAndCannotRearmAStoppedTrial() {
        val log = HostTrialLog(folder.root)
        assertTrue(log.start(4320, 0, 1, wall, true, vitals))
        val file = File(folder.root, "host-trial-v1")
        val original = file.readText()
        // 让临时检查点不可写，模拟存储异常。原记录仍可读，取消标记独立生效。
        val block = File(folder.root, "host-trial-v1.tmp").apply { mkdir() }
        File(block, "busy").writeText("无法替换")
        log.observe(60_000, wall + 60_000, true, pulse = false) { vitals }
        assertFalse(log.summary(60_000)!!.saved)
        assertFalse(log.stop(65_000))
        assertFalse(log.active(66_000))
        assertEquals(original, file.readText())
        assertNotNull(log.archive(66_000))
        val recovered = HostTrialLog(folder.root)
        recovered.reopen(70_000, 1, wall + 70_000) { ExitKind.SYSTEM }
        assertFalse(recovered.active(70_000))
    }
}
