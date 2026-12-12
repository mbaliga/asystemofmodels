package xyz.mdhv.asom.desktop.mesh

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.mesh.net.Destination
import xyz.mdhv.asom.mesh.trust.Scope

/**
 * What the Compose app (and any in-process shell) sees of a [MeshService]: plain data, no core types, no secrets. The Devices and Keys screens are
 * written against [MeshPort], so they are tested with a fake and run on this class. Everything here runs IN-PROCESS: on Windows this is the only
 * place a trust-raising act exists (the control socket refuses them there, D-S3-14), and the confirmation is the owner's click in the window.
 *
 * Secrets: a vault key or passphrase goes from the screen's text field into the vault and is wiped; nothing here logs, stores or returns one.
 */
interface MeshPort {
    fun snapshot(): MeshSnapshot
    fun enable(): String
    fun disable(): String
    fun confirmNetwork(ifaceId: String): String
    fun unconfirmNetwork(ifaceId: String)
    fun setLending(on: Boolean): String
    fun pairShow(): PairShown
    fun pairJoin(link: String): String
    fun typeCode(code: String): String
    fun approveJoin(approve: Boolean): String
    fun cancelPairing()
    fun setPeerBoxes(peerTag: String, borrow: Boolean, lend: Boolean, showState: Boolean): String
    fun suspendPeer(peerTag: String): String
    fun restorePeer(peerTag: String): String
    fun revokePeer(peerTag: String): String
    fun forgetPeer(peerTag: String): String
    fun addEndpoint(peerTag: String, address: String, port: Int): String
    fun manifestView(): ManifestView
    fun shareManifest(peerTag: String): String
    fun advisor(model: String?): AdvisorView
    fun keys(): KeysView
    fun addKey(name: String, key: CharArray, passphrase: CharArray?): String
    fun removeKey(name: String): String
    fun unlockKeys(passphrase: CharArray?): String

    /** Runs one chat request through the router ("Use my devices"): this machine, a paired peer or a cloud member, whichever the router picks. [onText] gets the answer's text as it streams. */
    fun infer(model: String, prompt: String, maxTokens: Int, onText: (String) -> Unit): InferView
}

/** [servedBy] is `this device`, `peer` or `cloud <provider>`; [error] is a typed word or a short sentence, never the prompt. */
data class InferView(val status: Int, val servedBy: String, val error: String?)

enum class NetKindLabel(val label: String) { WIFI("Wi-Fi"), ETHERNET("Ethernet"), OVERLAY("overlay"), CELLULAR("cellular"), LOOPBACK("loopback"), OTHER("other") }

data class NetworkView(val id: String, val name: String, val kind: NetKindLabel, val addresses: List<String>, val confirmation: String, val confirmable: Boolean)

data class EndpointView(val address: String, val port: Int, val source: String, val via: String)

data class PeerView(
    val tag: String,
    /** What the peer calls itself. Always shown as self-reported. */
    val alias: String,
    val status: String,
    val platform: String,
    /** The owner granted this peer these scopes on this device (`infer` = may use my compute, `state` = may see my status, `manifest`). */
    val inbound: List<String>,
    /** Requests from this device's apps may be routed to the peer ("I borrow"). */
    val borrow: Boolean,
    val endpoints: List<EndpointView>,
)

data class PairingView(val state: String, val role: String, val sas: String?, val detail: String?, val peerTag: String?)

data class PairShown(val link: String, val expiresAtMs: Long, val modules: List<BooleanArray>)

data class AdvisorView(val state: String, val model: String?)

data class ManifestView(val available: Boolean, val bodyDigest: String?, val note: String)

data class DecisionView(val ts: Long, val egress: String, val servedBy: String, val model: String, val status: Int, val latencyMs: Long)

data class KeysView(val exists: Boolean, val locked: Boolean, val needsPassphrase: Boolean, val names: List<String>, val protection: String)

data class MeshSnapshot(
    val enabled: Boolean,
    val nodeTag: String?,
    /** `dedicated-user`, `shared-uid` or `foreground`: how this node runs, self-reported to peers. */
    val hostLabel: String,
    val platform: String,
    val keyStorage: String,
    val lender: String,
    val engine: Boolean,
    val port: Int,
    val listenerOpen: Boolean,
    val listenerReason: String?,
    val bound: List<String>,
    /** `open`, or the code of the host condition that keeps the listener closed (Windows: no matching firewall rule, network not Private). */
    val gate: String,
    val gateDetail: String?,
    val networks: List<NetworkView>,
    val peers: List<PeerView>,
    val pairing: PairingView?,
    val advisor: AdvisorView,
    val trace: Boolean,
    /** Linux only: `absent`, `present`, `unknown`; null elsewhere. */
    val weakHost: String?,
    val decisions: List<DecisionView>,
) {
    /** The role line of the Status screen. */
    val role: String
        get() = when {
            !enabled -> "mesh off"
            lender == "SERVING" || lender == "DRAINING" -> "lender and borrower"
            else -> "borrower (not lending)"
        }
}

class MeshFacade(
    private val svc: MeshService,
    /** The read-only nftables listing, only called on Linux and at most every 10 s. Null result is `unknown`. */
    private val nft: () -> String? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) : MeshPort {
    private val isLinux = svc.platformId == "linux"
    private var weakCache: Pair<Long, String>? = null

    private fun <T> refuse(block: () -> T, fallback: (String) -> T): T = try {
        block()
    } catch (e: MeshRefused) {
        fallback(e.code)
    } catch (e: IllegalArgumentException) {
        fallback("BAD_REQUEST")
    } catch (e: IllegalStateException) {
        fallback(e.message?.take(80) ?: "REFUSED")
    }

    private fun word(block: () -> JsonObject): String = refuse({ block(); "ok" }) { it }

    override fun snapshot(): MeshSnapshot {
        val st = svc.status()
        val l = st["listener"] as? JsonObject
        val n = svc.node
        val states = svc.confirmationStates()
        val nets = svc.listInterfaces().map { i ->
            NetworkView(
                i.id, i.name, runCatching { NetKindLabel.valueOf(i.kind.name) }.getOrDefault(NetKindLabel.OTHER), i.addresses, states[i.id] ?: "NONE",
                i.kind.name in setOf("WIFI", "ETHERNET", "OVERLAY"),
            )
        }
        val peers = svc.peers().map { p ->
            val eps = n?.endpointsOf(p.pin).orEmpty().map { EndpointView(it.addr, it.port, it.source.wire, it.via) }
            PeerView(p.pin.nodeTag, p.label.filter { !it.isISOControl() }.take(32), p.status, p.platform, p.inbound, p.route, eps)
        }
        val h = svc.pairingHandle
        val adv = svc.borrow.advisorStatus()
        val decisions = runCatching { svc.borrow.routeLog(20).map(::decision) }.getOrDefault(emptyList())
        return MeshSnapshot(
            enabled = svc.enabled, nodeTag = n?.pin?.nodeTag, hostLabel = svc.paths.mode.label, platform = svc.platformId, keyStorage = svc.keyStorageWire(),
            lender = svc.runtime.fsm.state.name, engine = (st["engine"] as? JsonPrimitive)?.content == "true", port = svc.config.meshPort,
            listenerOpen = (l?.get("open") as? JsonPrimitive)?.content == "true", listenerReason = (l?.get("reason") as? JsonPrimitive)?.content?.takeIf { it != "null" },
            bound = (l?.get("bound") as? kotlinx.serialization.json.JsonArray).orEmpty().map { (it as JsonPrimitive).content },
            gate = (l?.get("gate") as? JsonPrimitive)?.content ?: "open", gateDetail = (l?.get("gateDetail") as? JsonPrimitive)?.content,
            networks = nets, peers = peers,
            pairing = h?.let { PairingView(it.state, it.role, it.sas, it.detail, it.peer?.nodeTag) },
            advisor = AdvisorView((adv["state"] as? JsonPrimitive)?.content ?: "off", (adv["model"] as? JsonPrimitive)?.content?.takeIf { it != "null" }),
            trace = svc.borrow.traceActive(), weakHost = weakHost(), decisions = decisions,
        )
    }

    private fun weakHost(): String? {
        if (!isLinux) return null
        val now = clock()
        weakCache?.let { (at, v) -> if (now - at < 10_000) return v }
        val v = WeakHost.check(runCatching { nft() }.getOrNull(), svc.config.meshPort).wire
        weakCache = now to v
        return v
    }

    private fun decision(line: String): DecisionView {
        val r = JsonlLedgerSink.JSON.decodeFromString(RouteRecord.serializer(), line)
        val by = when (r.egress) {
            Egress.PEER -> "peer"
            Egress.CLOUD -> "cloud ${r.servedProvider ?: ""}".trim()
            else -> "this device"
        }
        return DecisionView(r.ts, r.egress.wire, by, r.servedModel ?: r.requestedModel, r.status, r.latencyMs)
    }

    override fun enable(): String = word { svc.meshEnable() }
    override fun disable(): String = word { svc.meshDisable() }
    override fun confirmNetwork(ifaceId: String): String = word { svc.confirmNetwork(ifaceId) }
    override fun unconfirmNetwork(ifaceId: String) = svc.unconfirmNetwork(ifaceId)
    override fun setLending(on: Boolean): String = word { svc.setLending(on) }

    override fun pairShow(): PairShown {
        val w = svc.openPairing()
        return PairShown(w.qr, w.expiresAtMs, QrText.modules(w.qr))
    }

    override fun pairJoin(link: String): String = refuse({ svc.joinPairing(link.trim()); "ok" }) { it }

    override fun typeCode(code: String): String = refuse({ svc.approvePairing(code.trim(), true); "ok" }) { it }

    override fun approveJoin(approve: Boolean): String = refuse({ svc.approvePairing(null, approve); if (!approve) svc.cancelPairing(); "ok" }) { it }

    override fun cancelPairing() = svc.cancelPairing()

    /** The three boxes after a pairing (T5): none is on by default. [lend] grants `infer`, [showState] grants `state`; [borrow] turns routing to the peer on. */
    override fun setPeerBoxes(peerTag: String, borrow: Boolean, lend: Boolean, showState: Boolean): String = word {
        val scopes = buildSet { if (lend) add(Scope.INFER); if (showState) add(Scope.STATE) }
        // the manifest scope is never changed here: it is shared only by a view-first approval of the digest
        val keep = svc.peers().firstOrNull { it.pin.nodeTag == peerTag }?.inbound.orEmpty().filter { it == Scope.MANIFEST.wire }.mapNotNull { w -> Scope.entries.firstOrNull { it.wire == w } }
        svc.setScopesExact(peerTag, scopes + keep, borrow)
    }

    override fun suspendPeer(peerTag: String): String = word { svc.suspend(peerTag) }
    override fun restorePeer(peerTag: String): String = word { svc.restore(peerTag) }
    override fun revokePeer(peerTag: String): String = word { svc.revoke(peerTag) }
    override fun forgetPeer(peerTag: String): String = word { svc.forget(peerTag) }

    override fun addEndpoint(peerTag: String, address: String, port: Int): String = refuse({
        val pin = svc.resolvePeer(peerTag)
        val n = svc.node ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        when (val d = n.addUserEndpoint(pin, address.trim(), port)) {
            Destination.Eligible -> "ok"
            is Destination.Refused -> d.code
        }
    }) { it }

    override fun manifestView(): ManifestView = refuse({
        val j = svc.manifestShow()
        ManifestView((j["available"] as? JsonPrimitive)?.content == "true", (j["bodyDigest"] as? JsonPrimitive)?.content?.takeIf { it != "null" }, (j["note"] as? JsonPrimitive)?.content.orEmpty())
    }) { ManifestView(false, null, it) }

    override fun shareManifest(peerTag: String): String = word { svc.manifestShare(peerTag) }

    override fun advisor(model: String?): AdvisorView {
        val j = if (model == null) svc.borrow.advisorOff() else svc.borrow.advisorOn(model)
        return AdvisorView((j["state"] as? JsonPrimitive)?.content ?: "off", (j["model"] as? JsonPrimitive)?.content?.takeIf { it != "null" })
    }

    override fun keys(): KeysView {
        val v = svc.vault
        val exists = v.exists()
        val names = if (exists && (!v.locked || !v.needsPassphrase)) runCatching { v.names() }.getOrDefault(emptyList()) else emptyList()
        val prot = (v as? xyz.mdhv.asom.desktop.vault.OsKeyVault)?.protection ?: if (v.needsPassphrase) "passphrase (PBKDF2, 600000 rounds, AES-GCM), file in this node's data directory" else "operating system"
        return KeysView(exists, v.locked && v.needsPassphrase, v.needsPassphrase, names, prot)
    }

    override fun addKey(name: String, key: CharArray, passphrase: CharArray?): String {
        try {
            val v = svc.vault
            val noPass = passphrase == null || passphrase.isEmpty()
            if (!v.exists()) {
                if (v.needsPassphrase && noPass) return "PASSPHRASE_REQUIRED"
                v.create(passphrase ?: CharArray(0))
            } else if (v.locked) {
                if (v.needsPassphrase && noPass) return "LOCKED"
                v.unlock(passphrase ?: CharArray(0))
            }
            v.add(name, key)
            return "ok"
        } catch (e: IllegalArgumentException) {
            return "BAD_REQUEST"
        } catch (e: xyz.mdhv.asom.desktop.vault.VaultException) {
            return "VAULT_REFUSED"
        } finally {
            key.fill('\u0000')
            passphrase?.fill('\u0000')
        }
    }

    override fun removeKey(name: String): String = try {
        if (svc.vault.remove(name)) "ok" else "NO_SUCH_KEY"
    } catch (e: xyz.mdhv.asom.desktop.vault.VaultException) {
        "VAULT_REFUSED"
    }

    override fun unlockKeys(passphrase: CharArray?): String = try {
        svc.vault.unlock(passphrase ?: CharArray(0))
        "ok"
    } catch (e: xyz.mdhv.asom.desktop.vault.VaultException) {
        "VAULT_REFUSED"
    } finally {
        passphrase?.fill('\u0000')
    }

    override fun infer(model: String, prompt: String, maxTokens: Int, onText: (String) -> Unit): InferView {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("model", JsonPrimitive(model)); put("stream", JsonPrimitive(true)); put("max_tokens", JsonPrimitive(maxTokens))
            put("messages", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.buildJsonObject { put("role", JsonPrimitive("user")); put("content", JsonPrimitive(prompt)) }) })
        }
        val pending = StringBuilder()
        fun drain(final: Boolean) {
            while (true) {
                val nl = pending.indexOf("\n")
                if (nl < 0 && !(final && pending.isNotEmpty())) break
                val line = if (nl < 0) pending.toString().also { pending.setLength(0) } else pending.substring(0, nl).also { pending.delete(0, nl + 1) }
                if (!line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]" || payload.isEmpty()) continue
                val text = runCatching {
                    val o = xyz.mdhv.asom.desktop.json.StrictJson.parse(payload) as? JsonObject
                    ((((o?.get("choices") as? kotlinx.serialization.json.JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject)?.get("content") as? JsonPrimitive)?.content
                }.getOrNull()
                if (!text.isNullOrEmpty()) onText(text)
            }
        }
        return try {
            val res = svc.borrow.infer("local-uid:app", body) { pending.append(String(it, Charsets.UTF_8)); drain(false) }
            drain(true)
            val by = res.headers["X-Asom-Served-By"]?.let { h -> if (h.startsWith("peer:")) "peer" else if (h.startsWith("cloud")) "cloud " + h.substringAfter(':').substringBefore('/') else "this device" } ?: when (res.record.egress) {
                Egress.PEER -> "peer"; Egress.CLOUD -> "cloud ${res.record.servedProvider ?: ""}".trim(); else -> "this device"
            }
            InferView(res.status, by, res.errorMessage)
        } catch (e: MeshRefused) {
            InferView(503, "-", e.code)
        } catch (e: IllegalArgumentException) {
            InferView(400, "-", "BAD_REQUEST")
        }
    }
}
