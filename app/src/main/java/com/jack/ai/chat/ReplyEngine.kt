package com.jack.ai.chat

import android.content.Context
import com.jack.ai.data.Quota
import com.jack.ai.data.Settings
import com.jack.ai.tools.SpendGate
import com.jack.ai.tools.ToolSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/** 应用进程持有回答。每个对话按顺序收尾，不同对话可以同时答。 */
internal class ReplyEngine(private val scope: CoroutineScope) {
    private class Queue {
        val lock = Mutex()
        val jobs = mutableListOf<Job>()
    }

    private val queues = mutableMapOf<String, Queue>()
    val jobs: Map<String, Job>
        get() = synchronized(queues) { queues.mapValues { (_, queue) -> queue.jobs.last() } }

    private val restore = MutableStateFlow(false)
    val restoring = restore.asStateFlow()
    private val restart = MutableStateFlow(false)
    val restartRequired = restart.asStateFlow()
    private var workers = 0

    /** 文件已经换好、但内存没能重载。整个进程都不能再用旧状态覆盖新文件。 */
    fun requireRestartAfterRestore() {
        restart.value = true
    }

    fun launchReply(convId: String, block: suspend () -> Unit): Boolean {
        val job = synchronized(queues) {
            if (restore.value) return false
            val queue = queues.getOrPut(convId) { Queue() }
            val reply = scope.launch(start = CoroutineStart.LAZY) { queue.lock.withLock { block() } }
            queue.jobs += reply
            reply.invokeOnCompletion {
                synchronized(queues) {
                    queue.jobs.remove(reply)
                    if (queue.jobs.isEmpty()) queues.remove(convId)
                }
            }
            reply
        }
        job.start()
        return true
    }

    /** 检查和关入口共用一把锁。不自动停掉做了一半的任务，也不在锁内读写备份。 */
    suspend fun <T> withRestore(block: suspend () -> T): T {
        synchronized(queues) {
            if (restore.value) throw IOException("正在恢复备份，请稍候")
            if (queues.isNotEmpty() || workers != 0) throw IOException("请等回答和后台任务完成，或先手动停止再恢复")
            restore.value = true
        }
        return try {
            block()
        } finally {
            if (!restart.value) restore.value = false
        }
    }

    /** 恢复过程中到点的任务先等，放行后再读取任务定义，不消耗 WorkManager 的重试次数。 */
    suspend fun <T> withWorker(block: suspend () -> T): T {
        while (true) {
            restore.first { !it }
            if (synchronized(queues) {
                if (restore.value) false else { workers++; true }
            }) break
        }
        return try {
            block()
        } finally {
            synchronized(queues) { workers-- }
        }
    }

    /** 额度优先于费用确认。两种入口各自决定怎么向用户提问。 */
    suspend fun execute(
        context: Context,
        settings: Settings,
        session: ToolSession,
        gate: SpendGate,
        name: String,
        args: String,
    ): String {
        if (session.maxRounds == 0) return session.stopNote ?: SpendGate.STOP
        val quotaStop = Quota.blocked(context, settings)?.let {
            Quota.message(it) + "。不要再调用工具，直接说明目前做到哪一步、还差什么，额度恢复后可以接着做。"
        }
        val reason = quotaStop ?: gate.check() ?: return session.execute(name, args)
        session.stopNote = reason
        session.maxRounds = 0
        return reason
    }
}
