package com.jack.ai.chat

import android.content.Context
import com.jack.ai.data.Quota
import com.jack.ai.data.Settings
import com.jack.ai.tools.SpendGate
import com.jack.ai.tools.ToolSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 应用进程持有回答。每个对话按顺序收尾，不同对话可以同时答。 */
internal class ReplyEngine(private val scope: CoroutineScope) {
    private class Queue {
        val lock = Mutex()
        val jobs = mutableListOf<Job>()
    }

    private val queues = mutableMapOf<String, Queue>()
    val jobs: Map<String, Job>
        get() = synchronized(queues) { queues.mapValues { (_, queue) -> queue.jobs.last() } }

    fun launchReply(convId: String, block: suspend () -> Unit) {
        val job = synchronized(queues) {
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
    }

    suspend fun stopAndWait() {
        val running = synchronized(queues) { queues.values.flatMap { it.jobs } }
        running.forEach { it.cancel() }
        running.joinAll()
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
