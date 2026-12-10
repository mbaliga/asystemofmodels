package xyz.mdhv.asom.desktop.ui

import xyz.mdhv.asom.desktop.mesh.AdvisorView
import xyz.mdhv.asom.desktop.mesh.DecisionView
import xyz.mdhv.asom.desktop.mesh.EndpointView
import xyz.mdhv.asom.desktop.mesh.InferView
import xyz.mdhv.asom.desktop.mesh.KeysView
import xyz.mdhv.asom.desktop.mesh.ManifestView
import xyz.mdhv.asom.desktop.mesh.MeshPort
import xyz.mdhv.asom.desktop.mesh.MeshSnapshot
import xyz.mdhv.asom.desktop.mesh.NetKindLabel
import xyz.mdhv.asom.desktop.mesh.NetworkView
import xyz.mdhv.asom.desktop.mesh.PairShown
import xyz.mdhv.asom.desktop.mesh.PairingView
import xyz.mdhv.asom.desktop.mesh.PeerView
import xyz.mdhv.asom.desktop.mesh.QrText

/**
 * A port with made-up data, used ONLY for the screenshots (`--render-screens <dir> --s3`) and the screen tests. Every screen built over it prints the SYNTHETIC banner. It opens no socket,
 * reads no identity and pairs nothing: an act just answers "ok".
 */
open class DemoMeshPort(private val platform: String = "linux", private val enabled: Boolean = true) : MeshPort {
    override fun snapshot(): MeshSnapshot = MeshSnapshot(
        enabled = enabled, nodeTag = if (enabled) "DEMO-0000-0000-0000" else null, hostLabel = "shared-uid", platform = platform, keyStorage = "file",
        lender = "OFF", engine = false, port = 11436, listenerOpen = false, listenerReason = null, bound = emptyList(),
        gate = if (platform == "windows") "RULE_MISSING" else "open", gateDetail = if (platform == "windows") "no rule with the printed scopes for Ethernet" else null,
        networks = listOf(
            NetworkView("demo:eth", "Ethernet (demo)", NetKindLabel.ETHERNET, listOf("192.0.2.10"), "MATCH", true),
            NetworkView("demo:wifi", "Wi-Fi (demo)", NetKindLabel.WIFI, listOf("198.51.100.7"), "CHANGED", true),
            NetworkView("demo:cell", "Cellular (demo)", NetKindLabel.CELLULAR, listOf("203.0.113.9"), "NONE", false),
        ),
        peers = listOf(
            PeerView(
                "DEMO-AAAA", "demo-studio", "PAIRED", "macos", listOf("state"), borrow = true,
                endpoints = listOf(EndpointView("192.0.2.20", 11436, "qr", "lan"), EndpointView("192.0.2.20", 11436, "hello", "lan"), EndpointView("192.0.2.21", 11436, "user", "lan")),
            ),
        ),
        pairing = PairingView("AWAIT_TYPED_CODE", "displayer", null, null, null),
        advisor = AdvisorView("unavailable", "demo-model"), trace = false,
        weakHost = if (platform == "linux") "unknown" else null,
        decisions = listOf(
            DecisionView(1_700_000_000_000, "local", "this device", "demo-model", 200, 412),
            DecisionView(1_700_000_001_000, "peer", "peer", "demo-model", 200, 903),
            DecisionView(1_700_000_002_000, "cloud", "cloud demo-provider", "demo-cloud-model", 200, 1_540),
        ),
    )

    fun shownDemo(): PairShown = PairShown("asom-pair:DEMO-NOT-A-REAL-LINK", 0L, QrText.modules("asom-pair:DEMO-NOT-A-REAL-LINK"))

    override fun enable() = "ok"
    override fun disable() = "ok"
    override fun confirmNetwork(ifaceId: String) = "ok"
    override fun unconfirmNetwork(ifaceId: String) {}
    override fun setLending(on: Boolean) = "ok"
    override fun pairShow(): PairShown = shownDemo()
    override fun pairJoin(link: String) = "ok"
    override fun typeCode(code: String) = "ok"
    override fun approveJoin(approve: Boolean) = "ok"
    override fun cancelPairing() {}
    override fun setPeerBoxes(peerTag: String, borrow: Boolean, lend: Boolean, showState: Boolean) = "ok"
    override fun suspendPeer(peerTag: String) = "ok"
    override fun restorePeer(peerTag: String) = "ok"
    override fun revokePeer(peerTag: String) = "ok"
    override fun forgetPeer(peerTag: String) = "ok"
    override fun addEndpoint(peerTag: String, address: String, port: Int) = "ok"
    override fun manifestView() = ManifestView(false, null, "no manifest: this node has no verified benchmark (S2 verify run) to claim; nothing is served")
    override fun shareManifest(peerTag: String) = "ok"
    override fun advisor(model: String?) = AdvisorView(if (model == null) "off" else "unavailable", model)
    override fun keys() = KeysView(true, false, platform != "windows", listOf("demo-provider-key"), if (platform == "windows") "Windows DPAPI, this user account only (not the machine scope)" else "passphrase (PBKDF2, 600000 rounds, AES-GCM), file in this node's data directory")
    override fun addKey(name: String, key: CharArray, passphrase: CharArray?): String { key.fill('\u0000'); passphrase?.fill('\u0000'); return "ok" }
    override fun removeKey(name: String) = "ok"
    override fun unlockKeys(passphrase: CharArray?): String { passphrase?.fill('\u0000'); return "ok" }
    override fun infer(model: String, prompt: String, maxTokens: Int, onText: (String) -> Unit): InferView { onText("demo answer"); return InferView(200, "peer", null) }
}
