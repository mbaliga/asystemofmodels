package xyz.mdhv.asom.wear.ui.theme

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import com.asystemofcells.hyle.tokens.HyleTokens

enum class ProvenanceKind(val glyph: String, val label: String) {
    LOCAL("●", "this device"), // filled circle
    PEER("◆", "peer"),         // diamond
    CLOUD("■", "cloud"),       // square
}

/**
 * Where a result came from. The ONLY consumer of Hyle `accent.violet` (#8E7BFF) and
 * `provenance.cloud` (#35E0FF), read straight from [HyleTokens] (guarded by
 * WearLiteralGuardTest). Hue is never the only signal (invariant 1.6): every badge draws a
 * distinct glyph AND a text label.
 */
@Composable
fun ProvenanceBadge(kind: ProvenanceKind, modifier: Modifier = Modifier) {
    val hue = when (kind) {
        ProvenanceKind.CLOUD -> Color(HyleTokens.Color.colorPaletteProvenanceCloud)
        ProvenanceKind.LOCAL, ProvenanceKind.PEER -> Color(HyleTokens.Color.colorPaletteAccentViolet)
    }
    Row(
        modifier.testTag("provenance_badge_${kind.name.lowercase()}"),
        horizontalArrangement = Arrangement.spacedBy(WearTokens.Space.S2),
    ) {
        Text(kind.glyph, color = hue, style = MaterialTheme.typography.caption1)
        Text(kind.label, color = hue, style = MaterialTheme.typography.caption1)
    }
}
