package com.jack.ai.ui

import android.database.sqlite.SQLiteDatabase
import android.webkit.JavascriptInterface
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** 每个独立应用一个库，只允许按条存取，不接受网页提供的 SQL。 */
internal class AppRecords(private val file: File) {
    private var db: SQLiteDatabase? = null
    private var closed = false

    @Synchronized fun close() {
        closed = true
        db?.close()
    }

    @Synchronized @JavascriptInterface
    fun request(op: String, id: Long, value: String, cents: Long): String = runCatching {
        check(!closed)
        val d = db ?: SQLiteDatabase.openOrCreateDatabase(file, null).also {
            it.execSQL("CREATE TABLE IF NOT EXISTS records(id INTEGER PRIMARY KEY AUTOINCREMENT, value TEXT, cents INTEGER)")
            db = it
        }
        val result = JSONObject()
        when (op) {
            "add", "edit" -> {
                require(value.length <= 65536)
                val fields = android.content.ContentValues().apply { put("value", value); put("cents", cents) }
                if (op == "add") result.put("id", d.insertOrThrow("records", null, fields))
                else check(d.update("records", fields, "id=?", arrayOf(id.toString())) == 1)
            }
            "remove" -> d.delete("records", "id=?", arrayOf(id.toString()))
            "list" -> {
                val rows = JSONArray()
                d.rawQuery("SELECT id,value,cents FROM records ORDER BY id DESC LIMIT 30 OFFSET ?", arrayOf(id.coerceAtLeast(0).toString())).use {
                    while (it.moveToNext()) rows.put(JSONArray().put(it.getLong(0)).put(it.getString(1)).put(it.getLong(2)))
                }
                result.put("rows", rows)
                d.rawQuery("SELECT count(*),total(cents) FROM records", null).use {
                    it.moveToFirst()
                    result.put("count", it.getLong(0)).put("total", it.getLong(1))
                }
            }
            else -> error("未知操作")
        }
        result.toString()
    }.getOrDefault("""{"error":"数据操作失败，请检查剩余空间并重试"}""")
}
