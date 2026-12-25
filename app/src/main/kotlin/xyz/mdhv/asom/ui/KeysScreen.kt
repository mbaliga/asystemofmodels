package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.catalogue.ProviderEntry
import xyz.mdhv.asom.ui.theme.AsomTokens

/**
 * THE only key write path in the entire system (invariant §1.4): BYOK keys
 * are entered here, Keystore-wrapped by the vault, and never accepted or
 * returned by any API. Stored keys are never redisplayed.
 */
@Composable
fun KeysScreen() {
    var refresh by remember { mutableIntStateOf(0) }
    var keyed by remember { mutableStateOf(setOf<String>()) }
    var unreadable by remember { mutableStateOf(false) }

    LaunchedEffect(refresh) {
        val snapshot = withContext(Dispatchers.IO) {
            val readable = ServiceLocator.vault.isReadable()
            readable to ServiceLocator.vault.providersWithKeys().toSet()
        }
        unreadable = !snapshot.first
        keyed = snapshot.second
    }

    LazyColumn(
        Modifier.fillMaxWidth().padding(AsomTokens.Space.S4),
        verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3),
    ) {
        if (unreadable) {
            item { VaultUnreadableCard(onReset = { vaultIo({ refresh++ }) { ServiceLocator.vault.reset() } }) }
        }
        item {
            Text(
                "Your key from the provider's own website. It is encrypted, stays on this phone and is never shown again.",
                color = AsomTokens.OnSurfaceDim,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        items(ServiceLocator.catalogue.providers, key = { it.id }) { provider ->
            ProviderKeyCard(
                provider = provider,
                hasKey = provider.id in keyed,
                onChanged = { refresh++ },
            )
        }
    }
}

/**
 * The device Keystore lost the master key, so every stored ciphertext is
 * permanently undecryptable (§8). Saying "key stored" here would be a lie and
 * every route would fail with no explanation.
 */
@Composable
private fun VaultUnreadableCard(onReset: () -> Unit) {
    Card {
        Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S3), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            // §1.6: glyph + label, never hue alone.
            Text("${AsomTokens.StateGlyph.FAILED} vault unreadable", color = AsomTokens.Violet, style = MaterialTheme.typography.titleMedium)
            Text(
                "The device Keystore can no longer decrypt the stored keys. Clear the " +
                    "vault and re-enter each key — asom never transfers keys for you.",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = onReset) {
                Text("Clear vault")
            }
        }
    }
}

@Composable
private fun ProviderKeyCard(provider: ProviderEntry, hasKey: Boolean, onChanged: () -> Unit) {
    var draft by remember(provider.id) { mutableStateOf("") }

    Card {
        Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S3), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(provider.displayName, style = MaterialTheme.typography.titleMedium)
                // §1.6: shape + label + hue, never color alone.
                Text(
                    text = if (hasKey) "${AsomTokens.StateGlyph.ACTIVE} key stored" else "${AsomTokens.StateGlyph.INACTIVE} no key",
                    color = if (hasKey) AsomTokens.Cyan else AsomTokens.Violet,
                )
            }
            if (provider.trainsOnData) {
                Text("${AsomTokens.StateGlyph.WARNING} trains on your data", color = AsomTokens.Violet, style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text(if (hasKey) "Replace key" else "Enter key") },
                visualTransformation = PasswordVisualTransformation(),
                // Tells the keyboard not to learn or suggest from it.
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                Button(
                    onClick = {
                        val value = draft.trim() // a pasted key often brings a space
                        draft = ""
                        vaultIo(onChanged) { ServiceLocator.vault.storeKey(provider.id, value) }
                    },
                    enabled = draft.isNotBlank(),
                ) {
                    Text("Save")
                }
                if (hasKey) {
                    OutlinedButton(
                        onClick = { vaultIo(onChanged) { ServiceLocator.vault.deleteKey(provider.id) } },
                    ) {
                        Text("Delete")
                    }
                }
            }
        }
    }
}

/**
 * Runs vault I/O off the main thread, then notifies the UI. A Keystore or Room
 * failure must not escape the coroutine: [done] re-reads the vault, so the
 * screen shows what actually happened instead of the process dying.
 */
private fun vaultIo(done: () -> Unit, block: () -> Unit) {
    ServiceLocator.scope.launch {
        runCatching { block() }
        withContext(Dispatchers.Main) { done() }
    }
}
