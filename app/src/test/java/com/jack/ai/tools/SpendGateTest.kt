package com.jack.ai.tools

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpendGateTest {
    @Test fun asksAtLimitAndMovesItOnWhenAllowed() = runBlocking {
        val asked = mutableListOf<Double>()
        val gate = SpendGate(4.0) { _, over -> asked += over; true }
        gate.add(3.5)
        assertNull(gate.check())
        gate.add(1.0)
        assertNull(gate.check())
        // 同意以后下一道关在 4.5 + 4 = 8.5，不到不再问
        gate.add(3.0)
        assertNull(gate.check())
        gate.add(1.0)
        assertNull(gate.check())
        assertEquals(listOf(4.0, 8.5), asked)
    }

    @Test fun refusedStaysStoppedWithoutAskingAgain() = runBlocking {
        var asks = 0
        val gate = SpendGate(1.0) { _, _ -> asks++; false }
        gate.add(1.0)
        assertEquals(SpendGate.STOP, gate.check())
        assertEquals(SpendGate.STOP, gate.check())
        assertEquals(1, asks)
    }

    @Test fun resumeKeepsSpendAndNextLimit() = runBlocking {
        val gate = SpendGate(4.0) { _, _ -> true }
        gate.add(4.5)
        assertNull(gate.check())

        val resumed = SpendGate(4.0, gate.progress) { spent, over ->
            assertEquals(8.5, spent, 0.0)
            assertEquals(8.5, over, 0.0)
            false
        }
        resumed.add(4.0)
        assertEquals(SpendGate.STOP, resumed.check())
    }

    @Test fun noLimitNeverAsks() = runBlocking {
        val gate = SpendGate(0.0) { _, _ -> error("不该问") }
        gate.add(1_000.0)
        assertNull(gate.check())
    }
}
