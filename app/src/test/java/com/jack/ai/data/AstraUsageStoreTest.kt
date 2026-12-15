package com.jack.ai.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AstraUsageStoreTest {
    @Test fun apiReferenceIsPerRequestAndNeverOverridesPaidOrSubscriptionCost() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = Store(app)
        val model = "gpt-6.3-astra"
        val plan = Endpoint("https://api.openai.com/v1", "", model, false, true, true,
            key = customModelKey("plan", model), price = CHATGPT_PRICE, chatgpt = true)
        val custom = plan.copy(key = customModelKey("service", model), price = Price(1.0, 2.0, 3.0), chatgpt = false)
        // 当天合计超过 272k，但两次均为短上下文。未上报缓存命中时按普通价估，不能当作已测零命中。
        assertEquals(0.0, store.addUsage(plan, 200_000, null, 0)!!, 0.0)
        assertEquals(0.0, store.addUsage(plan, 200_000, 100_000, 0)!!, 0.0)
        assertEquals(0.3, store.addUsage(custom, 200_000, 100_000, 0)!!, 1e-9)
        assertEquals(1.25, store.addUsage(custom, 300_000, 0, 0, exact = 1.25)!!, 0.0)
        val back = Store(app)
        val days = back.loadUsage()
        val sub = days.filter { it.model == plan.key }
        assertEquals(0.0, sub.sumOf { it.costYuan()!! }, 0.0)
        assertEquals(2, sub.sumOf { it.apiReferenceRequests })
        assertEquals(2.44, sub.sumOf { it.apiReferenceUsd }, 1e-9)
        val paid = days.filter { it.model == custom.key }
        assertEquals(1.55, paid.sumOf { it.costYuan()!! }, 1e-9)
        assertEquals(5.64, paid.sumOf { it.apiReferenceUsd }, 1e-9)
        val rows = back.recentRequests()
        assertNull(rows.first { it.model == plan.key }.reportedHit)
        assertEquals(4.8, rows.last { it.model == custom.key }.apiReferenceUsd!!, 1e-9)
    }
}
