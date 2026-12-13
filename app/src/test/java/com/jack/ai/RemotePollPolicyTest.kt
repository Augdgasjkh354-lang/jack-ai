package com.jack.ai

import org.junit.Assert.assertEquals
import org.junit.Test

class RemotePollPolicyTest {
    @Test fun stopsFastPollingWhenIdleLockedOrPolicyBlocksNetwork() {
        assertEquals(2_000L, remotePollDelay(0, busy = true, interactive = false, allowNetwork = true))
        assertEquals(30_000L, remotePollDelay(0, busy = false, interactive = false, allowNetwork = true))
        assertEquals(60_000L, remotePollDelay(0, busy = true, interactive = false, allowNetwork = false))
        assertEquals(30_000L, remotePollDelay(100, busy = true, interactive = false, allowNetwork = true))
    }
}
