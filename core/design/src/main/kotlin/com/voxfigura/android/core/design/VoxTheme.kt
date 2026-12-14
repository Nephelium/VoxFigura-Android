package com.voxfigura.android.core.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class VoxThemePreset(val labelZh: String, val isDark: Boolean) {
    LIGHT("亮色实验室", false),
    OLED_DARK("OLED 暗色", true),
    PROOF("宣纸护眼", false),
    NORD("冰川灰蓝", false),
}

@Immutable
data class VoxColorScheme(
    val bgApp: Color,
    val surface: Color,
    val surfaceSub: Color,
    val border: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    val selected: Color,
    val tractStageBg: Color,
    val isDark: Boolean,
)

@Immutable
data class VoxAnatomyColors(
    val tongueFill: Color,
    val tongueStroke: Color,
    val airway: Color,
    val headContour: Color,
    val palateWall: Color,
    val velum: Color,
    val f0Curve: Color,
    val pressurePr: Color,
    val playheadAlert: Color,
    val verifiedOk: Color,
    val unroundedSpread: Color,
    val roundedLip: Color,
)

object VoxPalettes {
    val Light = VoxColorScheme(
        bgApp = Color(0xFFF6F7F9),
        surface = Color(0xFFFFFFFF),
        surfaceSub = Color(0xFFEEF1F5),
        border = Color(0xFFD4DCE4),
        text = Color(0xFF1C2128),
        muted = Color(0xFF57606A),
        accent = Color(0xFF0969DA),
        selected = Color(0xFFE6F0FC),
        tractStageBg = Color(0xFFFFFFFF),
        isDark = false,
    )

    val OledDark = VoxColorScheme(
        bgApp = Color(0xFF0B0E13),
        surface = Color(0xFF141922),
        surfaceSub = Color(0xFF1B222E),
        border = Color(0xFF293342),
        text = Color(0xFFE8EDF4),
        muted = Color(0xFF95A2B3),
        accent = Color(0xFF79AAFF),
        selected = Color(0xFF182942),
        tractStageBg = Color(0xFF07090D),
        isDark = true,
    )

    val Proof = VoxColorScheme(
        bgApp = Color(0xFFF7F5EE),
        surface = Color(0xFFFDFBF5),
        surfaceSub = Color(0xFFEDE9DD),
        border = Color(0xFFD9D2C2),
        text = Color(0xFF2E2C24),
        muted = Color(0xFF6E6A5C),
        accent = Color(0xFF75642B),
        selected = Color(0xFFEFE9D6),
        tractStageBg = Color(0xFFFCF9F1),
        isDark = false,
    )

    val Nord = VoxColorScheme(
        bgApp = Color(0xFFECEFF4),
        surface = Color(0xFFF8FAFC),
        surfaceSub = Color(0xFFE2E8F0),
        border = Color(0xFFCBD5E1),
        text = Color(0xFF2E3440),
        muted = Color(0xFF4C566A),
        accent = Color(0xFF466680),
        selected = Color(0xFFDDE7F0),
        tractStageBg = Color(0xFFF4F7FB),
        isDark = false,
    )

    val AnatomyLight = VoxAnatomyColors(
        tongueFill = Color(0x5CD67E7C),
        tongueStroke = Color(0xFFB05856),
        airway = Color(0xFF1D7F7A),
        headContour = Color(0xFF6B7888),
        palateWall = Color(0xFF465466),
        velum = Color(0xFF8C6B99),
        f0Curve = Color(0xFF8A5A13),
        pressurePr = Color(0xFF6F52A3),
        playheadAlert = Color(0xFFB33448),
        verifiedOk = Color(0xFF267544),
        unroundedSpread = Color(0xFF0EA5E9),
        roundedLip = Color(0xFF9333EA),
    )

    val AnatomyDark = VoxAnatomyColors(
        tongueFill = Color(0x4DE08A88),
        tongueStroke = Color(0xFFEC9E9C),
        airway = Color(0xFF80C6C2),
        headContour = Color(0xFF7D8DA3),
        palateWall = Color(0xFF9FB0C4),
        velum = Color(0xFFB8A2D6),
        f0Curve = Color(0xFFE9C17E),
        pressurePr = Color(0xFFC6B4EC),
        playheadAlert = Color(0xFFF69BA1),
        verifiedOk = Color(0xFF86C99A),
        unroundedSpread = Color(0xFF38BDF8),
        roundedLip = Color(0xFFC084FC),
    )

    fun schemeFor(preset: VoxThemePreset): VoxColorScheme = when (preset) {
        VoxThemePreset.LIGHT -> Light
        VoxThemePreset.OLED_DARK -> OledDark
        VoxThemePreset.PROOF -> Proof
        VoxThemePreset.NORD -> Nord
    }
}

val PtbIpaFontFamily = FontFamily(
    Font(R.font.ptb_ipa_plus, FontWeight.Normal),
)

@Immutable
data class VoxTypographySet(
    val ipaDisplay: TextStyle,
    val ipaCard: TextStyle,
    val dialectHead: TextStyle,
    val body: TextStyle,
    val label: TextStyle,
    val metricMono: TextStyle,
)

private fun buildTypography(text: Color, muted: Color): VoxTypographySet = VoxTypographySet(
    ipaDisplay = TextStyle(
        fontFamily = PtbIpaFontFamily,
        fontSize = 26.sp,
        lineHeight = 40.sp,
        color = text,
        platformStyle = PlatformTextStyle(includeFontPadding = true),
    ),
    ipaCard = TextStyle(
        fontFamily = PtbIpaFontFamily,
        fontSize = 19.sp,
        lineHeight = 28.sp,
        color = text,
        platformStyle = PlatformTextStyle(includeFontPadding = true),
    ),
    dialectHead = TextStyle(
        fontSize = 17.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
        color = text,
    ),
    body = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = text,
    ),
    label = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        color = muted,
    ),
    metricMono = TextStyle(
        fontFamily = FontFamily.Monospace,
        fontSize = 11.5.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
        color = text,
    ),
)

val LocalVoxColors = staticCompositionLocalOf { VoxPalettes.Light }
val LocalVoxAnatomyColors = staticCompositionLocalOf { VoxPalettes.AnatomyLight }
val LocalVoxTypography = staticCompositionLocalOf {
    buildTypography(VoxPalettes.Light.text, VoxPalettes.Light.muted)
}

object VoxTheme {
    val colors: VoxColorScheme
        @Composable get() = LocalVoxColors.current
    val anatomy: VoxAnatomyColors
        @Composable get() = LocalVoxAnatomyColors.current
    val type: VoxTypographySet
        @Composable get() = LocalVoxTypography.current
}

@Composable
fun VoxFiguraTheme(
    preset: VoxThemePreset = VoxThemePreset.LIGHT,
    content: @Composable () -> Unit,
) {
    val colors = VoxPalettes.schemeFor(preset)
    val anatomy = if (colors.isDark) VoxPalettes.AnatomyDark else VoxPalettes.AnatomyLight
    val typo = buildTypography(colors.text, colors.muted)

    val m3Scheme = if (colors.isDark) {
        darkColorScheme(
            primary = colors.accent,
            onPrimary = Color(0xFF07111F),
            background = colors.bgApp,
            onBackground = colors.text,
            surface = colors.surface,
            onSurface = colors.text,
            surfaceVariant = colors.surfaceSub,
            onSurfaceVariant = colors.muted,
            outline = colors.border,
        )
    } else {
        lightColorScheme(
            primary = colors.accent,
            onPrimary = Color.White,
            background = colors.bgApp,
            onBackground = colors.text,
            surface = colors.surface,
            onSurface = colors.text,
            surfaceVariant = colors.surfaceSub,
            onSurfaceVariant = colors.muted,
            outline = colors.border,
        )
    }

    CompositionLocalProvider(
        LocalVoxColors provides colors,
        LocalVoxAnatomyColors provides anatomy,
        LocalVoxTypography provides typo,
    ) {
        MaterialTheme(
            colorScheme = m3Scheme,
            content = content,
        )
    }
}

@Composable
fun VoxCard(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(12.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = VoxTheme.colors
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = c.surface,
        border = BorderStroke(1.dp, c.border),
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.padding(contentPadding), content = content)
    }
}

@Composable
fun VoxPill(
    text: String,
    selected: Boolean = false,
    accentColor: Color? = null,
    leadingIpa: String? = null,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val c = VoxTheme.colors
    val bg = when {
        selected -> c.selected
        else -> c.surfaceSub
    }
    val borderColor = when {
        selected -> accentColor ?: c.accent
        else -> c.border
    }
    val textColor = when {
        selected -> accentColor ?: c.accent
        else -> c.text
    }
    val content: @Composable () -> Unit = {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!leadingIpa.isNullOrBlank()) {
                Text(
                    text = leadingIpa,
                    style = VoxTheme.type.ipaCard.copy(fontSize = 13.5.sp, lineHeight = 18.sp, color = textColor),
                )
                Spacer(modifier = Modifier.width(5.dp))
            }
            Text(
                text = text,
                style = VoxTheme.type.label.copy(color = textColor),
            )
        }
    }
    if (onClick != null) {
        Surface(
            onClick = onClick,
            modifier = modifier.heightIn(min = 36.dp),
            shape = RoundedCornerShape(999.dp),
            color = bg,
            border = BorderStroke(1.dp, borderColor),
        ) {
            content()
        }
    } else {
        Box(
            modifier = modifier
                .clip(RoundedCornerShape(999.dp))
                .background(bg)
                .border(1.dp, borderColor, RoundedCornerShape(999.dp)),
        ) {
            content()
        }
    }
}

@Composable
fun VoxSectionHeader(
    title: String,
    trailing: String? = null,
    modifier: Modifier = Modifier,
) {
    val c = VoxTheme.colors
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = VoxTheme.type.label.copy(color = c.muted, fontWeight = FontWeight.SemiBold),
            modifier = Modifier.weight(1f),
        )
        if (!trailing.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = trailing, style = VoxTheme.type.metricMono.copy(color = c.muted))
        }
    }
}
