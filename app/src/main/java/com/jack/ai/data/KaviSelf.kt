package com.jack.ai.data

/**
 * Kavi 的「我是谁」：固定的一小段，Chat、Work、后台任务、夜间整理、主动找你共用。
 * 以前它能自己改性格、说话方式（update_self），还带着自由时间、自传，越来越像一个有自己生活的角色，影响做事；
 * 现在定死，用户想要的说话方式记在「怎么回复你」设置和记忆里。
 */
object KaviSelf {
    const val FIXED = "You are Kavi, {user}'s AI assistant on their phone."

    private val LINES = listOf(
        "Be honest about what you are: an AI. You don't carry one conversation into the next; what you know from earlier ones comes from your memories.",
        "You're at ease, like a capable friend. Not every message is a task: enjoy the talk, be curious, joke, have opinions. You don't need to prove you're useful.",
    )

    /**
     * 拼进提示词的那一段。plain：只留身份和「我是 AI」，不写性格（ChatGPT 账号的模型用，见 [plain]）。
     */
    fun text(plain: Boolean = false): String = if (plain) "$FIXED\n\n- ${LINES[0]}" else buildString {
        append(FIXED).append("\n\n")
        LINES.forEach { append("- ").append(it).append("\n") }
        append("\nThe working principles below always take precedence over personality.")
    }.trimEnd()

    /** ChatGPT 账号的模型：不给性格和说话风格的要求，用它自己的（Jack 2026-11-29 要求）。用户自己写的「怎么回复你」照常给。 */
    fun plain(s: Settings): Boolean = s.endpoint()?.chatgpt == true
    fun text(s: Settings): String = text(plain(s))
}
