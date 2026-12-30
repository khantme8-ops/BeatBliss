package com.music.bitchord.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.music.bitchord.R
import com.music.bitchord.data.settings.AppFont
import com.music.bitchord.data.settings.BackgroundTheme

// Apple Music's signature red. No longer the primary accent, but kept for the
// spots (Replay's rank badge) that want that specific red regardless of theme.
val AccentRed = Color(0xFFFA2D48)

private val DarkColors = darkColorScheme(
    primary = Color.White,
    onPrimary = Color.Black,
    background = Color.Black,
    onBackground = Color.White,
    surface = Color(0xFF0D0D0F),
    onSurface = Color.White,
    surfaceVariant = Color(0xFF1C1C1E),
    onSurfaceVariant = Color(0xFF8E8E93),
    outline = Color(0xFF2C2C2E),
)

private val LightColors = lightColorScheme(
    primary = Color.Black,
    onPrimary = Color.White,
    background = Color.White,
    onBackground = Color.Black,
    surface = Color(0xFFF7F7F9),
    onSurface = Color.Black,
    surfaceVariant = Color(0xFFF2F2F7),
    onSurfaceVariant = Color(0xFF6E6E73),
    outline = Color(0xFFE5E5EA),
)

/**
 * SF Pro Display, the face Apple Music itself is set in, drawn one weight
 * lighter than it is asked for.
 *
 * Measured against Apple Music's own screens, every weight here came out a
 * cut heavier than the same text there: its titles are Semibold where these
 * asked for Bold, its metadata Medium where these asked for Semibold. The
 * shift is made once, in the family, so it reaches the type scale and every
 * weight set in place alike and keeps the steps between them: Heavy draws
 * Bold, Bold draws Semibold, Semibold draws Medium, Medium draws Regular.
 * Regular stays Regular — no lighter cut is bundled, and Apple's body text is
 * Regular too. A FontWeight in this app therefore names the step it sits at in
 * the scale, not the cut it draws.
 *
 * Compose synthesises nothing, so a weight outside these falls back to the
 * nearest one listed.
 */
val SFProDisplay = FontFamily(
    Font(R.font.sf_pro_display_regular, FontWeight.W400),
    Font(R.font.sf_pro_display_regular, FontWeight.W500),
    Font(R.font.sf_pro_display_medium, FontWeight.W600),
    Font(R.font.sf_pro_display_semibold, FontWeight.W700),
    Font(R.font.sf_pro_display_bold, FontWeight.W800),
)

/*
 * Letter spacing measured off Apple Music's own screens: the spacing the
 * bundled Display cut needs, at the weight it draws, to set a line to the
 * width Apple sets it. Apple sets text under 20pt in SF Pro Text, which is
 * spaced looser than Display, so the small sizes open up — about +0.25 to
 * +0.4 at 12 to 14 — and the spacing closes as the size grows, to just under
 * nothing for semibold titles at 18 to 24. The large titles had nothing to
 * measure against and follow the same trend.
 */
private val BitChordTypography = Typography(
    displayLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 34.sp, letterSpacing = (-0.5).sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 30.sp, letterSpacing = (-0.4).sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.W700, fontSize = 22.sp, letterSpacing = (-0.25).sp),
    titleLarge = TextStyle(fontWeight = FontWeight.W700, fontSize = 20.sp, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 16.sp, letterSpacing = 0.05.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.W400, fontSize = 16.sp, letterSpacing = 0.2.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.W400, fontSize = 14.sp, letterSpacing = 0.3.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 12.sp, letterSpacing = 0.25.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.W600, fontSize = 11.sp, letterSpacing = 0.3.sp),
).withFamily(SFProDisplay)

/**
 * SF Pro Display as the app first shipped it, before [SFProDisplay] moved every
 * weight a cut lighter: each weight draws its own cut, Heavy included. Kept for
 * [AppFont.LEGACY].
 */
val SFProDisplayLegacy = FontFamily(
    Font(R.font.sf_pro_display_regular, FontWeight.W400),
    Font(R.font.sf_pro_display_medium, FontWeight.W500),
    Font(R.font.sf_pro_display_semibold, FontWeight.W600),
    Font(R.font.sf_pro_display_bold, FontWeight.W700),
    Font(R.font.sf_pro_display_heavy, FontWeight.W800),
)

// Heavy, tight typography — the original scale [AppFont.LEGACY] restores.
private val LegacyTypography = Typography(
    displayLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 34.sp, letterSpacing = (-0.8).sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 30.sp, letterSpacing = (-0.7).sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.W700, fontSize = 22.sp, letterSpacing = (-0.4).sp),
    titleLarge = TextStyle(fontWeight = FontWeight.W700, fontSize = 20.sp, letterSpacing = (-0.3).sp),
    titleMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 16.sp, letterSpacing = (-0.2).sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.W400, fontSize = 16.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.W400, fontSize = 14.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 12.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.W600, fontSize = 11.sp),
).withFamily(SFProDisplayLegacy)

/**
 * Vazirmatn for Persian UI, where SF Pro Display lacks Arabic-script glyphs.
 * Letter spacing stays at 0 so cursive Persian letters stay joined cleanly.
 */
val Vazirmatn = FontFamily(
    Font(R.font.vazirmatn_regular, FontWeight.W400),
    Font(R.font.vazirmatn_medium, FontWeight.W500),
    Font(R.font.vazirmatn_semibold, FontWeight.W600),
    Font(R.font.vazirmatn_bold, FontWeight.W700),
    Font(R.font.vazirmatn_extrabold, FontWeight.W800),
)

/**
 * Noto Sans Myanmar for the Burmese font option ([AppFont.MYANMAR]).
 * Letter spacing stays at 0: Myanmar script stacks marks above and below the
 * baseline, and tight tracking breaks the shaping. Latin is in the font, so
 * English labels stay in the same family instead of falling back.
 */
val NotoSansMyanmar = FontFamily(
    Font(R.font.noto_sans_myanmar_regular, FontWeight.W400),
    Font(R.font.noto_sans_myanmar_medium, FontWeight.W500),
    Font(R.font.noto_sans_myanmar_semibold, FontWeight.W600),
    Font(R.font.noto_sans_myanmar_bold, FontWeight.W700),
    Font(R.font.noto_sans_myanmar_extrabold, FontWeight.W800),
)

private val MyanmarTypography = Typography(
    displayLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 34.sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 30.sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.W700, fontSize = 22.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.W700, fontSize = 20.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 16.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.W400, fontSize = 16.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.W400, fontSize = 14.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 12.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.W600, fontSize = 11.sp),
).withFamily(NotoSansMyanmar)

/**
 * Inter for the "Inter (Claude style)" font option ([AppFont.INTER]): the
 * open grotesque closest to Claude's UI type, not Anthropic's own face.
 * Slightly tight tracking, as Inter is spaced wide by default.
 */
val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.W400),
    Font(R.font.inter_medium, FontWeight.W500),
    Font(R.font.inter_semibold, FontWeight.W600),
    Font(R.font.inter_bold, FontWeight.W700),
    Font(R.font.inter_extrabold, FontWeight.W800),
)

private val InterTypography = Typography(
    displayLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 34.sp, letterSpacing = (-0.5).sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 30.sp, letterSpacing = (-0.4).sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.W700, fontSize = 22.sp, letterSpacing = (-0.25).sp),
    titleLarge = TextStyle(fontWeight = FontWeight.W700, fontSize = 20.sp, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 16.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.W400, fontSize = 16.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.W400, fontSize = 14.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 12.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.W600, fontSize = 11.sp),
).withFamily(Inter)

private val VazirmatnTypography = Typography(
    displayLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 34.sp),
    headlineLarge = TextStyle(fontWeight = FontWeight.W800, fontSize = 30.sp),
    headlineMedium = TextStyle(fontWeight = FontWeight.W700, fontSize = 22.sp),
    titleLarge = TextStyle(fontWeight = FontWeight.W700, fontSize = 20.sp),
    titleMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 16.sp),
    bodyLarge = TextStyle(fontWeight = FontWeight.W400, fontSize = 16.sp),
    bodyMedium = TextStyle(fontWeight = FontWeight.W400, fontSize = 14.sp),
    labelMedium = TextStyle(fontWeight = FontWeight.W600, fontSize = 12.sp),
    labelSmall = TextStyle(fontWeight = FontWeight.W600, fontSize = 11.sp),
).withFamily(Vazirmatn)

/** Applies [family] to every style in the scale, so nothing is left on Roboto. */
private fun Typography.withFamily(family: FontFamily) = Typography(
    displayLarge = displayLarge.copy(fontFamily = family),
    displayMedium = displayMedium.copy(fontFamily = family),
    displaySmall = displaySmall.copy(fontFamily = family),
    headlineLarge = headlineLarge.copy(fontFamily = family),
    headlineMedium = headlineMedium.copy(fontFamily = family),
    headlineSmall = headlineSmall.copy(fontFamily = family),
    titleLarge = titleLarge.copy(fontFamily = family),
    titleMedium = titleMedium.copy(fontFamily = family),
    titleSmall = titleSmall.copy(fontFamily = family),
    bodyLarge = bodyLarge.copy(fontFamily = family),
    bodyMedium = bodyMedium.copy(fontFamily = family),
    bodySmall = bodySmall.copy(fontFamily = family),
    labelLarge = labelLarge.copy(fontFamily = family),
    labelMedium = labelMedium.copy(fontFamily = family),
    labelSmall = labelSmall.copy(fontFamily = family),
)

/**
 * The colour scheme for a coloured [BackgroundTheme], or null for
 * [BackgroundTheme.DEFAULT] (plain light/dark, untouched).
 *
 * The background is the exact palette shade. Cards ([surfaceVariant], which
 * Settings groups and most inset surfaces paint) sit one step off it so they
 * still read as cards, and every "on" colour follows the shade: white on the
 * two deep greens, black on the three lighter ones. Muted text
 * ([onSurfaceVariant]) is a deep or pale green rather than grey, kept dark or
 * light enough to read on both the background and the card step.
 */
private fun backgroundThemeColors(theme: BackgroundTheme) = when (theme) {
    BackgroundTheme.DEFAULT -> null
    BackgroundTheme.FERN_1 -> DarkColors.copy(
        primary = Color.White, onPrimary = Color(0xFF234512),
        background = Color(0xFF234512), onBackground = Color.White,
        surface = Color(0xFF2C5518), onSurface = Color.White,
        surfaceVariant = Color(0xFF1B360E), onSurfaceVariant = Color(0xFFC4DDB2),
        surfaceContainerHigh = Color(0xFF2C5518),
        outline = Color(0xFF4A7A34), outlineVariant = Color(0xFF33551F),
    )
    BackgroundTheme.FERN_2 -> DarkColors.copy(
        primary = Color.White, onPrimary = Color(0xFF3B6E1D),
        background = Color(0xFF3B6E1D), onBackground = Color.White,
        surface = Color(0xFF477F24), onSurface = Color.White,
        surfaceVariant = Color(0xFF315C17), onSurfaceVariant = Color(0xFFD6EBC4),
        surfaceContainerHigh = Color(0xFF477F24),
        outline = Color(0xFF5E9440), outlineVariant = Color(0xFF47702B),
    )
    BackgroundTheme.FERN_3 -> LightColors.copy(
        primary = Color.Black, onPrimary = Color(0xFF57A02B),
        background = Color(0xFF57A02B), onBackground = Color.Black,
        surface = Color(0xFF66B237), onSurface = Color.Black,
        surfaceVariant = Color(0xFF4C8F24), onSurfaceVariant = Color(0xFF1E3A0E),
        surfaceContainerHigh = Color(0xFF66B237),
        outline = Color(0xFF3B6E1D), outlineVariant = Color(0xFF477F24),
    )
    BackgroundTheme.FERN_4 -> LightColors.copy(
        primary = Color.Black, onPrimary = Color(0xFF86C65C),
        background = Color(0xFF86C65C), onBackground = Color.Black,
        surface = Color(0xFF96D16E), onSurface = Color.Black,
        surfaceVariant = Color(0xFF76B54E), onSurfaceVariant = Color(0xFF274A12),
        surfaceContainerHigh = Color(0xFF96D16E),
        outline = Color(0xFF57A02B), outlineVariant = Color(0xFF66B237),
    )
    BackgroundTheme.FERN_5 -> LightColors.copy(
        primary = Color.Black, onPrimary = Color(0xFFBCE29F),
        background = Color(0xFFBCE29F), onBackground = Color.Black,
        surface = Color(0xFFCBEAB2), onSurface = Color.Black,
        surfaceVariant = Color(0xFFAAD68A), onSurfaceVariant = Color(0xFF33551B),
        surfaceContainerHigh = Color(0xFFCBEAB2),
        outline = Color(0xFF86C65C), outlineVariant = Color(0xFF96D16E),
    )
    // Soft radial blue gradient (see [backgroundBrush]): deep blue centre,
    // near-white edges. [background] is only the flat fallback for places
    // that paint a plain colour (sheets, backdrop floor) — the pale edge
    // shade, so those stay light. Cards are translucent white so the
    // gradient shows through them, and muted text is a deep blue-grey dark
    // enough to read even over the blue centre.
    BackgroundTheme.ICE_BLUE -> LightColors.copy(
        primary = Color.Black, onPrimary = Color(0xFFDDE9F9),
        background = Color(0xFFC9DAF4), onBackground = Color.Black,
        surface = Color(0x8CFFFFFF), onSurface = Color.Black,
        surfaceVariant = Color(0x61FFFFFF), onSurfaceVariant = Color(0xFF1D3A5C),
        surfaceContainerLowest = Color(0x99FFFFFF),
        surfaceContainerLow = Color(0x73FFFFFF),
        surfaceContainer = Color(0x66FFFFFF),
        surfaceContainerHigh = Color(0x73FFFFFF),
        surfaceContainerHighest = Color(0x8CFFFFFF),
        outline = Color(0xFF7FA8D9), outlineVariant = Color(0xFFA3C0EC),
    )
}

/**
 * The gradient a [BackgroundTheme] paints behind the whole app, or null for
 * the flat themes (they use their scheme background as before). Only
 * [BackgroundTheme.ICE_BLUE] is a gradient: a soft radial blue, centre a
 * little above the middle like the reference, fading to near-white at the
 * edges. Sized from the surface being painted so it always fills it.
 */
fun BackgroundTheme.backgroundBrush(size: Size): Brush? = when (this) {
    BackgroundTheme.ICE_BLUE -> Brush.radialGradient(
        colorStops = arrayOf(
            0f to Color(0xFF4F89DB),
            0.35f to Color(0xFF77A3E2),
            0.62f to Color(0xFFA3C0EC),
            0.85f to Color(0xFFC9DAF4),
            1f to Color(0xFFDDE9F9),
        ),
        center = Offset(size.width * 0.5f, size.height * 0.44f),
        radius = maxOf(size.width, size.height) * 0.68f,
    )
    else -> null
}

/** Paints [theme]'s background (gradient or flat [fallback]) over this scope. */
fun DrawScope.drawBackgroundTheme(theme: BackgroundTheme, fallback: Color) {
    val brush = theme.backgroundBrush(size)
    if (brush != null) drawRect(brush) else drawRect(fallback)
}

/**
 * The whole-app background for [theme]: the gradient for ICE_BLUE, the
 * scheme background for every flat theme, exactly as `.background(...)`
 * painted it before.
 */
@Composable
fun Modifier.appBackground(theme: BackgroundTheme): Modifier {
    val fallback = MaterialTheme.colorScheme.background
    return drawBehind { drawBackgroundTheme(theme, fallback) }
}

@Composable
fun BitChordTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    font: AppFont = AppFont.DEFAULT,
    backgroundTheme: BackgroundTheme = BackgroundTheme.DEFAULT,
    content: @Composable () -> Unit,
) {
    val isPersian = LocalConfiguration.current.locales.get(0)?.language == "fa"
    MaterialTheme(
        colorScheme = backgroundThemeColors(backgroundTheme)
            ?: if (darkTheme) DarkColors else LightColors,
        typography = when {
            isPersian -> VazirmatnTypography
            font == AppFont.MYANMAR -> MyanmarTypography
            font == AppFont.INTER -> InterTypography
            font == AppFont.LEGACY -> LegacyTypography
            else -> BitChordTypography
        },
        content = content,
    )
}

/**
 * Draws the status and navigation bar glyphs dark or light.
 *
 * `enableEdgeToEdge()` decides this from the *system* dark-mode setting, which
 * is the wrong input the moment the in-app theme disagrees with it: Light theme
 * on a phone in dark mode left white icons on a white bar, invisible. The bars
 * have to follow the content the app is actually painting. The player supplies
 * its own stable light-icon value and paints contrast behind it; every other
 * surface follows the theme. Hence a parameter rather than reading it here.
 */
@Composable
fun SystemBarIcons(dark: Boolean) {
    val view = LocalView.current
    if (view.isInEditMode) return
    val window = findWindow(view) ?: return
    SideEffect {
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = dark
            isAppearanceLightNavigationBars = dark
        }
    }
}

