package xyz.mdhv.asom.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * Token-contract seam (invariant §1.7): every screen consumes colors/shapes
 * exclusively through this object, never inline. As of the Hyle adoption the
 * VALUES are now sourced from the vendored Hyle design tokens (see
 * `com/asystemofcells/hyle/README.md`) via [HyleSeam] — the field names below are kept
 * stable so screens are untouched.
 *
 * Invariant §1.6 (owner is red-green colorblind — hard constraint):
 * red/green NEVER carry meaning. The semantic hue pair is violet/cyan and
 * every state indicator also carries a shape/label redundancy — see
 * [StateGlyph]. The violet/cyan binding is pinned in [HyleSeam] and guarded by
 * `HyleSeamTest`; Hyle's radium-green and red/green feedback hues are never bound.
 */
object AsomTokens {
    /** Semantic "attention / inactive / needs-action" hue — Hyle `accent.violet` #8E7BFF. */
    val Violet = Color(HyleSeam.Violet)

    /** Semantic "active / healthy / present" hue — Hyle `provenance.cloud` cold-cyan #35E0FF. */
    val Cyan = Color(HyleSeam.Cyan)

    val Background = Color(HyleSeam.Background)
    val Surface = Color(HyleSeam.Surface)
    val OnSurface = Color(HyleSeam.OnSurface)
    val OnSurfaceDim = Color(HyleSeam.OnSurfaceDim)

    // Roles beyond the original six (see HyleSeam).
    val OnAction = Color(HyleSeam.OnAction)
    val Outline = Color(HyleSeam.Outline)
    val OutlineHairline = Color(HyleSeam.OutlineHairline)
    val VioletDeep = Color(HyleSeam.VioletDeep)
    val SurfaceLow = Color(HyleSeam.SurfaceLow)
    val SurfaceMid = Color(HyleSeam.SurfaceMid)
    val SurfaceHigh = Color(HyleSeam.SurfaceHigh)
    val SurfaceHighest = Color(HyleSeam.SurfaceHighest)
    val Scrim = Color(HyleSeam.Scrim)
    val InverseSurface = Color(HyleSeam.InverseSurface)
    val OnInverseSurface = Color(HyleSeam.OnInverseSurface)

    /** Hyle `spacing.*` (dp). Pages never write a `.dp` literal. */
    object Space {
        val S0: Dp = HyleSeam.Space.S0.dp
        val S1: Dp = HyleSeam.Space.S1.dp
        val S2: Dp = HyleSeam.Space.S2.dp
        val S3: Dp = HyleSeam.Space.S3.dp
        val S4: Dp = HyleSeam.Space.S4.dp
        val S5: Dp = HyleSeam.Space.S5.dp
        val S6: Dp = HyleSeam.Space.S6.dp
        val S8: Dp = HyleSeam.Space.S8.dp
        val S10: Dp = HyleSeam.Space.S10.dp
        val S12: Dp = HyleSeam.Space.S12.dp
        val S16: Dp = HyleSeam.Space.S16.dp
    }

    /** Hyle `radius.*`. */
    object Radius {
        val Sm: Dp = HyleSeam.Radius.Sm.dp
        val Md: Dp = HyleSeam.Radius.Md.dp
        val Lg: Dp = HyleSeam.Radius.Lg.dp
        val Xl: Dp = HyleSeam.Radius.Xl.dp
        val Full: Dp = HyleSeam.Radius.Full.dp
    }

    /** Hyle `size.border.*`. */
    object Border {
        val Thin: Dp = HyleSeam.Border.Thin.dp
        val Thick: Dp = HyleSeam.Border.Thick.dp
    }

    /** Hyle `size.control.*`. */
    object Control {
        val Sm: Dp = HyleSeam.Control.Sm.dp
        val Md: Dp = HyleSeam.Control.Md.dp
        val Lg: Dp = HyleSeam.Control.Lg.dp
    }

    /** Hyle `font.size.*` (sp). */
    object FontSize {
        val Micro: TextUnit = HyleSeam.FontSize.Micro.sp
        val Label: TextUnit = HyleSeam.FontSize.Label.sp
        val Xs: TextUnit = HyleSeam.FontSize.Xs.sp
        val Sm: TextUnit = HyleSeam.FontSize.Sm.sp
        val Md: TextUnit = HyleSeam.FontSize.Md.sp
        val Lg: TextUnit = HyleSeam.FontSize.Lg.sp
        val Xl: TextUnit = HyleSeam.FontSize.Xl.sp
        val X2: TextUnit = HyleSeam.FontSize.X2.sp
        val X3: TextUnit = HyleSeam.FontSize.X3.sp
    }

    /** Hyle `duration.*` in milliseconds, for `tween(durationMillis = ...)`. */
    object Motion {
        const val INSTANT_MS: Int = HyleSeam.Duration.Instant
        const val CALM_MS: Int = HyleSeam.Duration.Calm
        const val PANE_MS: Int = HyleSeam.Duration.Pane
    }

    /** Layout extents with no Hyle token of their own (see [HyleSeam.DialogListMaxHeight]). */
    object Layout {
        /** Screen width in dp at which the shell uses a NavigationRail. */
        const val EXPANDED_MIN_WIDTH_DP: Int = HyleSeam.ExpandedMinWidthDp
        val DialogListMaxHeight: Dp = HyleSeam.DialogListMaxHeight.dp

        /** The pairing QR: a whole multiple of Hyle's largest spacing step. Dark modules are [Background], light ones [InverseSurface] (a normal-polarity code). */
        val QrSize: Dp = (HyleSeam.Space.S16 * 4).dp
    }

    /**
     * Shape/label redundancy (§1.6): color alone never encodes state. Every state
     * glyph the UI shows lives here, so a page never types one inline. A glyph is
     * always paired with a text label at the call site.
     */
    object StateGlyph {
        const val ACTIVE = "●"      // filled circle: active / present
        const val INACTIVE = "○"    // hollow circle: inactive / absent
        const val PENDING = "◐"     // half circle: in progress
        const val VERIFYING = "◑"   // other half: verifying
        const val FAILED = "✕"      // cross: failed / revoked / unreadable
        const val WARNING = "⚠"     // warning sign: needs attention
        const val RECORDING = "⦿"   // circled bullet: recording
        const val CLOUD = "▲"       // triangle: egress to cloud
        const val LOCAL = "■"       // square: stays on device
    }
}

private fun hyleStyle(
    size: TextUnit,
    weight: Int = HyleSeam.TypeExtras.WeightRegular,
    lineHeightRatio: Float = HyleSeam.TypeExtras.LineHeightNormal,
    trackingEm: Float = HyleSeam.TypeExtras.TrackingNormal,
) = TextStyle(
    fontSize = size,
    fontWeight = FontWeight(weight),
    lineHeight = (size.value * lineHeightRatio).sp,
    letterSpacing = trackingEm.em,
)

/**
 * Material type scale rebuilt from Hyle `font.size.*` / `font.weight.*` /
 * `font.lineHeight.*` / `font.tracking.*`. The platform default font family is kept
 * (Hyle's fonts are not bundled by its Kotlin/QML outputs or Android library).
 * Small label styles carry Hyle's `tracking.label`.
 */
internal val AsomTypography: Typography = Typography(
    displayLarge = hyleStyle(AsomTokens.FontSize.X3, HyleSeam.TypeExtras.WeightMedium, HyleSeam.TypeExtras.LineHeightTight),
    displayMedium = hyleStyle(AsomTokens.FontSize.X2, HyleSeam.TypeExtras.WeightMedium, HyleSeam.TypeExtras.LineHeightTight),
    displaySmall = hyleStyle(AsomTokens.FontSize.Xl, HyleSeam.TypeExtras.WeightMedium, HyleSeam.TypeExtras.LineHeightTight),
    headlineLarge = hyleStyle(AsomTokens.FontSize.X2, HyleSeam.TypeExtras.WeightMedium, HyleSeam.TypeExtras.LineHeightTight),
    headlineMedium = hyleStyle(AsomTokens.FontSize.Xl, HyleSeam.TypeExtras.WeightMedium, HyleSeam.TypeExtras.LineHeightTight),
    headlineSmall = hyleStyle(AsomTokens.FontSize.Lg, HyleSeam.TypeExtras.WeightMedium, HyleSeam.TypeExtras.LineHeightTight),
    titleLarge = hyleStyle(AsomTokens.FontSize.Xl, HyleSeam.TypeExtras.WeightMedium, HyleSeam.TypeExtras.LineHeightTight),
    titleMedium = hyleStyle(AsomTokens.FontSize.Md, HyleSeam.TypeExtras.WeightMedium),
    titleSmall = hyleStyle(AsomTokens.FontSize.Sm, HyleSeam.TypeExtras.WeightMedium),
    bodyLarge = hyleStyle(AsomTokens.FontSize.Md),
    bodyMedium = hyleStyle(AsomTokens.FontSize.Sm),
    bodySmall = hyleStyle(AsomTokens.FontSize.Xs),
    labelLarge = hyleStyle(AsomTokens.FontSize.Sm, HyleSeam.TypeExtras.WeightMedium),
    labelMedium = hyleStyle(AsomTokens.FontSize.Xs, HyleSeam.TypeExtras.WeightMedium, trackingEm = HyleSeam.TypeExtras.TrackingLabel),
    labelSmall = hyleStyle(AsomTokens.FontSize.Label, HyleSeam.TypeExtras.WeightMedium, trackingEm = HyleSeam.TypeExtras.TrackingLabel),
)

private fun TextStyle.withFamily(family: FontFamily?): TextStyle =
    if (family == null) this else copy(fontFamily = family)

/** [AsomTypography] with the bundled Hyle Grotesk Classic family applied to every style. */
internal fun asomTypography(family: FontFamily?): Typography = with(AsomTypography) {
    Typography(
        displayLarge = displayLarge.withFamily(family),
        displayMedium = displayMedium.withFamily(family),
        displaySmall = displaySmall.withFamily(family),
        headlineLarge = headlineLarge.withFamily(family),
        headlineMedium = headlineMedium.withFamily(family),
        headlineSmall = headlineSmall.withFamily(family),
        titleLarge = titleLarge.withFamily(family),
        titleMedium = titleMedium.withFamily(family),
        titleSmall = titleSmall.withFamily(family),
        bodyLarge = bodyLarge.withFamily(family),
        bodyMedium = bodyMedium.withFamily(family),
        bodySmall = bodySmall.withFamily(family),
        labelLarge = labelLarge.withFamily(family),
        labelMedium = labelMedium.withFamily(family),
        labelSmall = labelSmall.withFamily(family),
    )
}

/** Hyle `radius.*` mapped onto Material's five shape slots (Hyle's largest step is `radius.xl`). */
internal val AsomShapes: Shapes = Shapes(
    extraSmall = RoundedCornerShape(AsomTokens.Radius.Sm),
    small = RoundedCornerShape(AsomTokens.Radius.Md),
    medium = RoundedCornerShape(AsomTokens.Radius.Lg),
    large = RoundedCornerShape(AsomTokens.Radius.Xl),
    extraLarge = RoundedCornerShape(AsomTokens.Radius.Xl),
)

@Composable
fun AsomTheme(content: @Composable () -> Unit) {
    val assets = LocalContext.current.assets
    val typography = remember(assets) { asomTypography(HyleFonts.family(assets)) }
    MaterialTheme(
        // Every role Material reads is filled from Hyle. `error` is VIOLET, never red
        // (§1.6); every error site also carries a glyph + label.
        colorScheme = darkColorScheme(
            primary = AsomTokens.Cyan,
            onPrimary = AsomTokens.OnAction,
            primaryContainer = AsomTokens.SurfaceHigh,
            onPrimaryContainer = AsomTokens.OnSurface,
            inversePrimary = AsomTokens.VioletDeep,
            secondary = AsomTokens.Violet,
            onSecondary = AsomTokens.OnAction,
            secondaryContainer = AsomTokens.SurfaceHighest,
            onSecondaryContainer = AsomTokens.OnSurface,
            tertiary = AsomTokens.Violet,
            onTertiary = AsomTokens.OnAction,
            tertiaryContainer = AsomTokens.SurfaceHighest,
            onTertiaryContainer = AsomTokens.OnSurface,
            background = AsomTokens.Background,
            onBackground = AsomTokens.OnSurface,
            surface = AsomTokens.Surface,
            onSurface = AsomTokens.OnSurface,
            surfaceVariant = AsomTokens.SurfaceMid,
            onSurfaceVariant = AsomTokens.OnSurfaceDim,
            surfaceTint = AsomTokens.Cyan,
            inverseSurface = AsomTokens.InverseSurface,
            inverseOnSurface = AsomTokens.OnInverseSurface,
            error = AsomTokens.Violet,
            onError = AsomTokens.OnAction,
            errorContainer = AsomTokens.SurfaceHighest,
            onErrorContainer = AsomTokens.Violet,
            outline = AsomTokens.Outline,
            outlineVariant = AsomTokens.OutlineHairline,
            scrim = AsomTokens.Scrim,
            surfaceBright = AsomTokens.SurfaceHigh,
            surfaceDim = AsomTokens.Background,
            surfaceContainerLowest = AsomTokens.Background,
            surfaceContainerLow = AsomTokens.SurfaceLow,
            surfaceContainer = AsomTokens.SurfaceMid,
            surfaceContainerHigh = AsomTokens.SurfaceHigh,
            surfaceContainerHighest = AsomTokens.SurfaceHighest,
        ),
        typography = typography,
        shapes = AsomShapes,
        content = content,
    )
}
