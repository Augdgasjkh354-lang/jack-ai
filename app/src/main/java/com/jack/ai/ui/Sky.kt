package com.jack.ai.ui

import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.dp
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Kavi 的那片天：记忆页是整页的夜空，新对话的空白页顶上也露一角——
 * 首页只有一条跟着时间变色的天幕，星光和流星留给记忆页。
 */

/** 星星的位置是固定的（每次打开一样）：x、y 在 0..1 之间，第三个数是大小，第四个是闪的快慢和起点。 */
private class Star(val x: Float, val y: Float, val r: Float, val speed: Float, val phase: Float)

private val STARS: List<Star> = run {
    val r = java.util.Random(27)
    List(46) { Star(r.nextFloat(), r.nextFloat(), 0.6f + r.nextFloat() * 1.6f, 0.6f + r.nextFloat() * 1.8f, r.nextFloat() * 6.28f) }
}

/** 稀稀落落的星星：越靠上越亮、越密。[time] 给了就一闪一闪（每颗星快慢、起点不一样）。 */
internal fun DrawScope.drawStars(color: Color = Color.White, strength: Float = 1f, time: Float? = null) {
    STARS.forEach { s ->
        val twinkle = if (time == null) 1f else 0.45f + 0.55f * (0.5f + 0.5f * sin(time * s.speed + s.phase))
        val c = Offset(s.x * size.width, s.y * s.y * size.height)
        val base = (0.25f + (1 - s.y) * 0.45f) * strength * twinkle
        drawCircle(color.copy(alpha = base.coerceIn(0f, 1f)), s.r.dp.toPx() / 2 + 0.5f, c)
        // 大一点的星亮起来时带个十字星芒
        if (time != null && s.r > 1.7f && twinkle > 0.8f) {
            val k = (twinkle - 0.8f) / 0.2f
            val len = s.r.dp.toPx() * 3.2f * k
            val a = (base * 0.7f * k).coerceIn(0f, 1f)
            drawLine(color.copy(alpha = a), Offset(c.x - len, c.y), Offset(c.x + len, c.y), 0.7.dp.toPx(), StrokeCap.Round)
            drawLine(color.copy(alpha = a), Offset(c.x, c.y - len), Offset(c.x, c.y + len), 0.7.dp.toPx(), StrokeCap.Round)
        }
    }
}

/** 右上角的一轮光。[breath] 0..1：光圈微微胀缩。 */
internal fun DrawScope.drawHalo(color: Color, alpha: Float, breath: Float = 0f) {
    val c = Offset(size.width * 0.82f, 70.dp.toPx())
    val r = 120.dp.toPx() * (1f + 0.06f * breath)
    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = alpha * (1f + 0.15f * breath)), Color.Transparent), center = c, radius = r), radius = r, center = c)
}

/**
 * 流星：每隔 [every] 秒从右上往左下划过一颗，0.9 秒划完。哪一颗、从哪起都按第几次算，不用随机数。
 */
internal fun DrawScope.drawShootingStar(time: Float, color: Color, every: Float = 9f) {
    val n = (time / every).toInt()
    val local = time - n * every
    val dur = 0.9f
    if (local > dur || n == 0) return
    val p = local / dur
    val seed = (n * 7919) % 1000 / 1000f
    val sx = size.width * (0.45f + 0.5f * seed)
    val sy = size.height * (0.05f + 0.25f * ((n * 104729) % 1000 / 1000f))
    val ang = (PI * (0.78 + 0.08 * seed)).toFloat() // 朝左下
    val dist = size.width * 0.45f
    val head = Offset(sx + cos(ang) * dist * p, sy + sin(ang) * dist * p)
    val tailLen = dist * 0.35f * sin(p * PI.toFloat())
    val tail = Offset(head.x - cos(ang) * tailLen, head.y - sin(ang) * tailLen)
    val fade = sin(p * PI.toFloat())
    drawLine(Brush.linearGradient(listOf(color.copy(alpha = 0.9f * fade), Color.Transparent), head, tail), head, tail, 1.6.dp.toPx(), StrokeCap.Round)
    drawCircle(color.copy(alpha = fade), 1.4.dp.toPx(), head)
}

/** 记忆页的星空和月光。开着特效时星星会闪，夜里偶尔有流星。 */
@Composable
fun NightStars(modifier: Modifier, light: Boolean = false) {
    val rich = richFx()
    val clock = rememberFxClock(rich)
    // 自己一层：每帧只重画这片天，不连带整页
    Canvas(modifier.graphicsLayer()) {
        val t = if (rich) clock.value else null
        val breath = if (t == null) 0f else 0.5f + 0.5f * sin(t * 0.8f)
        // 浅色模式是黎明的天：星点换成淡淡的靛蓝，月光换成晨光的暖金
        if (light) { drawStars(Color(0xFF5B62B8), 0.45f, t); drawHalo(Color(0xFFF2C46A), 0.28f, breath) }
        else {
            drawStars(time = t); drawHalo(Color(0xFFF2D38A), 0.2f, breath)
            if (t != null) drawShootingStar(t + 4f, Color.White, every = 7f)
        }
    }
}

/** 这个钟点天上那轮光的颜色：清晨偏暖、白天偏金、傍晚偏紫、夜里是月亮的淡金。 */
internal fun skyGlow(hour: Int): Long = when (hour) {
    in 5..7 -> 0xFFFF9E6B
    in 8..16 -> 0xFFFFC857
    in 17..19 -> 0xFFB58CFF
    else -> 0xFFF2D38A
}

/** 冷色弧带随钟点改变色温。暖色只染一侧，不再单独画光球。 */
internal fun auroraHues(hour: Int): List<Long> = when (hour) {
    in 5..7 -> listOf(0xFF75D8CC, 0xFF8A9DFA, 0xFFE99EBA)
    in 8..16 -> listOf(0xFF57DBC9, 0xFF638DFC, 0xFFA392FF)
    in 17..19 -> listOf(0xFF729DF2, 0xFFAC83F0, 0xFFFB8EAD)
    else -> listOf(0xFF4FE0A8, 0xFF5AA8FF, 0xFFAB8CFF)
}

/** 与静态画法共用同一条弧线，开特效时只有边沿和薄幕轻轻浮动。 */
private const val AURORA_SRC = """
uniform float2 iSize;
uniform float iTime;
uniform float4 c1;
uniform float4 c2;
uniform float4 c3;
uniform float strength;
uniform float glowMode;

float hash21(float2 p) {
    return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453);
}

float vnoise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    float a = hash21(i);
    float b = hash21(i + float2(1.0, 0.0));
    float c = hash21(i + float2(0.0, 1.0));
    float d = hash21(i + float2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / iSize;
    float t = iTime;
    float d = length(float2(uv.x - 0.25, uv.y / 1.12 + 0.40));
    d += 0.028 * sin(uv.x * 5.4 + t * 0.36) + 0.014 * sin(uv.x * 9.0 - t * 0.24);
    float wave = smoothstep(0.56, 0.92, d) * (1.0 - smoothstep(0.92, 1.18, d));
    float rays = vnoise(float2(uv.x * 18.0 + t * 0.16, t * 0.08));
    float band = wave * (0.80 + 0.20 * rays) + 0.12 * (1.0 - smoothstep(0.5, 1.0, d));
    float3 rgb = mix(c1.rgb, c2.rgb, smoothstep(0.0, 0.42, uv.x));
    rgb = mix(rgb, c3.rgb, smoothstep(0.42, 1.0, uv.x));
    rgb += 0.055 * glowMode * wave * wave * (1.0 - rgb);
    float a = clamp(band, 0.0, 1.0) * strength * (1.0 - smoothstep(0.59, 0.86, uv.y));
    return half4(half3(rgb * a), half(a));
}
"""

/** 编好的极光着色器；编不了（老系统、测试环境）就是 null，退回静态弧带。 */
@RequiresApi(33)
private class AuroraShader {
    val shader = android.graphics.RuntimeShader(AURORA_SRC)
    val brush = ShaderBrush(shader)

    // 共用的着色器需要比较真实参数；不同窗口、主题和横竖屏切换都要重设。稳定后只更新时间。
    private var lastWidth = 0f
    private var lastHeight = 0f
    private var lastHues: List<Color>? = null
    private var lastStrength = -1f
    private var lastGlow: Boolean? = null
    private var failed = false

    private fun setHue(name: String, c: Color) = shader.setFloatUniform(name, c.red, c.green, c.blue, 1f)

    fun set(w: Float, h: Float, time: Float, hues: List<Color>, strength: Float, glow: Boolean): Boolean {
        if (failed) return false
        return runCatching {
            if (w != lastWidth || h != lastHeight) {
                shader.setFloatUniform("iSize", w, h)
                lastWidth = w
                lastHeight = h
            }
            if (hues != lastHues) {
                setHue("c1", hues[0])
                setHue("c2", hues[1])
                setHue("c3", hues[2])
                lastHues = hues
            }
            if (strength != lastStrength) {
                shader.setFloatUniform("strength", strength)
                lastStrength = strength
            }
            if (glow != lastGlow) {
                shader.setFloatUniform("glowMode", if (glow) 1f else 0f)
                lastGlow = glow
            }
            shader.setFloatUniform("iTime", time)
        }.onFailure { failed = true }.isSuccess
    }
}

/** 着色器只编一次（全 App 共用）；编不了记下来，以后不再试。 */
private object AuroraCache {
    private var tried = false
    private var made: Any? = null
    fun get(): Any? {
        if (!tried) {
            tried = true
            made = if (Build.VERSION.SDK_INT >= 33 && FxConfig.shaders) runCatching { AuroraShader() }.getOrNull() else null
        }
        return made
    }
}

/**
 * 用一个横向渐变和一条弧形透明度蒙版合成笔刷，不用离屏图层。
 * 坐标按画布归一化，横屏、平板和窄屏都保留同一个向右上方扬起的弧度。
 */
private fun skyRibbon(hues: List<Color>): Brush {
    val clamp = android.graphics.Shader.TileMode.CLAMP
    val tint = android.graphics.LinearGradient(0f, 0f, 1f, 0f,
        IntArray(3) { hues[it].toArgb() }, floatArrayOf(0f, 0.42f, 1f), clamp)
    val mask = android.graphics.RadialGradient(0.25f, -0.4f, 1.18f,
        intArrayOf(0x20000000, 0x24000000, 0x79000000, 0xED000000.toInt(), 0x68000000, 0),
        floatArrayOf(0f, 0.48f, 0.62f, 0.78f, 0.89f, 1f), clamp)
    return ShaderBrush(android.graphics.ComposeShader(tint, mask, android.graphics.PorterDuff.Mode.DST_IN))
}

/** 首页天幕，发送时退到顶栏，完成时停止绘制。 */
@Composable
internal fun SkyBackdrop(modifier: Modifier, key: Any?, empty: Boolean, streaming: Boolean) {
    // 首次发送沿用同一片极光，收至顶栏。回答结束后移出画布，让绘制时钟停下来。
    val rich = richFx() && !LocalLowRam.current
    val target = if (empty) 1f else if (streaming && rich) 0.42f else 0f
    val appear = remember { Animatable(if (rich && empty) 0.62f else target) }
    LaunchedEffect(target, rich) {
        if (!rich) {
            appear.snapTo(target)
            return@LaunchedEffect
        }
        val duration = when {
            target == 0f -> 720
            !empty -> 480
            else -> 580
        }
        appear.animateTo(target, tween(duration))
    }
    val visible = remember { androidx.compose.runtime.derivedStateOf { appear.value > 0f } }
    if (!visible.value || (!empty && !rich)) return
    val height = androidx.compose.animation.core.animateFloatAsState(
        if (empty || !rich) 1f else 0.36f, if (rich) tween(420) else androidx.compose.animation.core.snap(), label = "skyHeight",
    )
    val dark = isDarkSurface
    val hour = remember(key) { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val accent = MaterialTheme.colorScheme.primary
    val hues = remember(hour, accent) {
        val tinted = accent.red != accent.green || accent.green != accent.blue
        auroraHues(hour).mapIndexed { i, value ->
            val hue = Color(value)
            when {
                i == 0 -> androidx.compose.ui.graphics.lerp(hue, Color(skyGlow(hour)), 0.08f)
                i == 2 && tinted -> androidx.compose.ui.graphics.lerp(hue, accent, 0.28f)
                else -> hue
            }
        }
    }
    val clock = rememberFxClock(rich)
    val aurora = remember(rich) { if (rich) AuroraCache.get() else null }
    val fallback = remember(hues) { skyRibbon(hues) }
    // 自己一层：每帧只重画这片天，不连带整页
    Canvas(modifier.graphicsLayer {
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
        scaleY = height.value
    }) {
        if (size.minDimension <= 0f) return@Canvas
        val a = (if (dark) 0.51f else 0.28f) * appear.value
        val t = clock.value
        // 软件画布（截图、长图等）绝不能绘制 RuntimeShader。
        if (Build.VERSION.SDK_INT >= 33 && aurora is AuroraShader &&
            drawContext.canvas.nativeCanvas.isHardwareAccelerated &&
            aurora.set(size.width, size.height, t, hues, a, glow = dark)) {
            drawRect(aurora.brush, size = Size(size.width, size.height * 0.86f))
        } else {
            val drift = if (rich) 0.035f * sin(t * 0.36f) else 0f
            scale(size.width, size.height * (1.12f + drift), Offset.Zero) {
                drawRect(fallback, size = Size(1f, 0.8f), alpha = a)
            }
        }
    }
}
