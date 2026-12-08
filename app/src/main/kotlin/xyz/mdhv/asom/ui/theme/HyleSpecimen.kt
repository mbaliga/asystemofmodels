package xyz.mdhv.asom.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight

/** One font specimen line in the given Hyle weight (pages may not write FontWeight inline). */
@Composable
fun HyleSpecimenLine(face: HyleFonts.Face, modifier: Modifier = Modifier) {
    Text(
        text = "${HyleFonts.NAME} ${face.label}: The quick brown fox jumps over the lazy dog",
        modifier = modifier.testTag("specimen_${face.label.lowercase()}"),
        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight(face.weight)),
    )
}
