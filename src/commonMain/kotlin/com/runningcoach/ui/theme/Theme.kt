package com.runningcoach.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.runningcoach.resources.Res
import com.runningcoach.resources.jetbrainsmono_medium
import com.runningcoach.resources.jetbrainsmono_regular
import com.runningcoach.resources.roboto_bold
import com.runningcoach.resources.roboto_light
import com.runningcoach.resources.roboto_medium
import com.runningcoach.resources.roboto_regular
import org.jetbrains.compose.resources.FontResource

/** A calendar span bar's tint: stronger than a done chip's, so a bar reads behind the chips of its days. */
internal const val SPAN_TINT_ALPHA = 0.24f

/** A NORMAL span's tint ([ExtendedColors.spanLightAlpha]): half the usual one, since it restricts nothing. */
private const val SPAN_LIGHT_ALPHA = SPAN_TINT_ALPHA / 2

/** How strongly an away period's stripes ([ExtendedColors.spanHatch]) draw over its `spanHoliday` bar. */
private const val SPAN_HATCH_ALPHA = 0.45f

// The holiday span role of each scheme, which the away-period hatch is drawn in.
private val DarkSpanHoliday = Color(0xFF2DD4BF)
private val LightSpanHoliday = Color(0xFF179299)

/** How the app picks light or dark; saved in the preferences file. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/**
 * Colours the Material scheme has no slot for: data series, attention, zones, the brand dot and ink on data colours.
 * Bright colours are for data (dots, chip fills, bars, zones); words and meaningful icons in a warning or success tone
 * take [attentionText] or [successText], which stay at least 4.5:1 on the light surfaces.
 */
@Immutable
data class ExtendedColors(
    val faint: Color,
    val sidebar: Color,
    /** 1 dp borders and dividers instead of shadows; also the Material `outline` slot. */
    val hairline: Color,
    val data1: Color,
    val data2: Color,
    val data3: Color,
    val barPast: Color,
    val barNow: Color,
    val figure: Color,
    val brand: Color,
    val attention: Color,
    val success: Color,
    /** [attention] as words or a meaningful icon: darker in light, where the bright amber is under 3:1 on white. */
    val attentionText: Color,
    /** [success] as words or a meaningful icon: darker in light, where the bright green is under 3.5:1 on white. */
    val successText: Color,
    val zoneE: Color,
    val zoneM: Color,
    val zoneSubT: Color,
    val zoneT: Color,
    val zoneI: Color,
    val zoneR: Color,
    val zoneStride: Color,
    val zoneRest: Color,
    val race: Color,
    /** Calendar spans by category: a SICK, INJURED or HOLIDAY event across the days it covers. */
    val spanSick: Color,
    val spanInjured: Color,
    val spanHoliday: Color,
    /** The tint of a span whose training availability is NORMAL: a lighter bar, since it restricts nothing. */
    val spanLightAlpha: Float,
    /** The stripes over an away period kept in the app's preferences, so it reads apart from a HOLIDAY event. */
    val spanHatch: Color,
    /** Text drawn on a data or athlete colour, such as avatar initials. */
    val onData: Color,
)

internal val DarkExtended =
    ExtendedColors(
        faint = Color(0xFF8A8AA6),
        sidebar = Color(0xFF14142A),
        hairline = Color(0xFF3A3A52),
        data1 = Color(0xFF22D3EE),
        data2 = Color(0xFFA598FF),
        data3 = Color(0xFFFF4D7D),
        barPast = Color(0xFF1C8FA6),
        barNow = Color(0xFF22D3EE),
        figure = Color(0xFF22D3EE),
        brand = Color(0xFFDD0447),
        attention = Color(0xFFF5B942),
        success = Color(0xFF4ADE80),
        attentionText = Color(0xFFF5B942),
        successText = Color(0xFF4ADE80),
        zoneE = Color(0xFF22D3EE),
        zoneM = Color(0xFF4ADE80),
        zoneSubT = Color(0xFFFACC15),
        zoneT = Color(0xFFFB923C),
        zoneI = Color(0xFFFF4D7D),
        zoneR = Color(0xFFC084FC),
        zoneStride = Color(0xFFA598FF),
        zoneRest = Color(0xFF6E6E8C),
        race = Color(0xFFFF79C6),
        spanSick = Color(0xFF60A5FA),
        spanInjured = Color(0xFFFF8A9A),
        spanHoliday = DarkSpanHoliday,
        spanLightAlpha = SPAN_LIGHT_ALPHA,
        spanHatch = DarkSpanHoliday.copy(alpha = SPAN_HATCH_ALPHA),
        onData = Color(0xFF0F0F1A),
    )

internal val LightExtended =
    ExtendedColors(
        faint = Color(0xFF6B6B8A),
        sidebar = Color(0xFFF6F7FB),
        hairline = Color(0xFFD3D3E2),
        data1 = Color(0xFF209FB5),
        data2 = Color(0xFF8839EF),
        data3 = Color(0xFFEA76CB),
        barPast = Color(0xFFAEDCE5),
        barNow = Color(0xFF209FB5),
        figure = Color(0xFF1A8A9E),
        brand = Color(0xFFDD0447),
        attention = Color(0xFFDF8E1D),
        success = Color(0xFF40A02B),
        attentionText = Color(0xFFA15C07),
        successText = Color(0xFF2F7D1F),
        zoneE = Color(0xFF209FB5),
        zoneM = Color(0xFF40A02B),
        zoneSubT = Color(0xFFDF8E1D),
        zoneT = Color(0xFFFE640B),
        zoneI = Color(0xFFD20F39),
        zoneR = Color(0xFF8839EF),
        zoneStride = Color(0xFF7287FD),
        zoneRest = Color(0xFF9CA0B0),
        race = Color(0xFFEA76CB),
        spanSick = Color(0xFF1E66F5),
        spanInjured = Color(0xFFE64553),
        spanHoliday = LightSpanHoliday,
        spanLightAlpha = SPAN_LIGHT_ALPHA,
        spanHatch = LightSpanHoliday.copy(alpha = SPAN_HATCH_ALPHA),
        onData = Color(0xFF0F0F1A),
    )

internal val DarkScheme: ColorScheme =
    darkColorScheme(
        primary = Color(0xFFA598FF),
        onPrimary = Color(0xFF0F0F1A),
        primaryContainer = Color(0x1FA598FF),
        onPrimaryContainer = Color(0xFFE8E8F0),
        secondary = Color(0xFF22D3EE),
        onSecondary = Color(0xFF0F0F1A),
        background = Color(0xFF0F0F1A),
        onBackground = Color(0xFFE8E8F0),
        surface = Color(0xFF1A1A2E),
        onSurface = Color(0xFFE8E8F0),
        surfaceVariant = Color(0xFF252540),
        onSurfaceVariant = Color(0xFF9E9EB8),
        surfaceContainerLowest = Color(0xFF0F0F1A),
        surfaceContainerLow = Color(0xFF14142A),
        surfaceContainer = Color(0xFF1A1A2E),
        surfaceContainerHigh = Color(0xFF1F1F36),
        surfaceContainerHighest = Color(0xFF252540),
        outline = DarkExtended.hairline,
        outlineVariant = Color(0xFF2C2C44),
        error = Color(0xFFFF6B7F),
        onError = Color(0xFF0F0F1A),
        scrim = Color(0x8C05050C),
    )

internal val LightScheme: ColorScheme =
    lightColorScheme(
        primary = Color(0xFF2A1C89),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0x142A1C89),
        onPrimaryContainer = Color(0xFF1A1A2E),
        secondary = LightExtended.data1,
        onSecondary = Color(0xFFFFFFFF),
        background = Color(0xFFFFFFFF),
        onBackground = Color(0xFF1A1A2E),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF1A1A2E),
        surfaceVariant = Color(0xFFEDEDF5),
        onSurfaceVariant = Color(0xFF4A4A6A),
        surfaceContainerLowest = Color(0xFFFFFFFF),
        surfaceContainerLow = LightExtended.sidebar,
        surfaceContainer = Color(0xFFFFFFFF),
        surfaceContainerHigh = Color(0xFFF3F3F9),
        surfaceContainerHighest = Color(0xFFEDEDF5),
        outline = LightExtended.hairline,
        outlineVariant = Color(0xFFE5E5EE),
        error = Color(0xFFD20F39),
        onError = Color(0xFFFFFFFF),
        scrim = Color(0x661A1A2E),
    )

private fun bundledFont(
    identity: String,
    resource: FontResource,
    weight: FontWeight,
) = Font(identity = identity, data = bundledFontBytes(resource), weight = weight, style = FontStyle.Normal)

/** The bytes of a bundled font, read without suspending: the theme's font families are plain values. */
internal expect fun bundledFontBytes(resource: FontResource): ByteArray

/** Roboto for words; bundled so every OS renders the same. */
val Sans: FontFamily by lazy {
    FontFamily(
        bundledFont("roboto_light.ttf", Res.font.roboto_light, FontWeight.Light),
        bundledFont("roboto_regular.ttf", Res.font.roboto_regular, FontWeight.Normal),
        bundledFont("roboto_medium.ttf", Res.font.roboto_medium, FontWeight.Medium),
        bundledFont("roboto_bold.ttf", Res.font.roboto_bold, FontWeight.Bold),
    )
}

/** JetBrains Mono for figures, column heads and workout text. */
val Mono: FontFamily by lazy {
    FontFamily(
        bundledFont("jetbrainsmono_regular.ttf", Res.font.jetbrainsmono_regular, FontWeight.Normal),
        bundledFont("jetbrainsmono_medium.ttf", Res.font.jetbrainsmono_medium, FontWeight.Medium),
    )
}

private fun sans(
    size: Int,
    line: Int,
    weight: FontWeight = FontWeight.Normal,
) = TextStyle(fontFamily = Sans, fontWeight = weight, fontSize = size.sp, lineHeight = line.sp)

private fun typography(): Typography =
    Typography(
        displayLarge = sans(72, 72, FontWeight.Bold).copy(letterSpacing = (-2).sp),
        displayMedium = sans(56, 60, FontWeight.Bold).copy(letterSpacing = (-1.5).sp),
        displaySmall = sans(36, 42, FontWeight.Medium),
        headlineLarge = sans(32, 38, FontWeight.Medium),
        headlineMedium = sans(28, 34, FontWeight.Medium),
        headlineSmall = sans(20, 28, FontWeight.Light),
        titleLarge = sans(22, 28, FontWeight.Medium),
        titleMedium = sans(16, 22, FontWeight.Medium),
        titleSmall = sans(14, 20, FontWeight.Medium),
        bodyLarge = sans(15, 22),
        bodyMedium = sans(14, 20),
        bodySmall = sans(12, 17),
        labelLarge = sans(14, 20, FontWeight.Medium),
        labelMedium = sans(12, 16, FontWeight.Medium),
        labelSmall = TextStyle(fontFamily = Mono, fontSize = 11.sp, lineHeight = 15.sp, letterSpacing = 0.7.sp),
    )

/** Monospaced figure and workout-text style. */
val DataStyle: TextStyle get() = TextStyle(fontFamily = Mono, fontSize = 12.sp, lineHeight = 18.sp)

/** Monospaced text by role; every figure, table cell and workout text uses one of these. */
object DataStyles {
    /** Chart value labels and chip volumes. */
    val tiny: TextStyle get() = DataStyle.copy(fontSize = 10.5.sp, lineHeight = 14.sp)

    /** Single-line chip volumes. */
    val small: TextStyle get() = DataStyle.copy(fontSize = 11.sp)

    /** Workout steps and diff lines. */
    val text: TextStyle get() = DataStyle.copy(lineHeight = 20.sp)

    /** Table cells, paces and changed values. */
    val table: TextStyle get() = DataStyle.copy(fontSize = 13.sp)

    /** Stepper values. */
    val control: TextStyle get() = DataStyle.copy(fontSize = 14.sp)

    /** A figure beside a card title. */
    val figure: TextStyle get() = DataStyle.copy(fontSize = 18.sp)
}

/** Badge counts on the icon rail. */
val Typography.badge: TextStyle get() = labelSmall.copy(fontSize = 9.sp)

/** Tags and figure units. */
val Typography.caption: TextStyle get() = bodySmall.copy(fontSize = 11.sp)

/** Chip titles. */
val Typography.chipTitle: TextStyle get() = bodySmall.copy(fontSize = 12.sp, lineHeight = 15.sp)

/** Segmented options and notices. */
val Typography.control: TextStyle get() = bodySmall.copy(fontSize = 13.sp)

/** Notice text. */
val Typography.notice: TextStyle get() = bodyMedium.copy(fontSize = 13.sp)

/** A week's figure on the calendar. */
val Typography.weekFigure: TextStyle get() = titleSmall.copy(fontSize = 15.sp)

/** Section titles in Settings. */
val Typography.sectionTitle: TextStyle get() = titleSmall.copy(fontSize = titleMedium.fontSize)

/** Suggestion card titles. */
val Typography.cardTitle: TextStyle get() = titleMedium.copy(fontSize = 17.sp)

/** A workout's title in its detail panel. */
val Typography.detailTitle: TextStyle get() = titleMedium.copy(fontSize = 18.sp)

/** Small headline figures and today's workout title. */
val Typography.figure: TextStyle get() = titleLarge.copy(fontSize = 20.sp)

/** The unit beside the headline figure. */
val Typography.headlineUnit: TextStyle get() = headlineSmall.copy(fontSize = 26.sp)

/** The Fitness card's form figure, a step under the headline figure. */
val Typography.formFigure: TextStyle
    get() = displaySmall.copy(fontSize = 40.sp, lineHeight = 44.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp)

/** The season strip's countdown, as in "102 days". */
val Typography.countdown: TextStyle
    get() = headlineLarge.copy(fontSize = 30.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp)

/** The unit beside a wellness tile's figure. */
val Typography.tileUnit: TextStyle get() = bodyMedium

/** The brand name at [size] sp. */
fun Typography.brand(size: Int): TextStyle = titleSmall.copy(fontSize = size.sp, fontWeight = FontWeight.Bold)

private val AppShapes =
    Shapes(
        extraSmall = RoundedCornerShape(7.dp),
        small = RoundedCornerShape(9.dp),
        medium = RoundedCornerShape(12.dp),
        large = RoundedCornerShape(16.dp),
        extraLarge = RoundedCornerShape(20.dp),
    )

val LocalExtendedColors = staticCompositionLocalOf { DarkExtended }

/** The app's extended colours; use with `MaterialTheme.colorScheme` for everything else. */
val ext: ExtendedColors
    @Composable get() = LocalExtendedColors.current

/** Whether [this] resolves to dark right now. */
@Composable
fun ThemeMode.isDark(): Boolean =
    when (this) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

/** Material3 theme in the intervals.icu visual language: ink ground, hairline cards, cyan/violet/pink data colours. */
@Composable
fun RunningCoachTheme(
    mode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit,
) {
    val dark = mode.isDark()
    CompositionLocalProvider(LocalExtendedColors provides if (dark) DarkExtended else LightExtended) {
        MaterialTheme(
            colorScheme = if (dark) DarkScheme else LightScheme,
            typography = typography(),
            shapes = AppShapes,
            content = content,
        )
    }
}

/** A page title in a phone's top bar: one step under [Typography.titleLarge]. */
val Typography.phoneTitle: TextStyle get() = titleLarge.copy(fontSize = 20.sp, lineHeight = 26.sp)

/** A bottom tab's label. */
val Typography.tabLabel: TextStyle get() = labelMedium.copy(lineHeight = 16.sp)

/** This week's headline figure on a phone, and the unit and sentence beside and under it. */
val Typography.phoneHeadline: TextStyle
    get() = displayLarge.copy(fontSize = 44.sp, lineHeight = 48.sp, letterSpacing = (-1).sp)
val Typography.phoneHeadlineUnit: TextStyle get() = headlineSmall.copy(fontSize = 18.sp, lineHeight = 22.sp)
val Typography.phoneSentence: TextStyle get() = headlineSmall.copy(fontSize = 17.sp, lineHeight = 22.sp)

/** The season strip's countdown on a phone. */
val Typography.phoneCountdown: TextStyle get() = countdown.copy(fontSize = 26.sp, lineHeight = 30.sp)
