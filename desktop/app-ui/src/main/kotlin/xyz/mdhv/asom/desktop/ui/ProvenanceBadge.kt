package xyz.mdhv.asom.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Where a model runs. Colour is never the only carrier: each kind has its own shape AND a text label. */
enum class ProvenanceKind(val label: String) {
    LOCAL("this device"),
    PEER("peer"),
    CLOUD("cloud"),
}

/** Violet for LOCAL and PEER, cyan for CLOUD. Glyphs: LOCAL filled circle, PEER diamond, CLOUD square. */
@Composable
fun ProvenanceBadge(kind: ProvenanceKind, modifier: Modifier = Modifier) {
    val color: Color = when (kind) {
        ProvenanceKind.LOCAL, ProvenanceKind.PEER -> HyleSeam.provenanceViolet
        ProvenanceKind.CLOUD -> HyleSeam.provenanceCyan
    }
    Row(modifier = modifier.testTag("badge-${kind.name}"), verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(12.dp)) {
            when (kind) {
                ProvenanceKind.LOCAL -> drawCircle(color = color)
                ProvenanceKind.PEER -> {
                    val w = size.width
                    val h = size.height
                    val p = Path().apply {
                        moveTo(w / 2f, 0f)
                        lineTo(w, h / 2f)
                        lineTo(w / 2f, h)
                        lineTo(0f, h / 2f)
                        close()
                    }
                    drawPath(p, color)
                }
                ProvenanceKind.CLOUD -> drawRect(color = color, topLeft = Offset.Zero, size = Size(size.width, size.height))
            }
        }
        Spacer(Modifier.width(HyleSeam.space2))
        Text(kind.label, style = HyleSeam.body)
    }
}
