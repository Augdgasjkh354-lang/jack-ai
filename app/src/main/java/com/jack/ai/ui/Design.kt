package com.jack.ai.ui

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.ui.unit.IntOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.jack.ai.R
import dev.chrisbanes.haze.hazeEffect
import dev.chrisbanes.haze.hazeSource

/**
 * 全 App 共用的那套样子：圆角、分类色、代码字体、动效、触感。
 * 新写界面时从这里拿，不再各处写死数字和色值。
 */

/** 圆角只有这五档：小标签 8、小方块和按钮 12、提示条和图片 16、卡片和气泡 22、输入框、弹出菜单和底部面板 30。 */
object Radii {
    val xs = RoundedCornerShape(8.dp)
    val s = RoundedCornerShape(12.dp)
    val m = RoundedCornerShape(16.dp)
    val l = RoundedCornerShape(22.dp)
    val xl = RoundedCornerShape(30.dp)

    /** 聊天气泡：自己说的右上角收小，对方说的左上角收小。 */
    val bubbleMine = RoundedCornerShape(22.dp, 8.dp, 22.dp, 22.dp)
    val bubbleTheirs = RoundedCornerShape(8.dp, 22.dp, 22.dp, 22.dp)

    /** 从底下升起来的面板：只有上面两个角是圆的。 */
    val sheetTop = RoundedCornerShape(topStart = 30.dp, topEnd = 30.dp)
}

/** 现在是不是深色的底（记忆页那种自带夜色的也算）。 */
val isDarkSurface: Boolean
    @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.surface.luminance() < 0.5f

/**
 * 简约列表（设置这类页面，学 Mika）：浅灰的页面上放纯白分组，灰底够深，分组不用描边也不投影就分得开；
 * 深色下页面纯黑、分组深灰。
 */
val plainListBg: Color
    @Composable @ReadOnlyComposable get() = if (isDarkSurface) MaterialTheme.colorScheme.background else Color(0xFFF2F2F4)

/** 简约列表里分组卡片的底。 */
val plainCard: Color
    @Composable @ReadOnlyComposable get() =
        if (isDarkSurface) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLowest

/**
 * 分类用的颜色（工具图标、设置分组、状态点）：浅色模式用深一点的，深色模式用亮一点的，
 * 在两种底上都看得清。和强调色无关，换主题色时它们不变。
 */
enum class Hue(private val light: Long, private val dark: Long) {
    BLUE(0xFF2F6FEB, 0xFF6AA5FF),
    VIOLET(0xFF7C4DEB, 0xFFAB94FF),
    GREEN(0xFF1E9461, 0xFF4CC98A),
    ORANGE(0xFFE0561A, 0xFFFF9257),
    AMBER(0xFFD98200, 0xFFF2B544),
    RED(0xFFE5484D, 0xFFFF7A7F),
    SKY(0xFF0C8FD6, 0xFF4FC3F7),
    GRAY(0xFF6B7280, 0xFFA3A8B4);

    val color: Color
        @Composable @ReadOnlyComposable get() = Color(if (isDarkSurface) dark else light)

    /** 图标后面那块浅色底。 */
    val wash: Color
        @Composable @ReadOnlyComposable get() = color.copy(alpha = if (isDarkSurface) 0.2f else 0.12f)

    companion object {
        /** 老数据里存的是色值（比如常用开场的 tint）：按最接近的那一类取色。 */
        fun of(argb: Long): Hue = entries.minBy { h ->
            val a = Color(argb); val b = Color(h.light)
            val dr = a.red - b.red; val dg = a.green - b.green; val db = a.blue - b.blue
            dr * dr + dg * dg + db * db
        }
    }
}

/** 文件类型的标签色：白字压在上面，两种模式下都一样。 */
object FileColors {
    val word = Color(0xFF2B579A)
    val slides = Color(0xFFD24726)
    val sheet = Color(0xFF217346)
    val pdf = Color(0xFFB3261E)
    val image = Color(0xFF3F9499)
    val text = Color(0xFF737373)
    val code = Color(0xFF7B5BA6)
}

/** 代码用的等宽字体（JetBrains Mono，只带了英文和符号；中文自动落回系统字体）。 */
val CodeFont = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)

/** 等宽数字：金额、时间、计数一位一位对齐，数字变的时候不左右晃。 */
val TextStyle.tabular: TextStyle get() = copy(fontFeatureSettings = "tnum")

/** 动效的时长：小的状态变化、展开收起、整页切换。 */
object Motion {
    const val QUICK = 140
    const val NORMAL = 220
    const val PAGE = 280
}

/** 同级页面从底栏上方轻轻展开，底栏中心留在原位。 */
internal fun tabTransition(): ContentTransform {
    val anchor = androidx.compose.ui.graphics.TransformOrigin(0.5f, 1f)
    return (fadeIn(tween(170, delayMillis = 20)) +
        scaleIn(tween(215), initialScale = 0.988f, transformOrigin = anchor)) togetherWith
        (fadeOut(tween(120)) + scaleOut(tween(150), targetScale = 0.994f, transformOrigin = anchor))
}

/**
 * 整页切换：进一页时新页从右边弹着滑进来、淡入，旧页往后沉（缩小一点、变淡），像一张张纸叠上去；返回时反过来，
 * 上面那页滑走，下面那页从后面浮回来。位移用弹簧，切到一半又返回也接得上。[depth] 是切过去以后的页数，越深的页叠得越上面。
 */
fun pageTransition(forward: Boolean, depth: Int = 0): ContentTransform {
    val move = spring<IntOffset>(dampingRatio = 0.94f, stiffness = 640f, visibilityThreshold = IntOffset(1, 1))
    val fade = tween<Float>(190)
    val quick = tween<Float>(150)
    val sink = spring<Float>(dampingRatio = 1f, stiffness = 580f)
    return if (forward) {
        ContentTransform(
            slideInHorizontally(move) { it / 8 } + fadeIn(fade),
            slideOutHorizontally(move) { -it / 26 } + scaleOut(sink, targetScale = 0.982f) + fadeOut(quick),
            targetContentZIndex = depth.toFloat(),
        )
    } else {
        ContentTransform(
            slideInHorizontally(move) { -it / 26 } + scaleIn(sink, initialScale = 0.982f) + fadeIn(fade),
            slideOutHorizontally(move) { it / 8 } + fadeOut(quick),
            // 按层数叠：返回时被关掉的那页（更深一层）在上面滑走，下面那页从后面浮上来
            targetContentZIndex = depth.toFloat(),
        )
    }
}

/** 按下去微微缩一下，松手弹回来。和 clickable 用同一个 interactionSource。 */
fun Modifier.pressScale(source: InteractionSource, to: Float = 0.96f): Modifier = composed {
    if (reduceMotion()) return@composed this
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) to else 1f, spring(dampingRatio = 0.78f, stiffness = 850f), label = "press")
    graphicsLayer { scaleX = scale; scaleY = scale }
}

/** 深色模式下给卡片描一道很淡的亮边，一层一层分得更清楚；浅色模式不画。 */
fun Modifier.hairline(shape: Shape): Modifier = composed {
    if (isDarkSurface) border(1.dp, Color.White.copy(alpha = 0.07f), shape) else this
}

/**
 * 全 App 统一的卡片：浅色是白底加一道细边，深色是比底色亮一档的灰加很淡的亮边（和设置页、提醒卡一个样子）。
 * ui 包里直接写 Card(...) 就是这个，别 import material3 的 Card，否则会盖掉。
 * 传了 [colors] 的（比如记忆页的夜空卡）按传的颜色画、不加边。
 */
@Composable
fun Card(
    modifier: Modifier = Modifier,
    shape: Shape = Radii.l,
    colors: androidx.compose.material3.CardColors? = null,
    border: androidx.compose.foundation.BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) = androidx.compose.material3.Card(modifier, shape, colors ?: cardColors(), border = border ?: if (colors == null) cardEdge() else null, content = content)

@Composable
fun Card(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = Radii.l,
    colors: androidx.compose.material3.CardColors? = null,
    border: androidx.compose.foundation.BorderStroke? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    // 按下去往手指那边微微压下去、亮一下（特效关了就只缩一下）
    androidx.compose.material3.Card(onClick, modifier.pressTilt(press, shape, 0.98f), enabled, shape, colors ?: cardColors(),
        border = border ?: if (colors == null) cardEdge() else null, interactionSource = press, content = content)
}

@Composable
private fun cardColors() = androidx.compose.material3.CardDefaults.cardColors(containerColor = plainCard, contentColor = MaterialTheme.colorScheme.onSurface)

/** 卡片的边：浅色用分隔线的颜色，深色用很淡的白。 */
@Composable
fun cardEdge(): androidx.compose.foundation.BorderStroke =
    androidx.compose.foundation.BorderStroke(1.dp, if (isDarkSurface) Color.White.copy(alpha = 0.07f) else MaterialTheme.colorScheme.outlineVariant)

/** 展开 / 收起的小箭头：转过去，不是换一个图标。 */
@Composable
fun Chevron(expanded: Boolean, modifier: Modifier = Modifier, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    val turn by animateFloatAsState(if (expanded) 180f else 0f, Springs.defaultSpatial(), label = "chevron")
    Icon(Icons.Default.KeyboardArrowDown, if (expanded) "收起" else "展开", modifier.graphicsLayer { rotationZ = turn }, tint = tint)
}

/**
 * Kavi 在忙的那颗「星」：一个带光晕的小点，慢慢地一明一暗。
 * 等回答、正在写的时候用它，不用转圈。
 * 开着「动态特效」时是一颗四角星芒：慢慢转、一胀一缩，光晕在几种极光色之间流转，旁边一颗小星和它此起彼伏地闪。
 */
@Composable
fun BreathingStar(modifier: Modifier = Modifier, size: Dp = 18.dp, color: Color = MaterialTheme.colorScheme.onSurface) {
    if (richFx()) {
        val t = rememberInfiniteTransition(label = "star")
        val beat by t.animateFloat(0f, 1f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "beat")
        val turn by t.animateFloat(0f, 360f, infiniteRepeatable(tween(7000, easing = androidx.compose.animation.core.LinearEasing)), label = "turn")
        val hue by t.animateFloat(0f, 1f, infiniteRepeatable(tween(4200, easing = androidx.compose.animation.core.LinearEasing)), label = "hue")
        val glows = auroraColors()
        Canvas(modifier.size(size)) {
            val c = Offset(this.size.width / 2, this.size.height / 2)
            val r = this.size.minDimension / 2
            // 光晕的颜色在几种极光色之间慢慢过渡
            val f = hue * glows.size
            val i = f.toInt() % glows.size
            val glow = androidx.compose.ui.graphics.lerp(glows[i], glows[(i + 1) % glows.size], f - f.toInt())
            drawCircle(Brush.radialGradient(listOf(glow.copy(alpha = 0.22f + 0.28f * beat), Color.Transparent), c, r), r, c)
            drawSparkle(c, r * (0.52f + 0.14f * beat), color, glow, alpha = 0.75f + 0.25f * beat, turn = turn * 0.25f)
            // 右上角的小星：大星暗的时候它亮
            val small = Offset(c.x + r * 0.62f, c.y - r * 0.62f)
            drawSparkle(small, r * 0.2f * (0.4f + 0.6f * (1f - beat)), color, glow, alpha = 0.9f * (1f - beat))
        }
        return
    }
    Canvas(modifier.size(size)) {
        val beat = 0.7f
        val c = Offset(this.size.width / 2, this.size.height / 2)
        val r = this.size.minDimension / 2
        drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.10f + 0.22f * beat), Color.Transparent), c, r), r, c)
        drawCircle(color.copy(alpha = 0.55f + 0.45f * beat), r * (0.26f + 0.10f * beat), c)
    }
}

/** 触感：跟着系统的「触摸振动」开关走，系统里关了就不震。 */
class Haptics(private val view: View) {
    /** 轻轻一下：发送、切换开关。 */
    fun tick() { view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK) }

    /** 挑了一个（换页签、换版本、选模型）：比 tick 更轻更脆，像拨盘的一格。 */
    fun select() {
        view.performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK)
    }

    /** 长按出菜单。 */
    fun longPress() { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }

    /** 出错、做不了：和「做完了」区分开的一下。老系统用长按那下代替。 */
    fun reject() {
        view.performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.LONG_PRESS)
    }

    /** 做完了：回答写完。老系统没有这一种，用轻的那下代替。 */
    fun done() {
        view.performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CONTEXT_CLICK)
    }
}

@Composable
fun rememberHaptics(): Haptics {
    val view = LocalView.current
    return remember(view) { Haptics(view) }
}

/**
 * 全 App 的开关都走这一个：和系统的一样，只是拨动时轻轻震一下。
 * （同一个包里的这个 Switch 会盖过 material3 的，界面代码照常写 Switch(...) 就行。）
 */
@Composable
fun Switch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val haptics = rememberHaptics()
    androidx.compose.material3.Switch(
        checked = checked,
        onCheckedChange = onCheckedChange?.let { change -> { on -> haptics.tick(); change(on) } },
        modifier = modifier,
        enabled = enabled,
    )
}

/**
 * 毛玻璃。整屏会滚动的内容挂 [glassSource]，浮在它上面的东西（顶栏、输入框、圆按钮、标题胶囊）用 [glass]：
 * 后面的消息真的被模糊，再压一层半透明的灰（Android 12 起；更老的系统退成一层更不透明的灰）。
 * 没有可模糊的底时（设置页、侧边栏，或者自己就在可滚动内容里面），[glass] 退成一层很淡的半透明。
 */
val LocalGlass = androidx.compose.runtime.staticCompositionLocalOf<dev.chrisbanes.haze.HazeState?> { null }

/** 关掉就全部退成半透明，不做模糊（本地截图测试用：Robolectric 编不了模糊用的着色器）。 */
object GlassConfig { @Volatile var blur = true }

/** 采样和显示要同时停下，否则省电时仍会为没用到的模糊录制整页。 */
@Composable
@ReadOnlyComposable
private fun blurGlass() = GlassConfig.blur && android.os.Build.VERSION.SDK_INT >= 31 &&
    !LocalLowRam.current && !LocalPowerSave.current

private fun glassTint(dark: Boolean) = if (dark) Color(0xFF2A2A2D) else Color(0xFFF2F2F4)

/** 玻璃片的颜色：浅色是带一点灰的白，深色是比纯黑亮几档的灰；颗粒只留薄薄一层。 */
@Composable
fun glassStyle(): dev.chrisbanes.haze.HazeStyle {
    val dark = isDarkSurface
    val bg = MaterialTheme.colorScheme.background
    return remember(dark, bg) {
        val tint = glassTint(dark)
        dev.chrisbanes.haze.HazeStyle(
            backgroundColor = bg,
            tint = dev.chrisbanes.haze.HazeTint(tint.copy(alpha = if (dark) 0.6f else 0.7f)),
            blurRadius = 20.dp,
            noiseFactor = 0.028f,
            fallbackTint = dev.chrisbanes.haze.HazeTint(tint.copy(alpha = 0.92f)),
        )
    }
}

/** 顶栏、输入框后面那一整条：颜色和底色一样，只是半透明加模糊，消息滚进去是渐渐糊掉，不是一刀切掉。 */
@Composable
fun barStyle(): dev.chrisbanes.haze.HazeStyle {
    val bg = MaterialTheme.colorScheme.background
    return remember(bg) {
        dev.chrisbanes.haze.HazeStyle(
            backgroundColor = bg,
            tint = dev.chrisbanes.haze.HazeTint(bg.copy(alpha = 0.72f)),
            blurRadius = 24.dp,
            noiseFactor = 0f,
            fallbackTint = dev.chrisbanes.haze.HazeTint(bg.copy(alpha = 0.94f)),
        )
    }
}

/** 没有可模糊的底时，玻璃退成这层淡淡的半透明。 */
val glassFill: Color
    @Composable @ReadOnlyComposable get() = if (isDarkSurface) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.045f)

/** 玻璃的边：上沿亮、下沿淡，像光从上面打下来。 */
@Composable
@ReadOnlyComposable
fun glassEdge(): Brush = if (isDarkSurface) Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.20f), Color.White.copy(alpha = 0.05f)))
    else Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.04f), Color.Black.copy(alpha = 0.09f)))

/** 会被模糊的那层内容。里面的东西自己不再取模糊（自己模糊自己会套娃），退成半透明。 */
@Composable
fun GlassSource(state: dev.chrisbanes.haze.HazeState, modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit) {
    Box(if (blurGlass()) modifier.hazeSource(state) else modifier) {
        androidx.compose.runtime.CompositionLocalProvider(LocalGlass provides null) { content() }
    }
}

/** 一片玻璃：裁成 [shape]、模糊后面的内容、描一道上亮下淡的边。 */
fun Modifier.glass(shape: Shape): Modifier = composed {
    val haze = LocalGlass.current
    val clipped = clip(shape)
    val dark = isDarkSurface
    val base = when {
        haze == null -> clipped.background(glassFill)
        blurGlass() -> clipped.hazeEffect(haze, glassStyle())
        // 浮在消息上的控件不能像普通卡片一样透亮，否则底下的字会重叠。
        else -> clipped.background(glassTint(dark).copy(alpha = 0.92f))
    }
    if (!richFx()) return@composed base.border(0.8.dp, glassEdge(), shape)
    // 上缘窄反光、下沿一点主题色。文字区域不叠高光，也不再采样背景。
    val accent = MaterialTheme.colorScheme.primary
    val sheen = remember(dark, accent) {
        Brush.verticalGradient(
            0f to Color.White.copy(alpha = if (dark) 0.105f else 0.46f),
            0.32f to Color.White.copy(alpha = 0f),
            0.64f to accent.copy(alpha = 0f),
            1f to accent.copy(alpha = if (dark) 0.035f else 0.04f),
        )
    }
    val rim = remember(dark) {
        Brush.linearGradient(
            0f to Color.White.copy(alpha = if (dark) 0.36f else 0.94f),
            0.38f to Color.White.copy(alpha = if (dark) 0.1f else 0.45f),
            0.72f to Color.Black.copy(alpha = if (dark) 0.1f else 0.085f),
            1f to Color.White.copy(alpha = if (dark) 0.17f else 0.58f),
        )
    }
    base.background(sheen).border(0.8.dp, rim, shape)
}

/**
 * 顶栏 / 底栏后面那条渐变的玻璃：靠屏幕边的一头最糊，往内容那头渐渐变清楚。
 * [top] 为 true 时是顶栏（上糊下清），否则是底栏（下糊上清）。
 */
fun Modifier.glassBar(top: Boolean): Modifier = composed {
    val bg = MaterialTheme.colorScheme.background
    val haze = (if (blurGlass()) LocalGlass.current else null)
        // 没有模糊时退成一条从底色渐渐变透明的渐变，标题和消息照样不叠在一起
        ?: return@composed background(remember(top, bg) {
            if (top) Brush.verticalGradient(0f to bg, 0.78f to bg, 1f to bg.copy(alpha = 0f))
            else Brush.verticalGradient(0f to bg.copy(alpha = 0f), 0.22f to bg, 1f to bg)
        })
    hazeEffect(haze, barStyle()) {
        progressive = dev.chrisbanes.haze.HazeProgressive.verticalGradient(
            startIntensity = if (top) 1f else 0f, endIntensity = if (top) 0f else 1f,
            easing = androidx.compose.animation.core.LinearEasing,
        )
    }
}

/** 自己发的消息气泡用不用主题色（设置 → 外观）。聊天页按设置提供。 */
val LocalBubbleAccent = androidx.compose.runtime.compositionLocalOf { true }

/** 浮在底色上面的那一层（圆按钮、胶囊、输入框、弹出菜单）用的颜色：深色是比纯黑亮一档的灰，浅色是很浅的灰。 */
val raisedColor: Color
    @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme.let { if (isDarkSurface) it.surfaceContainerHigh else it.surfaceContainer }

/**
 * 圆形的图标按钮：一片圆的毛玻璃；按下去缩一下、轻轻震一下。
 * 顶栏的菜单、新对话这类都用它。
 */
@Composable
fun CircleIconButton(icon: ImageVector, label: String, modifier: Modifier = Modifier, size: Dp = 42.dp, iconSize: Dp = 22.dp,
                     enabled: Boolean = true, onClick: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    val haptics = rememberHaptics()
    Box(
        modifier.pressScale(press, 0.9f).size(size).glass(CircleShape)
            .clickable(interactionSource = press, indication = androidx.compose.foundation.LocalIndication.current, enabled = enabled) { haptics.tick(); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        // 图标换了（菜单 ↔ 关闭、播放 ↔ 暂停）弹着换，不是一下跳过去
        PopSwap(icon) { ic -> Icon(ic, label, Modifier.size(iconSize), tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.4f)) }
    }
}

/** 弹出菜单：大圆角、比底色亮一档、深色模式带一道淡边。里面放 [MenuRow]。 */
@Composable
fun RoundMenu(expanded: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    androidx.compose.material3.DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.widthIn(min = 220.dp),
        shape = Radii.xl,
        containerColor = raisedColor,
        tonalElevation = 0.dp,
        shadowElevation = 12.dp,
        border = if (isDarkSurface) androidx.compose.foundation.BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)) else null,
        content = content,
    )
}

/**
 * 弹出菜单里的一行：左边一个圆底的图标，右边是字；选中的用强调色、末尾打勾。
 * 图标没有现成的就给一个字（比如 @）。
 */
@Composable
fun MenuRow(label: String, icon: ImageVector? = null, glyph: String? = null, sub: String? = null, checked: Boolean = false,
            enabled: Boolean = true, danger: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val press = remember { MutableInteractionSource() }
    val ink = (if (danger) colors.error else if (checked) colors.primary else colors.onSurface).copy(alpha = if (enabled) 1f else 0.4f)
    Row(
        Modifier.fillMaxWidth().pressScale(press, 0.97f).heightIn(min = 54.dp)
            .clickable(interactionSource = press, indication = androidx.compose.foundation.LocalIndication.current, enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(38.dp).clip(CircleShape).background(colors.onSurface.copy(alpha = 0.08f)), contentAlignment = Alignment.Center) {
            if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = ink)
            else Text(glyph.orEmpty(), color = ink, style = MaterialTheme.typography.titleMedium)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = ink, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 1)
        }
        if (checked) {
            Spacer(Modifier.width(10.dp))
            Icon(Icons.Default.Check, "已选", Modifier.size(20.dp), tint = colors.primary)
        }
    }
}

/**
 * 全 App 的描边按钮都走这一个：一颗半透明的玻璃胶囊，按下去缩一下。
 * （和 [Switch] 一样，同一个包里的这个会盖过 material3 的，界面代码照常写 OutlinedButton(...)。）
 * 传了 colors 只用它的字色（比如删除用红字），底色总是玻璃。
 */
@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: androidx.compose.material3.ButtonColors? = null,
    /** 在做：字前面转个小圈，点了不重复触发。 */
    busy: Boolean = false,
    /** 灰着时点一下说为什么（见 SmartButtons.kt）。 */
    whyDisabled: String? = null,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val press = remember { MutableInteractionSource() }
    val haptics = rememberHaptics()
    val base = colors ?: androidx.compose.material3.ButtonDefaults.outlinedButtonColors()
    val fill = glassFill
    DisabledReason(modifier, enabled && !busy, whyDisabled) { inner ->
        androidx.compose.material3.OutlinedButton(
            onClick = { if (!busy) { haptics.tick(); onClick() } },
            modifier = inner.pressScale(press, 0.95f),
            enabled = enabled,
            shape = CircleShape,
            colors = base.copy(containerColor = fill, disabledContainerColor = fill.copy(alpha = fill.alpha * 0.5f)),
            border = androidx.compose.foundation.BorderStroke(0.8.dp, glassEdge()),
            interactionSource = press,
        ) { BusyMark(busy); content() }
    }
}

/** 分段按钮和底部导航共用的玻璃滑块，顶部留一线高光。 */
internal fun Modifier.lensFill(): Modifier = composed {
    val dark = isDarkSurface
    val fill = if (!richFx()) {
        background(if (dark) Color.White.copy(alpha = 0.16f) else Color.White)
    } else {
        val tint = auroraColors().first()
        background(remember(dark, tint) {
            Brush.verticalGradient(if (dark) listOf(
                Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.14f), tint.copy(alpha = 0.16f),
            ) else listOf(Color.White, Color.White, androidx.compose.ui.graphics.lerp(Color.White, tint, 0.08f)))
        })
    }
    if (dark) fill.hairline(CircleShape) else fill.border(0.6.dp, Color.Black.copy(alpha = 0.065f), CircleShape)
}

/**
 * 几个并排的页签（项目页的「聊天 / 资料 / 记忆」这类）：一条玻璃胶囊，选中的那格有一块实心的底，
 * 换页签时那块底弹着滑过去，不是一格一格闪。
 */
@Composable
fun GlassTabs(labels: List<String>, selected: Int, modifier: Modifier = Modifier, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val haptics = rememberHaptics()
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxWidth().glass(CircleShape).padding(4.dp)) {
        val cell = maxWidth / labels.size.coerceAtLeast(1)
        val rich = richFx()
        val position by animateFloatAsState(selected.toFloat(),
            spring(dampingRatio = 0.75f, stiffness = 500f), label = "tab")
        // 高度由文字决定，放大字号或换行时滑块跟着整行，不再固定在左上方的 36dp。
        Box(Modifier.matchParentSize()) {
            Box(Modifier.offset { androidx.compose.ui.unit.IntOffset((cell * position).roundToPx(), 0) }
                .width(cell).fillMaxHeight()
                .graphicsLayer {
                    // 经过两格交界时拉长，落到格子中央时恢复原形。
                    val fraction = position - kotlin.math.floor(position)
                    val stretch = if (rich) 4f * fraction * (1f - fraction) else 0f
                    scaleX = 1f + 0.22f * stretch
                    scaleY = 1f - 0.08f * stretch
                }
                .clip(CircleShape).lensFill())
        }
        Row(Modifier.selectableGroup(), verticalAlignment = Alignment.CenterVertically) {
            labels.forEachIndexed { i, label ->
                val on = i == selected
                Box(
                    Modifier.width(cell).heightIn(min = 36.dp).clip(CircleShape)
                        .selectable(selected = on, role = androidx.compose.ui.semantics.Role.Tab,
                            interactionSource = remember { MutableInteractionSource() }, indication = null) {
                            if (!on) { haptics.select(); onSelect(i) }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    // 字的颜色跟着那块底一起过渡，不是一下跳过去
                    val ink by androidx.compose.animation.animateColorAsState(if (on) colors.onSurface else colors.onSurfaceVariant,
                        Springs.defaultEffects(), label = "tabInk")
                    Text(label, textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.labelLarge, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal, color = ink)
                }
            }
        }
    }
}

/** 底部标签栏的一格。 */
class TabItem(val icon: ImageVector, val label: String, val selected: Boolean = false, val onClick: () -> Unit)

