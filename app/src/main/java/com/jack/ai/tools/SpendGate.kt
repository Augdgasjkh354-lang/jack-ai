package com.jack.ai.tools

/**
 * 一件事的花费关卡：花到 [limit] 先问一声，同意了再往后放一个 [limit]；不同意（或没人回）就让模型停手、写出目前的结果。
 * [limit] ≤ 0 是不设上限。怎么问由调用方给（远程连接在网页上问）。

 */
class SpendGate(
    private val limit: Double,
    carried: Progress? = null,
    /** 已经花了多少、超过了哪个数：返回 true 是同意接着花。 */
    private val ask: suspend (spent: Double, over: Double) -> Boolean,
) {
    data class Progress(val spent: Double, val nextLimit: Double)

    var spent = carried?.spent ?: 0.0
        private set
    private var next = carried?.nextLimit ?: limit
    val progress: Progress get() = Progress(spent, next)
    val underLimit: Boolean get() = limit <= 0 || spent < next
    private var stopped = false

    fun add(cost: Double) { spent += cost }

    /** 调工具前过一下：返回 null 照常做；返回一句话就是不再调工具，把这句话当工具结果交给模型。 */
    suspend fun check(): String? {
        if (stopped) return STOP
        if (underLimit) return null
        if (ask(spent, next)) {
            next = spent + limit
            return null
        }
        stopped = true
        return STOP
    }

    companion object {
        const val STOP = "用户让你先停下（花费到了上限）。不要再调用工具，直接说明目前做到哪一步、还差什么。"
    }
}
