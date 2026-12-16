package com.jack.ai.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.jack.ai.data.StudioAiLedger.Result.*
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
class StudioAiLedgerTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()

    @Test fun unknownChargesSurviveReopenAndDuplicateIdsStayBlockedAcrossUtcDays() {
        var now = 86_400_000L - 1
        fun open() = StudioAiLedger(ctx) { now }
        assertEquals(RESERVED, open().reserve("app", "pending", 900, 1000))
        assertEquals(BUDGET, open().reserve("app", "new", 101, 1000))
        assertEquals(DUPLICATE, open().reserve("app", "pending", 100, 1000))
        assertEquals(RESERVED, open().reserve("app", "new", 100, 1000))
        open().finish("app", "new", 70, 29, 7)
        open().finish("app", "new", 0, 10, 1)
        assertEquals(StudioAiLedger.Usage(29, 7, 1, 1), open().usage("app"))
        assertEquals(StudioAiLedger.Usage(0, 0, 0, 0), open().usage("other"))
        assertEquals(970L, open().spent("app"))
        now++
        assertEquals(0L, open().spent("app"))
        assertEquals(DUPLICATE, open().reserve("app", "pending", 900, 1000))
        assertEquals(RESERVED, open().reserve("app", "today", 1000, 1000))
        open().finish("app", "pending", 500, 53, 6)
        open().finish("app", "today", null, 61, 0)
        assertEquals(StudioAiLedger.Usage(61, 0, 1, 0), open().usage("app"))
        assertEquals(1000L, open().spent("app"))
        now--
        assertEquals(BUDGET, open().reserve("app", "rollback", 1, 1000))
    }

    @Test fun unreadableLedgerCannotBeRecreatedAsAnEmptyAllowance() {
        val file = File(ctx.noBackupFilesDir, "studio-ai.db")
        val broken = ByteArray(512) { 42 }
        file.writeBytes(broken)
        val attempt = runCatching { StudioAiLedger(ctx).reserve("app", "request", 10) }
        assertTrue(attempt.isFailure)
        assertArrayEquals(broken, file.readBytes())
    }

    @Test fun concurrentReservationsCannotExceedEitherHostLimit() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            fun batch(apps: List<String>, request: (Int) -> String) = apps.mapIndexed { i, app ->
                pool.submit<StudioAiLedger.Result> {
                    StudioAiLedger(ctx).reserve(app, request(i), StudioAiLedger.APP_DAILY_MICROS, Long.MAX_VALUE)
                }
            }.map { it.get() }
            val same = batch(List(4) { "app" }) { "one" }
            assertEquals(1, same.count { it == RESERVED })
            assertEquals(3, same.count { it == DUPLICATE })
            assertEquals(BUDGET, StudioAiLedger(ctx).reserve("app", "other", 1))
            val distinct = batch(List(8) { "game$it" }) { "one" }
            assertEquals(4, distinct.count { it == RESERVED })
            assertEquals(4, distinct.count { it == BUDGET })
            assertEquals(StudioAiLedger.GLOBAL_DAILY_MICROS, StudioAiLedger(ctx).spent())
        } finally { pool.shutdownNow() }
    }
}
