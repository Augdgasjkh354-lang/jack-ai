package com.jack.ai

import com.jack.ai.data.background.BackgroundBlock
import com.jack.ai.data.background.ExitKind
import com.jack.ai.data.integrations.RemoteLink
import com.jack.ai.data.integrations.RemotePermit
import com.jack.ai.data.integrations.RemoteSequence
import com.jack.ai.data.integrations.RemoteStandby
import com.jack.ai.data.integrations.remoteMayRestart
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RemotePollPolicyTest {
    @Test fun stopsFastPollingWhenIdleLockedOrPolicyBlocksNetwork() {
        assertEquals(2_000L, remotePollDelay(0, busy = true, interactive = false, allowNetwork = true, elapsed = 0))
        assertEquals(15_000L, remotePollDelay(0, busy = false, interactive = false, allowNetwork = true, elapsed = 0))
        assertEquals(60_000L, remotePollDelay(0, busy = true, interactive = false, allowNetwork = false, elapsed = 0))
        assertEquals(30_000L, remotePollDelay(100, busy = true, interactive = false, allowNetwork = true, elapsed = 0))
        assertEquals(250L, remotePollDelay(0, false, false, true, 51_000L))
    }

    @Test fun slowProcessingDoesNotMoveTheLegacyHeartbeatAndUnconfirmedStatesNeverBecomeOnline() {
        // 同一个假时钟：上行 0–8 秒、站点处理和回包 0–4 秒、调度迟到 0–4 秒。
        var start = 0L
        var previousReceipt = 0L
        repeat(1920) { i ->
            val outbound = (i * 613L) % 8001
            val processing = (i * 103L) % 4001
            val elapsed = outbound + processing
            val received = start + outbound
            assertTrue(received - previousReceipt < 30_000L)
            previousReceipt = received
            val next = start + elapsed + remotePollDelay(0, false, false, true, elapsed)
            assertEquals(start + 15_000L, next)
            start = next + (i * 107L) % 4001
        }
        assertEquals(RemoteLink.ONLINE, remoteFreshLink(RemoteLink.ONLINE, 0, 29_999))
        assertEquals(RemoteLink.STALE, remoteFreshLink(RemoteLink.ONLINE, 0, 30_000))
        assertEquals(RemoteLink.STALE, remoteFreshLink(RemoteLink.ONLINE, 0, 55_000))
        assertEquals(RemoteLink.NETWORK, remoteBlockedLink(BackgroundBlock.NETWORK))
        assertEquals(RemoteLink.PAUSED, remoteBlockedLink(BackgroundBlock.SCREEN_OFF))
        assertEquals(RemoteLink.RESTRICTED, remoteBlockedLink(BackgroundBlock.HOT))
        for (state in RemoteLink.entries - RemoteLink.ONLINE) assertEquals(state, remoteFreshLink(state, 10, 11))
    }

    @Test fun onlyExplicitMatchingStandbyCanResumeAndRestartNeverReusesAnOldHeartbeat() {
        val dir = Files.createTempDirectory("remote-test").toFile()
        try {
            val grant = RemoteStandby(dir)
            fun current() = RemoteStandby(dir).read("fixture", "key").permit
            assertFalse(remoteMayRestart(current(), true, ExitKind.SYSTEM))
            assertTrue(grant.write(RemotePermit.STANDBY, "fixture", "key"))
            assertTrue(grant.read("fixture", "key").since > 0L)
            assertEquals(RemotePermit.OFF, grant.read("fixture", "changed").permit)
            assertTrue(remoteMayRestart(current(), true, ExitKind.SYSTEM))
            assertFalse(remoteMayRestart(current(), false, ExitKind.SYSTEM))
            for (reason in ExitKind.entries - ExitKind.SYSTEM) assertFalse(remoteMayRestart(current(), true, reason))
            val seq = RemoteSequence(dir)
            val first = seq.next()
            assertTrue(seq.next() > first)
            val recreated = RemoteSequence(dir)
            assertTrue(recreated.next() > first + 1)
            recreated.observe(1_000_000L)
            assertEquals(1_000_001L, recreated.next())
            assertTrue(grant.write(RemotePermit.OFF))
            assertFalse(remoteMayRestart(current(), true, ExitKind.SYSTEM))
            assertTrue(grant.write(RemotePermit.STANDBY, "fixture", "key"))
            File(dir, "remote-permit.tmp").mkdir()
            assertFalse(grant.write(RemotePermit.OFF))
            assertEquals(RemotePermit.OFF, current())
        } finally { dir.deleteRecursively() }
    }
}
