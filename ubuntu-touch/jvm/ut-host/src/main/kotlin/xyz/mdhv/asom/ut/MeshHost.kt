package xyz.mdhv.asom.ut

import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.manifest.json.JValue
import xyz.mdhv.asom.mesh.identity.FileNikStore
import xyz.mdhv.asom.mesh.identity.MemoryLeafStore
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.JvmInterfaceProvider
import xyz.mdhv.asom.mesh.net.NetworkConfirmations
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.node.MeshConfig as NodeMeshConfig
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.ReasonToken
import xyz.mdhv.asom.mesh.node.SituationProbe
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.mesh.policy.LenderLocalView
import xyz.mdhv.asom.mesh.policy.PeerStatus
import xyz.mdhv.asom.mesh.policy.PresenceSignals
import xyz.mdhv.asom.mesh.policy.StateDoc
import xyz.mdhv.asom.mesh.session.NoopEngine
import xyz.mdhv.asom.mesh.session.ServingView
import xyz.mdhv.asom.mesh.session.StateResult
import xyz.mdhv.asom.mesh.transport.DEFAULT_MESH_PORT
import xyz.mdhv.asom.mesh.trust.FileRegistryStore
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.RegistryResult
import xyz.mdhv.asom.mesh.trust.RouteCeiling
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.wire.KeyTier
import xyz.mdhv.asom.mesh.wire.Platform
import xyz.mdhv.asom.meshrouter.AppPolicy
import xyz.mdhv.asom.meshrouter.AttemptCtx
import xyz.mdhv.asom.meshrouter.BreakerView
import xyz.mdhv.asom.meshrouter.ClientChannel
import xyz.mdhv.asom.meshrouter.CloudExecutor
import xyz.mdhv.asom.meshrouter.DeviceClass
import xyz.mdhv.asom.meshrouter.ExecResult
import xyz.mdhv.asom.meshrouter.FileKey
import xyz.mdhv.asom.meshrouter.FileKind
import xyz.mdhv.asom.meshrouter.FrozenCloudView
import xyz.mdhv.asom.meshrouter.LinkStats
import xyz.mdhv.asom.meshrouter.LocalExecutor
import xyz.mdhv.asom.meshrouter.MeshNodePeerExecutor
import xyz.mdhv.asom.meshrouter.MeshPipeline
import xyz.mdhv.asom.meshrouter.MeshRequest
import xyz.mdhv.asom.meshrouter.MeshSnapshot
import xyz.mdhv.asom.meshrouter.NodeView
import xyz.mdhv.asom.meshrouter.PeerAlias
import xyz.mdhv.asom.meshrouter.PeerExecutor
import xyz.mdhv.asom.meshrouter.PeerInfo as RouterPeerInfo
import xyz.mdhv.asom.meshrouter.PeerLimits
import xyz.mdhv.asom.meshrouter.PeerRowView
import xyz.mdhv.asom.meshrouter.PriorSources
import xyz.mdhv.asom.meshrouter.SelfSituation
import xyz.mdhv.asom.meshrouter.Tier

/** The caller label of every row this host writes (S3 package brief: `self-ui:ut`). */
const val UT_CALLER_PKG = "self-ui:ut"

/**
 * What the host's UI frames may ask of the mesh. [NodeSession] holds one; the default [NoMesh] answers nothing, so every S2 vector and fake node keeps its S2 behaviour.
 * Every method is called with the session lock held and must not block; long work (a pairing wait, a borrow) runs on the host's own threads and reports through [MeshEvents].
 */
interface MeshPort {
    val active: Boolean

    /** Called once by the session: where asynchronous frames go, the focus test (L-UT1) and what to do when a borrow ends. */
    fun bind(events: MeshEvents, mayDial: () -> Boolean, borrowFinished: (String) -> Unit) {}
    fun peerViews(): List<PeerView>
    fun requester(): Requester
    fun netList(): List<JObject>
    fun netConfirm(id: String): String
    fun netUnconfirm(id: String): String
    fun pairOpen(): String
    fun pairTyped(sas: String): String
    fun pairCancel(): String
    fun peersDetail(): List<JObject>
    fun peerOp(peer: String, op: String): String
    fun peerGrant(peer: String, borrow: Boolean, status: Boolean): String
    fun peerEndpoint(peer: String, addr: String, port: Int): String
    fun nodeTag(): String
    fun close()
}

object NoMesh : MeshPort {
    override val active: Boolean = false
    override fun peerViews(): List<PeerView> = emptyList()
    override fun requester(): Requester = NoRequester
    override fun netList(): List<JObject> = emptyList()
    override fun netConfirm(id: String) = "UNSUPPORTED"
    override fun netUnconfirm(id: String) = "UNSUPPORTED"
    override fun pairOpen() = "UNSUPPORTED"
    override fun pairTyped(sas: String) = "UNSUPPORTED"
    override fun pairCancel() = "UNSUPPORTED"
    override fun peersDetail(): List<JObject> = emptyList()
    override fun peerOp(peer: String, op: String) = "UNSUPPORTED"
    override fun peerGrant(peer: String, borrow: Boolean, status: Boolean) = "UNSUPPORTED"
    override fun peerEndpoint(peer: String, addr: String, port: Int) = "UNSUPPORTED"
    override fun nodeTag(): String = "none"
    override fun close() {}
}

/**
 * The interfaces the mesh sees on this device (S3, ERR-UT3-3).
 *
 *  - Only WIFI and ETHERNET are offered to be confirmed: an OVERLAY interface is shown as OTHER, so the core refuses it (`KIND_NOT_CONFIRMABLE`) as it refuses CELLULAR.
 *  - `:core:mesh` couples dialling to `MeshNode.enable()`, and `enable()` and the housekeeping tick bind the listener on the confirmed addresses. Ubuntu Touch
 *    wants a listener ONLY while the owner's pairing window is open, but a borrow needs the node enabled to dial. So on the paths that BIND (the housekeeping thread and
 *    [asListenerPath], which this host wraps around every call that can bind) this provider returns the interfaces with no addresses unless [windowOpen]. The listener
 *    then finds nothing to bind. The dialler's own check (the local address of the socket must be an address of a confirmed interface) reads the real addresses.
 */
class UtInterfaceProvider(private val inner: InterfaceProvider, private val windowOpen: () -> Boolean) : InterfaceProvider {
    private val listenerPath = ThreadLocal.withInitial { false }

    override fun list(): List<Iface> {
        val real = inner.list().map { if (it.kind == IfaceKind.OVERLAY) it.copy(kind = IfaceKind.OTHER) else it }
        return if (!windowOpen() && onListenerPath()) real.map { it.copy(addresses = emptyList()) } else real
    }

    private fun onListenerPath(): Boolean = listenerPath.get() || Thread.currentThread().name == "asom-mesh-housekeeping"

    fun <T> asListenerPath(block: () -> T): T {
        val before = listenerPath.get()
        listenerPath.set(true)
        try {
            return block()
        } finally {
            listenerPath.set(before)
        }
    }
}

/** The banded situation of a node that lends nothing: OFF, nothing held. */
private class RequesterSituation(private val clock: Clock) : SituationProbe {
    override fun view(): LenderLocalView = LenderLocalView(
        fsm = Fsm.OFF, powerSource = "unknown", charging = false, batteryBand = null, batteryPercentExact = null, thermalBand = 0, governor = Governor.RUN,
        backend = "cpu", commit = "0000000", confVersion = "0.2.0", held = emptyList(), localQueued = 0, peerQueued = 0, loadedModels = emptyList(),
        freeMemoryBytes = 0, manifestSeq = null, manifestDigest = null, presence = PresenceSignals(false, 3_600_000, true, null, false, null, null, 0),
    )
}

/** Reports an asynchronous pairing change to the UI as a frame (`pair.state`). */
fun interface MeshEvents {
    fun emit(frame: NodeFrame)
}

/**
 * The Ubuntu Touch requester (S3). A borrow-only mesh member:
 *
 *  - the NIK is a FILE (`identity/nik.p8`, 0600, outside the ledger directory); at rest it is protected only by the file system (fscrypt on Ubuntu Touch where the user turned it on),
 *    and the UI says so; the TLS leaf is memory-only ([MemoryLeafStore]); the registry is a file ([FileRegistryStore]);
 *  - NO keys: no cloud executor (a cloud attempt is never planned), no vault, nothing a provider could use;
 *  - it lends nothing ([NoopEngine], a situation that is OFF, an empty `held` list);
 *  - the listener opens only for the owner's pairing window ([windowMs], 120 s) on the addresses of a confirmed WIFI or ETHERNET interface, and closes with it;
 *  - it dials only while the UI is focused (L-UT1): every reason token and every borrow is gated by [mayDial] (the UI's `active` heartbeat at most 10 s old).
 *
 * The listener and the dialler are `:core:mesh`'s, behind [MeshNode]. This class never opens a socket.
 */
class UtMeshHost(
    private val layout: UtLayout,
    private val ledgerSink: () -> LedgerPort?,
    interfaces: InterfaceProvider = JvmInterfaceProvider(),
    private val clock: Clock = Clock.SYSTEM,
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val port: Int = DEFAULT_MESH_PORT,
    private val deviceName: String = defaultName(),
    private val catalogue: () -> Catalogue = { StarterCatalogue.load() },
    private val keyTier: KeyTier = KeyTier.FILE,
) : MeshPort {
    @Volatile private var windowOpenFlag = false
    @Volatile private var mayDial: () -> Boolean = { false }
    @Volatile private var events: MeshEvents = MeshEvents { }
    private val provider = UtInterfaceProvider(interfaces) { windowOpenFlag }
    private val confirmations = NetworkConfirmations()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "asom-ut-mesh").apply { isDaemon = true } }
    @Volatile private var nodeRef: MeshNode? = null
    @Volatile private var pipelineRef: MeshPipeline? = null
    @Volatile private var windowCloseAt = 0L
    @Volatile private var lastPairState = ""
    private val stateCache = ConcurrentHashMap<String, Pair<Long, StateDoc>>()
    private val json = Json { ignoreUnknownKeys = true }

    override val active: Boolean get() = true

    override fun bind(events: MeshEvents, mayDial: () -> Boolean, borrowFinished: (String) -> Unit) {
        this.events = events
        this.mayDial = mayDial
        this.onBorrowFinished = borrowFinished
        // Defence in depth for L-UT1: whatever the lifecycle counter says, a mesh session never outlives the focus that let it open.
        scheduler.scheduleWithFixedDelay({ runCatching { reapUnfocused() } }, REAP_MS, REAP_MS, TimeUnit.MILLISECONDS)
    }

    private fun reapUnfocused() {
        val n = nodeRef ?: return
        if (mayDial()) return
        if (n.sessions.openSessions().isNotEmpty()) requesterImpl.closeSessions("unfocused")
    }

    /** True while the pairing window (and with it the listener) is open. */
    val windowOpen: Boolean get() = windowOpenFlag

    private val sink = MeshLedgerSink { row ->
        val l = ledgerSink() ?: throw LedgerWriteException("no ledger")
        l.append(row)
    }

    @Synchronized private fun node(): MeshNode {
        nodeRef?.let { return it }
        val dir = layout.paths.identityDir
        UtPaths.privateDir(dir)
        val nik = FileNikStore(dir.resolve("nik.p8"), layout.paths.ledgerDir).openOrCreate(null, "file")
        val registry = FileRegistryStore(layout.paths.dataDir.resolve("mesh-registry.json"))
        val n = MeshNode(
            NodeMeshConfig(
                deviceName.take(32), Platform.UBUNTU_TOUCH, keyTier, "asom-ut/0.0.0", port = port,
                pairingGrants = emptySet(), tickMs = 500, // a fresh pairing grants nothing: the owner ticks Borrow and Status afterwards
            ),
            nik, MemoryLeafStore(), registry, sink, provider, RequesterSituation(clock), NoopEngine, { ServingView(servingConditionsOk = false, presenceActive = true) },
            clock = clock, confirmations = confirmations,
        )
        nodeRef = n
        return n
    }

    private fun pinOf(nodeId: String): Pin? = Pin.fromNodeId(nodeId) ?: node().peers().map { it.pin }.firstOrNull { it.nodeTag == nodeId }

    override fun nodeTag(): String = nodeRef?.pin?.nodeTag ?: "none"

    // ------------------------------------------------------------------------------------------------------------------------------ networks

    override fun netList(): List<JObject> {
        val n = node()
        val confirmed = confirmations.all().map { it.ifaceId }.toSet()
        return n.listInterfaces().map { i ->
            JObject(
                listOf(
                    "id" to JString(i.id), "kind" to JString(i.kind.name.lowercase()), "name" to JString(i.name.take(32)),
                    "addresses" to JArray(i.addresses.take(4).map { JString(it) }), "confirmed" to JBool(i.id in confirmed),
                ),
            )
        }
    }

    override fun netConfirm(id: String): String {
        val n = node()
        return when (val r = provider.asListenerPath { n.confirmNetwork(id) }) {
            is NetworkConfirmations.ConfirmResult.Confirmed -> "ok"
            is NetworkConfirmations.ConfirmResult.Refused -> r.code
        }
    }

    override fun netUnconfirm(id: String): String {
        provider.asListenerPath { node().unconfirmNetwork(id) }
        return "ok"
    }

    // ------------------------------------------------------------------------------------------------------------------------------ pairing window

    /**
     * Opens the pairing window: the listener binds the addresses of the confirmed interfaces (WIFI or ETHERNET), the node is D, a QR is shown. After [windowMs] or when the
     * ceremony ends, the window, the pairing and the listener close. Refused when no network is confirmed or the app is not focused.
     */
    @Synchronized override fun pairOpen(): String {
        if (!mayDial()) return "NOT_FOCUSED"
        val n = node()
        if (windowOpenFlag) return "WINDOW_ALREADY_OPEN"
        if (confirmations.all().isEmpty()) return "NO_CONFIRMED_NETWORK"
        val wasEnabled = n.enabled
        windowOpenFlag = true
        // An already-enabled node (a borrow enabled it with no window) does not re-bind on enable(): refresh the listener instead,
        // so a second device can pair after a borrow. The node and its live borrow sessions are never disabled on the failure path.
        val outcomes = provider.asListenerPath {
            if (wasEnabled) {
                for (c in confirmations.all()) n.confirmNetwork(c.ifaceId)
                emptyList()
            } else {
                n.enable()
            }
        }
        val bound = provider.asListenerPath { n.boundAddresses }
        if (bound.isEmpty()) {
            if (!wasEnabled) provider.asListenerPath { n.disable() }
            windowOpenFlag = false
            return "NO_ADDRESS_TO_BIND"
        }
        val w = n.openPairingWindow()
        windowCloseAt = clock.nowMs() + windowMs
        lastPairState = ""
        events.emit(NodeFrame.PairWindow(w.qr, QrPng.base64(w.qr), windowMs, n.boundPorts.firstOrNull() ?: port, bound))
        scheduler.schedule({ watch(n) }, WATCH_MS, TimeUnit.MILLISECONDS)
        check(outcomes.isNotEmpty() || bound.isNotEmpty())
        return "ok"
    }

    private fun watch(n: MeshNode) {
        try {
            if (!windowOpenFlag) return
            val h = n.pairingHandle
            val state = h?.state ?: "NEW"
            if (state != lastPairState) {
                lastPairState = state
                events.emit(NodeFrame.PairState(state, h?.detail ?: "", h?.peer?.nodeTag ?: ""))
            }
            val expired = clock.nowMs() >= windowCloseAt
            if (expired || (h != null && h.finished)) {
                closeWindow(if (expired && h?.finished != true) "WINDOW_EXPIRED" else state)
                return
            }
        } catch (_: RuntimeException) {
            runCatching { closeWindow("ERROR") }
            return
        }
        scheduler.schedule({ watch(n) }, WATCH_MS, TimeUnit.MILLISECONDS)
    }

    @Synchronized private fun closeWindow(why: String) {
        if (!windowOpenFlag) return
        val n = nodeRef
        if (n != null) {
            n.cancelPairing()
            provider.asListenerPath { n.disable() }
        }
        windowOpenFlag = false
        events.emit(NodeFrame.PairState("CLOSED", why, ""))
    }

    override fun pairTyped(sas: String): String {
        val n = nodeRef ?: return "NO_WINDOW"
        if (!windowOpenFlag) return "NO_WINDOW"
        n.approve(sas, true)
        return "ok"
    }

    override fun pairCancel(): String {
        closeWindow("CANCELLED")
        return "ok"
    }

    // ------------------------------------------------------------------------------------------------------------------------------ peers

    override fun peersDetail(): List<JObject> = node().peers().map { p ->
        JObject(
            listOf(
                "peer" to JString(p.pin.nodeTag), "alias" to JString(UiProjection.sanitizeAlias(p.pin.nodeTag)),
                "status" to JString((p.status?.name ?: "UNKNOWN").lowercase()),
                "borrow" to JBool(p.outboundAllowed), "state" to JBool(Scope.STATE in p.granted),
            ),
        )
    }

    override fun peerViews(): List<PeerView> =
        nodeRef?.peers().orEmpty().filter { it.status == PeerStatus.PAIRED && it.outboundAllowed }.map { PeerView(it.pin.nodeTag, emptySet(), cooling = false) }

    private fun result(r: RegistryResult): String = when (r) {
        is RegistryResult.Changed, RegistryResult.Updated -> "ok"
        is RegistryResult.Refused -> r.code.name
    }

    override fun peerOp(peer: String, op: String): String {
        val n = node()
        val p = pinOf(peer) ?: return "NO_SUCH_PEER"
        return when (op) {
            "suspend" -> result(n.pausePeer(p))
            "restore" -> result(n.restorePeer(p))
            "revoke" -> result(n.revokePeer(p))
            "forget" -> result(n.forgetPeer(p))
            else -> "BAD_OP"
        }
    }

    /** The two boxes of the Devices screen: Borrow (route to this device, ceiling D1) and Status (this device may read my banded state). Nothing else is grantable. */
    override fun peerGrant(peer: String, borrow: Boolean, status: Boolean): String {
        val n = node()
        val p = pinOf(peer) ?: return "NO_SUCH_PEER"
        val a = result(n.setRoute(p, borrow, RouteCeiling.D1))
        if (a != "ok") return a
        return result(n.setInboundScopes(p, if (status) setOf(Scope.STATE) else emptySet()))
    }

    override fun peerEndpoint(peer: String, addr: String, port: Int): String {
        val n = node()
        val p = pinOf(peer) ?: return "NO_SUCH_PEER"
        return n.addUserEndpoint(p, addr, port).let { if (it is xyz.mdhv.asom.mesh.net.Destination.Refused) it.code else "ok" }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ borrowing

    /** The reason a dial may carry: a local caller's request while the UI is focused, otherwise none (the gate then refuses and counts it; no frame leaves). */
    fun reason(): ReasonToken? = if (mayDial()) ReasonToken.LOCAL_CALLER_REQUEST else null

    /** A dial needs the node enabled (core). Enabling binds nothing here: with no window open the listener path sees no addresses ([UtInterfaceProvider]). */
    private fun ensureEnabled() {
        val n = node()
        if (!n.enabled) provider.asListenerPath { n.enable() }
    }

    private fun ownPin(): String = node().pin.nodeId

    private fun pipeline(): MeshPipeline = pipelineRef ?: synchronized(this) {
        pipelineRef ?: build().also { pipelineRef = it }
    }

    private fun build(): MeshPipeline {
        val n = node()
        val inner = MeshNodePeerExecutor(n, { pkg, pin -> PeerAlias.of(aliasKey(), pkg, pin.nodeId) }, { clock.nowMs() })
        return MeshPipeline(
            snapshots = { snapshot() }, local = NoLocal, peer = FocusedPeerExecutor(inner) { mayDial() }, cloud = NoCloud, ledger = sink,
            apps = { pkg -> AppPolicy(pkg, meshAllowed = true, cloudBanned = true, deviceOnly = false, allowMeshOnMetered = true, neverCloudWhenDevicesCanAnswer = false) },
            clock = clock, ownNikPin = ownPin(),
        )
    }

    /** The per-app alias key of the router: derived from the NIK pin, so it is stable and never leaves the device. */
    private fun aliasKey(): ByteArray = MessageDigest.getInstance("SHA-256").digest(("asom-ut-alias/1" + ownPin()).toByteArray(Charsets.UTF_8))

    private fun fileOf(modelId: String, sha: String): FileKey? {
        val m = catalogue().model(modelId) ?: return null
        val f = m.files.firstOrNull { it.sha256 == sha } ?: return null
        return FileKey(m.id, f.sha256, f.quant, f.bytes, m.rank, FileKind.CHAT, m.ctx ?: DEFAULT_CTX)
    }

    private fun filesFor(held: List<String>): List<FileKey> =
        catalogue().models.flatMap { m -> m.files.filter { it.sha256 in held }.map { f -> FileKey(m.id, f.sha256, f.quant, f.bytes, m.rank, FileKind.CHAT, m.ctx ?: DEFAULT_CTX) } }

    private fun tieKey(pin: String): String = MessageDigest.getInstance("SHA-256").digest(("asom-tie/1" + pin).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun selfView(): NodeView {
        val n = node()
        val priors = PriorSources.priorsOf(PriorSources.declared(n.pin.nodeId, DeviceClass.PHONE, "cpu", emptyList()))
        return NodeView(
            nodeId = n.pin.nodeId, nodeTag = n.pin.nodeTag, tier = Tier.SELF, deviceClass = DeviceClass.PHONE, peer = null, files = emptyList(), priors = priors,
            self = SelfSituation(
                batteryPermille = null, charging = true, onBattery = false, saver = false, batteryDesignMilliWh = null, thermalCode = 0, governor = Governor.RUN, availBytes = null,
                loaded = emptySet(), userActive = true, busyForMs = 0, hasEngine = false, backend = "cpu", localQueueMs = 0,
            ),
            state = null, stateRxMonoMs = null, sessionOpen = false, goawaySeen = false, link = null, breaker = BreakerView(null, null), lastSameFileMonoMs = emptyMap(), ownReservationsMs = 0,
        )
    }

    private fun peerView(pin: Pin, now: Long): NodeView? {
        val n = node()
        val cached = stateCache[pin.nodeId]?.takeIf { now - it.first < STATE_TTL_MS }
        // a state read dials when no session is live: it carries the focus-gated reason, so an unfocused app asks nobody
        val doc = cached?.second ?: (n.requestState(pin, reason(), 4_000) as? StateResult.Ok)?.doc?.also { stateCache[pin.nodeId] = now to it } ?: return null
        val files = filesFor(doc.held)
        val priors = PriorSources.priorsOf(PriorSources.declared(pin.nodeId, DeviceClass.DESKTOP, doc.backend, files))
        return NodeView(
            nodeId = pin.nodeId, nodeTag = pin.nodeTag, tier = Tier.PEER, deviceClass = DeviceClass.DESKTOP,
            peer = PeerRowView(paired = true, routeEnabled = true, inferGrantedToMe = true, requireCharging = false, limits = PeerLimits(1, 8_388_608, 4_096, 30, 300_000)),
            files = files, priors = priors, self = null, state = doc, stateRxMonoMs = now, sessionOpen = n.liveSession(pin) != null, goawaySeen = false,
            link = LinkStats(5, 100_000, xyz.mdhv.asom.mesh.ledger.PeerPath.LAN, false, n.liveSession(pin) != null, 1), breaker = BreakerView(null, null),
            lastSameFileMonoMs = emptyMap(), ownReservationsMs = 0,
        )
    }

    private fun snapshot(): MeshSnapshot {
        val now = clock.nowMs()
        val n = node()
        val routable = n.peers().filter { it.status == PeerStatus.PAIRED && it.outboundAllowed }
        val peers = routable.mapNotNull { p -> runCatching { peerView(p.pin, now) }.getOrNull() }
        return MeshSnapshot(
            nowMonoMs = now, wallNowMs = now, meshGlobalOn = true, self = selfView(), peers = peers, cloud = FrozenCloudView(catalogue(), emptySet(), emptyMap(), emptyMap()),
            tracker = emptyMap(), caps = emptyMap(), appEwmaOut = emptyMap(), config = xyz.mdhv.asom.meshrouter.MeshConfig(), requesterTieKey = tieKey(n.pin.nodeId),
        )
    }

    private object NoLocal : LocalExecutor {
        override suspend fun execute(ctx: AttemptCtx): ExecResult = ExecResult.Failed("LOCAL_ENGINE_ABSENT", 501, contentLeft = false, breaker = false)
    }

    private object NoCloud : CloudExecutor {
        override suspend fun execute(ctx: AttemptCtx): ExecResult = ExecResult.Failed("NO_PROVIDER_KEY", 503, contentLeft = false, breaker = false)
    }

    /** A peer attempt is made only while the UI is focused (L-UT1). The check is on the dial path itself, not only at the frame that asked for the request. */
    private class FocusedPeerExecutor(private val inner: PeerExecutor, private val mayDial: () -> Boolean) : PeerExecutor {
        override fun describe(nodeId: String, callerPkg: String): RouterPeerInfo? = inner.describe(nodeId, callerPkg)

        override suspend fun execute(ctx: AttemptCtx): ExecResult =
            if (!mayDial()) ExecResult.Failed("NOT_FOCUSED", 503, contentLeft = false, breaker = false) else inner.execute(ctx)

        override suspend fun probe(ctx: AttemptCtx): Boolean = false
    }

    private val requesterImpl = MeshRequester()

    override fun requester(): Requester = requesterImpl

    /** `borrow` frames to the pipeline. One worker thread per request; the session lock is never held while it runs. */
    private inner class MeshRequester : Requester {
        private val running = ConcurrentHashMap<String, Thread>()
        private val clientGone = ConcurrentHashMap.newKeySet<String>()

        override fun start(request: UiFrame.Borrow, sink: FrameSink) {
            val t = Thread({ run(request, sink) }, "asom-ut-borrow-${request.rid.take(16)}").apply { isDaemon = true }
            running[request.rid] = t
            t.start()
        }

        private fun run(request: UiFrame.Borrow, out: FrameSink) {
            try {
                val body = buildJsonObject {
                    put("model", request.model)
                    put("max_tokens", request.maxTokens)
                    put("stream", request.stream)
                    put("messages", buildJsonArray { for (m in request.messages) add(buildJsonObject { put("role", m.role); put("content", m.content) }) })
                }
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                val req = MeshRequest(
                    callerPkg = UT_CALLER_PKG, requestedModel = request.model, op = "chat", stream = request.stream, body = bytes,
                    promptTokens = (bytes.size / 4).coerceAtLeast(1), promptBytes = bytes.size.toLong(), maxTokens = request.maxTokens.toInt(), peerEligible = true,
                )
                val sse = SseDeltas { delta -> out.send(NodeFrame.Chunk(request.rid, delta)) }
                val channel = object : ClientChannel {
                    override fun commit(headers: Map<String, String>) {}
                    override fun chunk(bytes: ByteArray) { if (request.rid !in clientGone) sse.feed(bytes) }
                    override fun interrupted() { out.send(NodeFrame.Error(request.rid, UiErrorCode.MESH_STREAM_INTERRUPTED)) }
                }
                ensureEnabled()
                val res = runBlocking { pipeline().handle(req, channel) }
                if (request.rid in clientGone) return
                if (!request.stream && res.body != null) JsonOnce.deltaOf(res.body!!)?.let { out.send(NodeFrame.Chunk(request.rid, it)) }
                if (res.status in 200..299 && !res.interrupted) {
                    out.send(NodeFrame.End(request.rid, UiProjection.project(res.record)))
                } else if (!res.interrupted) {
                    out.send(NodeFrame.Error(request.rid, errorOf(res.errorCode?.name, res.status)))
                }
            } catch (e: CancellationException) {
                // cancelled by the frame that asked
            } catch (e: LedgerWriteException) {
                out.send(NodeFrame.Error(request.rid, UiErrorCode.LEDGER_UNAVAILABLE))
            } catch (e: RuntimeException) {
                out.send(NodeFrame.Error(request.rid, UiErrorCode.MESH_STREAM_INTERRUPTED))
            } finally {
                running.remove(request.rid)
                clientGone.remove(request.rid)
                finished(request.rid)
            }
        }

        private fun errorOf(name: String?, status: Int): UiErrorCode =
            (name?.let { UiErrorCode.fromWire(it) }) ?: if (status == 503) UiErrorCode.ALL_PROVIDERS_COOLING else UiErrorCode.MESH_STREAM_INTERRUPTED

        override fun cancel(rid: String) {
            clientGone += rid
            running[rid]?.interrupt()
        }

        override fun cancelAll() {
            for (rid in running.keys) cancel(rid)
        }

        override fun closeSessions(closedBy: String) {
            val n = nodeRef ?: return
            for (s in n.sessions.openSessions()) runCatching { s.goAway(xyz.mdhv.asom.mesh.wire.GoAwayReason.SHUTDOWN) }
            if (!windowOpenFlag) provider.asListenerPath { n.disable() }
        }

        override fun writeInterruptedRows(attemptIds: List<String>) {}
    }

    /** Called when a borrow ends so the session can settle the lifecycle; set by [NodeSession]. */
    @Volatile private var onBorrowFinished: (String) -> Unit = {}

    private fun finished(rid: String) = onBorrowFinished(rid)

    /** The counters a test reads: dials admitted and refused by the node's quiescence gate. */
    fun gateCounts(): Pair<Long, Long> = nodeRef?.gate?.let { it.admittedCount to it.refusedCount } ?: (0L to 0L)

    val boundAddresses: List<String> get() = nodeRef?.boundAddresses.orEmpty()

    val node: MeshNode? get() = nodeRef

    override fun close() {
        scheduler.shutdownNow()
        pipelineRef?.close()
        nodeRef?.let { n -> provider.asListenerPath { runCatching { n.close() } } }
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 120_000L
        private const val WATCH_MS = 250L
        private const val REAP_MS = 200L
        private const val STATE_TTL_MS = 5_000L
        private const val DEFAULT_CTX = 4096L

        fun defaultName(): String {
            val host = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull().orEmpty().substringBefore('.')
            val clean = host.filter { it.isLetterOrDigit() || it == '-' }.take(24)
            return if (clean.isEmpty()) "ubuntu-touch" else clean
        }
    }
}

/** Pulls `choices[0].delta.content` out of an SSE byte stream, whatever the chunk boundaries. */
internal class SseDeltas(private val onDelta: (String) -> Unit) {
    private val buf = StringBuilder()

    @Synchronized fun feed(bytes: ByteArray) {
        buf.append(String(bytes, Charsets.UTF_8))
        while (true) {
            val i = buf.indexOf("\n\n")
            if (i < 0) return
            val event = buf.substring(0, i)
            buf.delete(0, i + 2)
            for (line in event.lineSequence()) {
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data == "[DONE]" || data.isEmpty()) continue
                JsonOnce.deltaOf(data, "delta")?.takeIf { it.isNotEmpty() }?.let(onDelta)
            }
        }
    }
}

internal object JsonOnce {
    private val json = Json { ignoreUnknownKeys = true }

    /** The text of the first choice: `delta.content` for a stream chunk, `message.content` for a whole answer. */
    fun deltaOf(text: String, member: String = "message"): String? = try {
        val choice = ((json.parseToJsonElement(text).jsonObject["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)
        ((choice?.get(member) as? JsonObject)?.get("content") as? JsonPrimitive)?.takeIf { it.isString }?.content
    } catch (_: Exception) {
        null
    }
}

@Suppress("unused") private val keepPath: Path? = null
@Suppress("unused") private val keepJ: JValue? = null
@Suppress("unused") private val keepI: JInt? = null
@Suppress("unused") private val keepR: RouteRecord? = null
