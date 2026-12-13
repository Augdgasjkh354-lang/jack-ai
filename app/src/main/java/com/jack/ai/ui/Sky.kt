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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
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
 * 右上角一轮光（白天是太阳的暖光，夜里是月光），深色模式下再撒几颗星。
 * 开着「动态特效」时天是活的：一层跟着钟点换颜色的极光慢慢飘、星星一闪一闪、夜里偶尔划过一颗流星。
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

/** 这个钟点极光的三种颜色：清晨橙粉金、白天天蓝青金、傍晚紫粉橙、夜里是真极光的绿蓝紫。 */
internal fun auroraHues(hour: Int): List<Long> = when (hour) {
    in 5..7 -> listOf(0xFFFF9E6B, 0xFFFF7EB6, 0xFFFFD27A)
    in 8..16 -> listOf(0xFF5AB8FF, 0xFF7CE0D3, 0xFFFFC857)
    in 17..19 -> listOf(0xFFB58CFF, 0xFFFF7EB6, 0xFFFF9E6B)
    else -> listOf(0xFF4FE0A8, 0xFF5AA8FF, 0xFFAB8CFF)
}

/**
 * 极光的着色器（AGSL，Android 13 起）：三条波浪形的光带慢慢飘，下沿清楚，往上拖出一片一缕一缕的光帘，越往下越淡。
 * 深色模式光是「加」上去的（像真的发光）；浅色模式是淡淡的一层彩色。
 */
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

float ribbon(float2 uv, float base, float freq, float speed, float phase, float t) {
    float y = base
        + 0.06 * sin(uv.x * freq + t * speed + phase)
        + 0.04 * sin(uv.x * freq * 2.3 - t * speed * 0.7 + phase * 1.9)
        + 0.06 * (vnoise(float2(uv.x * 2.2 + t * 0.06, phase)) - 0.5);
    float d = uv.y - y;
    float core = exp(-d * d * 600.0);
    float rays = 0.35 + 0.65 * vnoise(float2(uv.x * 22.0 + t * 0.25 + phase * 5.0, t * 0.1 + phase));
    float curtain = exp(min(d, 0.0) * 4.0) * rays;
    float above = step(d, 0.0);
    return mix(core * 0.8, 0.75 * curtain + 0.35 * core, above);
}

half4 main(float2 fragCoord) {
    float2 uv = fragCoord / iSize;
    float t = iTime;
    float r1 = ribbon(uv, 0.30, 3.2, 0.32, 0.0, t);
    float r2 = ribbon(uv, 0.42, 2.4, 0.26, 2.1, t);
    float r3 = ribbon(uv, 0.22, 4.1, 0.21, 4.3, t);
    float3 col = c1.rgb * r1 + c2.rgb * r2 + c3.rgb * r3;
    float sum = r1 + r2 + r3;
    float fade = 1.0 - smoothstep(0.45, 1.0, uv.y);
    float a = clamp(sum, 0.0, 1.0) * strength * fade;
    if (glowMode > 0.5) {
        float3 glow = clamp(col * strength * fade, 0.0, 1.0);
        float m = max(glow.r, max(glow.g, glow.b));
        return half4(half3(glow), half(clamp(max(m, a * 0.5), 0.0, 1.0)));
    }
    float3 rgb = col / max(sum, 0.001);
    return half4(half3(rgb * a), half(a));
}
"""

/** 编好的极光着色器；编不了（老系统、测试环境）就是 null，退回画几团飘着的光。 */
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

/** 没有着色器时的极光：三团颜色的光慢慢绕着飘，叠在一起像流动的晕彩。 */
private fun DrawScope.drawAuroraBlobs(time: Float, hues: List<Color>, alpha: Float) {
    val w = size.width
    val h = size.height
    hues.forEachIndexed { i, c ->
        val sp = 0.11f + 0.04f * i
        val cx = w * (0.25f + 0.3f * i + 0.12f * sin(time * sp + i * 2.1f))
        val cy = h * (0.22f + 0.06f * i + 0.07f * cos(time * sp * 1.3f + i))
        val r = w * (0.55f + 0.08f * sin(time * 0.2f + i))
        // 在平板和横屏上压低光晕，边界自然褪尽，不把整页染上底色。
        val center = Offset(cx, cy)
        val light = Brush.radialGradient(listOf(c.copy(alpha = alpha), c.copy(alpha = 0f)), center, r)
        scale(1f, minOf(1f, h * 0.58f / r), center) { drawCircle(light, r, center) }
    }
}

/**
 * 空白页顶上的那一角天：跟着钟点换颜色的一轮光；深色模式下有星星。
 * 开着特效时：一层极光在飘、光圈微微呼吸、星星闪、夜里偶尔一颗流星；关了就直接显示静止的星光。
 */
@Composable
internal fun SkyBackdrop(modifier: Modifier, key: Any?, empty: Boolean, streaming: Boolean) {
    // 首次发送沿用同一片极光，收至顶栏。回答结束后移出画布，让绘制时钟停下来。
    val rich = richFx()
    val target = if (empty) 1f else if (streaming && rich) 0.42f else 0f
    val appear = remember { Animatable(if (rich) 0f else target) }
    LaunchedEffect(target, rich) {
        if (!rich) {
            appear.snapTo(target)
            return@LaunchedEffect
        }
        val duration = when {
            target == 0f -> 720
            !empty -> 480
            else -> 1400
        }
        appear.animateTo(target, tween(duration))
    }
    val visible = remember { androidx.compose.runtime.derivedStateOf { appear.value > 0f } }
    if (!visible.value || (!empty && !rich)) return
    val height = androidx.compose.animation.core.animateFloatAsState(
        if (empty) 1f else 0.36f, tween(520), label = "skyHeight",
    )
    val dark = isDarkSurface
    val ink = MaterialTheme.colorScheme.onSurface
    val hour = remember(key) { Calendar.getInstance().get(Calendar.HOUR_OF_DAY) }
    val glow = remember(hour) { Color(skyGlow(hour)) }
    val accent = MaterialTheme.colorScheme.primary
    val hues = remember(hour, accent) {
        // 只让最上方的一缕光呼应主题，保留早晚天色，黑白主题不染色。
        val tinted = accent.red != accent.green || accent.green != accent.blue
        auroraHues(hour).mapIndexed { i, value ->
            if (tinted && i == 2) androidx.compose.ui.graphics.lerp(Color(value), accent, 0.18f) else Color(value)
        }
    }
    val clock = rememberFxClock(rich)
    val useShader = rich && !LocalLowRam.current
    val aurora = remember(useShader) { if (useShader) AuroraCache.get() else null }
    // 自己一层：每帧只重画这片天，不连带整页
    Canvas(modifier.graphicsLayer {
        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0.5f, 0f)
        scaleY = height.value
    }) {
        val a = appear.value
        val t = if (rich) clock.value else null
        if (t != null && size.minDimension > 0f) {
            // 极光：先画，星星和那轮光在它上面
            // 着色器只能画在硬件加速的画布上：截图、长图这类画到 Bitmap 上的（软件画布）会直接抛错，那时退回画光团
            val hw = drawContext.canvas.nativeCanvas.isHardwareAccelerated
            if (hw && Build.VERSION.SDK_INT >= 33 && aurora is AuroraShader &&
                aurora.set(size.width, size.height, t, hues, (if (dark) 0.62f else 0.36f) * a, glow = dark)) {
                drawRect(aurora.brush)
            } else drawAuroraBlobs(t, hues, (if (dark) 0.16f else 0.2f) * a)
        }
        val breath = if (t == null) 0f else 0.5f + 0.5f * sin(t * 0.7f)
        if (dark) drawStars(ink, strength = 0.7f * a, time = t)
        drawHalo(glow, (if (dark) 0.16f else 0.22f) * a, breath)
        if (dark && t != null) drawShootingStar(t, ink.copy(alpha = a))
    }
}
