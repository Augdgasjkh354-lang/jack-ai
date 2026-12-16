package com.jack.ai.data

import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.util.Base64

/**
 * 工作室 AI 的本机调用账。原生界面逐次授权后、联网之前预占；没拿到完整用量就保留预占，
 * 断线、取消和重启都不能据此重发。只存应用和请求编号的摘要与微元金额，不随存档回滚。
 */
internal class StudioAiLedger(ctx: Context, private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        const val APP_DAILY_MICROS = 2_000_000L
        const val GLOBAL_DAILY_MICROS = 10_000_000L
        private val lock = Any()
    }

    enum class Result { RESERVED, DUPLICATE, BUDGET }

    data class Usage(val promptTokens: Long, val completionTokens: Long, val reported: Long, val unreported: Long)

    private val file = File(checkNotNull(ctx.noBackupFilesDir), "studio-ai.db")

    private fun digest(id: String): String {
        require(id.isNotBlank())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
        )
    }

    private fun <T> transaction(block: SQLiteDatabase.() -> T): T = synchronized(lock) {
        // 默认损坏处理会删库再建，导致之前的预占和请求编号丢失。损坏时宁可停用联网。
        SQLiteDatabase.openOrCreateDatabase(file.path, null) { error("工作室 AI 调用账损坏，已停止请求") }.use { db ->
            db.execSQL("PRAGMA synchronous=FULL")
            db.beginTransaction()
            try {
                if (db.version == 0) {
                    db.execSQL("CREATE TABLE calls(app TEXT NOT NULL, request TEXT NOT NULL, day INTEGER NOT NULL, " +
                        "micros INTEGER NOT NULL, settled INTEGER NOT NULL, prompt INTEGER, completion INTEGER, " +
                        "PRIMARY KEY(app, request)) WITHOUT ROWID")
                    db.execSQL("CREATE INDEX calls_day ON calls(day, app)")
                    db.version = 1
                }
                check(db.version == 1)
                val result = db.block()
                db.setTransactionSuccessful()
                result
            } finally {
                db.endTransaction()
            }
        }
    }

    // 按 UTC 自然日计入发起时的账期。时钟回拨不再开放过去日期的预算。
    private fun SQLiteDatabase.day() = maxOf(now() / 86_400_000L,
        DatabaseUtils.longForQuery(this, "SELECT coalesce(max(day),0) FROM calls", null))

    private fun SQLiteDatabase.total(day: Long, app: String?) = DatabaseUtils.longForQuery(this,
        "SELECT coalesce(sum(micros),0) FROM calls WHERE day=?" + if (app == null) "" else " AND app=?",
        if (app == null) arrayOf(day.toString()) else arrayOf(day.toString(), app))

    fun spent(appId: String? = null): Long = transaction { total(day(), appId?.let(::digest)) }

    /** 只汇总服务端同时报告了输入、输出的请求，未报告、仍在途或中断的另外计数。 */
    fun usage(appId: String): Usage = transaction {
        rawQuery("SELECT coalesce(sum(prompt),0), coalesce(sum(completion),0), " +
            "count(prompt), count(*) - count(prompt) FROM calls WHERE day=? AND app=?",
            arrayOf(day().toString(), digest(appId))).use { row ->
            check(row.moveToFirst())
            Usage(row.getLong(0), row.getLong(1), row.getLong(2), row.getLong(3))
        }
    }

    fun reserve(appId: String, requestId: String, maxMicros: Long, dailyMicros: Long = APP_DAILY_MICROS): Result {
        require(maxMicros > 0 && dailyMicros > 0)
        val app = digest(appId)
        val request = digest(requestId)
        return transaction {
            if (DatabaseUtils.longForQuery(this, "SELECT count(*) FROM calls WHERE app=? AND request=?",
                    arrayOf(app, request)) != 0L) return@transaction Result.DUPLICATE
            val day = day()
            if (maxMicros > minOf(APP_DAILY_MICROS, dailyMicros) - total(day, app) ||
                maxMicros > GLOBAL_DAILY_MICROS - total(day, null)) return@transaction Result.BUDGET
            execSQL("INSERT INTO calls(app,request,day,micros,settled) VALUES(?,?,?,?,0)", arrayOf(app, request, day, maxMicros))
            Result.RESERVED
        }
    }

    /** 只结算一次；即使跨日也修正原账期。预估偏低时仍按实际金额入账，不截断。 */
    fun finish(appId: String, requestId: String, actualMicros: Long?,
               promptTokens: Int? = null, completionTokens: Int? = null) {
        require(actualMicros == null || actualMicros >= 0)
        val reported = promptTokens != null && completionTokens != null && promptTokens >= 0 && completionTokens >= 0
        transaction {
            execSQL("UPDATE calls SET micros=coalesce(?,micros), settled=1, prompt=?, completion=? " +
                "WHERE app=? AND request=? AND settled=0",
                arrayOf(actualMicros, promptTokens.takeIf { reported }, completionTokens.takeIf { reported },
                    digest(appId), digest(requestId)))
        }
    }
}
