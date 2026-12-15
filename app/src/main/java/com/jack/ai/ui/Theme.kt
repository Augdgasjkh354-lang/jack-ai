package com.jack.ai.ui

import android.content.res.Configuration
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.LineBreak
import com.jack.ai.data.ThemeMode

// 冷白纸面配深墨字，强调色仍由用户选择。
private val LightColors = lightColorScheme(
    primary = Color(0xFF0A0A0A),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEDEDED),
    onPrimaryContainer = Color(0xFF0A0A0A),
    secondary = Color(0xFF5C5C5C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFF1F1F1),
    onSecondaryContainer = Color(0xFF0A0A0A),
    tertiary = Color(0xFF5C5C5C),
    background = Color(0xFFF6F8FC),
    onBackground = Color(0xFF172237),
    surface = Color(0xFFF6F8FC),
    onSurface = Color(0xFF172237),
    surfaceVariant = Color(0xFFEDF1F8),
    onSurfaceVariant = Color(0xFF53647A),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF3F6FC),
    surfaceContainer = Color(0xFFEEF2F9),
    surfaceContainerHigh = Color(0xFFE7EDF6),
    surfaceContainerHighest = Color(0xFFDFE6F1),
    outline = Color(0xFFA3A3A3),
    outlineVariant = Color(0xFFDAE2EE),
    inverseSurface = Color(0xFF1A1A1A),
    inverseOnSurface = Color(0xFFF5F5F5),
    error = Color(0xFFD92D20),
    errorContainer = Color(0xFFFDE7E5),
    onErrorContainer = Color(0xFF5C0F0A),
)

// 夜色底、略亮一档的控件和更亮的浮层。次级文字也要能在玻璃上读清。
private val DarkColors = darkColorScheme(
    primary = Color(0xFFFFFFFF),
    onPrimary = Color.Black,
    primaryContainer = Color(0xFF2C2C2E),
    onPrimaryContainer = Color(0xFFFFFFFF),
    secondary = Color(0xFFA1A1A6),
    onSecondary = Color.Black,
    secondaryContainer = Color(0xFF182333),
    onSecondaryContainer = Color(0xFFF3F7FF),
    tertiary = Color(0xFFA1A1A6),
    background = Color(0xFF0C111B),
    onBackground = Color(0xFFF3F7FF),
    surface = Color(0xFF0C111B),
    onSurface = Color(0xFFF3F7FF),
    surfaceVariant = Color(0xFF182333),
    onSurfaceVariant = Color(0xFFB7C4D6),
    surfaceContainerLowest = Color(0xFF080D15),
    surfaceContainerLow = Color(0xFF111927),
    surfaceContainer = Color(0xFF151E2B),
    surfaceContainerHigh = Color(0xFF182333),
    surfaceContainerHighest = Color(0xFF233045),
    outline = Color(0xFF6C6C72),
    outlineVariant = Color(0xFF303F54),
    inverseSurface = Color(0xFFF3F7FF),
    inverseOnSurface = Color(0xFF000000),
    error = Color(0xFFFF6B5E),
    errorContainer = Color(0xFF3D0F0B),
    onErrorContainer = Color(0xFFFFDAD5),
)

private val AppShapes = Shapes(
    extraSmall = Radii.xs,
    small = Radii.s,
    medium = Radii.m,
    large = Radii.l,
    extraLarge = Radii.xl,
)

// 层级靠字重和字距拉开：大标题粗、字距收紧；正文和小字的行高按中文放宽（默认的行高是给英文定的，中文挤）；
// 小标签的字距收回来（默认给英文大写加的宽字距，用在中文上显得散）
private val AppTypography = Typography().let { t ->
    // 断行：标题用「均衡」（两行差不多长，不会剩一两个字掉到第二行），说明文字用「整段优化」（避免最后一行只剩一个字）。
    // 聊天正文（bodyLarge）不改：回答边写边排，整段优化的算法每来一个字都要重排整段，长回答会卡
    val heading = LineBreak.Heading
    val para = LineBreak.Paragraph
    t.copy(
        headlineLarge = t.headlineLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.4).sp, lineBreak = heading),
        headlineMedium = t.headlineMedium.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp, lineBreak = heading),
        headlineSmall = t.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp, lineBreak = heading),
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.1).sp, lineBreak = heading),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp, lineBreak = heading),
        titleSmall = t.titleSmall.copy(fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp, lineBreak = heading),
        bodyLarge = t.bodyLarge.copy(fontSize = 16.sp, lineHeight = 26.sp, letterSpacing = 0.1.sp),
        bodyMedium = t.bodyMedium.copy(lineHeight = 22.sp, letterSpacing = 0.1.sp, lineBreak = para),
        bodySmall = t.bodySmall.copy(lineHeight = 18.sp, letterSpacing = 0.1.sp, lineBreak = para),
        labelLarge = t.labelLarge.copy(letterSpacing = 0.sp),
        labelMedium = t.labelMedium.copy(letterSpacing = 0.1.sp),
        labelSmall = t.labelSmall.copy(letterSpacing = 0.1.sp),
    )
}

/** 每一档字都换成同一个字体。 */
private fun androidx.compose.material3.Typography.withFamily(f: androidx.compose.ui.text.font.FontFamily) = copy(
    displayLarge = displayLarge.copy(fontFamily = f), displayMedium = displayMedium.copy(fontFamily = f), displaySmall = displaySmall.copy(fontFamily = f),
    headlineLarge = headlineLarge.copy(fontFamily = f), headlineMedium = headlineMedium.copy(fontFamily = f), headlineSmall = headlineSmall.copy(fontFamily = f),
    titleLarge = titleLarge.copy(fontFamily = f), titleMedium = titleMedium.copy(fontFamily = f), titleSmall = titleSmall.copy(fontFamily = f),
    bodyLarge = bodyLarge.copy(fontFamily = f), bodyMedium = bodyMedium.copy(fontFamily = f), bodySmall = bodySmall.copy(fontFamily = f),
    labelLarge = labelLarge.copy(fontFamily = f), labelMedium = labelMedium.copy(fontFamily = f), labelSmall = labelSmall.copy(fontFamily = f),
)

@Composable
fun isDark(mode: ThemeMode): Boolean = when (mode) {
    ThemeMode.SYSTEM -> isSystemInDarkTheme()
    ThemeMode.LIGHT -> false
    ThemeMode.DARK -> true
}

/** 自动检查没有 Compose 宿主。沿用试用页透明区域背后的主题底色，不改写网页自己的配色。 */
internal fun studioBackdrop(mode: ThemeMode, uiMode: Int): Int {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> (uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    return (if (dark) DarkColors else LightColors).background.toArgb()
}

/** 可选主题色：名字、浅色模式 (主色, 浅底, 深字)、深色模式 (主色, 深底, 浅字)。 */
data class Accent(val id: String, val label: String, val light: Triple<Long, Long, Long>, val dark: Triple<Long, Long, Long>)

val ACCENTS = listOf(
    Accent("mono", "黑白", Triple(0xFF0A0A0A, 0xFFEDEDED, 0xFF0A0A0A), Triple(0xFFFFFFFF, 0xFF2C2C2E, 0xFFFFFFFF)),
    Accent("ocean", "蓝", Triple(0xFF0A6CFF, 0xFFE3EEFF, 0xFF002A66), Triple(0xFF4A7DFF, 0xFF14254D, 0xFFD6E6FF)),
    Accent("pine", "绿", Triple(0xFF1F8F5A, 0xFFDFF3E8, 0xFF0B3A23), Triple(0xFF4CC98A, 0xFF0F2E1F, 0xFFD3F2E1)),
    Accent("plum", "紫", Triple(0xFF6E4BE8, 0xFFECE6FF, 0xFF2A1670), Triple(0xFFA894FF, 0xFF241A4D, 0xFFE8E2FF)),
    Accent("clay", "橙", Triple(0xFFE2552B, 0xFFFDE5DC, 0xFF5A1C08), Triple(0xFFFF8A5C, 0xFF3D1A0E, 0xFFFFDDCF)),
    Accent("rose", "红", Triple(0xFFE0345A, 0xFFFDE2E8, 0xFF5C0A1E), Triple(0xFFFF6B8A, 0xFF3D0F1A, 0xFFFFDDE4)),
    Accent("pink", "粉", Triple(0xFFE0338E, 0xFFFCE3F0, 0xFF5C0A33), Triple(0xFFFF6FB5, 0xFF3D0F27, 0xFFFFDDEE)),
    Accent("cocoa", "可可", Triple(0xFF8A6A4F, 0xFFF1E8DF, 0xFF3A2816), Triple(0xFFB8946F, 0xFF33261A, 0xFFF1E3D3)),
)

/** 低内存机保留玻璃的色层和描边，不额外录一整页来做模糊。 */
internal val LocalLowRam = androidx.compose.runtime.staticCompositionLocalOf { false }

@Composable
fun JackTheme(mode: ThemeMode, accent: String = "mono", fontScale: Float = 1f, appIcon: String = "k", font: String = "",
              richFx: Boolean = true, content: @Composable () -> Unit) {
    val dark = isDark(mode)
    val colors = remember(dark, accent) {
        val a = ACCENTS.firstOrNull { it.id == accent } ?: ACCENTS.first()
        val (p, c, on) = if (dark) a.dark else a.light
        val base = if (dark) DarkColors else LightColors
        val primary = Color(p)
        val l = primary.luminance() + 0.05f
        base.copy(
            primary = primary,
            // 保留原色，在黑白字之间选实际对比度高的一种，亮绿、浅紫按钮上的小字也能看清。
            onPrimary = if (l / 0.05f >= 1.05f / l) Color.Black else Color.White,
            primaryContainer = Color(c),
            onPrimaryContainer = Color(on),
        )
    }
    val density = LocalDensity.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val lowRam = remember(ctx) { ctx.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true }
    val links = remember(ctx) { JackUriHandler(ctx) }
    // 换了字体：整套字号、字重都不变，只换字形；读不到字体文件就退回系统字体
    val family = remember(font) { if (font.isEmpty()) null else AppFonts.family(ctx, font) }
    val typeface = remember(font) { if (font.isEmpty()) null else AppFonts.typeface(ctx, font) }
    val typography = remember(family) { if (family == null) AppTypography else AppTypography.withFamily(family) }
    CompositionLocalProvider(
        LocalDensity provides Density(density.density, density.fontScale * fontScale),
        androidx.compose.ui.platform.LocalUriHandler provides links,
        LocalAppIcon provides appIcon,
        AppFonts.LocalFamily provides family,
        AppFonts.LocalTypeface provides typeface,
        LocalRichFx provides richFx,
        LocalLowRam provides lowRam,
    ) {
        MaterialTheme(
            colorScheme = colors,
            shapes = AppShapes,
            typography = typography,
            content = { SystemMotion(content) },
        )
    }
}
