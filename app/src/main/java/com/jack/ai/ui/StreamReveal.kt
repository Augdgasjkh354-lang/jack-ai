package com.jack.ai.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import kotlinx.coroutines.flow.first

/**
 * 让回答柔和地流出来：模型一次吐一大段，屏幕上按打字的节奏一点点放出来。
 * 输出中固定每秒 100 字（每帧一两个字，连续地流，看得清在写什么）；模型写得更快的部分先攒着，
 * 模型写完后剩下的在一两秒内加速放完，不让人干等。思考过程不经过这里，照模型原速。
 */
object StreamReveal {
    /** 每条消息已经放出来多少字。消息滑出屏幕再滑回来时接着放，不会从头重放。 */
    internal val shown: MutableMap<String, Int> = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 256
    }

    /** 还有字没放完（回答已经收完了也可能还在放）：聊天列表据此继续跟着往下走。 */
    internal val pending = mutableStateMapOf<String, Int>()

    /** 这一帧放多少字。backlog 是还没放出来的字数，dt 是距上一帧的秒数，live 是模型是否还在输出。 */
    internal const val LIVE_RATE = 100.0

    /** 写完后：每秒放剩下的两倍，最少每秒 150 字。剩 600 字约一秒半放完，剩 3000 字约两秒半。 */
    internal fun charsPerSecond(backlog: Int, live: Boolean): Double =
        if (live) LIVE_RATE else maxOf(150.0, backlog * 2.0)
}

/** 返回现在该显示的那一段文字。streaming=false 且以前没放过的消息（翻历史）直接整段显示。 */
@Composable
fun rememberRevealedText(id: String, full: String, streaming: Boolean): String = rememberRevealedInk(id, full, streaming).text

/**
 * 放出来的文字，加上「墨迹」：[tail] 是末尾还没「干」的那几个字（0 就是全干了）。
 * 字在流时末尾十几个字从淡到实，新字是洇出来的；停下来（模型在想、写完了）三分之一秒内全部变实。
 */
class RevealedInk(val text: String, val tail: Float)

/** 墨迹最长几个字、停下后多久干透（秒）。 */
internal const val INK_TAIL = 14f
private const val INK_DRY = 0.3

@Composable
fun rememberRevealedInk(id: String, full: String, streaming: Boolean): RevealedInk {
    val ink = richFx()
    var tail by remember(id) { mutableFloatStateOf(0f) }
    var len by remember(id) { mutableIntStateOf(StreamReveal.shown[id] ?: if (streaming) 0 else full.length) }
    // 上次长字的时刻：模型写完（streaming 变了、下面重开）时接着用，墨迹不会闪一下变实再变淡
    val grewAt = remember(id) { longArrayOf(0L) }
    val latest by rememberUpdatedState(full)
    // 列表换页时同一条消息可能短暂显示两次，按显示实例计数。
    if (len < full.length) DisposableEffect(id) {
        StreamReveal.pending[id] = (StreamReveal.pending[id] ?: 0) + 1
        onDispose {
            val left = (StreamReveal.pending[id] ?: 1) - 1
            if (left == 0) StreamReveal.pending.remove(id) else StreamReveal.pending[id] = left
        }
    }
    // 追上正文、墨迹干透就停止取帧。新字和干透落在同一帧时，条件可能一直为真，
    // 不能让协程自行退出后等重组重启，否则新字会一直藏到请求结束。
    if (streaming || len != full.length || tail > 0f) LaunchedEffect(id, streaming, ink) {
        var acc = 0.0
        var last = 0L
        while (true) {
            val now = withFrameNanos { it }
            val dt = if (last == 0L) 1.0 / 60 else ((now - last) / 1e9).coerceAtMost(0.1)
            last = now
            // 墨迹：上次长字到现在越久越干
            val grew = grewAt[0]
            tail = if (!ink || grew == 0L) 0f else (INK_TAIL * (1.0 - (now - grew) / 1e9 / INK_DRY)).coerceIn(0.0, INK_TAIL.toDouble()).toFloat()
            val target = latest.length
            if (len > target) len = target // 内容被换掉了（比如出错重来）
            val backlog = target - len
            if (backlog <= 0) {
                StreamReveal.shown[id] = len
                acc = 0.0
                if (tail <= 0f) {
                    snapshotFlow { latest.length }.first { it != len }
                    last = 0L
                }
                continue
            }
            acc += StreamReveal.charsPerSecond(backlog, streaming) * dt
            val step = acc.toInt()
            if (step > 0) {
                acc -= step
                var next = (len + step).coerceAtMost(target)
                // 别把一个表情（两个字符）切成两半
                if (next < target && Character.isHighSurrogate(latest[next - 1])) next++
                len = next
                StreamReveal.shown[id] = len
                grewAt[0] = now
                if (ink) tail = INK_TAIL
            }
        }
    }
    return RevealedInk(if (len >= full.length) full else full.substring(0, len), tail)
}

/** 正在写的那几个字：末尾 [tail] 个字越往后越淡（最后一个字约 15%）。tail 为 0 原样返回。 */
internal fun AnnotatedString.inkTail(color: Color, tail: Float): AnnotatedString {
    if (tail <= 0.5f || text.isEmpty()) return this
    val src = this
    val k = kotlin.math.ceil(tail).toInt().coerceAtMost(src.length)
    return buildAnnotatedString {
        append(src)
        for (d in 0 until k) {
            val pos = src.length - 1 - d
            if (src[pos].isWhitespace()) continue
            val a = (0.12f + 0.88f * (d + 0.5f) / tail).coerceAtMost(1f)
            if (a < 0.99f) addStyle(SpanStyle(color = color.copy(alpha = color.alpha * a)), pos, pos + 1)
        }
    }
}

/** 这一段是不是回答末尾正在写的那段：是的话给墨迹的字数（MarkdownBlocks 只给最后一段）。 */
internal val LocalInkTail = androidx.compose.runtime.compositionLocalOf { 0f }
