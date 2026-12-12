package xyz.mdhv.asom.wear.ui.theme

import com.asystemofcells.hyle.Argb
import com.asystemofcells.hyle.tokens.HyleTokens

/**
 * The watch's Hyle binding as raw ARGB longs (no Compose import) so the meaning guard
 * ([WearSeamTest]) is a plain JVM test. Unlike the phone seam this one binds NO violet or
 * cyan at all: accent violet and provenance cloud are consumed only by [ProvenanceBadge].
 * Hyle's danger/success/native/smog tokens are never bound (invariant 1.6, red/green never
 * carry meaning); errors are shown by glyph + label in the neutral ink.
 */
internal object WearSeam {
    const val Background: Argb = HyleTokens.Color.colorBackgroundField
    const val Surface: Argb = HyleTokens.Color.colorBackgroundSurface
    const val SurfaceRaised: Argb = HyleTokens.Color.controlSurfaceRaised
    const val OnSurface: Argb = HyleTokens.Color.colorTextPrimary
    const val OnSurfaceDim: Argb = HyleTokens.Color.colorTextSecondary
    const val Ink: Argb = HyleTokens.Color.colorBackgroundInverse
    const val OnInk: Argb = HyleTokens.Color.colorTextInverse

    /** Every colour the Compose theme consumes. */
    val Bound: List<Argb> = listOf(Background, Surface, SurfaceRaised, OnSurface, OnSurfaceDim, Ink, OnInk)

    object Space {
        const val S1: Int = HyleTokens.Dimension.spacing1
        const val S2: Int = HyleTokens.Dimension.spacing2
        const val S3: Int = HyleTokens.Dimension.spacing3
    }

    object FontSize {
        const val Label: Int = HyleTokens.Dimension.fontSizeLabel
        const val Xs: Int = HyleTokens.Dimension.fontSizeXs
        const val Sm: Int = HyleTokens.Dimension.fontSizeSm
        const val Md: Int = HyleTokens.Dimension.fontSizeMd
        const val Lg: Int = HyleTokens.Dimension.fontSizeLg
    }

    object Weight {
        const val Light: Int = 300
        const val Regular: Int = 400
        const val Medium: Int = 500
        const val Bold: Int = 700
    }
}
