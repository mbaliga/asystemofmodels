package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.storage.DownloadStatus
import xyz.mdhv.asom.storage.ModelDownloadEntity
import xyz.mdhv.asom.ui.theme.AsomTokens

/** Models tab (brief §10): download, progress, pin, evict, storage stats. */
@Composable
fun ModelsScreen() {
    val manager = ServiceLocator.modelDownloadManager
    val states by remember { manager.observeAll() }.collectAsState(initial = emptyList())
    val byId = states.associateBy { it.modelId }

    Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S4), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
        // Walks every model directory — never on the composition thread.
        var totalBytes by remember { mutableLongStateOf(0L) }
        LaunchedEffect(states) {
            totalBytes = withContext(Dispatchers.IO) { manager.totalBytesOnDisk() }
        }
        Text("Total storage: ${formatBytes(totalBytes)}", color = AsomTokens.OnSurfaceDim)

        LazyColumn(verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
            val downloadableModels = ServiceLocator.catalogue.models.filter { it.files.isNotEmpty() }
            items(downloadableModels, key = { it.id }) { model ->
                ModelCard(model, byId[model.id], manager)
            }
        }
    }
}

@Composable
private fun ModelCard(model: ModelEntry, state: ModelDownloadEntity?, manager: xyz.mdhv.asom.storage.ModelDownloadManager) {
    val status = state?.status?.let { runCatching { DownloadStatus.valueOf(it) }.getOrNull() }
        ?: DownloadStatus.NOT_DOWNLOADED
    val pinned = state?.pinned == true

    Card {
        Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S3), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(model.id, style = MaterialTheme.typography.titleMedium)
                // §1.6: shape + label + hue, never color alone.
                val (glyph, label, color) = when (status) {
                    DownloadStatus.DOWNLOADED -> Triple(AsomTokens.StateGlyph.ACTIVE, "downloaded", AsomTokens.Cyan)
                    DownloadStatus.DOWNLOADING -> Triple(AsomTokens.StateGlyph.PENDING, "downloading", AsomTokens.Violet)
                    DownloadStatus.VERIFYING -> Triple(AsomTokens.StateGlyph.VERIFYING, "verifying", AsomTokens.Violet)
                    DownloadStatus.FAILED -> Triple(AsomTokens.StateGlyph.FAILED, "failed", AsomTokens.Violet)
                    DownloadStatus.NOT_DOWNLOADED -> Triple(AsomTokens.StateGlyph.INACTIVE, "not downloaded", AsomTokens.OnSurfaceDim)
                }
                Text("$glyph $label", color = color)
            }
            val file = model.files.first()
            Text("${model.family} · ${file.quant ?: "?"} · ${formatBytes(file.bytes)}", style = MaterialTheme.typography.bodySmall)

            if (status == DownloadStatus.DOWNLOADING && state != null && state.bytesTotal > 0) {
                Text(
                    "${formatBytes(state.bytesDownloaded)} / ${formatBytes(state.bytesTotal)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AsomTokens.OnSurfaceDim,
                )
            }
            if (status == DownloadStatus.FAILED && state?.error != null) {
                Text("error: ${state.error}", color = AsomTokens.Violet, style = MaterialTheme.typography.bodySmall)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                when (status) {
                    DownloadStatus.NOT_DOWNLOADED, DownloadStatus.FAILED -> Button(onClick = { manager.download(model.id) }) {
                        Text("Download")
                    }
                    DownloadStatus.DOWNLOADING, DownloadStatus.VERIFYING -> OutlinedButton(onClick = { manager.cancel(model.id) }) {
                        Text("Cancel")
                    }
                    DownloadStatus.DOWNLOADED -> {
                        // Room refuses main-thread access, and evict deletes a
                        // multi-GB directory — both belong off the click thread.
                        OutlinedButton(onClick = {
                            ServiceLocator.scope.launch { manager.pin(model.id, !pinned) }
                        }) {
                            Text(if (pinned) "Unpin" else "Pin")
                        }
                        OutlinedButton(onClick = {
                            ServiceLocator.scope.launch { manager.evict(model.id) }
                        }, enabled = !pinned) {
                            Text("Evict")
                        }
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
    return "%.1f %s".format(bytes / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
}
