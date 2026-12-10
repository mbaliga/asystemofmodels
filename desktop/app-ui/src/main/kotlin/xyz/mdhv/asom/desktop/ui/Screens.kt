package xyz.mdhv.asom.desktop.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.desktop.HostFinder
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.NodeVersion
import xyz.mdhv.asom.desktop.models.JsonlLedgerReader

/** Facts available in-process. Reading them starts nothing: no server, no socket, no network connection. */
data class StatusFacts(
    val os: String,
    val arch: String,
    val jvm: String,
    val hostModule: String,
    val nodeVersion: String,
) {
    companion object {
        fun read(): StatusFacts {
            val host = when (val l = HostFinder.find()) {
                is HostLookup.Found -> "found (${l.platform.id})"
                HostLookup.None -> "none on the classpath"
                is HostLookup.Ambiguous -> "ambiguous (${l.ids.joinToString()})"
            }
            return StatusFacts(
                os = "${System.getProperty("os.name")} ${System.getProperty("os.version")}",
                arch = System.getProperty("os.arch") ?: "unknown",
                jvm = "${System.getProperty("java.vendor")} ${System.getProperty("java.version")}",
                hostModule = host,
                nodeVersion = NodeVersion.STRING,
            )
        }
    }
}

@Composable
internal fun ScreenFrame(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(HyleSeam.space6).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(HyleSeam.space4),
    ) {
        Text(title, style = HyleSeam.title, modifier = Modifier.testTag("title"))
        content()
    }
}

@Composable
internal fun Fact(name: String, value: String, tag: String? = null) {
    Column {
        Text(name, style = HyleSeam.label)
        Text(value, style = HyleSeam.body, modifier = if (tag != null) Modifier.testTag(tag) else Modifier)
    }
}

internal fun fmtBytes(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GiB".format(b / (1024.0 * 1024.0 * 1024.0))
    b >= 1L shl 20 -> "%.1f MiB".format(b / (1024.0 * 1024.0))
    else -> "$b B"
}

private fun fmtTs(ts: Long): String = java.time.Instant.ofEpochMilli(ts).toString()

// ---------------------------------------------------------------------------------------------------------------- Status

@Composable
fun StatusScreen(services: AppServices, facts: StatusFacts = StatusFacts.read()) = ScreenFrame("Status") {
    Fact("Operating system", facts.os)
    Fact("Architecture", facts.arch)
    Fact("JVM", facts.jvm)
    Fact("Host module", facts.hostModule)
    Fact("Node core", facts.nodeVersion)
    val p = services.profile
    Fact("Device class", "${p.deviceClass} (${p.os}, ${p.arch})", "device-class")
    Fact("Memory", "${fmtBytes(p.totalRamBytes)} total; free storage ${fmtBytes(p.freeStorageBytes)}")
    Fact("Data directory", services.dirs.root.toString())
    val mesh = services.meshModel
    Fact("Mesh", mesh.snap?.let { "${it.role}${it.nodeTag?.let { t -> " (node $t)" }.orEmpty()}" } ?: (mesh.unavailable ?: "not opened yet: open Devices"), "mesh-role-status")
    val w = services.wiring
    if (w.engine.hasLocalEngine) {
        val info = w.info
        Text("Engine: ${info.name} ${info.engineCommit} ${info.backend}", style = HyleSeam.heading, modifier = Modifier.testTag("engine-line"))
        Fact("Engine", "present; runs in this process; no socket is opened")
    } else {
        Text(ModelsController.NO_ENGINE, style = HyleSeam.heading, modifier = Modifier.testTag("no-engine"))
        w.unavailableReason?.let { Fact("Why", it) }
    }
}

// ---------------------------------------------------------------------------------------------------------------- Models

private fun stateLabel(s: ModelState?): String = when (s) {
    null, ModelState.NotInstalled -> "Not installed"
    is ModelState.Partial -> "Partial download: ${fmtBytes(s.bytes)} kept (can resume)"
    is ModelState.Downloading -> "Downloading: ${fmtBytes(s.downloaded)} of ${fmtBytes(s.total)}"
    is ModelState.Verified -> "VERIFIED: sha256 matches, ${fmtBytes(s.bytes)} on disk"
    is ModelState.Failed -> "Failed: ${s.message}"
}

@Composable
fun ModelsScreen(services: AppServices) = ScreenFrame("Models") {
    val c = services.models
    var showUnfit by remember { mutableStateOf(false) }
    Text(
        "Models are filtered by what fits this ${services.profile.deviceClass}: ${fmtBytes(services.profile.totalRamBytes)} RAM, " +
            "${fmtBytes(services.profile.freeStorageBytes)} free storage. Nothing is downloaded until you accept the consent panel.",
        style = HyleSeam.body,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = showUnfit, onCheckedChange = { showUnfit = it }, modifier = Modifier.testTag("show-unfit"))
        Text("Also show models that do not fit this device", style = HyleSeam.body)
    }
    c.consentFor?.let { id -> c.item(id)?.let { ConsentPanel(services, it) } }
    val shown = c.items.filter { showUnfit || it.fit.ok }
    if (shown.isEmpty()) Text("No model in the catalogue fits this device.", style = HyleSeam.body, modifier = Modifier.testTag("no-models"))
    shown.forEach { ModelRow(services, it) }
}

@Composable
internal fun ConsentPanel(services: AppServices, item: OneClickItem) {
    val c = services.models.consent(item)
    Column(
        Modifier.fillMaxWidth().testTag("consent-panel").border(HyleSeam.borderThin, HyleSeam.hairlineStrong).padding(HyleSeam.space4),
        verticalArrangement = Arrangement.spacedBy(HyleSeam.space2),
    ) {
        Text("Consent: download ${c.modelId}", style = HyleSeam.heading, modifier = Modifier.testTag("consent-title"))
        Fact("Size", "${c.bytes} bytes (${fmtBytes(c.bytes)})")
        Fact("Licence", c.licence)
        Fact("Publisher", c.publisher)
        Fact("Pinned revision", c.revision)
        Fact("Checksum (sha256)", c.sha256)
        Fact("Checksum source", c.checksumSource)
        Text("Hosts this download will contact", style = HyleSeam.label)
        c.hosts.forEach { Text(it, style = HyleSeam.body) }
        Fact("Free storage", "${fmtBytes(c.freeStorageBytes)} free; needs ${fmtBytes(c.storageNeededBytes)} (file plus margin)")
        Fact(
            "Fit",
            (if (c.fitOk) "Fits this device. " else "Does not fit: ${c.fitReasons.joinToString("; ")}. ") +
                "RAM need ${c.needRamBytes?.let { fmtBytes(it) } ?: "unknown"} at 2048 tokens of context, limit ${fmtBytes(c.ramLimitBytes)}.",
        )
        Text(
            "Every request and redirect is written to the ledger before any byte is read. The file is kept only if its sha256 matches. " +
                "Nothing else is sent: no account, no identifier.",
            style = HyleSeam.body,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3)) {
            Button(onClick = { services.models.accept() }, enabled = c.fitOk, modifier = Modifier.testTag("consent-accept")) { Text("Accept and download") }
            OutlinedButton(onClick = { services.models.decline() }, modifier = Modifier.testTag("consent-decline")) { Text("Decline") }
        }
    }
}

@Composable
private fun ModelRow(services: AppServices, item: OneClickItem) {
    val c = services.models
    val id = item.entry.id
    val state = c.states[id]
    val file = item.entry.files.first()
    Column(
        Modifier.fillMaxWidth().testTag("model-$id").border(HyleSeam.borderThin, HyleSeam.hairline).padding(HyleSeam.space3),
        verticalArrangement = Arrangement.spacedBy(HyleSeam.space1),
    ) {
        Text(id + (if (item.isStarter) "  [Starter]" else "") + (if (item.entry.ciOnly) "  [CI only]" else ""), style = HyleSeam.heading)
        Text(
            "${fmtBytes(file.bytes)}, ${item.entry.licence ?: "no licence listed"}, publisher: ${item.entry.publisher ?: "unknown"}, ${file.quant ?: "unquantised"}",
            style = HyleSeam.body,
        )
        Text(
            if (item.fit.ok) "Fits this device" else "Does not fit: ${item.fit.reasons.joinToString("; ")}",
            style = HyleSeam.label, modifier = Modifier.testTag("fit-$id"),
        )
        Text(stateLabel(state), style = HyleSeam.body, modifier = Modifier.testTag("state-$id"))
        if (state is ModelState.Downloading) {
            LinearProgressIndicator(progress = { if (state.total > 0) state.downloaded.toFloat() / state.total else 0f }, modifier = Modifier.fillMaxWidth())
        }
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3)) {
            when (state) {
                null, ModelState.NotInstalled, is ModelState.Failed -> {
                    val resumable = state is ModelState.Failed && state.resumable
                    if (item.fit.ok) {
                        if (resumable) Button(onClick = { c.startDownload(id) }, modifier = Modifier.testTag("resume-$id")) { Text("Resume") }
                        else Button(onClick = { c.requestConsent(id) }, modifier = Modifier.testTag("download-$id")) { Text("Download") }
                    }
                    if (state is ModelState.Failed) OutlinedButton(onClick = { c.evict(id) }, modifier = Modifier.testTag("evict-$id")) { Text("Remove files") }
                }
                is ModelState.Partial -> {
                    Button(onClick = { c.startDownload(id) }, modifier = Modifier.testTag("resume-$id")) { Text("Resume") }
                    OutlinedButton(onClick = { c.evict(id) }, modifier = Modifier.testTag("evict-$id")) { Text("Remove partial file") }
                }
                is ModelState.Downloading -> OutlinedButton(onClick = { c.cancel(id) }, modifier = Modifier.testTag("cancel-$id")) { Text("Cancel") }
                is ModelState.Verified -> {
                    Button(
                        onClick = { c.loadAndVerify(id) }, enabled = c.verifying[id] != true && services.wiring.engine.hasLocalEngine,
                        modifier = Modifier.testTag("verify-$id"),
                    ) { Text(if (c.verifying[id] == true) "Verifying..." else "Load & verify") }
                    OutlinedButton(onClick = { c.evict(id) }, modifier = Modifier.testTag("evict-$id")) { Text("Evict (delete)") }
                }
            }
        }
        if (state is ModelState.Verified && !services.wiring.engine.hasLocalEngine) {
            Text(ModelsController.NO_ENGINE, style = HyleSeam.label, modifier = Modifier.testTag("verify-noengine-$id"))
        }
        c.reports[id]?.let { VerifyReportView(it) }
    }
}

@Composable
private fun VerifyReportView(r: VerifyReport) {
    Column(Modifier.testTag("report-${r.modelId}"), verticalArrangement = Arrangement.spacedBy(HyleSeam.space1)) {
        Text(
            if (r.ok) "VERIFIED ON THIS DEVICE: llama.cpp ${r.commit} ${r.backend}" + (r.tokPerSec?.let { ", $it tok/s" } ?: "")
            else "NOT VERIFIED: ${r.error ?: "failed"}",
            style = HyleSeam.heading, modifier = Modifier.testTag("report-line-${r.modelId}"),
        )
        r.checks.forEach { Text("${it.id} ${it.status}: ${it.detail}", style = HyleSeam.code) }
        if (r.ok) Text("A CI or desktop run is not a statement about speed on other devices.", style = HyleSeam.label)
    }
}

// ---------------------------------------------------------------------------------------------------------------- Try

@Composable
fun TryScreen(services: AppServices) = ScreenFrame("Try") {
    val t = services.tryRunner
    val engine = services.wiring.engine
    val mesh = services.meshModel
    val meshOn = mesh.snap?.enabled == true
    var useDevices by remember { mutableStateOf(false) }
    // Re-read the installed list whenever any model state changes.
    @Suppress("UNUSED_VARIABLE") val dep = services.models.states.entries.joinToString { "${it.key}=${it.value::class.simpleName}" }
    val installed = if (engine.hasLocalEngine) t.installed() else emptyList()
    var prompt by remember { mutableStateOf("Once upon a time") }
    if (meshOn) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = useDevices, onCheckedChange = { useDevices = it }, modifier = Modifier.testTag("try-use-devices"))
            Text("Use my devices: let the router pick this machine, a paired device or a cloud key", style = HyleSeam.body)
        }
    }
    if (meshOn && useDevices) {
        var model by remember { mutableStateOf(installed.firstOrNull() ?: "stories15m") }
        OutlinedTextField(value = model, onValueChange = { model = it }, singleLine = true, label = { Text("Model id", style = HyleSeam.label) }, modifier = Modifier.testTag("try-devices-model"))
        OutlinedTextField(
            value = prompt, onValueChange = { prompt = it }, textStyle = HyleSeam.body, label = { Text("Prompt", style = HyleSeam.label) },
            modifier = Modifier.fillMaxWidth().testTag("try-prompt"),
        )
        Button(onClick = { t.startViaDevices(model, prompt) }, enabled = !t.running && model.isNotBlank(), modifier = Modifier.testTag("try-generate-devices")) { Text("Generate on my devices") }
        t.servedBy?.let { by ->
            when {
                by == "peer" -> ProvenanceBadge(ProvenanceKind.PEER)
                by.startsWith("cloud") -> ProvenanceBadge(ProvenanceKind.CLOUD)
                else -> ProvenanceBadge(ProvenanceKind.LOCAL)
            }
            Text("served by $by", style = HyleSeam.label, modifier = Modifier.testTag("try-served-by"))
        }
        Text(t.output.ifEmpty { if (t.running) "..." else "" }, style = HyleSeam.body, modifier = Modifier.fillMaxWidth().testTag("try-output"))
        if (t.summary.isNotEmpty()) Text(t.summary, style = HyleSeam.label, modifier = Modifier.testTag("try-summary"))
        t.error?.let { Text("Error: $it", style = HyleSeam.heading, modifier = Modifier.testTag("try-error")) }
        return@ScreenFrame
    }
    ProvenanceBadge(ProvenanceKind.LOCAL)
    Text("Runs in this process on this device. No network, no socket.", style = HyleSeam.body)
    if (!engine.hasLocalEngine) {
        Text(ModelsController.NO_ENGINE, style = HyleSeam.heading, modifier = Modifier.testTag("try-no-engine"))
        return@ScreenFrame
    }
    if (installed.isEmpty()) {
        Text("No model is installed yet. Download one on the Models screen.", style = HyleSeam.body, modifier = Modifier.testTag("try-none"))
        return@ScreenFrame
    }
    val selected = t.selected?.takeIf { it in installed } ?: installed.first()
    Text("Model", style = HyleSeam.label)
    installed.forEach { id ->
        OutlinedButton(onClick = { t.selected = id }, modifier = Modifier.testTag("try-model-$id")) { Text(if (id == selected) "> $id" else id) }
    }
    OutlinedTextField(
        value = prompt, onValueChange = { prompt = it }, textStyle = HyleSeam.body, label = { Text("Prompt", style = HyleSeam.label) },
        modifier = Modifier.fillMaxWidth().testTag("try-prompt"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3)) {
        Button(onClick = { t.start(selected, prompt) }, enabled = !t.running, modifier = Modifier.testTag("try-generate")) { Text("Generate") }
        OutlinedButton(onClick = { t.stop() }, enabled = t.running, modifier = Modifier.testTag("try-stop")) { Text("Stop") }
    }
    Text(t.output.ifEmpty { if (t.running) "..." else "" }, style = HyleSeam.body, modifier = Modifier.fillMaxWidth().testTag("try-output"))
    if (t.summary.isNotEmpty()) Text(t.summary, style = HyleSeam.label, modifier = Modifier.testTag("try-summary"))
    t.error?.let { Text("Error: $it", style = HyleSeam.heading, modifier = Modifier.testTag("try-error")) }
}

// ---------------------------------------------------------------------------------------------------------------- Devices, Bench

@Composable
fun BenchScreen() = ScreenFrame("Bench") {
    Text("The benchmark arrives in step 4", style = HyleSeam.body)
}

// ---------------------------------------------------------------------------------------------------------------- Ledger

@Composable
fun LedgerScreen(services: AppServices) = ScreenFrame("Ledger") {
    val tick = services.ledgerTick
    var manual by remember { mutableStateOf(0) }
    val rows = remember(tick, manual) { JsonlLedgerReader.read(services.dirs.ledgerFile) }
    Text("File: ${services.dirs.ledgerFile}", style = HyleSeam.label)
    OutlinedButton(onClick = { manual++ }, modifier = Modifier.testTag("ledger-refresh")) { Text("Refresh") }
    if (rows.isEmpty()) Text("No network events yet", style = HyleSeam.body, modifier = Modifier.testTag("ledger-empty"))
    Text("${rows.size} rows", style = HyleSeam.label, modifier = Modifier.testTag("ledger-count"))
    rows.asReversed().forEachIndexed { i, r -> LedgerRow(i, r) }
}

@Composable
private fun LedgerRow(i: Int, r: RouteRecord) {
    Row(Modifier.testTag("ledger-row-$i"), horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3), verticalAlignment = Alignment.CenterVertically) {
        when (r.egress) {
            Egress.LOCAL -> ProvenanceBadge(ProvenanceKind.LOCAL)
            Egress.PEER -> ProvenanceBadge(ProvenanceKind.PEER)
            Egress.CLOUD -> ProvenanceBadge(ProvenanceKind.CLOUD)
            else -> Text(r.egress.wire, style = HyleSeam.body)
        }
        val tokens = if (r.tokensIn != null || r.tokensOut != null) "  tokens ${r.tokensIn ?: "?"}/${r.tokensOut ?: "?"}" else ""
        Text(
            "${fmtTs(r.ts)}  ${r.servedProvider ?: "-"}  ${r.servedModel ?: r.requestedModel}  status ${r.status}  ${r.latencyMs} ms$tokens",
            style = HyleSeam.code,
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------- About

private fun resourceText(path: String): String? =
    object {}.javaClass.classLoader.getResourceAsStream(path)?.use { String(it.readBytes(), Charsets.UTF_8) }

@Composable
fun AboutScreen(services: AppServices? = null) = ScreenFrame("About") {
    Fact("Hyle design system commit", "f2d9d47")
    Fact("Build", resourceText("asom-ui-build.txt")?.trim()?.ifEmpty { null } ?: "unknown")
    Text("Third-party software and model licences", style = HyleSeam.heading)
    Text(
        "llama.cpp (ggml-org), MIT licence, runs the models in this process. Copyright the ggml authors. The native library is " +
            "built from the commit pinned in engine/llama.lock and is unsigned.",
        style = HyleSeam.body, modifier = Modifier.testTag("llama-licence"),
    )
    services?.models?.items?.forEach {
        Text("${it.entry.id}: ${it.entry.licence ?: "no licence listed (CI-only test model)"}; publisher ${it.entry.publisher ?: "unknown"}", style = HyleSeam.body)
    }
    Text("Hyle Grotesk Classic", style = HyleSeam.heading)
    listOf(
        "Light" to FontWeight.Light,
        "Regular" to FontWeight.Normal,
        "Medium" to FontWeight.Medium,
        "Bold" to FontWeight.Bold,
    ).forEach { (name, weight) ->
        Text("$name: The quick brown fox jumps over the lazy dog 0123456789", style = HyleSeam.body.copy(fontWeight = weight))
    }
    Text("SIL Open Font License 1.1", style = HyleSeam.label, modifier = Modifier.testTag("ofl"))
    Text(resourceText("hyle/fonts/LICENSE-NOTE.txt") ?: "LICENSE-NOTE.txt missing", style = HyleSeam.body)
}
