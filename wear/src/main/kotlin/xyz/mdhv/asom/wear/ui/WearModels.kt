package xyz.mdhv.asom.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.storage.DownloadStatus
import xyz.mdhv.asom.storage.ModelDownloadEntity
import xyz.mdhv.asom.wear.models.WearHost
import xyz.mdhv.asom.wear.models.WearPresentation
import xyz.mdhv.asom.wear.ui.theme.ProvenanceBadge
import xyz.mdhv.asom.wear.ui.theme.ProvenanceKind
import xyz.mdhv.asom.wear.ui.theme.WearTokens

private fun statusOf(state: ModelDownloadEntity?): DownloadStatus =
    state?.status?.let { runCatching { DownloadStatus.valueOf(it) }.getOrNull() } ?: DownloadStatus.NOT_DOWNLOADED

private fun isInstalled(s: DownloadStatus) = s == DownloadStatus.VERIFIED || s == DownloadStatus.DOWNLOADED
private fun isActive(s: DownloadStatus) = s == DownloadStatus.DOWNLOADING || s == DownloadStatus.QUEUED || s == DownloadStatus.VERIFYING

/** The one-click list for this watch: starter marked, fit shown, installed models carry the LOCAL badge. */
fun ScalingLazyListScope.modelsItems(host: WearHost, onOpen: (String) -> Unit) {
    item {
        val items = remember { host.items() }
        val states by remember { host.states() }.collectAsState(initial = emptyList())
        val byId = states.associateBy { it.modelId }
        androidx.compose.foundation.layout.Column {
            items.forEach { item ->
                val status = statusOf(byId[item.entry.id])
                Chip(
                    onClick = { onOpen(item.entry.id) },
                    label = { Text(item.entry.id) },
                    secondaryLabel = {
                        Text(
                            (if (item.isStarter) "starter · " else "") +
                                WearPresentation.formatBytes(item.entry.files.first().bytes) + " · " +
                                (if (isInstalled(status)) "installed" else WearPresentation.fitLine(item)),
                        )
                    },
                    modifier = Modifier.fillMaxWidth().testTag("model_${item.entry.id}"),
                )
            }
            if (items.isEmpty()) Text("No model fits this watch.", Modifier.testTag("models_empty"), textAlign = TextAlign.Center)
        }
    }
}

/** Consent (before any byte moves), progress, cancel, resume, evict and the way to Try. */
fun ScalingLazyListScope.modelDetailItems(host: WearHost, modelId: String, onTry: () -> Unit) {
    item {
        val item = remember(modelId) { host.items().firstOrNull { it.entry.id == modelId } }
        val states by remember { host.states() }.collectAsState(initial = emptyList())
        if (item == null) {
            Text("Unknown model", textAlign = TextAlign.Center)
            return@item
        }
        ModelDetail(host, item, states.firstOrNull { it.modelId == modelId }, onTry)
    }
}

@Composable
private fun ModelDetail(host: WearHost, item: OneClickItem, state: ModelDownloadEntity?, onTry: () -> Unit) {
    val model = item.entry
    val file = model.files.first()
    val status = statusOf(state)
    var wifiOnly by remember { mutableStateOf(true) }
    androidx.compose.foundation.layout.Column(
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(WearTokens.Space.S2),
    ) {
        Text(model.id, style = MaterialTheme.typography.title3, textAlign = TextAlign.Center)
        Text(
            when {
                isInstalled(status) -> "${WearTokens.StateGlyph.ACTIVE} verified"
                status == DownloadStatus.FAILED -> "${WearTokens.StateGlyph.FAILED} failed: ${state?.error.orEmpty()}"
                isActive(status) -> "${WearTokens.StateGlyph.PENDING} downloading"
                else -> "${WearTokens.StateGlyph.INACTIVE} not downloaded"
            },
            Modifier.testTag("detail_status"),
        )
        if (isInstalled(status)) ProvenanceBadge(ProvenanceKind.LOCAL)

        if (isActive(status) && state != null && state.bytesTotal > 0) {
            Text(
                "${WearPresentation.formatBytes(state.bytesDownloaded)} / ${WearPresentation.formatBytes(state.bytesTotal)}",
                Modifier.testTag("detail_progress"),
            )
            Chip(onClick = { host.cancel(model.id) }, label = { Text("Cancel") }, modifier = Modifier.fillMaxWidth().testTag("cancel"))
        } else if (isInstalled(status)) {
            Chip(onClick = onTry, label = { Text("Try") }, modifier = Modifier.fillMaxWidth().testTag("try_open"))
            Chip(onClick = { host.evict(model.id) }, label = { Text("Evict") }, modifier = Modifier.fillMaxWidth().testTag("evict"))
        } else {
            // Consent: everything that will happen, before the button.
            val p = host.profile
            Text("Size: ${WearPresentation.formatBytes(file.bytes)}", Modifier.testTag("consent_bytes"))
            Text("Licence: ${model.licence ?: "no licence recorded (CI-only test model)"}", Modifier.testTag("consent_licence"))
            Text("Publisher: ${WearPresentation.publisherLabel(model.publisher)}", Modifier.testTag("consent_publisher"))
            Text("From: ${WearPresentation.HOSTS_LINE}", Modifier.testTag("consent_hosts"))
            Text("Checksum: ${WearPresentation.checksumSource(file.shaSource)}", Modifier.testTag("consent_checksum"))
            Text(
                "Storage: ${WearPresentation.formatBytes(p.freeStorageBytes)} free · RAM: needs " +
                    "${item.fit.needBytes?.let(WearPresentation::formatBytes) ?: "?"} of ${WearPresentation.formatBytes(p.totalRamBytes)}",
                Modifier.testTag("consent_fit"),
            )
            Text(WearPresentation.fitLine(item), Modifier.testTag("consent_fit_line"))
            Chip(
                onClick = { wifiOnly = !wifiOnly },
                label = { Text("Wi-Fi only: ${if (wifiOnly) "on" else "off"}") },
                modifier = Modifier.fillMaxWidth().testTag("consent_wifi"),
            )
            Text(
                "Every connection is written to the ledger before any data is read.",
                color = WearTokens.OnSurfaceDim,
                style = MaterialTheme.typography.caption2,
            )
            Chip(
                onClick = { host.download(model.id, wifiOnly) },
                enabled = item.fit.ok,
                label = { Text(if (status == DownloadStatus.FAILED || status == DownloadStatus.CANCELLED) "Resume download" else "Download") },
                modifier = Modifier.fillMaxWidth().testTag("consent_download"),
            )
        }
    }
}

/** In-process Try: the engine of THIS process answers; no server, no port, nothing leaves the watch. */
fun ScalingLazyListScope.tryItems(host: WearHost, modelId: String) {
    item {
        var text by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        androidx.compose.foundation.layout.Column(
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(WearTokens.Space.S2),
        ) {
            Text("Try $modelId (in process)", Modifier.testTag("try_title"), textAlign = TextAlign.Center)
            Chip(
                enabled = !busy && host.engine.hasLocalEngine,
                onClick = {
                    busy = true; text = ""; error = null
                    scope.launch {
                        try {
                            withContext(Dispatchers.Default) {
                                host.engine.streamChatCompletion(WearPresentation.tryRequest(modelId, "Say hello in five words."))
                                    .collect { chunk -> text += WearPresentation.chunkText(chunk) }
                            }
                        } catch (e: Exception) {
                            error = e.message ?: e.javaClass.simpleName
                        } finally {
                            busy = false
                        }
                    }
                },
                label = { Text(if (busy) "Generating" else "Send") },
                modifier = Modifier.fillMaxWidth().testTag("try_send"),
            )
            // S3: the same request through the mesh pipeline (SELF first, then the paired devices the owner allowed; never a cloud: the watch holds no key).
            host.mesh?.let { mesh ->
                val mui by mesh.ui.collectAsState()
                var viaResult by remember { mutableStateOf<xyz.mdhv.asom.wear.mesh.WearTryResult?>(null) }
                if (mui.on) {
                    Chip(
                        enabled = !busy,
                        onClick = {
                            busy = true; viaResult = null
                            scope.launch { try { viaResult = mesh.tryVia(modelId, "Say hello in five words.") } finally { busy = false } }
                        },
                        label = { Text("Send via my devices") },
                        modifier = Modifier.fillMaxWidth().testTag("try_send_devices"),
                    )
                    viaResult?.let { r ->
                        Text(r.text, Modifier.testTag("try_mesh_text"))
                        WearEcho(r)
                    }
                }
            }
            if (!host.engine.hasLocalEngine) Text(host.engineStatus, Modifier.testTag("try_no_engine"))
            Text(text, Modifier.testTag("try_text"))
            error?.let { Text("${WearTokens.StateGlyph.FAILED} $it", Modifier.testTag("try_error")) }
            if (text.isNotEmpty()) ProvenanceBadge(ProvenanceKind.LOCAL)
        }
    }
}
