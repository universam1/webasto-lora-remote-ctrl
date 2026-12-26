package dev.webasto.app

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlin.math.roundToInt

// The three themes. Hell and Dunkel follow the system by default, Nachtlicht is amber on black.

/** The stored choice. System picks Hell or Dunkel from the system setting. */
enum class ThemeChoice(val key: String) {
    System("system"), Light("light"), Dark("dark"), Night("night");

    companion object {
        fun fromKey(key: String?): ThemeChoice = entries.firstOrNull { it.key == key } ?: System
    }
}

/** The palette that is in use. */
enum class ThemeKind { Light, Dark, Night }

fun resolveTheme(choice: ThemeChoice, systemDark: Boolean): ThemeKind = when (choice) {
    ThemeChoice.System -> if (systemDark) ThemeKind.Dark else ThemeKind.Light
    ThemeChoice.Light -> ThemeKind.Light
    ThemeChoice.Dark -> ThemeKind.Dark
    ThemeChoice.Night -> ThemeKind.Night
}

/** The choice is kept in SharedPreferences (not part of the backup). */
class ThemeStore(private val prefs: SharedPreferences) {
    fun load(): ThemeChoice = ThemeChoice.fromKey(prefs.getString(KEY, null))
    fun save(choice: ThemeChoice) = prefs.edit().putString(KEY, choice.key).apply()

    companion object {
        private const val KEY = "theme"
        fun of(ctx: Context) = ThemeStore(ctx.getSharedPreferences("ui", Context.MODE_PRIVATE))
    }
}

private fun rgba(r: Int, g: Int, b: Int, a: Float) = Color(r, g, b, (a * 255).roundToInt())

/** All variables of the CSS palette (the names follow the CSS, camel case). The Material scheme holds only a part of them. */
data class WebastoColors(
    val dark: Boolean,
    val cardElevation: Dp,
    val shadow: Color,
    val bg: Color,
    val card: Color,
    val bar: Color,
    val text: Color,
    val muted: Color,
    val border: Color,
    val grid: Color,
    val accent: Color,
    val accentText: Color,
    val ok: Color,
    val warn: Color,
    val warnBg: Color,
    val err: Color,
    val onErr: Color,
    val tileOff: Color,
    val tileHeat: Color,
    val tileRun: Color,
    val tileVent: Color,
    val tileErr: Color,
    val tileText: Color,
    val tileErrText: Color,
    val tileIcon: Color,
    val glow: Color,
    val glow2: Color,
    val s1: Color,
    val s2: Color,
    val s3: Color,
    val band: Color,
    val ember: Color,
    val knob: Color,
    val toastOk: Color,
    val toastErr: Color,
    val toastInfo: Color,
) {
    companion object {
        val current: WebastoColors @Composable @ReadOnlyComposable get() = LocalWebastoColors.current

        val Light = WebastoColors(
            dark = false, cardElevation = 3.dp, shadow = Color(0xFF10233A),
        bg = Color(0xFFEEF2F6),
        card = Color(0xFFFFFFFF),
        bar = Color(0xFFFFFFFF),
        text = Color(0xFF10233A),
        muted = Color(0xFF55657A),
        border = Color(0xFFD2DBE5),
        grid = Color(0xFFE3E9F0),
        accent = Color(0xFF0B5CAB),
        accentText = Color(0xFFFFFFFF),
        ok = Color(0xFF1B7F3B),
        warn = Color(0xFF8A5300),
        warnBg = Color(0xFFFFF0D1),
        err = Color(0xFFC62828),
        onErr = Color(0xFFFFFFFF),
        tileOff = Color(0xFFDDE6F0),
        tileHeat = Color(0xFFFFE4C4),
        tileRun = Color(0xFFFFF0CC),
        tileVent = Color(0xFFD5EBF3),
        tileErr = Color(0xFFC62828),
        tileText = Color(0xFF10233A),
        tileErrText = Color(0xFFFFFFFF),
        tileIcon = Color(0xFF10233A),
        glow = rgba(255, 138, 31, 0.45f),
        glow2 = rgba(255, 209, 102, 0.55f),
        s1 = Color(0xFF0B5CAB),
        s2 = Color(0xFFE8630A),
        s3 = Color(0xFF1B9A7A),
        band = rgba(255, 138, 31, 0.16f),
        ember = Color(0xFFE8630A),
        knob = Color(0xFFFFFFFF),
        toastOk = Color(0xFF7BDC98),
        toastErr = Color(0xFFFF8A8A),
        toastInfo = Color(0xFF8FC2FF),
        )

        val Dark = WebastoColors(
            dark = true, cardElevation = 1.dp, shadow = Color(0xFF000000),
        bg = Color(0xFF000000),
        card = Color(0xFF0A1524),
        bar = Color(0xFF000000),
        text = Color(0xFFE7EEF6),
        muted = Color(0xFF93A6BB),
        border = Color(0xFF1B2F48),
        grid = Color(0xFF14243A),
        accent = Color(0xFF6AA8EC),
        accentText = Color(0xFF061423),
        ok = Color(0xFF5FCF80),
        warn = Color(0xFFF0B04D),
        warnBg = Color(0xFF3A2A0C),
        err = Color(0xFFFF6B6B),
        onErr = Color(0xFFFFFFFF),
        tileOff = Color(0xFF12293F),
        tileHeat = Color(0xFF2E1C0B),
        tileRun = Color(0xFF3A3012),
        tileVent = Color(0xFF10354A),
        tileErr = Color(0xFFB3261E),
        tileText = Color(0xFFE7EEF6),
        tileErrText = Color(0xFFFFFFFF),
        tileIcon = Color(0xFFE7EEF6),
        glow = rgba(255, 138, 31, 0.42f),
        glow2 = rgba(255, 209, 102, 0.22f),
        s1 = Color(0xFF6AA8EC),
        s2 = Color(0xFFFF8A1F),
        s3 = Color(0xFF3CC29A),
        band = rgba(255, 138, 31, 0.2f),
        ember = Color(0xFFFF8A1F),
        knob = Color(0xFFFFFFFF),
        toastOk = Color(0xFF7BDC98),
        toastErr = Color(0xFFFF8A8A),
        toastInfo = Color(0xFF8FC2FF),
        )

        val Night = WebastoColors(
            dark = true, cardElevation = 0.dp, shadow = Color(0xFF000000),
        bg = Color(0xFF0A0705),
        card = Color(0xFF130E0A),
        bar = Color(0xFF130E0A),
        text = Color(0xFFD9A36A),
        muted = Color(0xFF8F6B48),
        border = Color(0xFF2B2016),
        grid = Color(0xFF21180F),
        accent = Color(0xFFB8692E),
        accentText = Color(0xFF0A0705),
        ok = Color(0xFFA88A3C),
        warn = Color(0xFFC98A3A),
        warnBg = Color(0xFF24180C),
        err = Color(0xFFC4553A),
        onErr = Color(0xFFE8B27A),
        tileOff = Color(0xFF17110C),
        tileHeat = Color(0xFF2A170B),
        tileRun = Color(0xFF241A0B),
        tileVent = Color(0xFF18140E),
        tileErr = Color(0xFF5A1F12),
        tileText = Color(0xFFD9A36A),
        tileErrText = Color(0xFFE8B27A),
        tileIcon = Color(0xFFD9A36A),
        glow = rgba(201, 105, 40, 0.32f),
        glow2 = rgba(201, 138, 58, 0.12f),
        s1 = Color(0xFFC98A3A),
        s2 = Color(0xFFC4553A),
        s3 = Color(0xFF8F8A48),
        band = rgba(196, 85, 58, 0.18f),
        ember = Color(0xFFD0682A),
        knob = Color(0xFFD9A36A),
        toastOk = Color(0xFFC9A24A),
        toastErr = Color(0xFFD06A4A),
        toastInfo = Color(0xFFC98A3A),
        )

        fun of(kind: ThemeKind) = when (kind) {
            ThemeKind.Light -> Light
            ThemeKind.Dark -> Dark
            ThemeKind.Night -> Night
        }
    }
}

val LocalWebastoColors = staticCompositionLocalOf { WebastoColors.Light }

/** Sizes: cards 16 dp, buttons 14 dp, inputs 12 dp, hero 24 dp, tab bar 62 dp, content 720 dp wide. */
object WebastoDims {
    val screenPadding = 16.dp
    val cardPadding = 14.dp
    val gap = 12.dp
    val cardRadius = 16.dp
    val buttonRadius = 14.dp
    val inputRadius = 12.dp
    val heroRadius = 24.dp
    val buttonHeight = 48.dp
    val tabHeight = 62.dp
    val contentWidth = 720.dp
    val wideContentWidth = 1100.dp
    val railWidth = 80.dp
    val railItemHeight = 56.dp
}

/** Text styles that Material has no slot for. */
object WebastoType {
    val hero = TextStyle(fontSize = 80.sp, fontWeight = FontWeight.Light, letterSpacing = (-3).sp)
    val heroUnit = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Normal)
    val target = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.SemiBold)
    val state = TextStyle(fontSize = 23.sp, fontWeight = FontWeight.Bold)
    val value = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    val tab = TextStyle(fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
}

// 1rem = 16 sp: h1 1.25rem, h2 1.05rem, .sub .875rem, .small .85rem, .lbl .8rem.
private val webastoTypography = Typography(
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 22.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp),
    bodySmall = TextStyle(fontSize = 13.6.sp, lineHeight = 19.sp),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold),
    titleMedium = TextStyle(fontSize = 16.8.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold),
    titleSmall = TextStyle(fontSize = 14.4.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelLarge = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 13.6.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium),
    labelSmall = TextStyle(fontSize = 12.8.sp, lineHeight = 17.sp),
)

private val webastoShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(WebastoDims.inputRadius),
    medium = RoundedCornerShape(WebastoDims.buttonRadius),
    large = RoundedCornerShape(WebastoDims.cardRadius),
    extraLarge = RoundedCornerShape(WebastoDims.heroRadius),
)

private fun scheme(c: WebastoColors) = (if (c.dark) darkColorScheme() else lightColorScheme()).let { base ->
    base.copy(
        primary = c.accent, onPrimary = c.accentText,
        primaryContainer = c.tileOff, onPrimaryContainer = c.text,
        secondary = c.accent, onSecondary = c.accentText,
        secondaryContainer = c.tileOff, onSecondaryContainer = c.text,
        tertiary = c.s3, onTertiary = c.accentText,
        background = c.bg, onBackground = c.text,
        surface = c.card, onSurface = c.text,
        surfaceVariant = c.tileOff, onSurfaceVariant = c.muted,
        surfaceTint = Color.Transparent,
        surfaceContainerLowest = c.card, surfaceContainerLow = c.card, surfaceContainer = c.card,
        surfaceContainerHigh = c.card, surfaceContainerHighest = c.card,
        outline = c.border, outlineVariant = c.grid,
        error = c.err, onError = c.onErr, errorContainer = c.warnBg, onErrorContainer = c.warn,
    )
}

/** Material theme plus the extra colors in [WebastoColors.current]. No dynamic color. */
@Composable
fun WebastoTheme(choice: ThemeChoice = ThemeChoice.System, content: @Composable () -> Unit) {
    val colors = WebastoColors.of(resolveTheme(choice, isSystemInDarkTheme()))
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? android.app.Activity)?.window ?: return@SideEffect
            val bars = WindowCompat.getInsetsController(window, view)
            bars.isAppearanceLightStatusBars = !colors.dark
            bars.isAppearanceLightNavigationBars = !colors.dark
        }
    }
    CompositionLocalProvider(LocalWebastoColors provides colors) {
        MaterialTheme(colorScheme = scheme(colors), typography = webastoTypography, shapes = webastoShapes, content = content)
    }
}
