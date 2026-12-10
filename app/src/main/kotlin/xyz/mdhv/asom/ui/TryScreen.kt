package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.models.ChatEcho
import xyz.mdhv.asom.models.LocalChatClient
import xyz.mdhv.asom.service.AsomService
import xyz.mdhv.asom.ui.theme.AsomTokens
import xyz.mdhv.asom.ui.theme.ProvenanceBadge
import xyz.mdhv.asom.ui.theme.ProvenanceKind

/** Try destination: pick an installed local model and ask it something through the daemon. */
@Composable
fun TryScreen() {
    val installed = remember { ServiceLocator.engineSelection.engine.installedModels().map { it.id } }
    var chosen by remember { mutableStateOf(installed.firstOrNull()) }
    Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S4), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
        if (installed.isEmpty()) {
            Text(
                "No local model is installed. Download one on the Models tab first.",
                Modifier.testTag("try_empty"),
                color = AsomTokens.OnSurfaceDim,
            )
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                installed.forEach { id ->
                    OutlinedButton(onClick = { chosen = id }, modifier = Modifier.testTag("try_pick_$id")) {
                        Text(if (id == chosen) "${AsomTokens.StateGlyph.ACTIVE} $id" else id)
                    }
                }
            }
            chosen?.let { TryPanel(it, onClose = null) }
        }
    }
}

/**
 * Sends one streamed request to the daemon on 127.0.0.1:11435 with the app's own token and `local-only` policy, and shows
 * the text with the echo headers (X-Asom-Egress, X-Asom-Served-By) and the LOCAL badge.
 */
@Composable
fun TryPanel(modelId: String, onClose: (() -> Unit)?) {
    val context = LocalContext.current
    val running by AsomService.running.collectAsState()
    var prompt by remember { mutableStateOf("Say hello in five words.") }
    var text by remember { mutableStateOf("") }
    var echo by remember { mutableStateOf<ChatEcho?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxWidth().testTag("try_panel_$modelId"), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
        Text("Try $modelId (local-only, via 127.0.0.1)", style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(value = prompt, onValueChange = { prompt = it }, modifier = Modifier.fillMaxWidth().testTag("try_prompt"))
        Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            if (!running) {
                OutlinedButton(onClick = { AsomService.start(context) }, modifier = Modifier.testTag("try_start_daemon")) { Text("Start daemon") }
            }
            Button(
                enabled = running && !busy,
                modifier = Modifier.testTag("try_send"),
                onClick = {
                    busy = true; text = ""; echo = null; error = null
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                LocalChatClient.streamLocalOnly(ServiceLocator.devToken, modelId, prompt) { delta -> text += delta }
                            }
                            echo = result
                        } catch (e: Exception) {
                            error = e.message ?: e.javaClass.simpleName
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(if (busy) "Generating…" else "Send") }
            // S3: the same request under `auto`, so the router may place it on a paired device or the cloud (needs "devices" on for this app in Devices).
            OutlinedButton(
                enabled = running && !busy,
                modifier = Modifier.testTag("try_send_devices"),
                onClick = {
                    busy = true; text = ""; echo = null; error = null
                    scope.launch {
                        try {
                            echo = withContext(Dispatchers.IO) { LocalChatClient.completeOnce(ServiceLocator.devToken, modelId, prompt, "auto") }
                        } catch (e: Exception) {
                            error = e.message ?: e.javaClass.simpleName
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text("Send via my devices") }
            onClose?.let { OutlinedButton(onClick = it) { Text("Close") } }
        }
        if (!running) Text("The daemon is stopped; start it to answer on 127.0.0.1:11435.", color = AsomTokens.OnSurfaceDim, style = MaterialTheme.typography.bodySmall)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(text, Modifier.testTag("try_text"))
        }
        error?.let { Text("${AsomTokens.StateGlyph.FAILED} $it", Modifier.testTag("try_error"), color = AsomTokens.Violet) }
        echo?.let { e ->
            Text("HTTP ${e.status}", Modifier.testTag("try_status"), style = MaterialTheme.typography.bodySmall)
            Text("X-Asom-Egress: ${e.egress ?: "absent"}", Modifier.testTag("try_egress"), style = MaterialTheme.typography.bodySmall)
            Text("X-Asom-Served-By: ${e.servedBy ?: "absent"}", Modifier.testTag("try_served_by"), style = MaterialTheme.typography.bodySmall)
            e.failover?.let { Text("X-Asom-Failover: $it", Modifier.testTag("try_failover"), style = MaterialTheme.typography.bodySmall) }
            when (e.egress) {
                "local" -> ProvenanceBadge(ProvenanceKind.LOCAL)
                "peer" -> ProvenanceBadge(ProvenanceKind.PEER)
                "cloud" -> ProvenanceBadge(ProvenanceKind.CLOUD)
            }
        }
    }
}
