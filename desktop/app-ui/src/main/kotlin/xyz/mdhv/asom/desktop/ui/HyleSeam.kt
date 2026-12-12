package xyz.mdhv.asom.desktop.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.asystemofcells.hyle.tokens.HyleTokens

/**
 * The ONLY place Hyle token values become Compose Color / TextStyle / Dp. Never bound here, on purpose: signalDanger,
 * signalSuccess, provenanceNative, smog, feedback danger/success (red and green never carry meaning; asom invariant 6).
 */
object HyleSeam {
    private fun c(argb: Long): Color = Color(argb)

    // Surfaces and ink.
    val field: Color = c(HyleTokens.Color.colorBackgroundField)
    val surface: Color = c(HyleTokens.Color.colorBackgroundSurface)
    val textPrimary: Color = c(HyleTokens.Color.colorTextPrimary)
    val textSecondary: Color = c(HyleTokens.Color.colorTextSecondary)
    val textFaint: Color = c(HyleTokens.Color.colorTextFaint)
    val textInverse: Color = c(HyleTokens.Color.colorTextInverse)
    val hairline: Color = c(HyleTokens.Color.colorBorderHairline)
    val hairlineStrong: Color = c(HyleTokens.Color.colorBorderStrong)
    val actionPrimary: Color = c(HyleTokens.Color.colorActionPrimary)
    val onActionPrimary: Color = c(HyleTokens.Color.colorActionOnPrimary)
    val warning: Color = c(HyleTokens.Color.colorFeedbackWarning)

    /** The light ground a QR code needs (dark modules in [textInverse] on it): a QR drawn light-on-dark is inverted and some scanners refuse it. */
    val inverse: Color = c(HyleTokens.Color.colorBackgroundInverse)

    // The semantic provenance pair. Used by ProvenanceBadge.kt only (HyleLiteralGuardTest).
    val provenanceViolet: Color = c(HyleTokens.Color.colorPaletteAccentViolet)
    val provenanceCyan: Color = c(HyleTokens.Color.colorPaletteProvenanceCloud)

    // Spacing and radii.
    val space1: Dp = HyleTokens.Dimension.spacing1.dp
    val space2: Dp = HyleTokens.Dimension.spacing2.dp
    val space3: Dp = HyleTokens.Dimension.spacing3.dp
    val space4: Dp = HyleTokens.Dimension.spacing4.dp
    val space6: Dp = HyleTokens.Dimension.spacing6.dp
    /** One QR module's edge. */
    val qrCell: Dp = HyleTokens.Dimension.spacing2.dp

    /** Provenance badge glyph edge. */
    val glyph: Dp = HyleTokens.Dimension.spacing3.dp
    val radiusMd: Dp = HyleTokens.Dimension.radiusMd.dp
    val borderThin: Dp = HyleTokens.Dimension.sizeBorderThin.dp

    /** Hyle Grotesk Classic, four static weights loaded from the vendored TTFs. */
    val grotesk: FontFamily = FontFamily(
        Font(resource = "hyle/fonts/HyleGroteskClassic-Light.ttf", weight = FontWeight.Light),
        Font(resource = "hyle/fonts/HyleGroteskClassic-Regular.ttf", weight = FontWeight.Normal),
        Font(resource = "hyle/fonts/HyleGroteskClassic-Medium.ttf", weight = FontWeight.Medium),
        Font(resource = "hyle/fonts/HyleGroteskClassic-Bold.ttf", weight = FontWeight.Bold),
    )
    val mono: FontFamily = FontFamily.Monospace

    private fun style(size: Int, weight: FontWeight, family: FontFamily = grotesk): TextStyle =
        TextStyle(fontFamily = family, fontWeight = weight, fontSize = size.sp, color = textPrimary)

    val title: TextStyle = style(HyleTokens.Dimension.fontSize2xl, FontWeight.Medium)
    val heading: TextStyle = style(HyleTokens.Dimension.fontSizeLg, FontWeight.Medium)
    val body: TextStyle = style(HyleTokens.Dimension.fontSizeSm, FontWeight.Normal)
    val label: TextStyle = style(HyleTokens.Dimension.fontSizeXs, FontWeight.Medium).copy(color = textSecondary)
    val code: TextStyle = style(HyleTokens.Dimension.fontSizeXs, FontWeight.Normal, mono)

    val colorScheme: ColorScheme = darkColorScheme(
        primary = actionPrimary,
        onPrimary = onActionPrimary,
        background = field,
        onBackground = textPrimary,
        surface = surface,
        onSurface = textPrimary,
        surfaceVariant = surface,
        onSurfaceVariant = textSecondary,
        outline = hairlineStrong,
        outlineVariant = hairline,
        secondaryContainer = hairlineStrong,
        onSecondaryContainer = textPrimary,
    )
}
