package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.contract.PairingStatusCode
import xyz.mdhv.asom.pairing.PairingEntity
import xyz.mdhv.asom.ui.theme.AsomTokens

/**
 * The Hotspot tab (§5.7): paired apps, live status, immediate revocation —
 * the server checks the store per request, so revoke takes effect on the
 * next call.
 */
@Composable
fun HotspotScreen() {
    val pairings by remember { ServiceLocator.pairingDb.dao().observeAll() }
        .collectOnMain(initial = emptyList())

    if (pairings.isEmpty()) {
        Text(
            "No paired apps yet. Open an app that can use asom and choose asom there. Its request appears here for you to approve.",
            Modifier.padding(AsomTokens.Space.S4),
            color = AsomTokens.OnSurfaceDim,
        )
        return
    }

    LazyColumn(
        Modifier.fillMaxWidth().padding(AsomTokens.Space.S4),
        verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3),
    ) {
        items(pairings, key = { it.packageName + it.certHash }) { pairing ->
            PairingCard(pairing)
        }
    }
}

@Composable
private fun PairingCard(pairing: PairingEntity) {
    val registry = ServiceLocator.pairingRegistry

    Card {
        Column(Modifier.fillMaxWidth().padding(AsomTokens.Space.S3), verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S1)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(pairing.label, style = MaterialTheme.typography.titleMedium)
                // §1.6: shape + label + hue.
                when (pairing.status) {
                    PairingStatusCode.PAIRED -> Text("${AsomTokens.StateGlyph.ACTIVE} paired", color = AsomTokens.Cyan)
                    PairingStatusCode.PENDING -> Text("${AsomTokens.StateGlyph.PENDING} pending", color = AsomTokens.Violet)
                    PairingStatusCode.REVOKED -> Text("${AsomTokens.StateGlyph.FAILED} revoked", color = AsomTokens.Violet)
                    else -> Text("${AsomTokens.StateGlyph.INACTIVE} unknown", color = AsomTokens.OnSurfaceDim)
                }
            }
            Text(pairing.packageName, style = MaterialTheme.typography.bodySmall)
            Text(
                "cert ${pairing.certHash.take(16)}…",
                style = MaterialTheme.typography.bodySmall,
                color = AsomTokens.OnSurfaceDim,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(AsomTokens.Space.S2)) {
                if (pairing.status == PairingStatusCode.PAIRED) {
                    OutlinedButton(onClick = {
                        ServiceLocator.scope.launch {
                            registry.revoke(pairing.packageName, pairing.certHash)
                        }
                    }) {
                        Text("Revoke")
                    }
                }
                OutlinedButton(onClick = {
                    ServiceLocator.scope.launch {
                        registry.remove(pairing.packageName, pairing.certHash)
                    }
                }) {
                    Text("Remove")
                }
            }
        }
    }
}
