package xyz.mdhv.asom.ui.theme

import com.asystemofcells.hyle.Argb
import com.asystemofcells.hyle.tokens.HyleTokens

/**
 * The asom → Hyle colour binding, expressed as raw ARGB longs (no Compose import),
 * so the Invariant §1.6 guard ([HyleSeamTest]) can be a pure-JVM unit test. The
 * Compose seam [AsomTokens] wraps each of these in `androidx.compose.ui.graphics.Color`.
 *
 * §1.6 (owner is red-green colorblind — hard constraint): the two MEANING-BEARING
 * hues are violet (attention / needs-action) and cyan (active / healthy). Adopting
 * Hyle does NOT change that pair:
 *  - violet ← Hyle `accent.violet` (#8E7BFF) — a byte-for-byte match to asom's own.
 *  - cyan   ← Hyle `provenance.cloud` cold-cyan (#35E0FF) — asom standardises the
 *            radiant hue on Hyle's cyan candidate; Hyle's radium yellow-green
 *            provenance hue and its red/green `feedback` signals are deliberately
 *            NEVER bound into a meaning-bearing role. [HyleSeamTest] enforces this.
 *
 * Neutrals map to Hyle's field/ink ramp (dark-only system; UI surfaces sit at
 * #121212-class, never pure black, per Hyle's halation rule).
 */
internal object HyleSeam {
    /** Attention / inactive / needs-action. */
    const val Violet: Argb = HyleTokens.Color.colorPaletteAccentViolet

    /** Active / healthy / present. */
    const val Cyan: Argb = HyleTokens.Color.colorPaletteProvenanceCloud

    const val Background: Argb = HyleTokens.Color.colorPaletteFieldNear
    const val Surface: Argb = HyleTokens.Color.colorBackgroundSurface
    const val OnSurface: Argb = HyleTokens.Color.colorTextPrimary
    const val OnSurfaceDim: Argb = HyleTokens.Color.colorTextSecondary

    /**
     * Hues that MUST NOT back any meaning-bearing asom colour (§1.6). Kept here so
     * the guard test reads the ban from one authoritative list.
     */
    val ForbiddenRedGreen: Set<Argb> = setOf(
        HyleTokens.Color.colorPaletteProvenanceNative, // radium yellow-green #C7EF9E
        HyleTokens.Color.colorFeedbackSuccess,         // green #5BBF7A
        HyleTokens.Color.colorFeedbackDanger,          // red   #E5564B
        HyleTokens.Color.colorPaletteMaterialSmog,     // red   #CC1A0A
    )

    // ---- Colour roles beyond the original six (every ColorScheme role Material reads) ----
    /** Content on a violet/cyan action fill — Hyle `action.onPrimary`. */
    const val OnAction: Argb = HyleTokens.Color.colorActionOnPrimary
    /** Strong outline (outlined buttons / fields) — Hyle `border.strong`. */
    const val Outline: Argb = HyleTokens.Color.colorBorderStrong
    /** Hairline divider — Hyle `border.hairline`. */
    const val OutlineHairline: Argb = HyleTokens.Color.colorBorderHairline
    /** Deep violet — Hyle `action.primary.active`; inverse-primary. */
    const val VioletDeep: Argb = HyleTokens.Color.colorActionPrimaryActive
    /** Surface ramp (Hyle control surfaces), low to high. */
    const val SurfaceLow: Argb = HyleTokens.Color.colorPaletteFieldRaised
    const val SurfaceMid: Argb = HyleTokens.Color.controlSurface
    const val SurfaceHigh: Argb = HyleTokens.Color.controlSurfaceRaised
    const val SurfaceHighest: Argb = HyleTokens.Color.controlSurfaceHigh
    /** Modal scrim — Hyle `palette.field.void`. */
    const val Scrim: Argb = HyleTokens.Color.colorPaletteFieldVoid
    /** Inverse surface / its content — Hyle `background.inverse` / `text.inverse`. */
    const val InverseSurface: Argb = HyleTokens.Color.colorBackgroundInverse
    const val OnInverseSurface: Argb = HyleTokens.Color.colorTextInverse

    /** Every colour the Compose seam actually consumes. */
    val Bound: List<Argb> = listOf(
        Violet, Cyan, Background, Surface, OnSurface, OnSurfaceDim,
        OnAction, Outline, OutlineHairline, VioletDeep,
        SurfaceLow, SurfaceMid, SurfaceHigh, SurfaceHighest,
        Scrim, InverseSurface, OnInverseSurface,
    )

    // ---- Non-colour tokens, straight from the generated HyleTokens.Dimension / Duration ----
    object Space {
        const val S0: Int = HyleTokens.Dimension.spacing0
        const val S1: Int = HyleTokens.Dimension.spacing1
        const val S2: Int = HyleTokens.Dimension.spacing2
        const val S3: Int = HyleTokens.Dimension.spacing3
        const val S4: Int = HyleTokens.Dimension.spacing4
        const val S5: Int = HyleTokens.Dimension.spacing5
        const val S6: Int = HyleTokens.Dimension.spacing6
        const val S8: Int = HyleTokens.Dimension.spacing8
        const val S10: Int = HyleTokens.Dimension.spacing10
        const val S12: Int = HyleTokens.Dimension.spacing12
        const val S16: Int = HyleTokens.Dimension.spacing16
    }

    object Radius {
        const val None: Int = HyleTokens.Dimension.radiusNone
        const val Sm: Int = HyleTokens.Dimension.radiusSm
        const val Md: Int = HyleTokens.Dimension.radiusMd
        const val Lg: Int = HyleTokens.Dimension.radiusLg
        const val Xl: Int = HyleTokens.Dimension.radiusXl
        const val Full: Int = HyleTokens.Dimension.radiusFull
    }

    object Border {
        const val Thin: Int = HyleTokens.Dimension.sizeBorderThin
        const val Thick: Int = HyleTokens.Dimension.sizeBorderThick
    }

    object Control {
        const val Sm: Int = HyleTokens.Dimension.sizeControlSm
        const val Md: Int = HyleTokens.Dimension.sizeControlMd
        const val Lg: Int = HyleTokens.Dimension.sizeControlLg
    }

    object FontSize {
        const val Micro: Int = HyleTokens.Dimension.fontSizeMicro
        const val Label: Int = HyleTokens.Dimension.fontSizeLabel
        const val Xs: Int = HyleTokens.Dimension.fontSizeXs
        const val Sm: Int = HyleTokens.Dimension.fontSizeSm
        const val Md: Int = HyleTokens.Dimension.fontSizeMd
        const val Lg: Int = HyleTokens.Dimension.fontSizeLg
        const val Xl: Int = HyleTokens.Dimension.fontSizeXl
        const val X2: Int = HyleTokens.Dimension.fontSize2xl
        const val X3: Int = HyleTokens.Dimension.fontSize3xl
    }

    object Duration {
        const val Instant: Int = HyleTokens.Duration.durationInstant
        const val Calm: Int = HyleTokens.Duration.durationCalm
        const val Pane: Int = HyleTokens.Duration.durationPane
    }

    /**
     * Typography values Hyle defines in `tokens/typography.json` but whose generated
     * Kotlin output (HyleTokens.kt, vendored verbatim, never hand-edited) does NOT
     * carry: weights, line-height ratios, tracking (em). They are mirrored here, once,
     * from tokens/typography.json at Hyle f2d9d47. Re-check on every Hyle re-sync.
     */
    object TypeExtras {
        const val WeightLight: Int = 300
        const val WeightBold: Int = 700
        const val WeightRegular: Int = 400
        const val WeightMedium: Int = 500
        const val WeightSemibold: Int = 600
        const val LineHeightTight: Float = 1.2f
        const val LineHeightNormal: Float = 1.5f
        const val TrackingNormal: Float = 0f
        const val TrackingLabel: Float = 0.2f
        const val TrackingTitle: Float = 0.34f
    }

    /**
     * Layout extent with no Hyle token of its own: a scrolling list inside a dialog
     * is capped at a whole multiple of Hyle's largest spacing step (`spacing.16`).
     */
    const val DialogListMaxHeight: Int = Space.S16 * 6

    /**
     * Screen width (dp) from which the shell uses a NavigationRail instead of bottom
     * navigation: Material's medium/expanded window-size-class boundary. Hyle has no
     * breakpoint token.
     */
    const val ExpandedMinWidthDp: Int = 600
}
