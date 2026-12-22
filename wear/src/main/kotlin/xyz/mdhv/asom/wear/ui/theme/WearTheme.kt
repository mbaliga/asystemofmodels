package xyz.mdhv.asom.wear.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material.Colors
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Typography

/**
 * Token-contract seam for the watch: screens consume colours, spacing and type only through
 * [WearTokens] and the Wear [MaterialTheme], never inline.
 */
object WearTokens {
    val OnSurface = Color(WearSeam.OnSurface)
    val OnSurfaceDim = Color(WearSeam.OnSurfaceDim)

    object Space {
        val S1: Dp = WearSeam.Space.S1.dp
        val S2: Dp = WearSeam.Space.S2.dp
        val S3: Dp = WearSeam.Space.S3.dp
    }

    /**
     * Shape redundancy for state (invariant 1.6): glyphs here, never a hue alone.
     * A glyph is always paired with a text label at the call site.
     */
    object StateGlyph {
        const val ACTIVE = "●"
        const val INACTIVE = "○"
        const val PENDING = "◐"
        const val FAILED = "✕"
        const val WARNING = "⚠"
    }
}

private fun hyleStyle(size: Int, weight: Int): TextStyle =
    TextStyle(fontSize = size.sp, fontWeight = FontWeight(weight), lineHeight = (size * 1.3f).sp)

/** Wear type scale on Hyle `font.size.*` / weights; [family] is the bundled Hyle Grotesk Classic. */
internal fun wearTypography(family: FontFamily?): Typography = Typography(
    defaultFontFamily = family ?: FontFamily.Default,
    title1 = hyleStyle(WearSeam.FontSize.Lg, WearSeam.Weight.Medium),
    title2 = hyleStyle(WearSeam.FontSize.Md, WearSeam.Weight.Medium),
    title3 = hyleStyle(WearSeam.FontSize.Sm, WearSeam.Weight.Medium),
    body1 = hyleStyle(WearSeam.FontSize.Sm, WearSeam.Weight.Regular),
    body2 = hyleStyle(WearSeam.FontSize.Xs, WearSeam.Weight.Regular),
    button = hyleStyle(WearSeam.FontSize.Sm, WearSeam.Weight.Medium),
    caption1 = hyleStyle(WearSeam.FontSize.Xs, WearSeam.Weight.Medium),
    caption2 = hyleStyle(WearSeam.FontSize.Label, WearSeam.Weight.Regular),
    caption3 = hyleStyle(WearSeam.FontSize.Label, WearSeam.Weight.Regular),
)

internal val WearColors: Colors = Colors(
    primary = Color(WearSeam.Ink),
    primaryVariant = Color(WearSeam.Ink),
    secondary = Color(WearSeam.SurfaceRaised),
    secondaryVariant = Color(WearSeam.SurfaceRaised),
    background = Color(WearSeam.Background),
    surface = Color(WearSeam.Surface),
    // Errors are neutral ink plus a glyph and a label, never red (invariant 1.6).
    error = Color(WearSeam.Ink),
    onPrimary = Color(WearSeam.OnInk),
    onSecondary = Color(WearSeam.OnSurface),
    onBackground = Color(WearSeam.OnSurface),
    onSurface = Color(WearSeam.OnSurface),
    onSurfaceVariant = Color(WearSeam.OnSurfaceDim),
    onError = Color(WearSeam.OnInk),
)

@Composable
fun WearTheme(content: @Composable () -> Unit) {
    val assets = LocalContext.current.assets
    val typography = remember(assets) { wearTypography(WearFonts.family(assets)) }
    MaterialTheme(colors = WearColors, typography = typography, content = content)
}
