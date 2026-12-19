package xyz.mdhv.asom.desktop.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation

/** Exact copy shared by the Devices screen, the Keys screen and the tests. */
object Copy {
    const val KEYS_INTRO =
        "Your own keys for cloud providers (bring your own key). You type them here and nowhere else. They stay on THIS node: they are never in the Ledger, a log, a trace, " +
            "a frame to a paired device, the local API or an export, and no other device can ask this one for a key."
    const val KEYS_ENTRY_LIMIT =
        "While you type, the window holds the text in memory that this program cannot overwrite until the window lets go of it; the vault copy is wiped after use. " +
            "This is a limit of the toolkit, not a defence."

    /** D-S3-13: the hardened launcher of the macOS plan (S-M3) is not built. */
    const val MACOS_S_M3 =
        "macOS: D-S3-13. The hardened launcher (S-M3) is not built. This app is not signed by a Team ID in this build, so code that runs as you and is injected into it could read what it holds, " +
            "including keys it has opened. Keys here are protected by a passphrase you type, not by the Keychain (the Keychain vault is not built)."
    const val WINDOWS_NOTE = "Windows: the keys are wrapped for your Windows account with DPAPI (user scope). A program that runs as you can ask Windows to unwrap them, so keys are entered only in this window, never over the control socket."
    const val LINUX_NOTE = "Linux: the keys are in one file in this node's data directory, encrypted with a passphrase (PBKDF2, 600000 rounds, then AES-GCM). `asom keys add` enters them through your own terminal; this screen is the other way in."
}

@Composable
fun KeysScreen(services: AppServices) {
    val m = services.meshModel
    LaunchedEffect(m) { m.ensureOpen() }
    KeysContent(m)
}

@Composable
fun KeysContent(m: MeshViewModel) = ScreenFrame("Keys") {
    if (m.demo) Text(DevicesCopy.DEMO_BANNER, style = HyleSeam.heading, modifier = Modifier.testTag("demo-banner"))
    Text(Copy.KEYS_INTRO, style = HyleSeam.body, modifier = Modifier.testTag("keys-intro"))
    val port = m.port
    val s = m.snap
    val k = m.keys
    if (port == null || k == null) {
        Text(m.unavailable ?: if (m.ready) "Keys are not available." else "Opening...", style = HyleSeam.body, modifier = Modifier.testTag("keys-unavailable"))
        return@ScreenFrame
    }
    when (s?.platform) {
        "macos" -> Text(Copy.MACOS_S_M3, style = HyleSeam.heading, modifier = Modifier.testTag("macos-sm3"))
        "windows" -> Text(Copy.WINDOWS_NOTE, style = HyleSeam.label, modifier = Modifier.testTag("platform-note"))
        "linux" -> Text(Copy.LINUX_NOTE, style = HyleSeam.label, modifier = Modifier.testTag("platform-note"))
        else -> {}
    }
    Text("Protection: ${k.protection}", style = HyleSeam.label, modifier = Modifier.testTag("keys-protection"))
    if (m.message.isNotEmpty()) Text("Refused: ${m.message}", style = HyleSeam.heading, modifier = Modifier.testTag("keys-message"))

    var pass by remember { mutableStateOf("") }
    val needPass = k.needsPassphrase && (!k.exists || k.locked)
    if (k.locked) {
        Text("The vault is locked. Type its passphrase to open it.", style = HyleSeam.body, modifier = Modifier.testTag("keys-locked"))
        OutlinedTextField(
            value = pass, onValueChange = { pass = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            label = { Text("Vault passphrase", style = HyleSeam.label) }, modifier = Modifier.fillMaxWidth().testTag("keys-pass-unlock"),
        )
        Button(onClick = { val p = pass.toCharArray(); pass = ""; m.act { unlockKeys(p) } }, enabled = pass.isNotEmpty(), modifier = Modifier.testTag("keys-unlock")) { Text("Unlock") }
    }
    Text("Stored keys (names only; a value is never shown)", style = HyleSeam.heading)
    if (k.names.isEmpty()) Text(if (k.locked) "locked" else "none", style = HyleSeam.body, modifier = Modifier.testTag("keys-none"))
    k.names.forEach { n ->
        Row(Modifier.testTag("key-$n"), horizontalArrangement = Arrangement.spacedBy(HyleSeam.space3), verticalAlignment = Alignment.CenterVertically) {
            ProvenanceBadge(ProvenanceKind.CLOUD)
            Text(n, style = HyleSeam.body, modifier = Modifier.testTag("key-name-$n"))
            OutlinedButton(onClick = { m.act { removeKey(n) } }, modifier = Modifier.testTag("key-remove-$n")) { Text("Remove") }
        }
    }
    if (!k.locked) {
        Column(Modifier.fillMaxWidth().border(HyleSeam.borderThin, HyleSeam.hairline).padding(HyleSeam.space3), verticalArrangement = Arrangement.spacedBy(HyleSeam.space2)) {
            Text("Add a key", style = HyleSeam.heading)
            var name by remember { mutableStateOf("") }
            var key by remember { mutableStateOf("") }
            OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Name (letters, digits, . _ -)", style = HyleSeam.label) }, modifier = Modifier.fillMaxWidth().testTag("keys-name"))
            OutlinedTextField(
                value = key, onValueChange = { key = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                label = { Text("Key", style = HyleSeam.label) }, modifier = Modifier.fillMaxWidth().testTag("keys-key"),
            )
            if (needPass) OutlinedTextField(
                value = pass, onValueChange = { pass = it }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                label = { Text(if (k.exists) "Vault passphrase" else "New vault passphrase", style = HyleSeam.label) }, modifier = Modifier.fillMaxWidth().testTag("keys-pass"),
            )
            Text(Copy.KEYS_ENTRY_LIMIT, style = HyleSeam.label, modifier = Modifier.testTag("keys-limit"))
            Button(
                onClick = {
                    val n = name; val kk = key.toCharArray(); val pp = pass.takeIf { it.isNotEmpty() }?.toCharArray()
                    key = ""; pass = ""; name = ""
                    m.act { addKey(n, kk, pp) }
                },
                enabled = name.isNotBlank() && key.isNotEmpty() && (!needPass || pass.isNotEmpty()),
                modifier = Modifier.testTag("keys-add"),
            ) { Text("Store the key on this node") }
        }
    }
}
