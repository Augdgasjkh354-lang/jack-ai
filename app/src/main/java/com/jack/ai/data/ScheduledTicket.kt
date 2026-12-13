package com.jack.ai.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * WorkManager 在进程被回收后会再给同一个请求一次执行机会；这不是“上次一定没做”。
 * 一代安排只留最近一张本机票据，先落盘、后做事。定期检查的 Worker 编号不变，
 * 每轮使用独立执行号，避免下次监控复用上次的断点、结果或计费。
 */
@Serializable
internal data class ScheduledTicket(
    val generation: String,
    val worker: String,
    val run: String,
    val started: Long,
    val done: Boolean = false,
    val steps: Int = 0,
    val cost: Double = 0.0,
) {
    internal enum class State { NEW, RECHECK, FINISHED }

    fun state(request: String, now: Long, periodMs: Long = 0): State = when {
        !done -> State.RECHECK
        worker != request -> State.NEW
        periodMs > 0 && now - started >= periodMs -> State.NEW
        else -> State.FINISHED
    }
}

internal class ScheduleJournal(directory: File, family: String, id: String, private val generation: String) {
    private val file = File(directory, "schedule/$family-${UUID.nameUUIDFromBytes("$id\u0000$generation".toByteArray())}.json")

    /** 文件损坏不能当作首次执行。 */
    fun read(): ScheduledTicket? = synchronized(lock) {
        if (!file.exists()) return@synchronized null
        Json.decodeFromString(ScheduledTicket.serializer(), file.readText()).also {
            if (it.generation != generation || it.worker.isBlank() || it.run.isBlank())
                throw java.io.IOException("执行记录与任务不一致")
        }
    }

    /** 先前读取后若已被别的 Worker 认领，不能用过期快照覆盖它。 */
    fun begin(worker: String, now: Long, previous: ScheduledTicket?, periodic: Boolean = false): ScheduledTicket? = synchronized(lock) {
        if (previous?.done == false || read() != previous) return@synchronized null
        val ticket = ScheduledTicket(generation, worker, if (periodic) UUID.randomUUID().toString() else worker, now)
        write(ticket)
        ticket
    }

    fun progress(ticket: ScheduledTicket, steps: Int, cost: Double) = synchronized(lock) {
        val old = read()
        if (old?.run == ticket.run && !old.done) write(old.copy(steps = steps, cost = cost))
    }

    fun finish(ticket: ScheduledTicket) = synchronized(lock) {
        val old = read()
        if (old?.run == ticket.run && !old.done) write(old.copy(done = true))
    }

    private fun write(ticket: ScheduledTicket) = SafeFile.writeText(file, Json.encodeToString(ScheduledTicket.serializer(), ticket))

    private companion object { val lock = Any() }
}
