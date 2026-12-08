package xyz.mdhv.asom.wear.ui.theme

import com.asystemofcells.hyle.tokens.HyleTokens
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Invariant 1.6 at the watch seam: nothing violet/cyan/red/green is bound into a theme role. */
class WearSeamTest {
    private val forbidden = setOf(
        HyleTokens.Color.colorPaletteAccentViolet,
        HyleTokens.Color.colorPaletteProvenanceCloud,
        HyleTokens.Color.colorPaletteProvenanceNative,
        HyleTokens.Color.colorFeedbackSuccess,
        HyleTokens.Color.colorFeedbackDanger,
        HyleTokens.Color.colorPaletteMaterialSmog,
    )

    @Test
    fun noBoundColourIsAForbiddenHue() {
        for (bound in WearSeam.Bound) {
            assertFalse(bound in forbidden, "seam colour 0x${bound.toString(16).uppercase()} is a banned hue")
        }
    }

    @Test
    fun theTwoMeaningHuesKeepTheirHyleValues() {
        assertEquals(0xFF8E7BFFL, HyleTokens.Color.colorPaletteAccentViolet)
        assertEquals(0xFF35E0FFL, HyleTokens.Color.colorPaletteProvenanceCloud)
    }

    @Test
    fun badgeKindsHaveDistinctGlyphsAndTheExpectedLabels() {
        assertEquals(3, ProvenanceKind.values().map { it.glyph }.toSet().size)
        assertEquals(listOf("this device", "peer", "cloud"), ProvenanceKind.values().map { it.label })
    }
}
