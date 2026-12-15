package com.jack.ai.data.integrations

/**
 * GPT 按 OpenAI 官方 API 标准价（美元 / 百万 token）算一次请求值多少钱，给统计页看 ChatGPT 套餐划不划算。
 * 来源：developers.openai.com/api/docs/pricing（2026-12-14 核对 Astra 档）。输入超过 272K 按长上下文价。
 * 思考的 token 算在输出里（API 也是这么收的）；只估输入和输出的 API 价值，不含缓存写入费。
 */
object GptApiPrice {
    /** 短上下文的输入、命中缓存的输入、输出；长上下文的三个（没有就和短的一样）。 */
    data class Rate(val input: Double, val cached: Double, val output: Double,
                    val longInput: Double = input, val longCached: Double = cached, val longOutput: Double = output)

    const val LONG_CONTEXT = 272_000

    const val ASTRA_63 = "gpt-6.3-astra"
    private val astraName = Regex("""(?:gpt[- ]?)?6\.3[- _]?astra(?:-\d{4}-?\d{2}-?\d{2})?""")

    private val RATES = mapOf(
        ASTRA_63 to Rate(8.0, 0.40, 40.0, 16.0, 0.80, 60.0),
        "gpt-6.2-astra" to Rate(8.0, 0.40, 40.0, 16.0, 0.80, 60.0),
        "gpt-6.2-sol" to Rate(2.0, 0.10, 10.0, 4.0, 0.20, 15.0),
        "gpt-6-astra" to Rate(10.0, 1.0, 50.0, 20.0, 2.0, 75.0),
        "gpt-6.1-sol" to Rate(2.0, 0.10, 10.0, 4.0, 0.20, 15.0),
        "gpt-6.1-terra" to Rate(1.0, 0.05, 5.0, 2.0, 0.10, 7.5),
        "gpt-6-luna" to Rate(0.10, 0.01, 0.50, 0.20, 0.02, 0.75),
        "gpt-6-sol" to Rate(2.0, 0.20, 10.0, 4.0, 0.40, 15.0),
        "gpt-5.6-sol" to Rate(4.0, 0.40, 20.0, 8.0, 0.80, 30.0),
        "gpt-5.6-terra" to Rate(2.0, 0.20, 12.0, 4.0, 0.40, 18.0),
        "gpt-5.6-luna" to Rate(0.20, 0.02, 1.20, 0.40, 0.04, 1.80),
        "gpt-5.5" to Rate(5.0, 0.50, 30.0, 10.0, 1.0, 45.0),
        "gpt-5.4" to Rate(2.5, 0.25, 15.0, 5.0, 0.50, 22.5),
        "gpt-5.4-mini" to Rate(0.75, 0.075, 4.5),
        "gpt-5.4-nano" to Rate(0.20, 0.02, 1.25),
        "gpt-5.3-codex" to Rate(1.75, 0.175, 14.0),
        "gpt-5.2" to Rate(1.75, 0.175, 14.0),
        "gpt-5.1" to Rate(1.25, 0.125, 10.0),
        "gpt-5" to Rate(1.25, 0.125, 10.0),
        "gpt-5-mini" to Rate(0.25, 0.025, 2.0),
        "gpt-5-nano" to Rate(0.05, 0.005, 0.40),
    )

    /** 统计记录保存 c:服务:模型，接口传 slug，老记录也可能是显示名。只用于参考价，不用于路由。 */
    private fun slug(model: String): String {
        val key = model.trim()
        val id = (com.jack.ai.data.parseCustomKey(key)?.second ?: key).substringAfterLast('/').trim().lowercase()
        return if (astraName.matches(id)) ASTRA_63 else id
    }

    fun isAstra63(model: String): Boolean = slug(model) == ASTRA_63

    /** 认模型：先认全名，再认最长的「名字-」前缀（gpt-5.4-mini-2026xxxx 这类带日期的）。 */
    fun rateOf(model: String): Rate? {
        val m = slug(model)
        RATES[m]?.let { return it }
        // 不把未知的 Astra 衍生型号（例如 -mini）按标准版估价。
        if (m.startsWith("$ASTRA_63-")) return null
        return RATES.entries.filter { m.startsWith(it.key + "-") }.maxByOrNull { it.key.length }?.value
    }

    /** 这次请求按 API 价值多少美元；不认识的模型返回 null。 */
    fun usd(model: String, input: Int, cached: Int, output: Int): Double? {
        if (input < 0 || output < 0) return null
        val r = rateOf(model) ?: return null
        val long = input > LONG_CONTEXT
        val hit = cached.coerceIn(0, input)
        return ((input - hit) * (if (long) r.longInput else r.input) +
            hit * (if (long) r.longCached else r.cached) +
            output * (if (long) r.longOutput else r.output)) / 1_000_000.0
    }
}
