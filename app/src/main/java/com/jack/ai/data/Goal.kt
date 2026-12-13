package com.jack.ai.data

import kotlinx.serialization.Serializable

/** 思路来自 deepseek-ai/deepseek-harness packages/goal/goal/，MIT。每个对话至多一个，连同对话序列化。 */
@Serializable
data class Goal(
    val objective: String,
    val criteria: List<String>,
    val status: String = "active",
    val progress: List<String> = emptyList(),
    val autoRounds: Int = 0,
    val id: String = newId(),
    /** 已经结算的所有轮次累计花费（元）：上限按整个目标算，不按每轮各算各的。 */
    val spent: Double = 0.0,
    /** 一轮自动续做开始了还没收尾：进程被杀、WorkManager 重跑时接着这一轮，不再算一轮（以前每被杀一次多算一轮，提前暂停）。 */
    val inRound: Boolean = false,
    /** 交付和结算以这一轮的编号去重，不能用重启后变化的进程号。 */
    val roundId: String = "",
    val roundStartedAt: Long = 0,
    val manualResume: Boolean = false,
    /** 用户手动续做可以重开一段预算，但已经记下的花费不能消失。 */
    val budgetBase: Double = 0.0,
) {
    val label: String get() = labels[status] ?: status
    val canContinue: Boolean get() = status == "active" && (autoRounds < 5 || inRound)
    val currentSpend: Double get() = (spent - budgetBase).coerceAtLeast(0.0)

    /** 未结算轮次的花费留在断点里。只有用户主动继续允许重开预算窗口，不改历史账。 */
    internal fun manualContinue(pending: Double): Goal = copy(
        status = "active", autoRounds = if (inRound) 1 else 0, manualResume = true,
        budgetBase = spent + if (inRound) pending.coerceAtLeast(0.0) else 0.0,
    )

    internal fun budgetSpend(pending: Double): Double = (spent + pending - budgetBase).coerceAtLeast(0.0)

    internal fun beginRound(now: Long): Goal = copy(
        autoRounds = if (inRound) autoRounds else autoRounds + 1,
        inRound = true, roundId = roundId.takeIf { inRound && it.isNotEmpty() } ?: newId(),
        roundStartedAt = now, manualResume = false,
    )

    internal fun settle(round: String, cost: Double, note: String): Goal {
        if (!inRound || round != roundId || round.isEmpty()) return this
        return copy(spent = spent + cost, inRound = false, roundStartedAt = 0)
            .let { if (status == "active") it.update(note = note) else it }
    }

    /** 思路来自 deepseek-ai/deepseek-harness packages/goal/goal/，MIT。状态与进展一起保存。 */
    fun update(status: String = this.status, note: String = ""): Goal {
        require(status in labels) { "状态只能是 active、paused、blocked、complete" }
        return copy(status = status, progress = if (note.isBlank()) progress else progress + note)
    }

    companion object {
        val labels = mapOf("active" to "进行中", "paused" to "暂停", "blocked" to "受阻", "complete" to "完成")
        fun budgetReached(limit: Double, spent: Double) = limit > 0 && spent >= limit
    }
}
