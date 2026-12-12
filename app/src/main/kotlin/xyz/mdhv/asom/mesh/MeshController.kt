package xyz.mdhv.asom.mesh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import xyz.mdhv.asom.Settings
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.ledger.LedgerDao
import xyz.mdhv.asom.mesh.android.AndroidMeshInputs
import xyz.mdhv.asom.mesh.android.AndroidMeshNode
import xyz.mdhv.asom.mesh.android.AndroidMeshNodeFactory
import xyz.mdhv.asom.mesh.android.AndroidNikStore
import xyz.mdhv.asom.mesh.android.AndroidSituationProbe
import xyz.mdhv.asom.mesh.android.EngineFacts
import xyz.mdhv.asom.mesh.android.LendDecision
import xyz.mdhv.asom.mesh.android.LendGate
import xyz.mdhv.asom.mesh.android.LendInputs
import xyz.mdhv.asom.mesh.android.LendSettings
import xyz.mdhv.asom.mesh.android.MeshSnapshotSource
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.NetworkConfirmations
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.node.LenderPolicy
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.PairingHandle
import xyz.mdhv.asom.mesh.node.PeerInfo
import xyz.mdhv.asom.mesh.session.ServingView
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.meshrouter.AppPolicy
import xyz.mdhv.asom.meshrouter.ClaimKey
import xyz.mdhv.asom.meshrouter.FileKey
import xyz.mdhv.asom.meshrouter.FileKind
import xyz.mdhv.asom.meshrouter.MeshNodePeerExecutor
import xyz.mdhv.asom.meshrouter.PeerAlias
import xyz.mdhv.asom.meshrouter.PerfPrior
import xyz.mdhv.asom.meshrouter.PriorSources
import xyz.mdhv.asom.meshrouter.SelfSituation
import xyz.mdhv.asom.meshrouter.DeviceClass
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.server.MeshRuntime

/** What the Devices, Lend and Status screens read. Rebuilt by [MeshController.refresh]; never carries a key or a token. */
data class MeshUi(
    val meshOn: Boolean = false,
    val nodeEnabled: Boolean = false,
    val ifaces: List<Iface> = emptyList(),
    val confirmedIfaceIds: Set<String> = emptySet(),
    val reconfirmWhy: List<String> = emptyList(),
    val peers: List<PeerInfo> = emptyList(),
    val boundAddresses: List<String> = emptyList(),
    val lend: LendDecision? = null,
    val pairingQr: String? = null,
    val pairingExpiresAtMs: Long = 0,
    val pairingState: String? = null,
    val pairingSas: String? = null,
    val keyStorage: String? = null,
    val message: String? = null,
)

/**
 * The phone's mesh, in one place (S3 brief C). Built lazily the FIRST time the owner turns "Use my devices" on: only then is the Keystore NIK generated (MESH_CORE
 * erratum 5) and the node constructed. With the switch off nothing here runs: no key, no node, no listener, no dial.
 *
 * The node is enabled only while it has a reason ([LendGate] open, or at least one app uses the mesh for borrowing) AND a confirmed, unchanged network; otherwise it is
 * disabled and the listener does not exist. [reevaluate] is local state only (it never dials and never sends); the FGS calls it every few seconds.
 */
class MeshController(
    private val ctx: Context,
    private val settings: Settings,
    private val ledgerDao: () -> LedgerDao,
    private val engine: () -> LocalEngine,
    private val catalogue: () -> Catalogue,
    private val onLedgerDegraded: () -> Unit,
) {
    private val built = AtomicReference<Built?>(null)
    private val _ui = MutableStateFlow(MeshUi(meshOn = settings.meshEnabled))
    val ui: StateFlow<MeshUi> get() = _ui

    /** The Lend screen is the frontmost UI (PF mode): lending by hand lasts only while it is. */
    @Volatile var lendScreenFront: Boolean = false

    @Volatile private var pairingOpenUntilMs: Long = 0
    @Volatile private var lastReconfirmNotified: Boolean = false
    private val aliasKey: ByteArray by lazy {
        val p = ctx.getSharedPreferences("asom-mesh-alias", Context.MODE_PRIVATE)
        val existing = p.getString("k", null)
        if (existing != null) android.util.Base64.decode(existing, android.util.Base64.NO_WRAP) else ByteArray(32).also {
            SecureRandom().nextBytes(it)
            p.edit().putString("k", android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)).apply()
        }
    }

    private class Built(val mesh: AndroidMeshNode, val snapshots: MeshSnapshotSource, val probe: AndroidSituationProbe, val peerExec: MeshNodePeerExecutor)

    val node: MeshNode? get() = built.get()?.mesh?.node

    /**
     * The runtime the server uses for apps whose toggle is on. It exists from the start (the server config is built once, when the FGS starts) and delegates to the
     * node that is built the first time the owner turns the mesh on; while the mesh is off, or no node exists, `meshOn()` is false and the server takes the unchanged
     * S2 path for every request. The tie key needs the NIK pin: it is read here only if the NIK already exists (a first-ever enable takes effect for the tie key at the
     * next service start; placement is correct without it, only the tie-break between equal peers is then not randomised per requester).
     */
    val runtime: MeshRuntime by lazy {
        val clock = Clock { System.nanoTime() / 1_000_000 }
        MeshRuntime(
            peerExecutor = object : xyz.mdhv.asom.meshrouter.PeerExecutor {
                private fun inner() = built.get()?.peerExec
                override fun describe(nodeId: String, callerPkg: String) = inner()?.describe(nodeId, callerPkg)
                override suspend fun execute(ctx: xyz.mdhv.asom.meshrouter.AttemptCtx) =
                    inner()?.execute(ctx) ?: xyz.mdhv.asom.meshrouter.ExecResult.Failed("PEER_UNREACHABLE", 502, contentLeft = false)
                override suspend fun probe(ctx: xyz.mdhv.asom.meshrouter.AttemptCtx) = inner()?.probe(ctx) ?: false
            },
            nodeSnapshot = { cloud, _ -> (built.get() ?: error("the mesh is off")).let { it.snapshots.snapshot(cloud, engine().hasLocalEngine) } },
            apps = { pkg -> appPolicy(pkg) },
            clock = clock,
            ownNikPin = runCatching { AndroidNikStore().openIfPresent()?.pin }.getOrNull(),
            peerModels = { _ -> built.get()?.snapshots?.offeredModels().orEmpty() },
            meshOn = { settings.meshEnabled && built.get()?.mesh?.node?.enabled == true },
        )
    }

    /** A second engine instance would need its own RAM guard check (S3_PLAN 4.5). This phone has one engine handle, so the advisor is shown unavailable. */
    val advisorAvailable: Boolean get() = false

    // ------------------------------------------------------------------------------------------------------------------------ switch

    /** The owner turns "Use my devices" on. Generates the NIK on the first call. Returns an error text, or null. */
    @Synchronized fun enableMesh(): String? {
        return try {
            ensureBuilt()
            settings.meshEnabled = true
            refresh()
            null
        } catch (e: Exception) {
            settings.meshEnabled = false
            "could not create the device key: ${e.javaClass.simpleName}"
        }
    }

    /** Process start with the switch already on (the FGS calls this): rebuild the node from the existing Keystore NIK; never creates one. */
    @Synchronized fun resume() {
        if (!settings.meshEnabled) return
        try {
            if (AndroidNikStore().exists()) ensureBuilt()
        } catch (_: Exception) {
            say("The device key could not be opened.")
        }
        reevaluate()
    }

    /** The FGS stopped: the node (and its listener) must not outlive the daemon. The owner's switches are left as they are. */
    @Synchronized fun suspend() {
        built.get()?.mesh?.node?.let { if (it.enabled) it.disable() }
        refresh()
    }

    @Synchronized fun disableMesh() {
        settings.meshEnabled = false
        settings.lending = false
        built.get()?.mesh?.node?.let { if (it.enabled) it.disable() }
        pairingOpenUntilMs = 0
        refresh()
    }

    private fun ensureBuilt(): Built {
        built.get()?.let { return it }
        val nik = AndroidNikStore().openOrCreate()
        val probe = AndroidSituationProbe(ctx, lending = { lendOpen() }, engine = { facts() })
        val lenderPolicy = LenderPolicy { servingView(probe) }
        val lender = LocalEngineLender(engine, catalogue)
        val mesh = AndroidMeshNodeFactory.build(
            AndroidMeshInputs(
                context = ctx, deviceName = settings.deviceName, nik = nik, ledgerDao = ledgerDao(), engine = lender, lenderPolicy = lenderPolicy, situation = probe,
                serveWhileLocked = { settings.serveWhileLocked }, overlaySelected = { settings.overlaySelected }, onLedgerDegraded = onLedgerDegraded,
            ),
        )
        val snapshots = MeshSnapshotSource(
            node = mesh.node, selfFiles = { selfFiles() }, selfPriors = { selfPriors() }, selfSituation = { selfSituation(probe) },
            platformOf = { null }, monoMs = { System.nanoTime() / 1_000_000 },
        )
        val peerExec = MeshNodePeerExecutor(mesh.node, { pkg, pin -> PeerAlias.of(aliasKey, pkg, pin.nodeId) })
        return Built(mesh, snapshots, probe, peerExec).also { built.set(it) }
    }

    // ------------------------------------------------------------------------------------------------------------------------ policy

    /** Per-app "Use my devices", default OFF; "Never use the cloud" default OFF. The global switch gates everything. */
    fun appPolicy(pkg: String): AppPolicy = AppPolicy(
        pkg, meshAllowed = settings.meshEnabled && settings.appUsesMesh(pkg), cloudBanned = settings.appNeverCloud(pkg), deviceOnly = false,
        allowMeshOnMetered = false, neverCloudWhenDevicesCanAnswer = false,
    )

    private fun lendSettings() = LendSettings(
        lending = settings.lending && lendScreenFront, whileCharging = settings.lendWhileCharging, serveWhileLocked = settings.serveWhileLocked, acknowledgedT9 = settings.ackT9,
    )

    private fun lendInputs(b: Built): LendInputs {
        val charging = b.probe.read().charging
        return LendInputs(
            charging = charging, confirmedNetwork = b.mesh.confirmations.all().isNotEmpty(), networkNeedsReconfirm = b.mesh.watch.needsReconfirm,
            pairingWindowOpen = System.currentTimeMillis() < pairingOpenUntilMs, meshEnabled = settings.meshEnabled,
        )
    }

    private fun lendOpen(): Boolean {
        val b = built.get() ?: return false
        val d = LendGate.decide(lendSettings(), lendInputs(b))
        return d is LendDecision.Open && d.why != "pairing-window"
    }

    private fun servingView(probe: AndroidSituationProbe): ServingView {
        val r = probe.read()
        val charging = settings.lendWhileCharging && !settings.lending
        return ServingView(
            servingConditionsOk = lendOpen() && AndroidSituationProbe.governor(r) == Governor.RUN,
            presenceActive = charging && r.screenInteractive,
            predictedThermalHold = r.thermalStatus >= 3,
            estStartMs = engine().occupancy().estQueueMs ?: (engine().occupancy().queued * 10_000L),
        )
    }

    private fun facts(): EngineFacts {
        val e = engine()
        val occ = e.occupancy()
        return EngineFacts(
            backend = e.describe().backend.takeIf { it in setOf("cpu", "vulkan", "opencl") } ?: "cpu",
            commit = e.describe().engineCommit.takeIf { it.matches(Regex("^[0-9a-f]{7,40}$")) } ?: "0000000",
            loadedModels = listOfNotNull(occ.loadedModelId), held = emptyList(), localQueued = occ.queued + if (occ.running) 1 else 0, peerQueued = 0,
        )
    }

    private fun selfFiles(): List<FileKey> = engine().installedModels().mapNotNull { m ->
        val e = catalogue().model(m.id) ?: return@mapNotNull null
        val f = e.files.firstOrNull() ?: return@mapNotNull null
        FileKey(m.id, f.sha256, f.quant, f.bytes, e.rank, FileKind.CHAT, e.ctx)
    }

    private fun selfPriors(): Map<ClaimKey, PerfPrior> {
        val b = built.get() ?: return emptyMap()
        return PriorSources.priorsOf(PriorSources.declared(b.mesh.node.pin.nodeId, DeviceClass.PHONE, "cpu", selfFiles()))
    }

    private fun selfSituation(probe: AndroidSituationProbe): SelfSituation {
        val r = probe.read()
        return SelfSituation(
            batteryPermille = r.batteryPercent?.let { it * 10 }, charging = r.charging, onBattery = !r.charging, saver = r.powerSave, batteryDesignMilliWh = null,
            thermalCode = r.thermalStatus.coerceAtLeast(0), governor = AndroidSituationProbe.governor(r), availBytes = r.availMemBytes,
            loaded = engine().installedModels().filter { it.loaded }.map { it.id }.toSet(), userActive = r.screenInteractive, busyForMs = 0,
            hasEngine = engine().hasLocalEngine, backend = "cpu",
        )
    }

    // ------------------------------------------------------------------------------------------------------------------------ state

    /**
     * Local state only: closes or opens the node by the gate, posts the one local notification when a Network change paused sharing, and rebuilds [ui]. Called by the
     * FGS every few seconds and by every screen action. It never dials and never sends (quiescence).
     */
    @Synchronized fun reevaluate() {
        val b = built.get()
        if (b == null || !settings.meshEnabled) {
            refresh()
            return
        }
        val n = b.mesh.node
        val decision = LendGate.decide(lendSettings(), lendInputs(b))
        val borrow = ctx.let { anyAppUsesMesh() }
        val lendReasons = decision is LendDecision.Open
        val unchanged = !b.mesh.watch.needsReconfirm
        val want = unchanged && b.mesh.confirmations.all().isNotEmpty() && (lendReasons || borrow)
        if (want && !n.enabled) runCatching { n.enable() }
        if (!want && n.enabled) n.disable()
        if (n.enabled) runCatching { n.tick() }
        notifyReconfirm(b)
        refresh()
    }

    private fun anyAppUsesMesh(): Boolean = (ctx.getSharedPreferences("asom-settings", Context.MODE_PRIVATE).getStringSet("mesh_apps_use", emptySet()) ?: emptySet()).isNotEmpty()

    private fun notifyReconfirm(b: Built) {
        val pending = b.mesh.watch.pending()
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (pending.isNotEmpty() && !lastReconfirmNotified) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "asom devices", NotificationManager.IMPORTANCE_LOW))
            nm.notify(
                NOTIFICATION_ID,
                NotificationCompat.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_sync_noanim).setContentTitle("Sharing with your devices is paused")
                    .setContentText(pending.first().why).setStyle(NotificationCompat.BigTextStyle().bigText(pending.first().why)).setAutoCancel(true).build(),
            )
            lastReconfirmNotified = true
        } else if (pending.isEmpty() && lastReconfirmNotified) {
            nm.cancel(NOTIFICATION_ID)
            lastReconfirmNotified = false
        }
    }

    fun refresh() {
        val b = built.get()
        if (b == null) {
            _ui.value = MeshUi(meshOn = settings.meshEnabled)
            return
        }
        val n = b.mesh.node
        val handle = n.pairingHandle
        _ui.update {
            MeshUi(
                meshOn = settings.meshEnabled, nodeEnabled = n.enabled, ifaces = runCatching { n.listInterfaces() }.getOrDefault(emptyList()),
                confirmedIfaceIds = b.mesh.confirmations.all().map { it.ifaceId }.toSet(), reconfirmWhy = b.mesh.watch.pending().map { it.why },
                peers = n.peers(), boundAddresses = n.boundAddresses, lend = LendGate.decide(lendSettings(), lendInputs(b)),
                pairingQr = it.pairingQr?.takeIf { System.currentTimeMillis() < pairingOpenUntilMs }, pairingExpiresAtMs = pairingOpenUntilMs,
                pairingState = handle?.state, pairingSas = handle?.sas, keyStorage = n.config.keyTier.wire, message = it.message,
            )
        }
    }

    fun say(text: String?) { _ui.update { it.copy(message = text) } }

    // ------------------------------------------------------------------------------------------------------------------------ owner acts (each is a tap)

    /** One-tap confirm (and reconfirm) of the network the phone is on. Opens the listener only if a reason exists. */
    fun confirmNetwork(ifaceId: String) {
        val n = built.get()?.mesh?.node ?: return
        val r = n.confirmNetwork(ifaceId)
        say(if (r is NetworkConfirmations.ConfirmResult.Refused) "That network cannot be confirmed (${r.code})." else null)
        reevaluate()
    }

    /** Opens the 120 s pairing window (this phone is D) and returns the QR text. Needs a confirmed, unchanged network. */
    @Synchronized fun showCode(): String? {
        val b = built.get() ?: return null
        if (b.mesh.confirmations.all().isEmpty() || b.mesh.watch.needsReconfirm) {
            say("Confirm your network first.")
            return null
        }
        pairingOpenUntilMs = System.currentTimeMillis() + 120_000
        reevaluate()
        if (!b.mesh.node.enabled) {
            say("The listener could not open. Check the network.")
            pairingOpenUntilMs = 0
            return null
        }
        return runCatching { b.mesh.node.openPairingWindow().qr }.onSuccess { q -> _ui.update { it.copy(pairingQr = q, message = null) } }
            .onFailure { pairingOpenUntilMs = 0; say("The pairing window could not open.") }.getOrNull()
    }

    fun cancelPairing() {
        built.get()?.mesh?.node?.cancelPairing()
        pairingOpenUntilMs = 0
        _ui.update { it.copy(pairingQr = null) }
        reevaluate()
    }

    /** This phone is S: it scanned or pasted [qr]. Returns the handle; its `sas` is shown to read out to the other device. */
    fun join(qr: String): PairingHandle? {
        val n = built.get()?.mesh?.node ?: return null
        if (!n.enabled) {
            say("Turn on the network first: confirm it, then enable a device or app.")
            return null
        }
        return n.join(qr.trim())
    }

    /** D-side approval needs the typed code; S-side passes null. A wrong code is refused by the core (three end the ceremony). */
    fun approve(typedSas: String?, approve: Boolean = true) {
        built.get()?.mesh?.node?.approve(typedSas, approve)
        reevaluate()
    }

    fun peerOp(op: (MeshNode, Pin) -> Unit, pin: Pin) {
        val n = built.get()?.mesh?.node ?: return
        op(n, pin)
        if (op === FORGET || op === REVOKE) built.get()?.snapshots?.forget(pin)
        reevaluate()
    }

    // ---- T5: the three separate, initially unchecked boxes after PAIR_COMMIT (per pair and per direction)

    /** "Send my apps' requests to this device" (I borrow). */
    fun setBorrow(pin: Pin, on: Boolean) { built.get()?.mesh?.node?.setRoute(pin, on); reevaluate() }

    /** "Let this device use my compute" (I lend) and "Let it see my status": the inbound scopes this phone grants the peer. Manifest is left as it is. */
    fun setInbound(pin: Pin, infer: Boolean, state: Boolean) {
        val n = built.get()?.mesh?.node ?: return
        val keep = n.peers().firstOrNull { it.pin == pin }?.granted.orEmpty().filter { it == xyz.mdhv.asom.mesh.trust.Scope.MANIFEST }.toMutableSet()
        if (infer) keep += xyz.mdhv.asom.mesh.trust.Scope.INFER
        if (state) keep += xyz.mdhv.asom.mesh.trust.Scope.STATE
        n.setInboundScopes(pin, keep)
        reevaluate()
    }

    /** The one manual endpoint entry. Judged by destination eligibility in the node; a refusal comes back as its code. */
    fun addEndpoint(pin: Pin, addr: String, port: Int): String? {
        val n = built.get()?.mesh?.node ?: return "NO_NODE"
        return (n.addUserEndpoint(pin, addr, port) as? xyz.mdhv.asom.mesh.net.Destination.Refused)?.code
    }

    /** View-first manifest (Amendment 3 (iii)): the digest of the exact body this phone would share, or null when it has nothing to share. */
    fun manifestDigest(): String? = built.get()?.mesh?.node?.manifestBodyDigest()

    fun approveManifestFor(pin: Pin): Boolean = built.get()?.mesh?.node?.approveManifestFor(pin) ?: false

    /** 'Mesh test burst': N local requests through the loopback API of this phone with `X-Asom-Policy: auto`, so the owner can read the router's placements. */
    fun nodeOrNull(): MeshNode? = node

    companion object {
        const val CHANNEL = "asom-mesh"
        const val NOTIFICATION_ID = 2
        val FORGET: (MeshNode, Pin) -> Unit = { n, p -> n.forgetPeer(p) }
        val REVOKE: (MeshNode, Pin) -> Unit = { n, p -> n.revokePeer(p) }
        val SUSPEND: (MeshNode, Pin) -> Unit = { n, p -> n.pausePeer(p) }
        val RESTORE: (MeshNode, Pin) -> Unit = { n, p -> n.restorePeer(p) }
    }
}
