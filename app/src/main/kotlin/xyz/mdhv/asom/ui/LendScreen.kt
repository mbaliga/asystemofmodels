package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.Settings
import xyz.mdhv.asom.mesh.android.LendDecision
import xyz.mdhv.asom.mesh.android.LendGate
import xyz.mdhv.asom.ui.theme.AsomTokens

/**
 * Lend (S3 brief C, PF mode). Two ways to lend, both off by default, and the peer listener exists ONLY while one of them (or a pairing window) holds it open:
 *
 * - Lend now (screen frontmost): lends while THIS screen is the frontmost UI; leaving it stops lending. The owner is present, so the phone says it is in use only
 *   through the banded state the design allows.
 * - Lend while charging (opt-in, in the foreground service): lends on the charger with the screen off. It needs "Serve while locked", whose warning (T9) sits next to
 *   its switch and must be accepted, because a charging phone is locked and an unlock-bound key could not serve at all.
 */
@Composable
fun LendScreen() {
    val context = LocalContext.current
    val settings = remember { Settings(context) }
    val mesh = ServiceLocator.mesh
    val ui by mesh.ui.collectAsState()
    val scope = rememberCoroutineScope()
    var lending by remember { mutableStateOf(settings.lending) }
    var charging by remember { mutableStateOf(settings.lendWhileCharging) }
    var locked by remember { mutableStateOf(settings.serveWhileLocked) }
    var ack by remember { mutableStateOf(settings.ackT9) }

    // PF mode: the Lend screen being on screen is what keeps manual lending alive.
    DisposableEffect(Unit) {
        mesh.lendScreenFront = true
        scope.launch(Dispatchers.IO) { mesh.reevaluate() }
        onDispose { mesh.lendScreenFront = false; scope.launch(Dispatchers.IO) { mesh.reevaluate() } }
    }
    LaunchedEffect(lending, charging, locked, ack) { launch(Dispatchers.IO) { mesh.reevaluate() } }

    Column(
        Modifier.fillMaxWidth().padding(AsomTokens.Space.S4).verticalScroll(rememberScrollState()).testTag("lend_screen"),
        verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3),
    ) {
        if (!ui.meshOn) {
            Text("Use my devices is off. Turn it on in Devices first.", Modifier.testTag("lend_mesh_off"), color = AsomTokens.OnSurfaceDim)
        }
        SwitchRow("Lend now (keep this screen open)", lending, ui.meshOn, "lend_now") { lending = it; settings.lending = it }
        Text("Paired devices you allowed can ask this phone to answer. Leaving this screen stops it.", style = MaterialTheme.typography.bodySmall, color = AsomTokens.OnSurfaceDim)

        SwitchRow("Serve while locked", locked, ui.meshOn, "serve_locked") {
            locked = it; settings.serveWhileLocked = it
            if (!it) { ack = false; settings.ackT9 = false; charging = false; settings.lendWhileCharging = false }
        }
        Text(LendGate.T9_TEXT, Modifier.testTag("t9_text"), style = MaterialTheme.typography.bodySmall)
        SwitchRow("I read this", ack, ui.meshOn && locked, "ack_t9") { ack = it; settings.ackT9 = it; if (!it) { charging = false; settings.lendWhileCharging = false } }

        SwitchRow("Lend while charging (screen off)", charging, ui.meshOn && locked && ack, "lend_charging") {
            charging = it; settings.lendWhileCharging = it
        }
        if (!(locked && ack)) Text("Needs Serve while locked and the warning accepted.", Modifier.testTag("charging_needs"), style = MaterialTheme.typography.bodySmall, color = AsomTokens.OnSurfaceDim)

        val d = ui.lend
        Text(
            when (d) {
                is LendDecision.Open -> "${AsomTokens.StateGlyph.ACTIVE} Open: ${d.why}"
                is LendDecision.Closed -> "${AsomTokens.StateGlyph.INACTIVE} Closed: ${d.text}"
                null -> "${AsomTokens.StateGlyph.INACTIVE} Closed"
            },
            Modifier.testTag("lend_state"),
            style = MaterialTheme.typography.titleSmall,
        )
        if (ui.boundAddresses.isNotEmpty()) Text("Listening on ${ui.boundAddresses.joinToString()}", Modifier.testTag("lend_bound"), style = MaterialTheme.typography.bodySmall)
        ui.reconfirmWhy.forEach { Text("${AsomTokens.StateGlyph.WARNING} $it", Modifier.testTag("lend_reconfirm")) }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, enabled: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3)) {
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled, modifier = Modifier.testTag(tag))
        Text(label)
    }
}
