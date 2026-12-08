package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import xyz.mdhv.asom.ui.theme.AsomTokens
import xyz.mdhv.asom.ui.theme.ProvenanceBadge
import xyz.mdhv.asom.ui.theme.ProvenanceKind

/** Placeholder: device pairing and the mesh arrive in step 3. Shows the badge legend. */
@Composable
fun DevicesScreen() {
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(AsomTokens.Space.S4),
        verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3),
    ) {
        Text("Device pairing and the mesh arrive in step 3")
        Text(
            "Where a result comes from is always shown with a shape and a word, never by colour alone:",
            color = AsomTokens.OnSurfaceDim,
            style = MaterialTheme.typography.bodySmall,
        )
        ProvenanceKind.values().forEach { ProvenanceBadge(it) }
    }
}
