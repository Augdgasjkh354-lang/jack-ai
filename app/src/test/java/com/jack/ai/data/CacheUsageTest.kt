package com.jack.ai.data

import com.jack.ai.ui.cacheRate
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class CacheUsageTest {
    @Test fun oldTotalsStillLoadAndOnlyMeasuredInputsCountTowardTheHitRate() {
        val old = Json.decodeFromString(UsageDay.serializer(),
            """{"date":"2026-12-14","model":"flash","prompt":9000,"cacheHit":4000,"hitKnown":true,"cost":2.0,"costed":true}""")
        assertEquals(4000L, old.cacheHit)
        assertEquals(2.0, old.costYuan()!!, 0.0)
        assertEquals("未提供", cacheRate(old.cacheSample, old.prompt))
        val measured = CacheSample().add(1000, 900).add(9000, null).add(9000, 9001)
        assertEquals("90.00%（覆盖 10.00%）", cacheRate(old.cacheSample + measured, old.prompt + 1000))
        assertEquals("0.00%", cacheRate(CacheSample().add(1000, 0), 1000))
        assertEquals(null, UsageRecord(0, "flash", prompt = 1000, hit = 0).reportedHit)
        assertEquals(0, UsageRecord(0, "flash", prompt = 1000, hit = 0, reported = true).reportedHit)
    }
}
