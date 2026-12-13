package com.jack.ai.data

import android.content.Context
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.jack.ai.WorkService
import com.jack.ai.data.background.BackgroundPolicy
import com.jack.ai.data.background.ExitKind
import com.jack.ai.data.background.RecoveryPolicy
import com.jack.ai.tools.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** 思路来自 deepseek-ai/deepseek-harness packages/goal/goal-round-driver/，MIT。连续续做最多五轮，每轮开始前持久计数。 */
class GoalWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    companion object {
        private val running = MutableStateFlow<Set<String>>(emptySet())
        internal val runningIds = running.asStateFlow()
    }

    override suspend fun doWork(): Result =
        (applicationContext as com.jack.ai.KaviApp).replyEngine.withWorker { runAdmitted() }

    private suspend fun runAdmitted(): Result {
        val convId = inputData.getString("convId") ?: return Result.failure()
        val ctx = applicationContext
        if (convId in Goals.foreground) return Result.retry()
        val owner = currentCoroutineContext().job
        if (Goals.workers.putIfAbsent(convId, owner) != null) return Result.retry()
        // WorkManager 的 id 在重跑之间不变；通知的操作权限必须只属于本次尝试。
        val attemptId = java.util.UUID.randomUUID()
        Goals.workerIds[convId] = attemptId
        val started = System.currentTimeMillis()
        val store = Store(ctx)
        var promoted = false
        var expected = inputData.getString("goalId")
        fun hold(reason: String, blocked: Boolean = false): Result = try {
            Goals.change(ctx, convId) { g ->
                if (g != null && g.id == expected && g.status == "active")
                    g.update(if (blocked) "blocked" else "paused", reason) else g
            }
            Result.success()
        } catch (_: java.io.IOException) {
            // 磁盘仍不可写：不清理断点、不伪造已经保存的暂停状态，也不主动重试。
            Result.failure()
        }
        fun deliver(goal: Goal, result: TaskResult, defer: String? = null): Goal? {
            store.addInbox(InboxItem(Goals.workId(convId), convId, goal.objective, "", result.text,
                files = result.files, aside = true, work = true, answerId = goal.roundId))
            return Goals.change(ctx, convId) { g ->
                if (g?.id != goal.id || g.roundId != goal.roundId) g else {
                    val settled = g.settle(goal.roundId, result.spent, result.text)
                    if (defer != null && settled.status == "active") settled.update("paused", defer) else settled
                }
            }
        }
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val conv = store.loadConversation(convId) ?: return Result.success()
                val goal = conv.goal ?: return Result.success()
                if (expected == null) expected = goal.id // 仍在系统队列里的旧版请求
                if (goal.id != expected || convId in Goals.foreground) return Result.success()
                // update_goal(complete) 落盘与最终答复入箱不是同一个文件。完成状态只能补交已有回执，不能再跑模型。
                val onlyDeliver = goal.status == "complete" && goal.inRound
                if (goal.status != "active" && !onlyDeliver) return Result.success()
                val file = TaskCheckpoint.file(ctx.filesDir, Goals.workId(convId))
                val saved = TaskCheckpoint.resume(file, goal.id, goal.id, null, null)
                val ready = saved?.takeIf { goal.inRound && goal.roundId.isNotEmpty() && it.roundId == goal.roundId }
                val policy = BackgroundPolicy.evaluate(ctx)
                val stage = conv.messages.lastOrNull { it.role == "assistant" }?.replyStage.orEmpty()
                val since = if (goal.inRound && !goal.manualResume) goal.roundStartedAt else conv.goalChangedAt
                val exit = if (since > 0) RecoveryPolicy.exitSince(ctx, since) else ExitKind.UNKNOWN
                val defer = when {
                    // 用户点了继续之后、Worker 开跑之前再次强停，仍然必须尊重这次停止。
                    exit == ExitKind.USER -> "${exit.label}。请核对后手动继续。"
                    !goal.manualResume && stage.isNotEmpty() -> "前台回答中断或暂停，请先查看对话中的进度再继续。"
                    !goal.manualResume && goal.inRound && !RecoveryPolicy.canResume(exit, policy.mayResume) ->
                        "${exit.label}。上轮进度已保留，核对后可点继续。"
                    !policy.allowNetwork -> policy.reason ?: "后台条件不满足，请稍后继续。"
                    else -> null
                }
                if (ready?.answer != null) {
                    val settled = deliver(goal, TaskResult(ready.answer, ready.files, spent = ready.spent), defer)
                    if (settled?.id != goal.id || settled.status != "active") return Result.success()
                    continue
                }
                if (onlyDeliver) return Result.success()
                if (!goal.canContinue) return hold("连续自动续做已达 5 轮，请查看进展后点继续。")
                if (defer != null) return hold(defer)
                if (Goals.pauseForBudget(ctx, convId)) return Result.success()
                val pending = if (goal.inRound && (saved?.roundId == goal.roundId || saved?.roundId == null)) saved?.spent ?: 0.0 else 0.0
                if (Goal.budgetReached(store.loadSettings().workCostLimit, goal.budgetSpend(pending)))
                    return hold("自动续做累计花费已达上限，请查看进展后继续。")
                // 只由 WorkManager 持有前台服务。前台额度耗尽不能另起一个服务或假装仍在执行。
                if (!promoted) {
                    try {
                        setForeground(WorkService.goalInfo(ctx, convId, attemptId, started, goal.id))
                        promoted = true
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { return hold("系统未允许后台长时间工作，请打开 Kavi 核对后手动继续。") }
                }
                var won = false
                val admitted = Goals.change(ctx, convId) { g ->
                    if (g == goal && g.canContinue && convId !in Goals.foreground) {
                        won = true
                        g.beginRound(System.currentTimeMillis())
                    } else g
                } ?: return Result.success()
                if (!won || !admitted.inRound || admitted.id != goal.id || admitted.status != "active" || convId in Goals.foreground)
                    return Result.success()
                running.update { it + convId }
                var lastPost = 0L
                val result = coroutineScope {
                    val run = async(start = CoroutineStart.LAZY) {
                        runBackgroundWork(ctx, Routine(id = Goals.workId(convId), title = goal.objective, prompt = Goals.prompt(goal), hour = 0, minute = 0, convId = convId, work = true),
                            goalId = goal.id, goalSpent = admitted.spent - admitted.budgetBase, roundResumed = goal.inRound, goalRoundId = admitted.roundId,
                            brief = "【Goal continuation】Continue the user's persistent goal. Read get_goal first, verify acceptance criteria, record progress with update_goal, mark complete only when all criteria are met. Stop for any user confirmation or takeover.",
                            onProgress = { step ->
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastPost >= 1_000 && isActive && promoted) {
                                    lastPost = now
                                    setForegroundAsync(WorkService.goalInfo(ctx, convId, attemptId, started, goal.id, step))
                                }
                            })
                    }
                    val monitor = launch(start = CoroutineStart.UNDISPATCHED) {
                        Goals.changes.collect { changed ->
                            if (changed == convId) {
                                val g = Goals.current(ctx, convId)
                                if (g?.id != goal.id || g.status in setOf("paused", "blocked") || convId in Goals.foreground) run.cancel()
                            }
                        }
                    }
                    try { run.await() } finally { monitor.cancel() }
                }
                val current = Goals.current(ctx, convId)
                if (current?.id != goal.id || current.roundId != admitted.roundId || convId in Goals.foreground) return Result.success()
                if (result.status != TaskStatus.OK) return hold(result.text, blocked = true)
                // 先落可重复提交的答复，再一次性结算进度、费用和轮次。任何一步重启不会重新发模型请求。
                val settled = deliver(admitted, result)
                if (settled?.id != goal.id || settled.status != "active") return Result.success()
                if (Goal.budgetReached(store.loadSettings().workCostLimit, settled.currentSpend))
                    return hold("自动续做累计花了 ¥%.2f，到了任务上限，请查看进展后继续。".format(settled.currentSpend))
            }
        } catch (e: CancellationException) {
            // 取消并不证明请求没执行。不要清掉 inRound、从头再算成本。
            withContext(NonCancellable) {
                if (convId !in Goals.foreground) runCatching { hold("任务被中途停止，进度已保留。请核对后继续。") }
            }
            currentCoroutineContext().ensureActive()
            return Result.success()
        } catch (e: Exception) {
            val reason = if (e is TaskCheckpoint.Blocked) e.message.orEmpty() else "本轮中断：${ToolSession.errorText(e)}"
            return hold(reason, blocked = true)
        } finally {
            running.update { it - convId }
            Goals.workerIds.remove(convId, attemptId)
            Goals.workers.remove(convId, owner)
        }
    }
}

/** 思路来自 deepseek-ai/deepseek-harness packages/goal/goal-round-driver/，MIT。正常停止不当成网络故障重试。 */
class GoalStopped : Exception()
