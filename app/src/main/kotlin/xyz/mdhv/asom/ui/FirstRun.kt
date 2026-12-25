package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import xyz.mdhv.asom.ui.theme.AsomTokens

/** What asom has to answer with. [localModel] counts only when this build can run one. */
data class SetUp(val cloudKey: Boolean, val localModel: Boolean) {
    /** Nothing could answer a request yet. */
    val empty: Boolean get() = !cloudKey && !localModel
}

/** The first thing a new owner sees on Status. It goes away for good once there is a key or a model. */
@Composable
fun FirstRunCard(canRunModels: Boolean, onAddKey: () -> Unit, onGetModel: () -> Unit) {
    Card(Modifier.testTag("first_run")) {
        Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S4), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
            Text("One place for AI on this phone", style = MaterialTheme.typography.titleMedium)
            Text("Other apps ask asom, and asom answers with your own cloud key or a model stored here.")
            if (canRunModels) {
                Button(onClick = onGetModel, modifier = Modifier.fillMaxWidth().testTag("first_run_model")) { Text("Download a model") }
                OutlinedButton(onClick = onAddKey, modifier = Modifier.fillMaxWidth().testTag("first_run_key")) { Text("Add a cloud key") }
            } else {
                Button(onClick = onAddKey, modifier = Modifier.fillMaxWidth().testTag("first_run_key")) { Text("Add a cloud key") }
            }
            Text("Then come back and press Start.", color = AsomTokens.OnSurfaceDim, style = MaterialTheme.typography.bodySmall)
        }
    }
}
