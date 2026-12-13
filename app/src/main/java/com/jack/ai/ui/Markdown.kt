package com.jack.ai.ui

import android.content.Context
import android.text.method.LinkMovementMethod
import android.util.TypedValue
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.Markwon
import io.noties.markwon.core.MarkwonTheme
import io.noties.markwon.ext.latex.JLatexMathPlugin
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.inlineparser.MarkwonInlineParserPlugin
import io.noties.markwon.linkify.LinkifyPlugin

private fun buildMarkwon(ctx: Context, textColor: Int, codeBg: Int, textSizePx: Float, accent: Int, muted: Int): Markwon =
    Markwon.builder(ctx)
        .usePlugin(MarkwonInlineParserPlugin.create())
        .usePlugin(JLatexMathPlugin.create(textSizePx) { builder ->
            builder.inlinesEnabled(true)
            builder.theme().textColor(textColor)
        })
        .usePlugin(TablePlugin.create(ctx))
        .usePlugin(StrikethroughPlugin.create())
        .usePlugin(LinkifyPlugin.create())
        .usePlugin(object : AbstractMarkwonPlugin() {
            override fun configureConfiguration(builder: io.noties.markwon.MarkwonConfiguration.Builder) {
                builder.linkResolver { view, link -> Links.open(view.context, link) }
            }

            override fun configureTheme(builder: MarkwonTheme.Builder) {
                val dp = ctx.resources.displayMetrics.density
                builder.codeBackgroundColor(codeBg)
                    .codeBlockBackgroundColor(codeBg)
                    .codeTextColor(textColor)
                    .codeBlockTextColor(textColor)
                    .codeBlockMargin((12 * dp).toInt())
                    .codeTextSize((textSizePx * 0.86f).toInt())
                    // 聊天里标题不用太大：比正文大一点、加粗就够了
                    .headingTextSizeMultipliers(floatArrayOf(1.3f, 1.2f, 1.1f, 1.0f, 1.0f, 1.0f))
                    .headingBreakHeight(0)
                    .linkColor(accent)
                    .isLinkUnderlined(true)
                    .listItemColor(accent)
                    .bulletWidth((5 * dp).toInt())
                    .blockQuoteColor(muted)
                    .blockQuoteWidth((3 * dp).toInt())
                    .thematicBreakColor(muted)
            }
        })
        .build()

private val BLOCK_LATEX = Regex("""\\\[(.+?)\\]""", RegexOption.DOT_MATCHES_ALL)
private val INLINE_LATEX = Regex("""\\\((.+?)\\\)""", RegexOption.DOT_MATCHES_ALL)
private val DOLLAR_BLOCK = Regex("""(?<!\$)\$\$(?!\$)(.+?)(?<!\$)\$\$(?!\$)""", RegexOption.DOT_MATCHES_ALL)
// 结尾的 $ 后面紧跟数字时不算公式结束（$5-$10 这种价格区间），和 Pandoc 的规则一样
private val DOLLAR_INLINE = Regex("""(?<![\$\\])\$(?!\$)([^\$\n]+?)(?<![\$\\])\$(?![\$\d])""")
private val CODE = Regex("""```[\s\S]*?(```|$)|`[^`\n]*`""")

/**
 * DeepSeek 输出公式常用 \( \) \[ \] 和 $ $，而 Markwon 只认 $$ $$。
 * 这里统一转换，代码块里的内容不动。
 */
fun normalizeLatex(src: String): String {
    val sb = StringBuilder()
    var last = 0
    for (m in CODE.findAll(src)) {
        sb.append(convertMath(src.substring(last, m.range.first)))
        sb.append(m.value)
        last = m.range.last + 1
    }
    sb.append(convertMath(src.substring(last)))
    return sb.toString()
}

private fun convertMath(s: String): String {
    if (!s.contains('\\') && !s.contains('$')) return s
    return s
        .replace(BLOCK_LATEX) { "\n$$\n" + it.groupValues[1].trim() + "\n$$\n" }
        .replace(DOLLAR_BLOCK) { m ->
            val body = m.groupValues[1].trim()
            if (body.contains('\n')) "\n$$\n$body\n$$\n" else "\n$$\n$body\n$$\n"
        }
        .replace(INLINE_LATEX) { "$$" + it.groupValues[1].trim() + "$$" }
        .replace(DOLLAR_INLINE) { m ->
            val body = m.groupValues[1]
            // 像 "$5 和 $10" 这种价格不当成公式
            if (body.first().isWhitespace() || body.last().isWhitespace()) m.value else "$$$body$$"
        }
}

@Composable
fun MarkdownText(
    markdown: String,
    color: Color,
    codeBackground: Color,
    modifier: Modifier = Modifier,
    textSizeSp: Float = 16f,
) {
    val ctx = LocalContext.current
    val argb = color.toArgb()
    val bg = codeBackground.toArgb()
    val accent = androidx.compose.material3.MaterialTheme.colorScheme.primary.toArgb()
    val muted = androidx.compose.material3.MaterialTheme.colorScheme.outlineVariant.toArgb()
    val px = with(androidx.compose.ui.platform.LocalDensity.current) { textSizeSp.sp.toPx() }
    val face = AppFonts.LocalTypeface.current
    val markwon = remember(argb, bg, px, accent, muted) { buildMarkwon(ctx, argb, bg, px, accent, muted) }
    AndroidView(
        modifier = modifier,
        factory = { c ->
            TextView(c).apply {
                setTextIsSelectable(true)
                movementMethod = LinkMovementMethod.getInstance()
                // 中文正文行高大约 1.6 倍字号读着最松快；字距稍微放开一点
                setLineSpacing(0f, 1.38f)
                letterSpacing = 0.02f
            }
        },
        update = { tv ->
            tv.setTextColor(argb)
            tv.setLinkTextColor(accent)
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
            // 设置里换了字体，回答正文跟着换
            if (tv.typeface != (face ?: android.graphics.Typeface.DEFAULT)) tv.typeface = face ?: android.graphics.Typeface.DEFAULT
            markwon.setMarkdown(tv, normalizeLatex(markdown))
        },
    )
}

/**
 * 长回答按段落分开渲染：每段一个 MarkdownText，写完的段落内容不变就不会重新排版，
 * 流式输出时只有正在写的最后一段在刷新（不然每来几个字整条回答都要重排一遍，滑动会卡）。
 */
@Composable
fun MarkdownBlocks(
    markdown: String,
    color: Color,
    codeBackground: Color,
    modifier: Modifier = Modifier,
    textSizeSp: Float = 16f,
) {
    val cache = remember { MarkdownBlocksCache() }
    val blocks = remember(markdown) { cache.update(markdown) }
    // 能长按选字复制：整段回答一个选择区
    androidx.compose.foundation.text.selection.SelectionContainer {
        androidx.compose.foundation.layout.Column(modifier, verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
            blocks.forEachIndexed { i, b ->
                // 只有末段订阅墨迹变化，历史段落不用每帧重新判断表格和公式。
                MarkdownBlock(b, i == blocks.lastIndex, color, codeBackground, textSizeSp)
            }
        }
    }
}

@Composable
private fun MarkdownBlock(block: String, isLast: Boolean, color: Color, codeBackground: Color, textSizeSp: Float) {
    val table = remember(block) { parseTable(block) }
    when {
        table != null -> MarkdownTable(table, Modifier.fillMaxWidth())
        // 公式只有 Markwon 画得了；其余都用 Compose 画，输出时字和框不会错位
        remember(block) { hasMath(block) } -> MarkdownText(block, color, codeBackground, Modifier.fillMaxWidth(), textSizeSp)
        else -> ComposeMarkdown(block, color, codeBackground, Modifier.fillMaxWidth(), textSizeSp, isLast)
    }
}

/**
 * 每个可见回答只留上一帧的分段。只有段外空行末尾的换行符已经到达，前面的段落才算写完；
 * 单独一个换行后面还可能跟表格分隔行。接着写时只切最后一段，重答、回退时校验旧前缀。
 */
internal class MarkdownBlocksCache {
    private var source = ""
    private var completedEnd = 0
    private var completedCount = 0
    private var blocks: List<String> = emptyList()

    fun update(markdown: String): List<String> {
        if (!markdown.regionMatches(0, source, 0, completedEnd)) {
            completedEnd = 0
            completedCount = 0
        }
        val next = ArrayList<String>(completedCount + 1)
        repeat(completedCount) { next += blocks[it] }
        scanBlocks(markdown, completedEnd) { block, end ->
            next.addAll(splitTables(block))
            if (end != null) {
                completedEnd = end
                completedCount = next.size
            }
        }
        source = markdown
        blocks = next
        return next
    }
}

/** 按空行切段；代码块（```）和公式块（$$）里的空行不切。end 是下段起点，末段未封口时为 null。 */
private inline fun scanBlocks(md: String, from: Int, emit: (block: String, end: Int?) -> Unit) {
    var start = from
    var i = from
    var fence = false
    var math = false
    while (i < md.length) {
        val newline = md.indexOf('\n', i)
        val t = md.substring(i, if (newline < 0) md.length else newline).trim()
        if (t.startsWith("```") || t.startsWith("~~~")) fence = !fence
        else if (!fence && t == "$$") math = !math
        if (t.isEmpty() && !fence && !math) {
            if (i > start) emit(md.substring(start, i - 1), if (newline < 0) null else newline + 1)
            if (newline < 0) return
            start = newline + 1
        }
        if (newline < 0) break
        i = newline + 1
    }
    if (start < md.length) emit(md.substring(start).trimEnd('\n'), null)
}

internal fun splitBlocks(md: String): List<String> = buildList {
    scanBlocks(md, 0) { block, _ -> add(block) }
}

private object PlainMd {
    val heading = Regex("^(\\s*)#{1,6}\\s+")
    val quote = Regex("^(\\s*)>\\s?")
    val task = Regex("^(\\s*)[-*+]\\s+\\[( |x|X)]\\s+")
    val bullet = Regex("^(\\s*)[-*+]\\s+")
    val image = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    val link = Regex("\\[([^\\]]+)]\\(([^)\\s]+)[^)]*\\)")
    val bold = Regex("(\\*\\*|__)(.+?)\\1")
    val strike = Regex("~~(.+?)~~")
    val italic = Regex("(?<![\\w*])\\*(?!\\s)(.+?)(?<!\\s)\\*(?![\\w*])")
    val code = Regex("`([^`]+)`")
    val blankLines = Regex("\\n{3,}")
}

/**
 * 回答去掉 Markdown 符号后的纯文字，贴到微信、短信里不带一堆「**」「##」「|」。
 * 代码块留里面的代码（去掉 ``` 那两行），链接留文字和网址，列表换成「• 」，表格一行一行用空格隔开。
 */
internal fun markdownToPlain(md: String): String {
    val out = mutableListOf<String>()
    var fence = false
    for (raw in md.lineSequence()) {
        val line = raw.trimEnd()
        if (line.trimStart().startsWith("```")) { fence = !fence; continue }
        if (fence) { out += raw; continue }
        // 没有任何标记的普通正文不必逐条跑正则。
        if (line.none { it in "#>+-*_~`[|" }) { out += line; continue }
        // 表格分隔行（|---|:--:|）不要
        if (MD_TABLE_SEPARATOR.matches(line)) continue
        // 分割线
        if (MD_RULE.matches(line)) continue
        var t = line
        // 表格行：| a | b | → a  b
        if (t.trimStart().startsWith("|") && t.trimEnd().endsWith("|") && t.count { it == '|' } >= 2) {
            t = t.trim().removePrefix("|").removeSuffix("|").split("|").joinToString("  ") { it.trim() }
        }
        t = t.replace(PlainMd.heading, "$1") // 标题
            .replace(PlainMd.quote, "$1") // 引用
            .replace(PlainMd.task, "$1• ") // 任务列表
            .replace(PlainMd.bullet, "$1• ") // 无序列表
            .replace(PlainMd.image, "$1") // 图片
            .replace(PlainMd.link) { m ->
                val (text, url) = m.destructured
                if (text == url) url else "$text（$url）"
            }
            .replace(PlainMd.bold, "$2") // 粗体
            .replace(PlainMd.strike, "$1") // 删除线
            .replace(PlainMd.italic, "$1") // 斜体
            .replace(PlainMd.code, "$1") // 行内代码
        out += t
    }
    return out.joinToString("\n").replace(PlainMd.blankLines, "\n\n").trim()
}
