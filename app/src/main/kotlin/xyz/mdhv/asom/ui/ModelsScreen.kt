package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.catalogue.OneClickCatalogue
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.device.AndroidDevice
import xyz.mdhv.asom.inference.conformance.CheckResult
import xyz.mdhv.asom.inference.conformance.ConformanceOptions
import xyz.mdhv.asom.inference.conformance.EngineConformance
import xyz.mdhv.asom.models.ModelPresentation
import xyz.mdhv.asom.storage.DownloadStatus
import xyz.mdhv.asom.storage.ModelDownloadEntity
import xyz.mdhv.asom.storage.ModelDownloadManager
import xyz.mdhv.asom.ui.theme.AsomTokens
import xyz.mdhv.asom.ui.theme.ProvenanceBadge
import xyz.mdhv.asom.ui.theme.ProvenanceKind

/**
 * Models tab (S2 one-click): the one-click catalogue filtered by fit on THIS device, a consent sheet before any byte moves,
 * a resumable verified download, Load and verify (engine conformance) and Try. CI-only test models are listed only when
 * the debug build is run by an instrumented test with `asom.ci.allowCiOnly=true`.
 */
@Composable
fun ModelsScreen() {
    val manager = ServiceLocator.modelDownloadManager
    val states by remember { manager.observeAll() }.collectAsState(initial = emptyList())
    val byId = states.associateBy { it.modelId }
    val ciOnly = ServiceLocator.allowCiOnlyModels
    val items = remember(states.size, ciOnly) {
        OneClickCatalogue.list(ServiceLocator.catalogue, ServiceLocator.deviceProfile(), includeCiOnly = ciOnly)
    }
    var consentFor by remember { mutableStateOf<OneClickItem?>(null) }

    Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S4), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
        // Walks every model directory, never on the composition thread.
        var totalBytes by remember { mutableLongStateOf(0L) }
        LaunchedEffect(states) {
            totalBytes = withContext(Dispatchers.IO) { manager.totalBytesOnDisk() }
        }
        Text("Total storage: ${ModelPresentation.formatBytes(totalBytes)}", color = AsomTokens.OnSurfaceDim)
        Text(
            ServiceLocator.engineSelection.status,
            Modifier.testTag("engine_status"),
            color = AsomTokens.OnSurfaceDim,
            style = MaterialTheme.typography.bodySmall,
        )

        LazyColumn(Modifier.testTag("models_list"), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
            items(items, key = { it.entry.id }) { item ->
                ModelCard(item, byId[item.entry.id], manager) { consentFor = item }
            }
        }
    }

    consentFor?.let { item ->
        ConsentSheet(item, onDismiss = { consentFor = null }) { wifiOnly ->
            consentFor = null
            // download() writes the queue row through Room, which refuses the main thread (emulator crash 2026-12-09)
            ServiceLocator.scope.launch { manager.download(item.entry.id, wifiOnly) }
        }
    }
}

/** The consent sheet: exactly what will be fetched, from where, how it is checked, before anything moves. */
@Composable
private fun ConsentSheet(item: OneClickItem, onDismiss: () -> Unit, onConfirm: (wifiOnly: Boolean) -> Unit) {
    var wifiOnly by remember { mutableStateOf(true) }
    val c = remember(item, wifiOnly) { ModelPresentation.consent(item, ServiceLocator.deviceProfile(), wifiOnly) }
    AlertDialog(
        modifier = Modifier.testTag("consent_${c.modelId}"),
        onDismissRequest = onDismiss,
        title = { Text("Download ${c.modelId}") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                Text("Size: ${c.bytes}", Modifier.testTag("consent_bytes"))
                Text("Licence: ${c.licence}", Modifier.testTag("consent_licence"))
                Text("Publisher: ${c.publisher}", Modifier.testTag("consent_publisher"))
                Text("Fetched from: ${c.hosts}", Modifier.testTag("consent_hosts"))
                Text("Checksum: ${c.checksum}", Modifier.testTag("consent_checksum"))
                Text("Free storage: ${c.freeStorage} (needs ${c.needStorage} plus a margin)", Modifier.testTag("consent_storage"))
                Text("RAM: needs ${c.ramNeed} of ${c.ramTotal}", Modifier.testTag("consent_ram"))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Wi-Fi only")
                    Switch(checked = wifiOnly, onCheckedChange = { wifiOnly = it }, modifier = Modifier.testTag("consent_wifi"))
                }
                Text(
                    "Every connection, including each redirect, is written to the ledger before any data is read.",
                    color = AsomTokens.OnSurfaceDim,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(wifiOnly) }, enabled = c.canDownload, modifier = Modifier.testTag("consent_download")) {
                Text("Download")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("consent_cancel")) { Text("Cancel") } },
    )
}

@Composable
private fun ModelCard(item: OneClickItem, state: ModelDownloadEntity?, manager: ModelDownloadManager, onAskConsent: () -> Unit) {
    val model = item.entry
    val file = model.files.first()
    val status = state?.status?.let { runCatching { DownloadStatus.valueOf(it) }.getOrNull() } ?: DownloadStatus.NOT_DOWNLOADED
    val installed = status == DownloadStatus.VERIFIED || status == DownloadStatus.DOWNLOADED
    val pinned = state?.pinned == true
    val runs = ServiceLocator.verifyRuns
    val verify = runs.results.collectAsState().value[model.id]
    val verifying = model.id in runs.running.collectAsState().value
    val verifyError = runs.errors.collectAsState().value[model.id]
    var tryOpen by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Card(Modifier.testTag("model_${model.id}")) {
        Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S3), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(model.id, style = MaterialTheme.typography.titleMedium)
                // Shape + label + hue, never color alone.
                val (glyph, label, color) = when (status) {
                    DownloadStatus.VERIFIED, DownloadStatus.DOWNLOADED -> Triple(AsomTokens.StateGlyph.ACTIVE, "verified", AsomTokens.Cyan)
                    DownloadStatus.QUEUED -> Triple(AsomTokens.StateGlyph.PENDING, "queued", AsomTokens.Violet)
                    DownloadStatus.DOWNLOADING -> Triple(AsomTokens.StateGlyph.PENDING, "downloading", AsomTokens.Violet)
                    DownloadStatus.VERIFYING -> Triple(AsomTokens.StateGlyph.VERIFYING, "verifying", AsomTokens.Violet)
                    DownloadStatus.FAILED -> Triple(AsomTokens.StateGlyph.FAILED, "failed", AsomTokens.Violet)
                    DownloadStatus.CANCELLED -> Triple(AsomTokens.StateGlyph.INACTIVE, "cancelled", AsomTokens.OnSurfaceDim)
                    DownloadStatus.NOT_DOWNLOADED -> Triple(AsomTokens.StateGlyph.INACTIVE, "not downloaded", AsomTokens.OnSurfaceDim)
                }
                Text("$glyph $label", Modifier.testTag("status_${model.id}"), color = color)
            }
            if (item.isStarter) Text("starter model for this device", Modifier.testTag("starter_${model.id}"), color = AsomTokens.Cyan)
            Text(
                "${model.family} · ${file.quant ?: "?"} · ${ModelPresentation.formatBytes(file.bytes)} · ${model.licence ?: "no licence recorded"}",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                "publisher: ${ModelPresentation.publisherLabel(model.publisher)} · checksum: ${ModelPresentation.checksumSource(file.shaSource)}",
                style = MaterialTheme.typography.bodySmall,
                color = AsomTokens.OnSurfaceDim,
            )
            Text(ModelPresentation.fitLine(item), Modifier.testTag("fit_${model.id}"), style = MaterialTheme.typography.bodySmall)
            if (installed) ProvenanceBadge(ProvenanceKind.LOCAL)

            val active = status == DownloadStatus.DOWNLOADING || status == DownloadStatus.QUEUED || status == DownloadStatus.VERIFYING
            if (active && state != null && state.bytesTotal > 0) {
                LinearProgressIndicator(
                    progress = { (state.bytesDownloaded.toFloat() / state.bytesTotal).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().testTag("progress_${model.id}"),
                )
                Text(
                    "${ModelPresentation.formatBytes(state.bytesDownloaded)} / ${ModelPresentation.formatBytes(state.bytesTotal)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = AsomTokens.OnSurfaceDim,
                )
            }
            if (status == DownloadStatus.FAILED && state?.error != null) {
                Text("error: ${state.error}", color = AsomTokens.Violet, style = MaterialTheme.typography.bodySmall)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                when {
                    active -> OutlinedButton(onClick = { ServiceLocator.scope.launch { manager.cancel(model.id) } }, modifier = Modifier.testTag("cancel_${model.id}")) { Text("Cancel") }
                    installed -> {
                        Button(
                            onClick = { runs.start(model.id) { runVerify(model.id, model.ciOnly) } },
                            enabled = !verifying,
                            modifier = Modifier.testTag("verify_${model.id}"),
                        ) { Text(if (verifying) "Verifying…" else "Load & verify") }
                        OutlinedButton(onClick = { tryOpen = true }, modifier = Modifier.testTag("try_${model.id}")) { Text("Try") }
                        // Room refuses main-thread access, and evict deletes a multi-GB directory.
                        OutlinedButton(onClick = { ServiceLocator.scope.launch { manager.pin(model.id, !pinned) } }) {
                            Text(if (pinned) "Unpin" else "Pin")
                        }
                        OutlinedButton(
                            onClick = { ServiceLocator.scope.launch { manager.evict(model.id) } },
                            enabled = !pinned,
                            modifier = Modifier.testTag("evict_${model.id}"),
                        ) { Text("Evict") }
                    }
                    else -> Button(
                        onClick = onAskConsent,
                        enabled = item.fit.ok,
                        modifier = Modifier.testTag("download_${model.id}"),
                    ) {
                        // A kept .part file resumes with a Range request.
                        Text(if (status == DownloadStatus.FAILED || status == DownloadStatus.CANCELLED) "Resume" else "Download")
                    }
                }
            }

            verify?.let { results -> VerifyResult(model.id, results, !model.ciOnly) }
            verifyError?.let { Text("${AsomTokens.StateGlyph.FAILED} could not verify: $it", color = AsomTokens.Violet, modifier = Modifier.testTag("verify_error_${model.id}")) }
            if (tryOpen) TryPanel(model.id) { tryOpen = false }
        }
    }
}

@Composable
private fun VerifyResult(modelId: String, results: List<CheckResult>, instruct: Boolean) {
    val info = ServiceLocator.engineSelection.engine.describe()
    val shown = ModelPresentation.verifyChecks(results, instruct)
    val passed = ModelPresentation.verifyPassed(results, instruct)
    Column(Modifier.testTag("verify_result_$modelId"), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S1)) {
        Text(
            if (passed) "${AsomTokens.StateGlyph.ACTIVE} verified on this device" else "${AsomTokens.StateGlyph.FAILED} verification failed",
            color = if (passed) AsomTokens.Cyan else AsomTokens.Violet,
        )
        Text(
            "engine ${info.name} ${info.engineCommit.take(12)} · backend ${info.backend} · " +
                ModelPresentation.evidenceLabel(AndroidDevice.isEmulator()),
            style = MaterialTheme.typography.bodySmall,
        )
        shown.forEach { Text(ModelPresentation.checkLabel(it), style = MaterialTheme.typography.bodySmall) }
    }
}

/** Load and verify = the shared engine conformance (C1 installed, C2 reply, C3 determinism, C7 speed, C6 for an instruct model). */
private suspend fun runVerify(modelId: String, ciOnly: Boolean): List<CheckResult> =
    EngineConformance.run(
        ServiceLocator.engineSelection.engine,
        modelId,
        ConformanceOptions(instruct = !ciOnly),
    )
