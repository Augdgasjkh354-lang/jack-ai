package com.jack.ai.ui

import com.jack.ai.data.StudioAiLedger
import com.jack.ai.data.UsageDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsageAccountingTest {
    @Test fun unpricedIsNotZeroAndReferenceDoesNotBecomeSpend() {
        val unpriced = UsageDay("2026-12-16", "c:api:gpt-6.3-astra", requests = 2,
            costed = true, unpriced = 2, apiReferenceUsd = 3.0, apiReferenceRequests = 2)
        val exactZero = UsageDay("2026-12-16", "c:plan:gpt-6.3-astra", requests = 1, costed = true)
        val partial = unpriced.copy(cost = 0.75, requests = 3)

        assertEquals("暂无记录", summarizeUsageCost(emptyList()).amountText)
        val missing = summarizeUsageCost(listOf(unpriced))
        assertNull(missing.recordedYuan)
        assertEquals("未计价", missing.amountText)
        assertTrue(missing.hasUnpriced)
        assertEquals("¥0", summarizeUsageCost(listOf(exactZero)).amountText)
        val mixed = summarizeUsageCost(listOf(partial, exactZero, unpriced))
        assertEquals("¥0.75", mixed.amountText)
        assertEquals(4L, mixed.unpricedCalls)
    }

    @Test fun studioDistinguishesProviderZeroEstimateAndUnresolvedHolds() {
        val snapshot = StudioAiLedger.Snapshot(
            settledMicros = 0, estimatedMicros = 1, reservedMicros = 900_000, ambiguousMicros = 300_000,
            chargedCalls = 1, estimatedCalls = 1, reservedCalls = 1, ambiguousCalls = 1,
            notSentCalls = 1, usage = StudioAiLedger.Usage(61, 0, 1, 4),
        )
        assertEquals(listOf(
            "服务方回报费用 ¥0 · 1 笔",
            "本机估算费用 ¥0.000001 · 1 笔",
            "未决预留 ¥1.2 · 2 笔（不代表扣款）",
            "已取得用量 1/4 笔 · 61 Token",
            "确认未发送 1 笔",
        ), snapshot.accountingLines())
        val heldOnly = snapshot.copy(estimatedMicros = 0, estimatedCalls = 0, chargedCalls = 0,
            notSentCalls = 0, usage = StudioAiLedger.Usage(0, 0, 0, 2)).accountingLines()
        assertFalse(heldOnly.any { "费用" in it })
        assertEquals("已取得用量 0/2 笔", heldOnly.last())
    }
}
