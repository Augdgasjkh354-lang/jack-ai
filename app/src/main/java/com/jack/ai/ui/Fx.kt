package com.jack.ai.ui

import android.os.Build
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.roundToInt

/*
 * 特效：比 MotionKit 里那些「过渡」更花一点的东西——会流动的光、扫过的亮带、迸出来的光点、跟着手指倾斜的卡片。
 * 全都看「动态特效」（设置 → 外观）和系统的动画开关：任何一个关了，就退回静止的样子，不影响功能。
 * 一直在动的（光边、扫光）只在需要时才转：Kavi 在干活、在想的时候；不在屏幕上就不画，不费电。
 */

/** 设置里的「动态特效」开没开（JackTheme 按设置提供）。 */
val LocalRichFx = staticCompositionLocalOf { true }

/** 特效开着：设置里开了，系统也没关动画。 */
@Composable
@ReadOnlyComposable
fun richFx(): Boolean = LocalRichFx.current && !reduceMotion() && !LocalPowerSave.current

/** 录音、回答和引导共用的状态灯。静止时不创建循环动画。 */
@Composable
internal fun statusPulse(duration: Int, peak: Float = 1f, fixed: Float = 1f): androidx.compose.runtime.State<Float> {
    if (!richFx()) return remember(fixed) { mutableFloatStateOf(fixed) }
    return rememberInfiniteTransition(label = "status").animateFloat(0.35f, peak,
        infiniteRepeatable(tween(duration), androidx.compose.animation.core.RepeatMode.Reverse), label = "light")
}

/** 本地截图测试关掉着色器（Robolectric 编不了 AGSL）。 */
object FxConfig { @Volatile var shaders = true }

/**
 * 流光的那几种颜色：蓝、紫、粉、金、青，像极光、像肥皂泡上的虹彩。
 * 选了主题色（不是黑白）就把主题色放进去打头，光边和 App 的颜色是一家的。
 */
@Composable
@ReadOnlyComposable
fun auroraColors(): List<Color> {
    val dark = isDarkSurface
    val base = if (dark) listOf(Color(0xFF6AA5FF), Color(0xFFAB8CFF), Color(0xFFFF7EB6), Color(0xFFFFC46B), Color(0xFF4FE0C8))
    else listOf(Color(0xFF3B82F6), Color(0xFF8B5CF6), Color(0xFFEC4899), Color(0xFFF59E0B), Color(0xFF14B8A6))
    val p = MaterialTheme.colorScheme.primary
    // 黑白主题的主色是纯黑 / 纯白，放进去会把彩虹冲灰，只在彩色主题时加
    val tinted = p.red != p.green || p.green != p.blue
    return if (tinted) listOf(p) + base.take(4) else base
}

/** 转着走的扫描渐变：[angle] 度。Compose 的 sweepGradient 不能转，自己拿安卓的 SweepGradient 套个矩阵。 */
private class TurningSweep(private val colors: List<Color>, private val angle: Float) : ShaderBrush() {
    override fun createShader(size: Size): Shader {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val ring = (colors + colors.first()).map { it.toArgb() }.toIntArray()
        return android.graphics.SweepGradient(cx, cy, ring, null).apply {
            setLocalMatrix(android.graphics.Matrix().apply { setRotate(angle, cx, cy) })
        }
    }
    override fun equals(other: Any?) = other is TurningSweep && other.angle == angle && other.colors == colors
    override fun hashCode() = angle.hashCode() * 31 + colors.hashCode()
}

/**
 * 「Kavi 在干活」的光边：[active] 时 [shape] 的一圈边变成缓缓转动的极光色，外面晕开一层柔光；开始、结束都是淡入淡出。
 * 挂在裁剪（clip / glass）之前，柔光才能晕到外面去。
 */
fun Modifier.auroraEdge(active: Boolean, shape: Shape, width: Dp = 1.5.dp, glow: Dp = 10.dp): Modifier = composed {
    val rich = richFx()
    val on by animateFloatAsState(if (active && rich) 1f else 0f, tween(if (active) 700 else 450), label = "auroraOn")
    if (on == 0f && !(active && rich)) return@composed this
    val spin by rememberInfiniteTransition(label = "aurora").animateFloat(
        0f, 360f, infiniteRepeatable(tween(5200, easing = LinearEasing)), label = "spin",
    )
    // 光晕一胀一缩，像在呼吸
    val breath by rememberInfiniteTransition(label = "auroraBreath").animateFloat(
        0f, 1f, infiniteRepeatable(tween(1800, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breath",
    )
    val colors = auroraColors()
    val dark = isDarkSurface
    drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val w = width.toPx()
        val g = glow.toPx()
        onDrawWithContent {
            val brush = TurningSweep(colors, spin)
            val a = on
            // 柔光：几层越来越粗、越来越淡的描边叠出来（老系统也能画，不用模糊）
            val haze = (if (dark) 0.22f else 0.16f) * (0.75f + 0.25f * breath)
            for (k in 3 downTo 1) {
                drawOutline(outline, brush, alpha = a * haze / k, style = Stroke(w + g * k / 3f * (0.85f + 0.15f * breath)))
            }
            drawContent()
            drawOutline(outline, brush, alpha = a * (if (dark) 0.95f else 0.85f), style = Stroke(w))
        }
    }
}

/** 聚焦时留一道淡色玻璃边，开始回答时沿边缘向发送键扫一次。 */
internal fun Modifier.inputLight(focused: Boolean, launched: Int, shape: Shape): Modifier = composed {
    if (!richFx()) return@composed this
    val focus by animateFloatAsState(if (focused) 1f else 0f, tween(240), label = "inputFocus")
    val sweep = remember { Animatable(1f) }
    val initial = remember { launched }
    LaunchedEffect(launched) {
        if (launched != initial) {
            sweep.snapTo(0f)
            sweep.animateTo(1f, tween(440))
        }
    }
    val hues = auroraColors()
    drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        val rim = Brush.horizontalGradient(listOf(hues.first(), hues[1], hues.last()))
        val line = Stroke(1.dp.toPx())
        val flash = Stroke(2.dp.toPx())
        onDrawWithContent {
            drawContent()
            if (focus > 0f) drawOutline(outline, rim, alpha = focus * 0.58f, style = line)
            if (sweep.value < 1f) {
                val band = size.width * 0.29f
                val x = (size.width + 2 * band) * sweep.value - band
                val shine = Brush.horizontalGradient(listOf(Color.Transparent, hues.last(), Color.White,
                    hues.first(), Color.Transparent), startX = x - band, endX = x + band)
                drawOutline(outline, shine, style = flash)
            }
        }
    }
}

/**
 * 一道亮带从左往右扫过：「思考中…」「正在搜索」这类在忙的字用。字平时淡一点，亮带扫到的地方是原色。
 * 只在绘制时读动画，不会每帧重组；不忙了、特效关了就是原样。
 */
fun Modifier.shimmer(active: Boolean, period: Int = 1500, dim: Float = 0.42f): Modifier = composed {
    if (!active || !richFx()) return@composed this
    val p by rememberInfiniteTransition(label = "shimmer").animateFloat(
        0f, 1f, infiniteRepeatable(tween(period, easing = LinearEasing)), label = "p",
    )
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val band = maxOf(size.width * 0.32f, 56.dp.toPx())
        val x = -band + (size.width + band * 2f) * p
        val low = Color.Black.copy(alpha = dim)
        drawRect(
            Brush.horizontalGradient(listOf(low, Color.Black, low), startX = x - band, endX = x + band, tileMode = TileMode.Clamp),
            blendMode = BlendMode.DstIn,
        )
    }
}

/**
 * 进场：一道带软边的「幕」从左往右拉开把字露出来，拉完再有一道虹彩的光从字上掠过一次。大标题（空白页的问候）用。
 * [key] 变了重播一次。
 */
fun Modifier.wipeIn(key: Any?, delayMs: Long = 120): Modifier = composed {
    val rich = richFx()
    val reveal = remember(key) { Animatable(if (rich) 0f else 1f) }
    val glint = remember(key) { Animatable(if (rich) 0f else 1f) }
    LaunchedEffect(key, rich) {
        if (!rich) { reveal.snapTo(1f); glint.snapTo(1f); return@LaunchedEffect }
        kotlinx.coroutines.delay(delayMs)
        reveal.animateTo(1f, tween(720, easing = FastOutSlowInEasing))
        glint.animateTo(1f, tween(1100, easing = LinearEasing))
    }
    val colors = auroraColors()
    graphicsLayer {
        compositingStrategy = CompositingStrategy.Offscreen
        translationY = (1f - reveal.value) * 10.dp.toPx()
    }.drawWithContent {
        drawContent()
        val r = reveal.value
        val soft = maxOf(size.width * 0.25f, 40.dp.toPx())
        if (r < 1f) {
            val edge = -soft + (size.width + soft) * r
            drawRect(
                Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = edge, endX = edge + soft),
                blendMode = BlendMode.DstIn,
            )
        }
        val g = glint.value
        if (r >= 1f && g in 0.001f..0.999f) {
            val band = maxOf(size.width * 0.4f, 80.dp.toPx())
            val x = -band + (size.width + band * 2f) * g
            val fade = sin(g * PI).toFloat()
            drawRect(
                Brush.horizontalGradient(listOf(Color.Transparent) + colors.take(3).map { it.copy(alpha = 0.9f * fade) } + Color.Transparent,
                    startX = x - band, endX = x + band),
                blendMode = BlendMode.SrcAtop,
            )
        }
    }
}

/** 新消息入场结束后移除临时图层，关掉系统动画时立即显示，不因切换设置重播。 */
private fun Modifier.messageEntry(mine: Boolean, rise: Int): Modifier = composed {
    val rich = richFx()
    val off = reduceMotion()
    var finished by remember { mutableStateOf(off) }
    if (finished) return@composed this
    val p = remember { Animatable(0f) }
    LaunchedEffect(off) {
        if (!off) {
            if (mine && rich) p.animateTo(1f, spring(dampingRatio = 0.87f, stiffness = 650f))
            else p.animateTo(1f, tween(if (rich) 245 else 175, easing = FastOutSlowInEasing))
        }
        finished = true
    }
    if (off) return@composed this
    graphicsLayer {
        val v = p.value
        alpha = (v * if (mine) 2f else 1.3f).coerceIn(0f, 1f)
        translationY = (1f - v) * (if (rich) rise else 6).dp.toPx()
        if (mine && rich) {
            // 长气泡从右下角放大时限制上沿位移，避免整段文字跟着弹跳。
            transformOrigin = TransformOrigin(1f, 1f)
            scaleX = 1f - (1f - v) * minOf(0.065f, 12.dp.toPx() / size.height.coerceAtLeast(1f))
            scaleY = scaleX
        }
        // 大段内容和低功耗状态只做轻浮入，不对整页文字施加模糊。
        renderEffect = if (!mine && rich && Build.VERSION.SDK_INT >= 31 && size.height <= 160.dp.toPx() && v < 0.65f) {
            val r = (1f - v) * (1f - v) * 3.dp.toPx()
            if (r > 0.5f) BlurEffect(r, r, TileMode.Decal) else null
        } else null
    }
}

fun Modifier.launchIn(): Modifier = messageEntry(mine = true, rise = 18)

fun Modifier.focusIn(rise: Int = 8): Modifier = messageEntry(mine = false, rise = rise)

/**
 * [trigger] 变了：从中间迸出一圈光环和一圈小光点（发出去的那一下）。trigger 为 0 不播。
 */
fun Modifier.burst(trigger: Int, color: Color? = null): Modifier = composed {
    if (!richFx()) return@composed this
    val p = remember { Animatable(1f) }
    val colors = auroraColors()
    LaunchedEffect(trigger) {
        if (trigger == 0) return@LaunchedEffect
        p.snapTo(0f)
        p.animateTo(1f, tween(620, easing = FastOutSlowInEasing))
    }
    drawWithContent {
        val v = p.value
        if (v < 1f) {
            val c = center
            val r0 = size.minDimension / 2f
            val fade = 1f - v
            drawCircle(color ?: colors.first(), r0 * (1f + 0.55f * v), c, alpha = 0.55f * fade, style = Stroke((2.5f * fade + 0.5f).dp.toPx()))
            val n = 10
            for (i in 0 until n) {
                val a = (i * 2 * PI / n + 0.3).toFloat()
                val d = r0 * (0.9f + 0.85f * v)
                val dot = colors[i % colors.size]
                drawCircle(dot, (2.6f * fade).dp.toPx(), Offset(c.x + cos(a) * d, c.y + sin(a) * d), alpha = fade)
            }
        }
        drawContent()
    }
}

/**
 * 按下去：往手指按的那一边微微压下去（3D 倾斜几度）、缩一点，按的地方亮起一团淡淡的光；松手弹回来。
 * 和 clickable 用同一个 interactionSource。特效关了就只缩一下（和 [pressScale] 一样）。
 */
fun Modifier.pressTilt(source: InteractionSource, shape: Shape, to: Float = 0.98f, maxDeg: Float = 2.5f): Modifier = composed {
    if (!richFx()) return@composed pressScale(source, to)
    var press by remember(source) { mutableStateOf<PressInteraction.Press?>(null) }
    var last by remember(source) { mutableStateOf(Offset.Unspecified) }
    LaunchedEffect(source) {
        source.interactions.collect { i ->
            when (i) {
                is PressInteraction.Press -> { press = i; last = i.pressPosition }
                is PressInteraction.Release -> if (i.press == press) press = null
                is PressInteraction.Cancel -> if (i.press == press) press = null
            }
        }
    }
    // 倾角、缩放、亮光共用一条弹簧。尺寸从绘制层取，不为每张卡片监听布局变化。
    val amount by animateFloatAsState(if (press != null) 1f else 0f,
        spring(dampingRatio = 0.82f, stiffness = 850f), label = "pressTilt")
    val dark = isDarkSurface
    graphicsLayer {
        val v = amount.coerceIn(0f, 1f)
        val at = last
        if (at.isSpecified && size.minDimension > 0f) {
            rotationX = (1f - 2f * at.y / size.height).coerceIn(-1f, 1f) * maxDeg * v
            rotationY = (2f * at.x / size.width - 1f).coerceIn(-1f, 1f) * maxDeg * 0.6f * v
        }
        scaleX = 1f - (1f - to) * v; scaleY = scaleX
        cameraDistance = 14f * density
    }.drawWithCache {
        val at = last
        val shine = if (at.isSpecified && size.minDimension > 0f) Brush.radialGradient(
            listOf(Color.White.copy(alpha = if (dark) 0.09f else 0.25f), Color.Transparent), at, size.maxDimension * 0.6f,
        ) else null
        val outline = if (shine != null) shape.createOutline(size, layoutDirection, this) else null
        onDrawWithContent {
            drawContent()
            if (amount > 0.01f && shine != null && outline != null) {
                drawOutline(outline, shine, alpha = amount.coerceAtMost(1f),
                    blendMode = if (dark) BlendMode.Plus else BlendMode.SrcOver)
            }
        }
    }
}

/** 四角的星芒：中间收腰的四角星（Kavi 的那颗星）。 */
internal fun sparklePath(c: Offset, r: Float, waist: Float = 0.18f): Path = Path().apply {
    val k = r * waist
    moveTo(c.x, c.y - r)
    quadraticTo(c.x + k, c.y - k, c.x + r, c.y)
    quadraticTo(c.x + k, c.y + k, c.x, c.y + r)
    quadraticTo(c.x - k, c.y + k, c.x - r, c.y)
    quadraticTo(c.x - k, c.y - k, c.x, c.y - r)
    close()
}

/**
 * 一直走的秒表（秒），给要连续动的画面用；只在画面在屏幕上时走。
 * 用「无限动画」那种取帧：界面测试里它不走，测试才等得到界面静下来。
 */
@Composable
fun rememberFxClock(running: Boolean = true): androidx.compose.runtime.State<Float> {
    val t = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        // 只有天空和星光读这个钟。按实际时间走，但每秒最多更新 30 次，手势和文字仍跟着屏幕刷新。
        val step = 1_000_000_000L / 30
        var previous = withInfiniteAnimationFrameNanos { it }
        var elapsed = (t.floatValue * 1e9).toLong()
        while (true) withInfiniteAnimationFrameNanos { now ->
            val before = elapsed / step
            // 长时间离开应用后，接着原来的位置飘，别让流星跳过整片天。
            elapsed += (now - previous).coerceIn(0L, 80_000_000L)
            previous = now
            if (elapsed / step != before) t.floatValue = (elapsed / 1e9).toFloat()
        }
    }
    return t
}

/** 画一颗星芒，带一圈光晕。 */
internal fun DrawScope.drawSparkle(c: Offset, r: Float, color: Color, glow: Color = color, alpha: Float = 1f, turn: Float = 0f) {
    if (alpha <= 0.01f) return
    drawCircle(Brush.radialGradient(listOf(glow.copy(alpha = 0.35f * alpha), Color.Transparent), c, r * 1.6f), r * 1.6f, c)
    val path = sparklePath(c, r)
    rotate(turn, c) { drawPath(path, color, alpha = alpha) }
}

/**
 * 侧边栏拉开时，后面的聊天页往后退：缩小一点、往右让一点、四角变圆，Android 12 起再慢慢糊开（像隔着一层毛玻璃）。
 * 跟着手指拉的程度走，不是开了才变。只在绘制层变，不重组。
 */
fun Modifier.drawerDepth(state: androidx.compose.material3.DrawerState): Modifier = composed {
    if (!richFx()) return@composed this
    val d = LocalDensity.current
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    val shift = with(d) { 18.dp.toPx() } * if (rtl) -1f else 1f
    val corner = with(d) { 24.dp.toPx() }
    val maxWidth = with(d) { androidx.compose.material3.DrawerDefaults.MaximumDrawerWidth.roundToPx().toFloat() }
    // 只有真的拉开才创建模糊，最多缓存 8 档。关闭时不保留缩放和偏移。
    val effects = if (Build.VERSION.SDK_INT >= 31 && !LocalLowRam.current) remember(d) { arrayOfNulls<BlurEffect>(8) } else null
    graphicsLayer {
        val off = state.currentOffset
        val width = minOf(size.width, maxWidth)
        val p = if (off.isFinite() && width > 0f) (1f + off / width).coerceIn(0f, 1f) else 0f
        scaleX = 1f - 0.04f * p; scaleY = scaleX
        translationX = shift * p
        clip = p > 0.005f
        if (clip) shape = androidx.compose.foundation.shape.RoundedCornerShape(corner * p)
        val step = (8 * p).roundToInt()
        renderEffect = if (effects != null && step > 0) {
            val r = step.dp.toPx()
            effects[step - 1] ?: BlurEffect(r, r, TileMode.Clamp).also { effects[step - 1] = it }
        } else null
    }
}
