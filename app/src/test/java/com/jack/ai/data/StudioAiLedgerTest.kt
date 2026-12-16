package com.jack.ai.data

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.jack.ai.data.StudioAiLedger.Result.*
import com.jack.ai.data.StudioAiLedger.State
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
class StudioAiLedgerTest {
    private val ctx = ApplicationProvider.getApplicationContext<Application>()
    private val file get() = File(ctx.noBackupFilesDir, "studio-ai.db")

    @Test fun snapshotsSeparateEstimatedExactAndUnknownAcrossUtcDaysAndApps() {
        var now = LocalDate.parse("2026-12-01").toEpochDay() * 86_400_000L - 1
        fun open() = StudioAiLedger(ctx) { now }
        assertEquals(StudioAiLedger.Snapshot(), open().statistics().today)
        assertFalse(file.exists())

        assertEquals(RESERVED, open().reserve("app", "pending", 900, 1000))
        assertTrue(open().markDispatched("app", "pending"))
        assertEquals(BUDGET, open().preflight("app", "new", 101, 1000).block)
        assertEquals(100L, open().preflight("app", "new", 101, 1000).appRemainingMicros)
        assertEquals(DUPLICATE, open().preflight("app", "pending", 100, 1000).block)
        assertEquals(RESERVED, open().reserve("app", "new", 100, 1000))
        assertFalse(open().finish("app", "new", 70, 29, 7)) // 尚未越过发送标记，不能结算。
        assertTrue(open().markDispatched("app", "new"))
        assertTrue(open().finish("app", "new", 70, 29, 7))
        assertFalse(open().finish("app", "new", 0, 10, 1))
        val yesterday = open().statistics().today
        assertEquals(70L, yesterday.estimatedMicros)
        assertEquals(1L, yesterday.estimatedCalls)
        assertEquals(900L, yesterday.ambiguousMicros)
        assertEquals(970L, yesterday.totalMicros)
        assertEquals(StudioAiLedger.Usage(29, 7, 1, 1), yesterday.usage)
        assertEquals(StudioAiLedger.Snapshot(), open().daySnapshot("other"))

        now++
        assertEquals(0L, open().spent("app"))
        assertEquals(DUPLICATE, open().reserve("app", "pending", 900, 1000))
        assertEquals(RESERVED, open().reserve("app", "today", 1000, 1000))
        assertTrue(open().markDispatched("app", "today"))
        assertTrue(open().finish("app", "pending", 500, 53, 6, providerReportedCost = true))
        assertTrue(open().finish("app", "today", null, 61, 0)) // 用量明确，费用仍未知。
        assertFalse(open().markNotSent("app", "today", allowDispatched = true))
        assertEquals(StudioAiLedger.Usage(61, 0, 1, 0), open().usage("app"))
        assertEquals(1000L, open().daySnapshot("app").ambiguousMicros)
        val stats = open().statistics()
        assertEquals(LocalDate.parse("2026-12-01"), stats.utcToday)
        assertEquals(stats.today, stats.month) // 跨日结算仍归到发起的上月。
        val day = stats.utcToday.toEpochDay()
        val settledYesterday = open().periodSnapshot(day - 1, day)
        assertEquals(70L, settledYesterday.estimatedMicros)
        assertEquals(500L, settledYesterday.settledMicros)
        assertEquals(1L, settledYesterday.chargedCalls)
        assertEquals(0L, settledYesterday.ambiguousMicros)

        now--
        assertEquals(BUDGET, open().reserve("app", "rollback", 1, 1000))
        assertEquals(stats.utcToday, open().statistics().utcToday)
    }

    @Test fun onlyConfirmedNotSentReleasesBudgetAndNoKeysBecomeReplayable() {
        val first = StudioAiLedger(ctx, "process-one")
        val stillFirst = StudioAiLedger(ctx, "process-one")
        assertEquals(RESERVED, first.reserve("app", "preparing", 600, 1000))
        assertEquals(RESERVED, first.reserve("app", "unknown", 200, 1000))
        assertTrue(first.markDispatched("app", "unknown"))
        assertFalse(first.markDispatched("app", "unknown"))
        assertFalse(first.markNotSent("app", "unknown"))
        assertEquals(RESERVED, first.reserve("app", "not-written", 200, 1000))
        assertTrue(first.markDispatched("app", "not-written"))
        assertTrue(first.markNotSent("app", "not-written", allowDispatched = true))
        assertEquals(RESERVED, first.reserve("app", "confirmed-zero", 100, 1000))
        assertTrue(first.markDispatched("app", "confirmed-zero"))
        assertTrue(first.finish("app", "confirmed-zero", 0, 25, 0, providerReportedCost = true))
        assertEquals(State.SETTLED, first.receipt("app", "confirmed-zero")?.state)
        assertFalse(first.preflight("app", "confirmed-zero", 1).receipt!!.possibleCharge)
        assertEquals(600L, stillFirst.daySnapshot("app").reservedMicros)
        assertFalse(stillFirst.receipt("app", "preparing")!!.possibleCharge)

        val restart = StudioAiLedger(ctx, "process-two")
        val after = restart.daySnapshot("app")
        assertEquals(0L, after.reservedMicros)
        assertEquals(200L, after.ambiguousMicros)
        assertEquals(2L, after.notSentCalls)
        assertEquals(1L, after.chargedCalls)
        for (key in listOf("preparing", "not-written")) {
            val duplicate = restart.preflight("app", key, 1)
            assertEquals(DUPLICATE, duplicate.block)
            assertEquals(State.NOT_SENT, duplicate.receipt?.state)
            assertFalse(duplicate.receipt!!.possibleCharge)
            assertFalse(restart.markDispatched("app", key))
        }
        assertEquals(DUPLICATE, restart.reserve("app", "unknown", 100))
        assertTrue(restart.receipt("app", "unknown")!!.possibleCharge)
        assertFalse(restart.markNotSent("app", "unknown", allowDispatched = true))
        assertEquals(RESERVED, restart.reserve("app", "new-action", 800, 1000))
    }

    @Test fun legacyRowsKeepAmountsUsageAndKeysWithoutInventingASettlement() {
        val day = LocalDate.parse("2026-12-01").toEpochDay()
        fun digest(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        )
        SQLiteDatabase.openOrCreateDatabase(file.path, null).use { db ->
            db.execSQL("CREATE TABLE calls(app TEXT NOT NULL, request TEXT NOT NULL, day INTEGER NOT NULL, " +
                "micros INTEGER NOT NULL, settled INTEGER NOT NULL, prompt INTEGER, completion INTEGER, " +
                "PRIMARY KEY(app, request)) WITHOUT ROWID")
            db.execSQL("CREATE INDEX calls_day ON calls(day, app)")
            db.version = 1
            db.execSQL("INSERT INTO calls VALUES(?,?,?,?,?,?,?)", arrayOf(digest("app"), digest("pending"), day, 400, 0, null, null))
            db.execSQL("INSERT INTO calls VALUES(?,?,?,?,?,?,?)", arrayOf(digest("other"), digest("limited"), day, 370, 1, 91, 0))
            db.execSQL("INSERT INTO calls VALUES(?,?,?,?,?,?,?)", arrayOf(digest("app"), digest("not-sent"), day, 0, 1, null, null))
        }
        val ledger = StudioAiLedger(ctx) { day * 86_400_000L }
        val stats = ledger.statistics()
        assertEquals(770L, stats.today.ambiguousMicros)
        assertEquals(2L, stats.today.ambiguousCalls)
        assertEquals(1L, stats.today.notSentCalls)
        assertEquals(0L, stats.today.estimatedMicros)
        assertEquals(StudioAiLedger.Usage(91, 0, 1, 2), stats.today.usage)
        assertEquals(400L, ledger.daySnapshot("app").ambiguousMicros)
        assertEquals(State.DISPATCHED, ledger.receipt("app", "pending")?.state)
        assertEquals(State.DISPATCHED, ledger.receipt("other", "limited")?.state)
        assertEquals(State.NOT_SENT, ledger.receipt("app", "not-sent")?.state)
        assertEquals(DUPLICATE, ledger.reserve("app", "pending", 10))
        assertEquals(DUPLICATE, ledger.reserve("other", "limited", 10))
        assertEquals(DUPLICATE, ledger.reserve("app", "not-sent", 10))
        assertFalse(ledger.markNotSent("app", "pending", allowDispatched = true))
        assertNull(ledger.receipt("app", "limited"))
        assertEquals(RESERVED, ledger.reserve("app", "after-update", 10))
    }

    @Test fun unreadableLedgerCannotBeRecreatedAsAnEmptyAllowance() {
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
            assertNull(StudioAiLedger(ctx).preflight("app", "one", StudioAiLedger.APP_DAILY_MICROS).block)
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
