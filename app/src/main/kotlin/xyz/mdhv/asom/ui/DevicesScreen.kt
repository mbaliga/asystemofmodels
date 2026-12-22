package xyz.mdhv.asom.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.BuildConfig
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.Settings
import xyz.mdhv.asom.mesh.MeshController
import xyz.mdhv.asom.mesh.android.QrCodes
import xyz.mdhv.asom.mesh.MeshTestBurst
import xyz.mdhv.asom.mesh.node.PeerInfo
import xyz.mdhv.asom.mesh.policy.PeerStatus
import xyz.mdhv.asom.ui.theme.AsomTokens
import xyz.mdhv.asom.ui.theme.ProvenanceBadge
import xyz.mdhv.asom.ui.theme.ProvenanceKind

/**
 * Amendment 3 in the owner's words (design 8.2, IC-3). Shown before "Use my devices" can be turned on, and kept on the screen afterwards.
 */
const val AMENDMENT_3_COPY =
    "Use my devices lets this phone talk to your other devices that you pair, and only those.\n\n" +
        "What can be sent without you asking, only to a device you paired on BOTH sides and gave the matching permission: this phone's coarse status " +
        "(power band, heat band, whether it is free) and a capability list you have looked at and approved for that device. Nothing is sent to anyone else, " +
        "and nothing is uploaded anywhere.\n\n" +
        "What is never sent this way: your prompts and answers, keys, which apps you use, or ledger rows. A prompt goes to another device only when one of your " +
        "own apps asks and you allowed that app to use your devices.\n\n" +
        "Because status changes when you use the phone, a paired device can guess roughly when you are using it. This phone starts no connection to another device " +
        "unless an app of yours asks, you are looking at this screen, or you started something here. Every connection and message is written to your ledger first."

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** FLAG_SECURE for as long as this is in composition: no screenshot, no screen recording, no recents thumbnail of the pairing code. */
@Composable
fun SecureWindow() {
    val activity = LocalView.current.context.findActivity()
    DisposableEffect(activity) {
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

@Composable
fun QrView(text: String, modifier: Modifier = Modifier) {
    val grid = remember(text) { QrCodes.encode(text) }
    val dark = AsomTokens.Background
    val light = AsomTokens.InverseSurface
    Canvas(modifier.size(AsomTokens.Layout.QrSize).testTag("qr_view")) {
        val quiet = 2
        val n = grid.size + 2 * quiet
        val cell = size.minDimension / n
        drawRect(light, Offset.Zero, size)
        for (r in grid.indices) for (c in grid[r].indices) if (grid[r][c]) drawRect(dark, Offset((c + quiet) * cell, (r + quiet) * cell), Size(cell, cell))
    }
}

@Composable
fun DevicesScreen() {
    val context = LocalContext.current
    val mesh = ServiceLocator.mesh
    val settings = remember { Settings(context) }
    val ui by mesh.ui.collectOnMain()
    val scope = rememberCoroutineScope()
    var askConsent by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }
    var typedSas by remember { mutableStateOf("") }
    var burst by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }

    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            withContext(Dispatchers.IO) { mesh.reevaluate() }
            delay(1_000)
        }
    }

    val scan = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.getStringExtra(ScanActivity.EXTRA_QR)?.let { qr -> scope.launch(Dispatchers.IO) { mesh.join(qr); mesh.refresh() } }
    }

    Column(
        Modifier.fillMaxWidth().padding(AsomTokens.Space.S4).verticalScroll(rememberScrollState()).testTag("devices_screen"),
        verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3),
    ) {
        // ---- the switch, with Amendment 3 first
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
            Switch(
                checked = ui.meshOn,
                onCheckedChange = { on -> if (on) askConsent = true else scope.launch(Dispatchers.IO) { mesh.disableMesh() } },
                modifier = Modifier.testTag("mesh_switch"),
            )
            Text("Use my devices: ${if (ui.meshOn) "ON" else "OFF"}", Modifier.testTag("mesh_state"), style = MaterialTheme.typography.titleMedium)
        }
        Text(AMENDMENT_3_COPY, Modifier.testTag("amendment3_copy"), style = MaterialTheme.typography.bodySmall, color = AsomTokens.OnSurfaceDim)
        ui.message?.let { Text("${AsomTokens.StateGlyph.WARNING} $it", Modifier.testTag("mesh_message")) }

        if (askConsent) {
            AlertDialog(
                onDismissRequest = { askConsent = false },
                title = { Text("Use my devices") },
                text = { Column(Modifier.verticalScroll(rememberScrollState())) { Text(AMENDMENT_3_COPY, style = MaterialTheme.typography.bodySmall) } },
                confirmButton = {
                    TextButton(
                        modifier = Modifier.testTag("mesh_consent_yes"),
                        onClick = { askConsent = false; scope.launch(Dispatchers.IO) { mesh.enableMesh() } },
                    ) { Text("I understand, turn on") }
                },
                dismissButton = { TextButton(onClick = { askConsent = false }) { Text("Cancel") } },
            )
        }

        if (!ui.meshOn) {
            Text("Everything else is off. No key is made and nothing is opened until you turn this on.", Modifier.testTag("mesh_off_note"), color = AsomTokens.OnSurfaceDim)
            Text(
                "Where a result comes from is always shown with a shape and a word, never by colour alone:",
                color = AsomTokens.OnSurfaceDim, style = MaterialTheme.typography.bodySmall,
            )
            ProvenanceKind.values().forEach { ProvenanceBadge(it) }
            return@Column
        }

        Text("This device: ${settings.deviceName} (key in ${ui.keyStorage ?: "?"})", style = MaterialTheme.typography.bodySmall)

        // ---- network
        Text("Network", style = MaterialTheme.typography.titleMedium)
        Text(
            "Only a Wi-Fi or Ethernet network you confirm is used, never mobile data. If this phone joins a different network, sharing pauses until you confirm again.",
            style = MaterialTheme.typography.bodySmall, color = AsomTokens.OnSurfaceDim,
        )
        ui.reconfirmWhy.forEach { Text("${AsomTokens.StateGlyph.WARNING} $it", Modifier.testTag("reconfirm_banner")) }
        if (ui.ifaces.isEmpty()) Text("No Wi-Fi or Ethernet network is connected.", Modifier.testTag("no_network"))
        ui.ifaces.forEach { i ->
            val confirmed = i.id in ui.confirmedIfaceIds
            val needs = ui.reconfirmWhy.isNotEmpty() && confirmed
            Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("${if (confirmed && !needs) AsomTokens.StateGlyph.ACTIVE else AsomTokens.StateGlyph.INACTIVE} ${i.name} ${i.kind.name.lowercase()} ${i.addresses.joinToString()}", Modifier.weight(1f))
                OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { mesh.confirmNetwork(i.id) } }, modifier = Modifier.testTag("confirm_${i.id}")) {
                    Text(if (needs) "Confirm again" else if (confirmed) "Confirmed" else "Confirm")
                }
            }
        }
        if (ui.boundAddresses.isNotEmpty()) Text("Listening on ${ui.boundAddresses.joinToString()} (paired devices only).", Modifier.testTag("bound_addresses"), style = MaterialTheme.typography.bodySmall)

        // ---- pairing
        Text("Pair a device", style = MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            Button(onClick = { scope.launch(Dispatchers.IO) { mesh.showCode() } }, modifier = Modifier.testTag("show_code")) { Text("Show code") }
            OutlinedButton(onClick = { scan.launch(Intent(context, ScanActivity::class.java)) }, modifier = Modifier.testTag("scan_code")) { Text("Scan") }
        }
        ui.pairingQr?.let { qr ->
            SecureWindow()
            val left = ((ui.pairingExpiresAtMs - now) / 1000).coerceAtLeast(0)
            QrView(qr)
            Text("Code valid for $left s. Pairing text (same as the code):", style = MaterialTheme.typography.bodySmall)
            androidx.compose.foundation.text.selection.SelectionContainer { Text(qr, Modifier.testTag("pairing_text"), style = MaterialTheme.typography.bodySmall) }
            OutlinedTextField(
                value = typedSas, onValueChange = { typedSas = it.take(12) }, label = { Text("Code shown on the other device") },
                modifier = Modifier.fillMaxWidth().testTag("typed_sas"), singleLine = true,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                Button(onClick = { scope.launch(Dispatchers.IO) { mesh.approve(typedSas.trim()) } }, modifier = Modifier.testTag("approve_pair")) { Text("Pair") }
                OutlinedButton(onClick = { typedSas = ""; scope.launch(Dispatchers.IO) { mesh.cancelPairing() } }) { Text("Cancel") }
            }
        }
        OutlinedTextField(
            value = pasteText, onValueChange = { pasteText = it }, label = { Text("Or paste the pairing text from the other device") },
            modifier = Modifier.fillMaxWidth().testTag("paste_text"),
        )
        OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { mesh.join(pasteText); mesh.refresh() } }, modifier = Modifier.testTag("paste_join"), enabled = pasteText.isNotBlank()) { Text("Pair with pasted text") }
        ui.pairingState?.let { Text("Pairing: $it", Modifier.testTag("pairing_state"), style = MaterialTheme.typography.bodySmall) }
        ui.pairingSas?.let { sas ->
            Text("Read this code to the other device:", style = MaterialTheme.typography.bodySmall)
            Text(sas, Modifier.testTag("pairing_sas"), style = MaterialTheme.typography.headlineMedium)
            Button(onClick = { scope.launch(Dispatchers.IO) { mesh.approve(null) } }, modifier = Modifier.testTag("approve_pair_s")) { Text("The other device shows the same pairing, continue") }
        }

        // ---- peers
        Text("Your devices", style = MaterialTheme.typography.titleMedium)
        if (ui.peers.isEmpty()) Text("No device is paired.", Modifier.testTag("no_peers"), color = AsomTokens.OnSurfaceDim)
        ui.peers.forEach { p -> PeerCard(p, mesh) }

        // ---- cloud members
        Text("Cloud members (your own keys)", style = MaterialTheme.typography.titleMedium)
        val keyed = remember(ui) { runCatching { ServiceLocator.vault.providersWithKeys() }.getOrDefault(emptyList()) }
        if (keyed.isEmpty()) Text("No cloud key is stored. Add one under Keys.", color = AsomTokens.OnSurfaceDim)
        keyed.forEach { Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) { ProvenanceBadge(ProvenanceKind.CLOUD); Text(it) } }

        // ---- apps
        Text("Apps that may use my devices", style = MaterialTheme.typography.titleMedium)
        AppToggles(settings)

        // ---- advisor and burst: test tools. The advisor cannot be switched on yet, so a release build shows neither.
        if (!BuildConfig.DEBUG) return@Column
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
            Switch(checked = false, onCheckedChange = null, enabled = mesh.advisorAvailable, modifier = Modifier.testTag("advisor_switch"))
            Text(if (mesh.advisorAvailable) "Local model advises placement" else "Advisor unavailable: a second engine instance does not fit this phone's memory guard. The deterministic router decides alone.", style = MaterialTheme.typography.bodySmall)
        }
        OutlinedButton(
            onClick = { scope.launch { burst = "running"; burst = withContext(Dispatchers.IO) { MeshTestBurst.run(settings, ServiceLocator.devToken, ServiceLocator.catalogue.models.firstOrNull { it.files.isNotEmpty() }?.id ?: "auto") } } },
            modifier = Modifier.testTag("mesh_burst"),
        ) { Text("Mesh test burst") }
        burst?.let { Text(it, Modifier.testTag("burst_result"), style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun PeerCard(p: PeerInfo, mesh: MeshController) {
    val scope = rememberCoroutineScope()
    var addr by remember { mutableStateOf("") }
    var epMsg by remember { mutableStateOf<String?>(null) }
    var manifestMsg by remember { mutableStateOf<String?>(null) }
    val status = when (p.status) { PeerStatus.PAIRED -> "paired"; PeerStatus.SUSPENDED -> "suspended"; PeerStatus.REVOKED -> "revoked"; null -> "unreadable" }
    Column(Modifier.fillMaxWidth().testTag("peer_${p.pin.nodeTag}"), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S1)) {
        Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            ProvenanceBadge(ProvenanceKind.PEER)
            Text("${p.pin.display} ($status)")
        }
        // T5 consent: three separate boxes, each OFF for a freshly paired device; per pair and per direction.
        val infer = xyz.mdhv.asom.mesh.trust.Scope.INFER in p.granted
        val state = xyz.mdhv.asom.mesh.trust.Scope.STATE in p.granted
        val paired = p.status == PeerStatus.PAIRED
        ConsentRow("Send my apps' requests to this device", p.outboundAllowed, paired, "t5_borrow_${p.pin.nodeTag}") { scope.launch(Dispatchers.IO) { mesh.setBorrow(p.pin, it) } }
        ConsentRow("Let this device use my compute", infer, paired, "t5_lend_${p.pin.nodeTag}") { scope.launch(Dispatchers.IO) { mesh.setInbound(p.pin, it, state) } }
        ConsentRow("Let it see my status", state, paired, "t5_status_${p.pin.nodeTag}") { scope.launch(Dispatchers.IO) { mesh.setInbound(p.pin, infer, it) } }
        Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            if (p.status == PeerStatus.PAIRED) OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { mesh.peerOp(MeshController.SUSPEND, p.pin) } }) { Text("Suspend") }
            if (p.status == PeerStatus.SUSPENDED) OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { mesh.peerOp(MeshController.RESTORE, p.pin) } }) { Text("Restore") }
            if (p.status != PeerStatus.REVOKED) OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { mesh.peerOp(MeshController.REVOKE, p.pin) } }) { Text("Revoke") }
            OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { mesh.peerOp(MeshController.FORGET, p.pin) } }) { Text("Forget") }
        }
        // manual endpoint: judged by destination eligibility in the node (private LAN addresses only)
        OutlinedTextField(value = addr, onValueChange = { addr = it }, label = { Text("Address host:port for this device") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("endpoint_${p.pin.nodeTag}"))
        OutlinedButton(onClick = {
            val (h, port) = addr.trim().substringBeforeLast(':', "") to (addr.trim().substringAfterLast(':', "").toIntOrNull() ?: 0)
            scope.launch(Dispatchers.IO) { epMsg = mesh.addEndpoint(p.pin, h, port)?.let { "Refused: $it" } ?: "Saved." }
        }) { Text("Save address") }
        epMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        // manifest, view first (Amendment 3 (iii))
        // No list exists until a benchmark has run, and the benchmark is not built yet: a release build shows the button once there is something to view.
        val hasList = remember(p) { runCatching { mesh.manifestDigest() != null }.getOrDefault(false) }
        if (BuildConfig.DEBUG || hasList) {
            OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { manifestMsg = mesh.manifestDigest()?.let { "Body digest $it" } ?: "This phone has no capability list to share yet (no benchmark has run)." } }) { Text("View what I would share") }
        }
        manifestMsg?.let { m ->
            Text(m, Modifier.testTag("manifest_view"), style = MaterialTheme.typography.bodySmall)
            if (m.startsWith("Body digest")) OutlinedButton(onClick = { scope.launch(Dispatchers.IO) { mesh.approveManifestFor(p.pin) } }) { Text("Share exactly this with them") }
        }
    }
}

@Composable
private fun ConsentRow(label: String, checked: Boolean, enabled: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled, modifier = Modifier.testTag(tag))
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun AppToggles(settings: Settings) {
    val pairings by remember { ServiceLocator.pairingDb.dao().observeAll() }.collectOnMain(initial = emptyList())
    var tick by remember { mutableStateOf(0) }
    val pkgs = (pairings.map { it.packageName } + "device-owner").distinct()
    pkgs.forEach { pkg ->
        key(pkg, tick) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                Text(if (pkg == MeshTestBurst.OWNER_CALLER) "asom itself (Try)" else pkg, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Text("devices")
                Switch(checked = settings.appUsesMesh(pkg), onCheckedChange = { settings.setAppUsesMesh(pkg, it); tick++; ServiceLocator.mesh.reevaluate() }, modifier = Modifier.testTag("app_mesh_$pkg"))
                Text("no cloud")
                Switch(checked = settings.appNeverCloud(pkg), onCheckedChange = { settings.setAppNeverCloud(pkg, it); tick++ }, modifier = Modifier.testTag("app_nocloud_$pkg"))
            }
        }
    }
}

