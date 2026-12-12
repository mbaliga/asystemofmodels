package xyz.mdhv.asom.wear.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text

/** One font specimen line in the given Hyle weight (pages may not write FontWeight inline). */
@Composable
fun WearSpecimenLine(face: WearFonts.Face, modifier: Modifier = Modifier) {
    Text(
        text = "${face.label}: The quick brown fox",
        modifier = modifier.testTag("specimen_${face.label.lowercase()}"),
        style = MaterialTheme.typography.body1.copy(fontWeight = FontWeight(face.weight)),
    )
}
