package xyz.mdhv.asom.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.foundation.lazy.ScalingLazyListScope
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.mesh.policy.PeerStatus
import xyz.mdhv.asom.wear.mesh.WearMesh
import xyz.mdhv.asom.wear.ui.theme.ProvenanceBadge
import xyz.mdhv.asom.wear.ui.theme.ProvenanceKind
import xyz.mdhv.asom.wear.ui.theme.WearTokens

private const val TICK_MS = 2_000L

/** Amendment 3 in the owner's words, short form for a small screen (the phone shows the long form). */
const val WEAR_AMENDMENT_3 =
    "Use my devices lets this watch talk to your other devices that you pair, and only those. Your prompts go to another device only when you ask on this watch " +
        "and allow that device. This watch never lends and holds no cloud key. Every connection is written to your ledger first."

/**
 * The watch's Devices screen: REQUESTER only. Switch (off by default, Amendment 3 first), confirm a Wi-Fi network, Show code (the watch is D: a 120 s window on the
 * confirmed address, the six-digit code typed from the other device's screen on a digit pad), the paired devices with their one consent box and Revoke.
 */
fun ScalingLazyListScope.wearDevicesItems(mesh: WearMesh) {
    item {
        val ui by mesh.ui.collectAsState()
        val scope = rememberCoroutineScope()
        var consent by remember { mutableStateOf(false) }
        var typed by remember { mutableStateOf("") }
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        LaunchedEffect(Unit) {
            while (true) {
                now = System.currentTimeMillis()
                withContext(Dispatchers.IO) { mesh.reevaluate() }
                delay(TICK_MS)
            }
        }
        Column(Modifier.fillMaxWidth().testTag("wear_devices"), verticalArrangement = Arrangement.spacedBy(WearTokens.Space.S2)) {
            Text("Use my devices: ${if (ui.on) "ON" else "OFF"}", Modifier.testTag("mesh_state"), style = MaterialTheme.typography.title3)
            Text(WEAR_AMENDMENT_3, Modifier.testTag("amendment3_copy"), color = WearTokens.OnSurfaceDim, style = MaterialTheme.typography.caption2, textAlign = TextAlign.Center)
            ui.message?.let { Text("${WearTokens.StateGlyph.WARNING} $it", Modifier.testTag("mesh_message")) }
            if (!ui.on) {
                if (!consent) {
                    Chip(onClick = { consent = true }, label = { Text("Turn on") }, modifier = Modifier.fillMaxWidth().testTag("mesh_switch"))
                } else {
                    Chip(
                        onClick = { consent = false; scope.launch(Dispatchers.IO) { mesh.enable() } },
                        label = { Text("I understand, turn on") }, modifier = Modifier.fillMaxWidth().testTag("mesh_consent_yes"),
                    )
                }
            } else {
                Chip(onClick = { scope.launch(Dispatchers.IO) { mesh.disable() } }, label = { Text("Turn off") }, modifier = Modifier.fillMaxWidth().testTag("mesh_switch"))
                ui.reconfirm.forEach { Text("${WearTokens.StateGlyph.WARNING} $it", Modifier.testTag("reconfirm_banner"), style = MaterialTheme.typography.caption2) }
                if (ui.ifaces.isEmpty()) Text("No Wi-Fi network.", Modifier.testTag("no_network"))
                ui.ifaces.forEach { i ->
                    val c = i.id in ui.confirmed
                    Chip(
                        onClick = { scope.launch(Dispatchers.IO) { mesh.confirm(i.id) } },
                        label = { Text("${if (c && ui.reconfirm.isEmpty()) WearTokens.StateGlyph.ACTIVE else WearTokens.StateGlyph.INACTIVE} ${i.name} ${i.addresses.firstOrNull().orEmpty()}") },
                        secondaryLabel = { Text(if (c && ui.reconfirm.isNotEmpty()) "Confirm again" else if (c) "Confirmed" else "Confirm") },
                        modifier = Modifier.fillMaxWidth().testTag("confirm_${i.id}"),
                    )
                }
                Chip(onClick = { scope.launch(Dispatchers.IO) { mesh.showCode() } }, label = { Text("Show code") }, modifier = Modifier.fillMaxWidth().testTag("show_code"))
                ui.qr?.let { qr ->
                    val left = ((ui.qrExpiresAtMs - now) / 1000).coerceAtLeast(0)
                    Text("Valid $left s. Enter this text on the other device:", style = MaterialTheme.typography.caption2)
                    Text(qr, Modifier.testTag("pairing_text"), style = MaterialTheme.typography.caption3)
                    Text(typed.padEnd(6, '-'), Modifier.testTag("typed_sas"), style = MaterialTheme.typography.title2)
                    Chip(onClick = { if (typed.length < 6) typed += "0" }, label = { Text("Add digit 0") }, modifier = Modifier.fillMaxWidth().testTag("digit_0"))
                    for (d in '1'..'9') {
                        Chip(onClick = { if (typed.length < 6) typed += d }, label = { Text("Add digit $d") }, modifier = Modifier.fillMaxWidth().testTag("digit_$d"))
                    }
                    Chip(onClick = { typed = typed.dropLast(1) }, label = { Text("Delete digit") }, modifier = Modifier.fillMaxWidth().testTag("digit_del"))
                    Chip(
                        onClick = { val t = typed; typed = ""; scope.launch(Dispatchers.IO) { mesh.approve(t) } },
                        enabled = typed.length == 6, label = { Text("Pair") }, modifier = Modifier.fillMaxWidth().testTag("approve_pair"),
                    )
                    Chip(onClick = { typed = ""; scope.launch(Dispatchers.IO) { mesh.cancelPairing() } }, label = { Text("Cancel") }, modifier = Modifier.fillMaxWidth())
                }
                ui.pairingState?.let { Text("Pairing: $it", Modifier.testTag("pairing_state"), style = MaterialTheme.typography.caption2) }
                if (ui.peers.isEmpty()) Text("No device is paired.", Modifier.testTag("no_peers"), color = WearTokens.OnSurfaceDim)
                ui.peers.forEach { p ->
                    val status = when (p.status) { PeerStatus.PAIRED -> "paired"; PeerStatus.SUSPENDED -> "suspended"; PeerStatus.REVOKED -> "revoked"; null -> "unreadable" }
                    ProvenanceBadge(ProvenanceKind.PEER)
                    Text("${p.pin.display} ($status)", Modifier.testTag("peer_${p.pin.nodeTag}"), style = MaterialTheme.typography.caption2)
                    Chip(
                        enabled = p.status == PeerStatus.PAIRED,
                        onClick = { scope.launch(Dispatchers.IO) { mesh.setBorrow(p.pin, !p.outboundAllowed) } },
                        label = { Text("Send my requests here") }, secondaryLabel = { Text(if (p.outboundAllowed) "ON" else "OFF") },
                        modifier = Modifier.fillMaxWidth().testTag("t5_borrow_${p.pin.nodeTag}"),
                    )
                    Chip(onClick = { scope.launch(Dispatchers.IO) { mesh.revoke(p.pin) } }, label = { Text("Revoke") }, modifier = Modifier.fillMaxWidth().testTag("revoke_${p.pin.nodeTag}"))
                }
            }
        }
    }
}

@Composable
internal fun WearEcho(r: xyz.mdhv.asom.wear.mesh.WearTryResult) {
    Text("HTTP ${r.status}", Modifier.testTag("try_mesh_status"), style = MaterialTheme.typography.caption2)
    Text("X-Asom-Egress: ${r.egress ?: "absent"}", Modifier.testTag("try_mesh_egress"), style = MaterialTheme.typography.caption2)
    Text("X-Asom-Served-By: ${r.servedBy ?: "absent"}", Modifier.testTag("try_mesh_served_by"), style = MaterialTheme.typography.caption2)
    r.failover?.let { Text("X-Asom-Failover: $it", Modifier.testTag("try_mesh_failover"), style = MaterialTheme.typography.caption2) }
    when (r.egress) {
        "local" -> ProvenanceBadge(ProvenanceKind.LOCAL)
        "peer" -> ProvenanceBadge(ProvenanceKind.PEER)
        "cloud" -> ProvenanceBadge(ProvenanceKind.CLOUD)
    }
}
