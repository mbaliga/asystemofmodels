package xyz.mdhv.asom.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.delay
import xyz.mdhv.asom.desktop.mesh.DecisionView
import xyz.mdhv.asom.desktop.mesh.MeshSnapshot
import xyz.mdhv.asom.desktop.mesh.NetKindLabel
import xyz.mdhv.asom.desktop.mesh.NetworkView
import xyz.mdhv.asom.desktop.mesh.PairShown
import xyz.mdhv.asom.desktop.mesh.PeerView

/** Exact copy the screen and its tests share. */
object DevicesCopy {
    const val AMENDMENT_3 =
        "Your devices talk to each other only on a network you confirm here, only while one of them lends or you are pairing, and only to devices you paired with. " +
            "Nothing is sent to anyone else, nothing is sent in the background, and every connection is written to the Ledger on both devices (Amendment 3)."
    const val BOX_BORROW = "Send my apps' requests to this device"
    const val BOX_LEND = "Let this device use my compute"
    const val BOX_STATE = "Let it see my status"
    const val WEAK_HOST_IC1 = "asom never changes the host firewall. Until you apply the printed rule, a host on another network that can route to the confirmed address can reach the mesh port; the TLS handshake still requires a paired device."
    const val DEMO_BANNER = "SYNTHETIC SCREENSHOT DATA: no device is paired and nothing here was measured."

    /** The words of a confirmation state. The state is in the text and in a bracket glyph; colour carries nothing. */
    fun confirmation(state: String): String = when (state) {
        "MATCH" -> "[=] confirmed, the network is the one you confirmed"
        "CHANGED" -> "[!] confirmed earlier, but the network changed: the listener is closed until you confirm it again"
        "GONE" -> "[x] confirmed earlier, the interface is gone"
        else -> "[ ] not confirmed"
    }

    fun kindWord(k: NetKindLabel): String = k.label
}

@Composable
fun DevicesScreen(services: AppServices) {
    val m = services.meshModel
    LaunchedEffect(m) {
        m.ensureOpen()
        if (m.poll && m.port != null) while (true) { m.refresh(); delay(1_000) }
    }
    DevicesContent(m)
}

@Composable
fun DevicesContent(m: MeshViewModel) = ScreenFrame("Devices") {
    if (m.demo) Text(DevicesCopy.DEMO_BANNER, style = HyleSeam.heading, modifier = Modifier.testTag("demo-banner"))
    Text(DevicesCopy.AMENDMENT_3, style = HyleSeam.body, modifier = Modifier.testTag("amendment3"))
    val port = m.port
    val s = m.snap
    if (port == null || s == null) {
        Text(m.unavailable ?: if (m.ready) "The mesh is not available." else "Opening...", style = HyleSeam.body, modifier = Modifier.testTag("mesh-unavailable"))
        WhereAModelRuns()
        return@ScreenFrame
    }
    if (m.message.isNotEmpty()) Text("Refused: ${m.message}", style = HyleSeam.heading, modifier = Modifier.testTag("mesh-message"))
    ThisDevice(m, s)
    if (s.enabled) {
        NetworksSection(m, s)
        ListenerSection(s)
        LendingSection(m, s)
        PairingSection(m, s)
        PeersSection(m, s)
        CloudSection(m)
        AdvisorSection(m, s)
        DecisionsSection(s)
    }
    WhereAModelRuns()
}

@Composable
private fun WhereAModelRuns() {
    Text("Where a model runs", style = HyleSeam.label)
    ProvenanceKind.entries.forEach { ProvenanceBadge(it) }
}

@Composable
private fun ThisDevice(m: MeshViewModel, s: MeshSnapshot) {
    Text("This device", style = HyleSeam.heading)
    Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3), verticalAlignment = Alignment.CenterVertically) {
        ProvenanceBadge(ProvenanceKind.LOCAL)
        Text("mesh: ${if (s.enabled) "on" else "off"}  role: ${s.role}", style = HyleSeam.body, modifier = Modifier.testTag("mesh-role"))
    }
    Text(
        "node ${s.nodeTag ?: "(no identity yet: it is created when you turn the mesh on)"}  runs as ${s.hostLabel}  key storage ${s.keyStorage}  host ${s.platform}",
        style = HyleSeam.label, modifier = Modifier.testTag("self-tier"),
    )
    if (s.hostLabel == "shared-uid") Text("shared-uid: this node runs as your own user, so other programs you run can ask it to act (they cannot be told apart from you).", style = HyleSeam.label, modifier = Modifier.testTag("shared-uid-note"))
    if (s.platform == "macos") Text(Copy.MACOS_S_M3, style = HyleSeam.label, modifier = Modifier.testTag("macos-sm3-devices"))
    if (!s.enabled) Button(onClick = { m.act { enable() } }, modifier = Modifier.testTag("mesh-enable")) { Text("Turn the mesh on") }
    else OutlinedButton(onClick = { m.act { disable() } }, modifier = Modifier.testTag("mesh-disable")) { Text("Turn the mesh off") }
}

@Composable
private fun NetworksSection(m: MeshViewModel, s: MeshSnapshot) {
    Text("Networks", style = HyleSeam.heading)
    Text("Confirm the network your devices share. Only a Wi-Fi or Ethernet network (or an overlay you chose) can be confirmed; a cellular link never can.", style = HyleSeam.label)
    if (s.networks.isEmpty()) Text("No network interface with an address.", style = HyleSeam.body, modifier = Modifier.testTag("no-networks"))
    s.networks.forEach { n -> NetworkRow(m, n) }
}

@Composable
private fun NetworkRow(m: MeshViewModel, n: NetworkView) {
    Column(Modifier.fillMaxWidth().border(HyleSeam.borderThin, HyleSeam.hairline).padding(HyleSeam.space3).testTag("net-${n.id}")) {
        Text("${n.kind.label}  ${n.name}  ${n.addresses.joinToString(", ")}", style = HyleSeam.body, modifier = Modifier.testTag("net-kind-${n.id}"))
        Text(DevicesCopy.confirmation(n.confirmation), style = HyleSeam.label, modifier = Modifier.testTag("net-state-${n.id}"))
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space2)) {
            if (n.confirmable) {
                Button(onClick = { m.act { confirmNetwork(n.id) } }, modifier = Modifier.testTag("net-confirm-${n.id}")) { Text(if (n.confirmation == "MATCH") "Confirm again" else "Confirm this network") }
                if (n.confirmation != "NONE") OutlinedButton(onClick = { m.act { unconfirmNetwork(n.id); "ok" } }, modifier = Modifier.testTag("net-forget-${n.id}")) { Text("Forget") }
            } else {
                Text("cannot be confirmed (${n.kind.label})", style = HyleSeam.label, modifier = Modifier.testTag("net-nope-${n.id}"))
            }
        }
    }
}

@Composable
private fun ListenerSection(s: MeshSnapshot) {
    val l = if (s.listenerOpen) "OPEN (${s.listenerReason ?: "-"}) on ${s.bound.joinToString(", ")}" else "closed"
    Text("Listener: $l  port ${s.port}", style = HyleSeam.body, modifier = Modifier.testTag("listener-line"))
    if (s.gate != "open") {
        Text("Host condition: CLOSED (${s.gate}) ${s.gateDetail.orEmpty()}", style = HyleSeam.heading, modifier = Modifier.testTag("gate-line"))
        if (s.platform == "windows") Text("Run `asom mesh firewall`, read what it prints and apply it yourself in an elevated prompt. The network must be Private.", style = HyleSeam.label, modifier = Modifier.testTag("gate-hint"))
    }
    s.weakHost?.let {
        Text("weak-host exposure: rule $it", style = HyleSeam.body, modifier = Modifier.testTag("weak-host"))
        Text("IC-1: ${DevicesCopy.WEAK_HOST_IC1} `asom doctor` prints the rule and never applies it.", style = HyleSeam.label, modifier = Modifier.testTag("ic1"))
    }
}

@Composable
private fun LendingSection(m: MeshViewModel, s: MeshSnapshot) {
    val on = s.lender != "OFF"
    Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3), verticalAlignment = Alignment.CenterVertically) {
        Switch(checked = on, onCheckedChange = { v -> m.act { setLending(v) } }, modifier = Modifier.testTag("lend-toggle"))
        Text("Lend this device's compute to paired devices: ${if (on) "on" else "off"}  (state ${s.lender}${if (!s.engine) "; this node has no local engine, so it offers no model" else ""})", style = HyleSeam.body, modifier = Modifier.testTag("lend-line"))
    }
}

@Composable
private fun PairingSection(m: MeshViewModel, s: MeshSnapshot) {
    Text("Pair a device", style = HyleSeam.heading)
    val p = s.pairing
    Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3)) {
        Button(onClick = { m.pairShow() }, modifier = Modifier.testTag("pair-show")) { Text("Show a pairing code") }
    }
    m.shown?.let { PairShownCard(m, it) }
    if (p != null && p.state == "AWAIT_TYPED_CODE") {
        var typed by remember { mutableStateOf("") }
        Text("Type the code the other device shows. It is read out on that device, never sent here.", style = HyleSeam.body, modifier = Modifier.testTag("pair-typed-prompt"))
        OutlinedTextField(value = typed, onValueChange = { typed = it }, singleLine = true, label = { Text("Code", style = HyleSeam.label) }, modifier = Modifier.testTag("pair-typed"))
        Button(onClick = { val t = typed; typed = ""; m.act { typeCode(t) } }, modifier = Modifier.testTag("pair-typed-go")) { Text("Pair") }
    }
    var link by remember { mutableStateOf("") }
    OutlinedTextField(value = link, onValueChange = { link = it }, label = { Text("Pairing link from the other device", style = HyleSeam.label) }, modifier = Modifier.fillMaxWidth().testTag("pair-link"))
    OutlinedButton(onClick = { val l = link; m.act { pairJoin(l) } }, enabled = link.isNotBlank(), modifier = Modifier.testTag("pair-join")) { Text("Join") }
    if (p != null && p.state == "SHOW_SAS" && p.sas != null) {
        Text("Read this code out on the other device: ${p.sas}", style = HyleSeam.title, modifier = Modifier.testTag("pair-sas"))
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3)) {
            Button(onClick = { m.act { approveJoin(true) } }, modifier = Modifier.testTag("pair-approve")) { Text("The other device asks for this code: pair") }
            OutlinedButton(onClick = { m.act { approveJoin(false) } }, modifier = Modifier.testTag("pair-decline")) { Text("Decline") }
        }
    }
    if (p != null) Text("Pairing: ${p.state}${p.detail?.let { " ($it)" }.orEmpty()}${p.peerTag?.let { " with $it" }.orEmpty()}", style = HyleSeam.label, modifier = Modifier.testTag("pair-state"))
}

@Composable
private fun PairShownCard(m: MeshViewModel, shown: PairShown) {
    Column(verticalArrangement = Arrangement.spacedBy(HyleSeam.space2), modifier = Modifier.testTag("pair-card")) {
        QrCode(shown.modules)
        Text("Or give the other device this link:", style = HyleSeam.label)
        Text(shown.link, style = HyleSeam.code, modifier = Modifier.testTag("pair-uri"))
        Text("The window closes after 120 seconds.", style = HyleSeam.label)
        OutlinedButton(onClick = { m.cancelPairing() }, modifier = Modifier.testTag("pair-cancel")) { Text("Cancel") }
    }
}

/** Dark modules on a light ground (the Hyle inverse), with the module matrix from the node's own encoder. */
@Composable
fun QrCode(modules: List<BooleanArray>) {
    val cell = HyleSeam.qrCell
    val n = modules.size
    Canvas(Modifier.size(cell * n).testTag("qr")) {
        val c = cell.toPx()
        drawRect(HyleSeam.inverse, Offset.Zero, size)
        for (y in 0 until n) for (x in 0 until n) if (modules[y][x]) drawRect(HyleSeam.textInverse, Offset(x * c, y * c), Size(c, c))
    }
}

@Composable
private fun PeersSection(m: MeshViewModel, s: MeshSnapshot) {
    Text("Paired devices", style = HyleSeam.heading)
    if (s.peers.isEmpty()) Text("No device is paired.", style = HyleSeam.body, modifier = Modifier.testTag("no-peers"))
    s.peers.forEach { PeerCard(m, it) }
}

@Composable
private fun PeerCard(m: MeshViewModel, p: PeerView) {
    Column(Modifier.fillMaxWidth().border(HyleSeam.borderThin, HyleSeam.hairline).padding(HyleSeam.space3).testTag("peer-${p.tag}"), verticalArrangement = Arrangement.spacedBy(HyleSeam.space2)) {
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3), verticalAlignment = Alignment.CenterVertically) {
            ProvenanceBadge(ProvenanceKind.PEER)
            Text("peer - ${p.alias.ifEmpty { "(no name)" }} (self-reported)", style = HyleSeam.body, modifier = Modifier.testTag("peer-name-${p.tag}"))
        }
        Text("tag ${p.tag}  status ${p.status}${if (p.platform.isNotEmpty()) "  platform ${p.platform} (self-reported)" else ""}", style = HyleSeam.label, modifier = Modifier.testTag("peer-status-${p.tag}"))
        val lend = "infer" in p.inbound
        val state = "state" in p.inbound
        CheckRow(DevicesCopy.BOX_BORROW, p.borrow, "box-borrow-${p.tag}") { v -> m.act { setPeerBoxes(p.tag, v, lend, state) } }
        CheckRow(DevicesCopy.BOX_LEND, lend, "box-lend-${p.tag}") { v -> m.act { setPeerBoxes(p.tag, p.borrow, v, state) } }
        CheckRow(DevicesCopy.BOX_STATE, state, "box-state-${p.tag}") { v -> m.act { setPeerBoxes(p.tag, p.borrow, lend, v) } }
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space2)) {
            if (p.status == "SUSPENDED") OutlinedButton(onClick = { m.act { restorePeer(p.tag) } }, modifier = Modifier.testTag("peer-restore-${p.tag}")) { Text("Restore") }
            else if (p.status == "PAIRED") OutlinedButton(onClick = { m.act { suspendPeer(p.tag) } }, modifier = Modifier.testTag("peer-suspend-${p.tag}")) { Text("Suspend") }
            if (p.status != "REVOKED") OutlinedButton(onClick = { m.act { revokePeer(p.tag) } }, modifier = Modifier.testTag("peer-revoke-${p.tag}")) { Text("Revoke") }
            OutlinedButton(onClick = { m.act { forgetPeer(p.tag) } }, modifier = Modifier.testTag("peer-forget-${p.tag}")) { Text("Forget") }
        }
        Text("Endpoints (where this device was last reachable; hints, never trust):", style = HyleSeam.label)
        if (p.endpoints.isEmpty()) Text("none known", style = HyleSeam.label, modifier = Modifier.testTag("peer-noep-${p.tag}"))
        p.endpoints.forEachIndexed { i, e -> Text("${e.address}:${e.port}  from ${e.source}  via ${e.via}", style = HyleSeam.code, modifier = Modifier.testTag("peer-ep-${p.tag}-$i")) }
        var addr by remember { mutableStateOf("") }
        var port by remember { mutableStateOf("11436") }
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space2), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(value = addr, onValueChange = { addr = it }, singleLine = true, label = { Text("Address", style = HyleSeam.label) }, modifier = Modifier.testTag("peer-addr-${p.tag}"))
            OutlinedTextField(value = port, onValueChange = { port = it.filter(Char::isDigit).take(5) }, singleLine = true, label = { Text("Port", style = HyleSeam.label) }, modifier = Modifier.testTag("peer-port-${p.tag}"))
            OutlinedButton(onClick = { val a = addr; val pt = port.toIntOrNull() ?: 0; m.act { addEndpoint(p.tag, a, pt) } }, enabled = addr.isNotBlank(), modifier = Modifier.testTag("peer-addep-${p.tag}")) { Text("Add") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space2)) {
            OutlinedButton(onClick = { m.viewManifest() }, modifier = Modifier.testTag("manifest-view-${p.tag}")) { Text("View my manifest first") }
            val mf = m.manifest
            OutlinedButton(onClick = { m.act { shareManifest(p.tag) } }, enabled = mf != null && mf.available, modifier = Modifier.testTag("manifest-share-${p.tag}")) { Text("Share it with this device") }
        }
        m.manifest?.let { mf -> Text(if (mf.available) "manifest digest ${mf.bodyDigest}" else mf.note, style = HyleSeam.label, modifier = Modifier.testTag("manifest-text-${p.tag}")) }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange, modifier = Modifier.testTag(tag))
        Text("${if (checked) "[x]" else "[ ]"} $label", style = HyleSeam.body, modifier = Modifier.testTag("$tag-label"))
    }
}

@Composable
private fun CloudSection(m: MeshViewModel) {
    val k = m.keys
    Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3), verticalAlignment = Alignment.CenterVertically) {
        ProvenanceBadge(ProvenanceKind.CLOUD)
        Text("Cloud members use the keys on this node's Keys screen (${k?.names?.size ?: 0} stored). A key never leaves this node.", style = HyleSeam.body, modifier = Modifier.testTag("cloud-line"))
    }
}

@Composable
private fun AdvisorSection(m: MeshViewModel, s: MeshSnapshot) {
    Text("Advisor", style = HyleSeam.heading)
    val a = s.advisor
    Text("advisor: ${a.state}${a.model?.let { " ($it)" }.orEmpty()}", style = HyleSeam.body, modifier = Modifier.testTag("advisor-line"))
    if (a.state == "unavailable") Text("unavailable: this node has no second engine, and the serving engine is never shared with the advisor.", style = HyleSeam.label, modifier = Modifier.testTag("advisor-unavailable"))
    var model by remember { mutableStateOf("") }
    OutlinedTextField(value = model, onValueChange = { model = it }, singleLine = true, label = { Text("Advisor model id", style = HyleSeam.label) }, modifier = Modifier.testTag("advisor-model"))
    Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space2)) {
        Button(onClick = { val id = model; m.act { advisor(id); "ok" } }, enabled = model.isNotBlank(), modifier = Modifier.testTag("advisor-on")) { Text("Turn on") }
        OutlinedButton(onClick = { m.act { advisor(null); "ok" } }, modifier = Modifier.testTag("advisor-off")) { Text("Turn off") }
    }
}

@Composable
private fun DecisionsSection(s: MeshSnapshot) {
    Text("Last ${s.decisions.size.coerceAtMost(20)} routing decisions", style = HyleSeam.heading)
    if (s.decisions.isEmpty()) Text("none yet", style = HyleSeam.body, modifier = Modifier.testTag("no-decisions"))
    s.decisions.takeLast(20).asReversed().forEachIndexed { i, d -> DecisionRow(i, d) }
}

@Composable
private fun DecisionRow(i: Int, d: DecisionView) {
    Row(horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3), verticalAlignment = Alignment.CenterVertically) {
        when (d.egress) {
            "peer" -> ProvenanceBadge(ProvenanceKind.PEER)
            "cloud" -> ProvenanceBadge(ProvenanceKind.CLOUD)
            else -> ProvenanceBadge(ProvenanceKind.LOCAL)
        }
        Text("${d.model}  status ${d.status}  ${d.latencyMs} ms  served by ${d.servedBy}", style = HyleSeam.code, modifier = Modifier.testTag("decision-$i"))
    }
}
