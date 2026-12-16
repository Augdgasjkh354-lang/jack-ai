package com.jack.ai.data

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Base64
import java.util.UUID

/**
 * 工作室 AI 的本机调用账。逐次授权后预占，持久标记可能发出后才联网。
 * 只有确认未发的请求退回预算。所有编号都保留防止重发，不随存档回滚。
 */
internal class StudioAiLedger(
    ctx: Context,
    private val processOwner: String = thisProcess,
    private val now: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val APP_DAILY_MICROS = 2_000_000L
        const val GLOBAL_DAILY_MICROS = 10_000_000L
        private const val DAY_MS = 86_400_000L
        private val lock = Any()
        private val thisProcess = UUID.randomUUID().toString()

        // 用量跨账期汇总；异常大额也不能变成负余额或卡住其他账期的统计。
        private fun plus(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }

    enum class Result { RESERVED, DUPLICATE, BUDGET }
    enum class State(val db: Int) {
        PREPARED(0), DISPATCHED(1), ESTIMATED(2), SETTLED(3), NOT_SENT(4),
    }

    data class Usage(val promptTokens: Long, val completionTokens: Long, val reported: Long, val unreported: Long)

    data class Receipt(
        val state: State,
        val amountMicros: Long,
        val promptTokens: Int?,
        val completionTokens: Int?,
    ) {
        val possibleCharge: Boolean get() = when (state) {
            State.PREPARED, State.NOT_SENT -> false
            State.ESTIMATED, State.DISPATCHED -> true
            State.SETTLED -> amountMicros > 0
        }
    }

    data class Preflight(
        val block: Result?,
        val receipt: Receipt?,
        val appRemainingMicros: Long,
        val globalRemainingMicros: Long,
    )

    data class Snapshot(
        val settledMicros: Long = 0,
        val estimatedMicros: Long = 0,
        val reservedMicros: Long = 0,
        val ambiguousMicros: Long = 0,
        val chargedCalls: Long = 0,
        val estimatedCalls: Long = 0,
        val reservedCalls: Long = 0,
        val ambiguousCalls: Long = 0,
        val notSentCalls: Long = 0,
        val usage: Usage = Usage(0, 0, 0, 0),
    ) {
        val totalMicros: Long get() = plus(plus(settledMicros, estimatedMicros), plus(reservedMicros, ambiguousMicros))
    }

    data class Statistics(val utcToday: LocalDate, val today: Snapshot, val month: Snapshot)

    private val file = File(checkNotNull(ctx.noBackupFilesDir), "studio-ai.db")

    private fun digest(id: String): String {
        require(id.isNotBlank())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
        )
    }

    private fun SQLiteDatabase.createCalls() {
        execSQL("CREATE TABLE calls(app TEXT NOT NULL, request TEXT NOT NULL, day INTEGER NOT NULL, " +
            "micros INTEGER NOT NULL CHECK(micros >= 0), state INTEGER NOT NULL CHECK(state BETWEEN 0 AND 4), " +
            "owner TEXT, prompt INTEGER, completion INTEGER, PRIMARY KEY(app, request)) WITHOUT ROWID")
        execSQL("CREATE INDEX calls_day ON calls(day, app)")
        execSQL("CREATE INDEX calls_prepared ON calls(owner) WHERE state=${State.PREPARED.db}")
    }

    private fun SQLiteDatabase.migrate() {
        when (version) {
            0 -> createCalls()
            1 -> {
                // 旧账只区分“已结算”和“未结算”；即使显示已结算，金额也可能仍是预占。
                // 除明确未发的零额外，旧记录金额、用量和防重键全部保留，费用待核对。
                execSQL("DROP INDEX calls_day")
                execSQL("ALTER TABLE calls RENAME TO calls_v1")
                createCalls()
                execSQL("INSERT INTO calls(app,request,day,micros,state,prompt,completion) " +
                    "SELECT app,request,day,micros,CASE WHEN settled=1 AND micros=0 AND prompt IS NULL AND completion IS NULL " +
                    "THEN ${State.NOT_SENT.db} ELSE ${State.DISPATCHED.db} END,prompt,completion FROM calls_v1")
                execSQL("DROP TABLE calls_v1")
            }
            2 -> return
            else -> error("不支持的工作室 AI 调用账版本")
        }
        version = 2
    }

    private fun <T> transaction(block: SQLiteDatabase.() -> T): T = synchronized(lock) {
        // 默认损坏处理会删库再建，导致之前的预占和请求编号丢失。损坏时宁可停用联网。
        SQLiteDatabase.openOrCreateDatabase(file.path, null) { error("工作室 AI 调用账损坏，已停止请求") }.use { db ->
            db.execSQL("PRAGMA synchronous=FULL")
            db.beginTransaction()
            try {
                db.migrate()
                // 工作室只在主进程执行。新进程只能回收前一进程未越过发送标记的记录。
                db.execSQL("UPDATE calls SET state=${State.NOT_SENT.db},micros=0,owner=NULL " +
                    "WHERE state=${State.PREPARED.db} AND owner IS NOT ?", arrayOf(processOwner))
                val result = db.block()
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }
    }

    // 按接受预占时的 UTC 账期计费，时钟回拨不能再次开启更早的预算。
    private fun SQLiteDatabase.day() = maxOf(now() / DAY_MS,
        DatabaseUtils.longForQuery(this, "SELECT coalesce(max(day),0) FROM calls", null))

    private fun SQLiteDatabase.receipt(app: String, request: String) =
        rawQuery("SELECT state,micros,prompt,completion FROM calls WHERE app=? AND request=?", arrayOf(app, request)).use { row ->
            if (!row.moveToFirst()) return@use null
            Receipt(State.entries.first { it.db == row.getInt(0) }, row.getLong(1),
                row.getInt(2).takeUnless { row.isNull(2) }, row.getInt(3).takeUnless { row.isNull(3) })
        }

    fun receipt(appId: String, requestId: String): Receipt? = transaction { receipt(digest(appId), digest(requestId)) }

    private fun SQLiteDatabase.remaining(day: Long, app: String, dailyMicros: Long): Pair<Long, Long> =
        rawQuery("SELECT CAST(total(CASE WHEN app=? THEN micros ELSE 0 END) AS INTEGER), " +
            "CAST(total(micros) AS INTEGER) FROM calls WHERE day=?", arrayOf(app, day.toString())).use { row ->
            check(row.moveToFirst())
            (minOf(APP_DAILY_MICROS, dailyMicros) - row.getLong(0)).coerceAtLeast(0) to
                (GLOBAL_DAILY_MICROS - row.getLong(1)).coerceAtLeast(0)
        }

    /** 仅用于弹窗前减少无效确认；不代替获得同意后的原子预占。 */
    fun preflight(appId: String, requestId: String, maxMicros: Long, dailyMicros: Long = APP_DAILY_MICROS): Preflight {
        require(maxMicros > 0 && dailyMicros > 0)
        val app = digest(appId)
        val request = digest(requestId)
        return transaction {
            val receipt = receipt(app, request)
            val (appRemaining, globalRemaining) = remaining(day(), app, dailyMicros)
            val reason = when {
                receipt != null -> Result.DUPLICATE
                maxMicros > minOf(appRemaining, globalRemaining) -> Result.BUDGET
                else -> null
            }
            Preflight(reason, receipt, appRemaining, globalRemaining)
        }
    }

    fun reserve(appId: String, requestId: String, maxMicros: Long, dailyMicros: Long = APP_DAILY_MICROS): Result {
        require(maxMicros > 0 && dailyMicros > 0)
        val app = digest(appId)
        val request = digest(requestId)
        return transaction {
            if (receipt(app, request) != null) return@transaction Result.DUPLICATE
            val day = day()
            val (appRemaining, globalRemaining) = remaining(day, app, dailyMicros)
            if (maxMicros > minOf(appRemaining, globalRemaining)) return@transaction Result.BUDGET
            execSQL("INSERT INTO calls(app,request,day,micros,state,owner) VALUES(?,?,?,?,?,?)",
                arrayOf(app, request, day, maxMicros, State.PREPARED.db, processOwner))
            Result.RESERVED
        }
    }

    /** 先把发送标记落盘。返回 false 一律不能发出请求。 */
    fun markDispatched(appId: String, requestId: String): Boolean = transaction {
        update("calls", ContentValues().apply { put("state", State.DISPATCHED.db) },
            "app=? AND request=? AND owner=? AND state=${State.PREPARED.db}",
            arrayOf(digest(appId), digest(requestId), processOwner)) == 1
    }

    /** 已越过发送标记时，仅当运输层或调用顺序确认未发才能退还预占。编号仍保留。 */
    fun markNotSent(appId: String, requestId: String, allowDispatched: Boolean = false): Boolean = transaction {
        val phases = if (allowDispatched) "${State.PREPARED.db},${State.DISPATCHED.db}" else State.PREPARED.db.toString()
        update("calls", ContentValues().apply {
            put("state", State.NOT_SENT.db)
            put("micros", 0L)
            putNull("owner")
            putNull("prompt")
            putNull("completion")
        }, "app=? AND request=? AND owner=? AND state IN ($phases) AND prompt IS NULL AND completion IS NULL",
            arrayOf(digest(appId), digest(requestId), processOwner)) == 1
    }

    /** 结算修正原账期。不编造费用；只拿到可靠用量仍留预占，等待核对。 */
    fun finish(appId: String, requestId: String, actualMicros: Long?,
               promptTokens: Int? = null, completionTokens: Int? = null, providerReportedCost: Boolean = false): Boolean {
        require(actualMicros == null || actualMicros >= 0)
        val reported = promptTokens != null && completionTokens != null && promptTokens >= 0 && completionTokens >= 0
        if (actualMicros == null && !reported) return false
        return transaction {
            update("calls", ContentValues().apply {
                if (actualMicros != null) {
                    put("state", if (providerReportedCost) State.SETTLED.db else State.ESTIMATED.db)
                    put("micros", actualMicros)
                    putNull("owner")
                }
                if (reported) {
                    put("prompt", promptTokens)
                    put("completion", completionTokens)
                }
            }, "app=? AND request=? AND owner=? AND state=${State.DISPATCHED.db}",
                arrayOf(digest(appId), digest(requestId), processOwner)) == 1
        }
    }

    /** 各状态金额互斥；明确未发的记录只计次数，不占用金额。 */
    private fun SQLiteDatabase.snapshot(fromDay: Long, untilDay: Long, app: String?): Snapshot {
        val args = if (app == null) arrayOf(fromDay.toString(), untilDay.toString())
            else arrayOf(fromDay.toString(), untilDay.toString(), app)
        val filter = if (app == null) "" else " AND app=?"
        return rawQuery("SELECT state, CAST(total(micros) AS INTEGER), count(*), " +
            "coalesce(sum(prompt),0), coalesce(sum(completion),0), count(prompt) " +
            "FROM calls WHERE day>=? AND day<?$filter GROUP BY state", args).use { rows ->
            var result = Snapshot()
            var prompt = 0L
            var completion = 0L
            var reported = 0L
            var unreported = 0L
            while (rows.moveToNext()) {
                val amount = rows.getLong(1)
                val count = rows.getLong(2)
                prompt += rows.getLong(3)
                completion += rows.getLong(4)
                reported += rows.getLong(5)
                unreported += count - rows.getLong(5)
                result = when (State.entries.first { it.db == rows.getInt(0) }) {
                    State.PREPARED -> result.copy(reservedMicros = amount, reservedCalls = count)
                    State.DISPATCHED -> result.copy(ambiguousMicros = amount, ambiguousCalls = count)
                    State.ESTIMATED -> result.copy(estimatedMicros = amount, estimatedCalls = count)
                    State.SETTLED -> result.copy(settledMicros = amount, chargedCalls = count)
                    State.NOT_SENT -> result.copy(notSentCalls = count)
                }
            }
            result.copy(usage = Usage(prompt, completion, reported, unreported))
        }
    }

    fun daySnapshot(appId: String? = null): Snapshot = transaction {
        val day = day()
        snapshot(day, day + 1, appId?.let(::digest))
    }

    fun periodSnapshot(fromUtcDay: Long, untilUtcDayExclusive: Long, appId: String? = null): Snapshot {
        require(fromUtcDay < untilUtcDayExclusive)
        return transaction { snapshot(fromUtcDay, untilUtcDayExclusive, appId?.let(::digest)) }
    }

    fun statistics(appId: String? = null): Statistics {
        if (!file.exists()) return Statistics(LocalDate.ofEpochDay(maxOf(now() / DAY_MS, 0)), Snapshot(), Snapshot())
        return transaction {
            val day = day()
            val local = LocalDate.ofEpochDay(day)
            val start = local.withDayOfMonth(1)
            val app = appId?.let(::digest)
            Statistics(local, snapshot(day, day + 1, app), snapshot(start.toEpochDay(), start.plusMonths(1).toEpochDay(), app))
        }
    }

    fun spent(appId: String? = null): Long = daySnapshot(appId).totalMicros
    fun usage(appId: String): Usage = daySnapshot(appId).usage
}
