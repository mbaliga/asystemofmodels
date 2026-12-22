package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.BuildConfig
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.Settings
import xyz.mdhv.asom.contract.Asom
import xyz.mdhv.asom.server.ledger.BodySink
import xyz.mdhv.asom.service.AsomService
import xyz.mdhv.asom.ui.theme.AsomTokens

@Composable
fun StatusScreen() {
    val context = LocalContext.current
    val running by AsomService.running.collectOnMain()
    val activity by AsomService.activity.collectOnMain()
    val settings = remember { Settings(context) }
    var bootStart by remember { mutableStateOf(settings.bootStartEnabled) }
    val verbose by ServiceLocator.verboseMode.collectOnMain()
    val startError by AsomService.startError.collectOnMain()
    val ledgerDegraded by ServiceLocator.ledgerDegraded.collectOnMain()
    // Binder calls: read again when the daemon changes and when the owner returns from the system settings.
    val notificationsEnabled by rememberOnResume(running) { NotificationManagerCompat.from(context).areNotificationsEnabled() }
    val batteryRestricted by rememberOnResume(running) { isBatteryRestricted(context) }
    val startAsom = rememberStartAsom()
    val goTo = LocalOpenDest.current
    val canRunModels = ServiceLocator.engineSelection.native
    // Null until read: the first-run card must not flash at an owner who is set up.
    var setUp by remember { mutableStateOf<SetUp?>(null) }
    LaunchedEffect(Unit) {
        setUp = withContext(Dispatchers.IO) {
            SetUp(
                // A vault that cannot be read is a problem the Keys screen explains, not a first run.
                cloudKey = runCatching { ServiceLocator.vault.providersWithKeys().isNotEmpty() }.getOrDefault(true),
                localModel = canRunModels && ServiceLocator.engineSelection.engine.installedModels().isNotEmpty(),
            )
        }
    }

    Column(
        Modifier.fillMaxWidth().padding(AsomTokens.Space.S4).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3),
    ) {
        // §1.6: state = color + shape + label (never color alone).
        Text(
            text = if (running) {
                "${AsomTokens.StateGlyph.ACTIVE} daemon running"
            } else {
                "${AsomTokens.StateGlyph.INACTIVE} daemon stopped"
            },
            color = if (running) AsomTokens.Cyan else AsomTokens.Violet,
            style = MaterialTheme.typography.titleLarge,
        )
        if (running) {
            val activityText = when (val a = activity) {
                AsomService.Activity.Idle -> "idle"
                AsomService.Activity.Serving -> "serving a request…"
                is AsomService.Activity.Streaming -> "streaming via ${a.providerId}…"
            }
            Text(activityText, color = AsomTokens.OnSurfaceDim)
        }
        // §1.6: every warning carries a glyph and a label, never hue alone.
        startError?.let { Text("${AsomTokens.StateGlyph.FAILED} $it", color = AsomTokens.Violet) }
        if (setUp?.empty == true) {
            FirstRunCard(canRunModels, onAddKey = { goTo(Dest.Keys) }, onGetModel = { goTo(Dest.Models) })
        }
        if (running && !notificationsEnabled) {
            SettingsHint(
                "${AsomTokens.StateGlyph.WARNING} Notifications are off, so nothing outside this app shows that asom is running.",
                "Notification settings",
                "status_notifications",
            ) { openNotificationSettings(context) }
        }
        if (running && batteryRestricted) {
            SettingsHint(
                "${AsomTokens.StateGlyph.WARNING} Your phone may stop asom to save battery. If that happens, let it run in the background.",
                "Battery settings",
                "status_battery",
            ) { openBatterySettings(context) }
        }
        if (ledgerDegraded) {
            Text(
                "${AsomTokens.StateGlyph.WARNING} a ledger row could not be written — the ledger is incomplete",
                color = AsomTokens.Violet,
                style = MaterialTheme.typography.bodySmall,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            Button(onClick = startAsom, enabled = !running, modifier = Modifier.testTag("status_start")) {
                Text("Start")
            }
            OutlinedButton(onClick = { AsomService.stop(context) }, enabled = running, modifier = Modifier.testTag("status_stop")) {
                Text("Stop")
            }
        }

        MeshStatusRows()
        InfoRow("Endpoint", "http://${Asom.BIND_HOST}:${Asom.DEFAULT_PORT}")
        InfoRow("Version", Asom.VERSION)
        // No catalogue is ever fetched: the list is part of the app and changes with an update.
        InfoRow("Model list", "built in, ${ServiceLocator.catalogue.updatedAt.take(10)}")
        LocalEngineRows()

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                Text("Start on boot")
                Text("Off unless you turn it on. Nothing runs until you start it.", color = AsomTokens.OnSurfaceDim, style = MaterialTheme.typography.bodySmall)
            }
            Switch(
                checked = bootStart,
                onCheckedChange = {
                    bootStart = it
                    settings.bootStartEnabled = it
                },
            )
        }

        // §9 verbose mode. The subtitle states exactly what is and is not
        // stored, so the toggle can never overpromise: streamed responses are
        // forwarded, never buffered, so only their metadata is recorded.
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f)) {
                // §1.6: state carries a glyph and a label, never hue alone.
                Text(if (verbose) "${AsomTokens.StateGlyph.RECORDING} Verbose ledger mode — recording" else "Verbose ledger mode")
                Text(
                    "Default OFF. Stores request bodies and non-streamed response " +
                        "bodies on this device only, capped at ${BodySink.MAX_BODY_CHARS / 1024} KB " +
                        "each and purged after 24h. Streamed responses record metadata only — " +
                        "they are never buffered. Never exported, never uploaded.",
                    color = AsomTokens.OnSurfaceDim,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = verbose,
                onCheckedChange = { ServiceLocator.setVerboseMode(it) },
            )
        }

        // For testing with curl on a debug build. A release build never shows a token.
        if (BuildConfig.DEBUG) {
            Text("Debug build: this app's own bearer token", color = AsomTokens.OnSurfaceDim)
            SelectionContainer {
                Text(ServiceLocator.devToken, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** A warning with the one button that fixes it. */
@Composable
private fun SettingsHint(text: String, action: String, tag: String, onClick: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S1)) {
        Text(text, color = AsomTokens.Violet, style = MaterialTheme.typography.bodySmall)
        OutlinedButton(onClick = onClick, modifier = Modifier.testTag(tag)) { Text(action) }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, color = AsomTokens.OnSurfaceDim)
        Text(value)
    }
}

/** EngineInfo plus what is installed and what is loaded; in a build without the native library it says so plainly. */
@Composable
private fun LocalEngineRows() {
    val selection = ServiceLocator.engineSelection
    val info = selection.engine.describe()
    if (!selection.native) {
        InfoRow("Local engine", selection.status)
        return
    }
    InfoRow("Local engine", "${info.name} ${info.engineCommit.take(12)} · backend ${info.backend}")
    val models = remember { selection.engine.installedModels() }
    InfoRow("Installed models", if (models.isEmpty()) "none" else models.joinToString { it.id })
    InfoRow("Loaded model", models.firstOrNull { it.loaded }?.id ?: "none")
}

/** S3: what the mesh is doing, with shapes and words. Reading it never starts the mesh (the controller is built only on the first enable). */
@Composable
private fun MeshStatusRows() {
    val ui by ServiceLocator.mesh.ui.collectOnMain()
    val lend = ui.lend
    InfoRow("Use my devices", if (ui.meshOn) "${AsomTokens.StateGlyph.ACTIVE} on" else "${AsomTokens.StateGlyph.INACTIVE} off")
    if (ui.meshOn) {
        InfoRow("Peer listener", if (ui.boundAddresses.isEmpty()) "${AsomTokens.StateGlyph.INACTIVE} closed" else "${AsomTokens.StateGlyph.ACTIVE} ${ui.boundAddresses.joinToString()}")
        InfoRow("Lending", when (lend) {
            is xyz.mdhv.asom.mesh.android.LendDecision.Open -> "${AsomTokens.StateGlyph.ACTIVE} ${lend.why}"
            is xyz.mdhv.asom.mesh.android.LendDecision.Closed -> "${AsomTokens.StateGlyph.INACTIVE} ${lend.text}"
            null -> "${AsomTokens.StateGlyph.INACTIVE} off"
        })
        InfoRow("Paired devices", ui.peers.size.toString())
        ui.reconfirmWhy.forEach { Text("${AsomTokens.StateGlyph.WARNING} $it", color = AsomTokens.Violet, style = MaterialTheme.typography.bodySmall) }
    }
}
