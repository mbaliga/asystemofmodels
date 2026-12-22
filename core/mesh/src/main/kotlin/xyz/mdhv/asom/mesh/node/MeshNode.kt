package xyz.mdhv.asom.mesh.node

import java.io.IOException
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import xyz.mdhv.asom.manifest.ManifestApprovals
import xyz.mdhv.asom.manifest.ManifestComposer
import xyz.mdhv.asom.manifest.ManifestInputs
import xyz.mdhv.asom.manifest.ManifestUnavailable
import xyz.mdhv.asom.manifest.Mode
import xyz.mdhv.asom.manifest.VerifyContext
import xyz.mdhv.asom.mesh.identity.LeafIssuer
import xyz.mdhv.asom.mesh.identity.LeafStore
import xyz.mdhv.asom.mesh.identity.NikSigner
import xyz.mdhv.asom.mesh.integration.Admission
import xyz.mdhv.asom.mesh.integration.DialOutcomes
import xyz.mdhv.asom.mesh.integration.HandshakeLimiter
import xyz.mdhv.asom.mesh.integration.SessionDriver
import xyz.mdhv.asom.mesh.ledger.ContractRowSink
import xyz.mdhv.asom.mesh.ledger.LedgerUnavailableException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.ledger.NodeLedger
import xyz.mdhv.asom.mesh.ledger.PeerPath
import xyz.mdhv.asom.mesh.net.Destination
import xyz.mdhv.asom.mesh.net.DestinationEligibility
import xyz.mdhv.asom.mesh.net.EndpointSource
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.net.NetworkConfirmations
import xyz.mdhv.asom.mesh.pairing.Endpoints
import xyz.mdhv.asom.mesh.policy.PeerStatus
import xyz.mdhv.asom.mesh.session.ConnectResult
import xyz.mdhv.asom.mesh.session.Dialer
import xyz.mdhv.asom.mesh.session.IdSource
import xyz.mdhv.asom.mesh.session.ManifestPort
import xyz.mdhv.asom.mesh.session.ManifestResult
import xyz.mdhv.asom.mesh.session.NodeConfig
import xyz.mdhv.asom.mesh.session.SecureIds
import xyz.mdhv.asom.mesh.session.Session
import xyz.mdhv.asom.mesh.session.SessionListener
import xyz.mdhv.asom.mesh.session.StateResult
import xyz.mdhv.asom.mesh.tls.MeshIdentity
import xyz.mdhv.asom.mesh.tls.MeshTlsEnv
import xyz.mdhv.asom.mesh.tls.MeshTlsException
import xyz.mdhv.asom.mesh.tls.TlsMeshConnection
import xyz.mdhv.asom.mesh.transport.DialPath
import xyz.mdhv.asom.mesh.transport.MeshConnection
import xyz.mdhv.asom.mesh.transport.MeshDialer
import xyz.mdhv.asom.mesh.transport.MeshListener
import xyz.mdhv.asom.mesh.trust.ChainMode
import xyz.mdhv.asom.mesh.trust.EndpointStore
import xyz.mdhv.asom.mesh.trust.MemoryEndpointStore
import xyz.mdhv.asom.mesh.trust.OutboundDecision
import xyz.mdhv.asom.mesh.trust.PeerRegistry
import xyz.mdhv.asom.mesh.trust.PeerStore
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.RegistryResult
import xyz.mdhv.asom.mesh.trust.RouteCeiling
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.trust.StoredEndpoint
import xyz.mdhv.asom.mesh.trust.StoredEndpointSource
import xyz.mdhv.asom.mesh.wire.ConnMode
import xyz.mdhv.asom.mesh.wire.Endpoint
import xyz.mdhv.asom.mesh.wire.GoAwayReason
import xyz.mdhv.asom.mesh.wire.PeerRole
import xyz.mdhv.asom.mesh.wire.Via
import xyz.mdhv.asom.mesh.session.MeshNode as SessionNode

/** Why enabling failed. */
class MeshEnableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A pairing window the owner opened on this node (this node is D, the displayer). [qr] is the exact text to show as a QR code. */
class PairingWindow(val qr: String, val expiresAtMs: Long)

/** A connection refused before authentication finished: the typed [refusal] (`MeshTlsRefusal`) and, for a chain the verifier refused, its [chainReject] code. */
class InboundRefusal(val refusal: String, val chainReject: String?)

/** One registry row as the UI shows it. */
class PeerInfo(val pin: Pin, val status: PeerStatus?, val granted: List<Scope>, val outboundAllowed: Boolean)

/** The result of asking for a session: the session, or the code of the refusal (a typed word, never peer text). */
class SessionResult(val session: Session?, val code: String)

/**
 * The node facade. Everything a platform shell needs, over ports: [enable] and [disable] the mesh, [confirmNetwork] on an interface, [openPairingWindow] (D) and
 * [join] (S), [approve] with the typed SAS, the registry operations, the [executor] for a requester's attempts, the [statePublisher], and manifest request and serve.
 *
 * Law of this class (design 8.6, Amendment 3): it is QUIESCENT. Nothing here dials, sends or probes on a timer. A dial needs a [ReasonToken] (a local caller's
 * request, an owner act, a banded-state change or an approved-manifest change); [MeshDialer] refuses a dial without one and writes nothing. The housekeeping tick
 * only expires local timers and writes local rows. The listener is OFF until [enable], binds only addresses of interfaces the owner confirmed, and every
 * endpoint, whatever its source, passes destination eligibility before the DIAL intent row.
 *
 * Every row goes through [MeshLedgerSink], which is synchronous and throws: a throw stops the frame that depended on the row (FC-1..FC-5).
 */
class MeshNode(
    val config: MeshConfig,
    private val nik: NikSigner,
    leafStore: LeafStore,
    registryStore: PeerStore,
    ledgerSink: MeshLedgerSink,
    private val interfaces: InterfaceProvider,
    situation: SituationProbe,
    engine: LenderEngine,
    lenderPolicy: LenderPolicy,
    private val tls: TlsContextFactory = TlsContextFactory.JSSE,
    private val clock: Clock = Clock.SYSTEM,
    private val ids: IdSource = SecureIds(),
    val confirmations: NetworkConfirmations = NetworkConfirmations(),
    endpointStore: EndpointStore? = null,
    private val claimInputs: ClaimInputs = ClaimInputs { null },
    private val decorate: (MeshConnection, String) -> MeshConnection = { c, _ -> c },
) : AutoCloseable {
    val pin: Pin = requireNotNull(Pin.fromNodeId(nik.pin)) { "the NIK pin is not a node id" }
    val registry = PeerRegistry(registryStore)
    val gate = QuiescenceGate()
    val statePublisher = StatePublisher(situation, clock)
    val approvals = ManifestApprovals()
    private val endpoints: EndpointStore = endpointStore ?: (registryStore as? EndpointStore) ?: MemoryEndpointStore()
    private val peerStore = registryStore
    private val leafIssuer = LeafIssuer(nik, leafStore) { clock.nowMs() / 1000 }
    private val ledger = NodeLedger(pin.nodeTag, ContractRowSink(ledgerSink)) { clock.nowMs() }
    private val spkis = ConcurrentHashMap<String, ByteArray>()
    private val rnd = SecureRandom()
    private val enabledFlag = AtomicBoolean(false)
    private val drivers = CopyOnWriteArrayList<SessionDriver>()
    private val limiter = HandshakeLimiter({ clock.nowMs() })
    private val worker: ExecutorService = Executors.newCachedThreadPool { r -> Thread(r, "asom-mesh-worker").also { it.isDaemon = true } }
    private var housekeeping: Thread? = null

    private val sessionNode = SessionNode(
        NodeConfig(
            pin, config.name, config.platform, config.keyTier, config.sw, productionKeys = config.productionKeys,
            endpointProvider = { advertisedWire() },
        ),
        ledger, registry, engine, lenderPolicy, statePublisher, FacadeManifestPort(), ids,
    )

    private val listener = MeshListener(interfaces, confirmations, config.port, onRefused = { sessionNode.inboundRefused.refused() }) { ch -> onInbound(ch) }
    private val dialer = MeshDialer(registry, { eligibleLocal() }, DialRowsNoop, gate)
    private val dialBackoff = DialBackoff()

    val executor = PeerExecutor(this)

    private val refusalLog = CopyOnWriteArrayList<InboundRefusal>()

    /** The last 64 pre-authentication refusals, as typed words (a TLS refusal and the chain reject code). Never peer-authored text. */
    val inboundRefusals: List<InboundRefusal> get() = refusalLog.toList()

    private val acceptErrorLog = CopyOnWriteArrayList<String>()

    /**
     * The last 64 inbound accept failures that are NOT a typed [MeshTlsException] (a raw TLS alert, an I/O error), as the exception class chain only: never a message, never peer-authored
     * text. Diagnostics for the hosted two-stack runs; it does not change what is refused.
     */
    val inboundAcceptErrors: List<String> get() = acceptErrorLog.toList()

    val enabled: Boolean get() = enabledFlag.get()

    /** The engine-level node (sessions, counters, ledger discipline); tests and platform shells read counters from it. */
    val sessions: SessionNode get() = sessionNode

    // ---------------------------------------------------------------------------------------------------------------- enable and disable

    /**
     * Turns the mesh on: issues the TLS leaf (memory only unless the [LeafStore] says otherwise), starts the listener on the addresses of confirmed interfaces and
     * the local housekeeping. Nothing is dialled and nothing is sent. The NIK exists before this call (the platform creates it at first enable).
     */
    @Synchronized fun enable(): List<xyz.mdhv.asom.mesh.transport.BindOutcome> {
        if (!enabledFlag.compareAndSet(false, true)) return emptyList()
        try {
            leafIssuer.current()
        } catch (e: Exception) {
            enabledFlag.set(false)
            throw MeshEnableException("the node could not issue its TLS leaf", e)
        }
        val out = listener.start()
        housekeeping = Thread({ housekeepingLoop() }, "asom-mesh-housekeeping").also { it.isDaemon = true; it.start() }
        return out
    }

    @Synchronized fun disable() {
        if (!enabledFlag.compareAndSet(true, false)) return
        listener.stop()
        cancelPairing()
        for (s in sessionNode.openSessions()) runCatching { s.goAway(GoAwayReason.SHUTDOWN) }
        drivers.toList().forEach { runCatching { it.close() } }
        drivers.clear()
        housekeeping?.interrupt()
        housekeeping = null
        try {
            sessionNode.inboundRefused.flush(force = true)
        } catch (_: Exception) {
            // the ledger is unavailable: the count stays in the counter
        }
    }

    override fun close() {
        disable()
        worker.shutdownNow()
    }

    /** Local timers only: the refused-inbound row, the pairing window clock, the band sampler and the listener's view of the network. It sends nothing and dials nothing. */
    fun tick() {
        if (!enabled) return
        try {
            sessionNode.inboundRefused.flush()
        } catch (_: Exception) {
            // the row could not be made durable; the count stays for the next window
        }
        statePublisher.refresh()
        listener.refresh()
        pairing.tick(clock.nowMs())
    }

    private fun housekeepingLoop() {
        while (enabledFlag.get() && !Thread.currentThread().isInterrupted) {
            try {
                Thread.sleep(config.tickMs)
            } catch (_: InterruptedException) {
                return
            }
            runCatching { tick() }
        }
    }

    // ---------------------------------------------------------------------------------------------------------------- networks

    fun listInterfaces(): List<Iface> = interfaces.list()

    /** The owner confirms [ifaceId] as a trusted network. Only WIFI, ETHERNET and the selected OVERLAY can be confirmed. Opens the listener on its addresses when the node is enabled. */
    fun confirmNetwork(ifaceId: String): NetworkConfirmations.ConfirmResult {
        val i = interfaces.list().firstOrNull { it.id == ifaceId } ?: return NetworkConfirmations.ConfirmResult.Refused("NO_SUCH_INTERFACE")
        val r = confirmations.confirm(i)
        if (enabled) listener.refresh()
        return r
    }

    fun unconfirmNetwork(ifaceId: String) {
        confirmations.revoke(ifaceId)
        if (enabled) listener.refresh()
    }

    val boundAddresses: List<String> get() = listener.boundAddresses
    val boundPorts: List<Int> get() = listener.boundPorts

    private fun eligibleLocal(): List<String> = confirmations.eligible(interfaces.list()).addresses

    private fun overlaySelected(): Boolean = confirmations.all().any { it.kind == IfaceKind.OVERLAY }

    private fun advertised(): List<Pair<String, Int>> {
        if (config.advertise.isNotEmpty()) return config.advertise.mapNotNull { e -> Endpoints.parse(e)?.let { it.addr to it.port } }.take(4)
        val ports = listener.boundPorts
        return listener.boundAddresses.zip(ports).take(4)
    }

    private fun isOverlayRange(addr: String): Boolean {
        val o = Endpoints.ipv4Octets(addr) ?: return false
        return o[0] == 100 && o[1] in 64..127
    }

    private fun advertisedWire(): List<Endpoint> = advertised().mapNotNull { (a, p) ->
        runCatching { Endpoint(a, p, if (isOverlayRange(a)) Via.OVERLAY else Via.LAN) }.getOrNull()
    }

    // ---------------------------------------------------------------------------------------------------------------- inbound

    private fun identity(): MeshIdentity = leafIssuer.current().identity

    private fun env(): MeshTlsEnv =
        MeshTlsEnv(registry.asStatusSource(), { Instant.ofEpochMilli(clock.nowMs()) }, { pairing.admits(clock.nowMs()) }, config.productionKeys)

    private fun onInbound(ch: SocketChannel) {
        val source = (ch.remoteAddress as? java.net.InetSocketAddress)?.address?.hostAddress?.substringBefore('%')
        val ticket = if (config.handshakeLimits && source != null) {
            when (val a = limiter.admit(source)) {
                is Admission.Admitted -> a
                is Admission.Refused -> {
                    runCatching { ch.close() }
                    sessionNode.inboundRefused.refused()
                    return
                }
            }
        } else null
        worker.execute {
            val conn = try {
                tls.accept(ch, identity(), env())
            } catch (e: MeshTlsException) {
                ticket?.release()
                refusalLog += InboundRefusal(e.refusal.name, e.chainReject?.name)
                while (refusalLog.size > 64) refusalLog.removeAt(0)
                sessionNode.inboundRefused.refused()
                return@execute
            } catch (e: Exception) {
                ticket?.release()
                acceptErrorLog += generateSequence<Throwable>(e) { it.cause }.take(4).joinToString(" <- ") { it.javaClass.simpleName }
                while (acceptErrorLog.size > 64) acceptErrorLog.removeAt(0)
                runCatching { ch.close() }
                sessionNode.inboundRefused.refused()
                return@execute
            }
            ticket?.release()
            spkis[conn.verifiedPin.nodeId] = conn.peerNodeSpki
            val path = if (source != null && isOverlayRange(source)) PeerPath.OVERLAY else PeerPath.LAN
            when (conn.mode) {
                ConnMode.ESTABLISHED -> adopt(sessionNode.accept(decorate(conn, "listener"), path))
                ConnMode.PAIRING -> pairing.acceptD(conn, decorate(conn, "pairing-listener"))
            }
        }
    }

    private fun adopt(s: Session): Session {
        s.listener = object : SessionListener {
            override fun onPeerEndpoints(endpoints: List<Endpoint>) = learnEndpoints(s.peer, endpoints)
        }
        drivers += SessionDriver(s, { clock.nowMs() }, "mesh-${s.peer.nodeTag}").start()
        return s
    }

    // ---------------------------------------------------------------------------------------------------------------- endpoints

    /** The stored endpoints of [peer], most trusted hint first. */
    fun endpointsOf(peer: Pin): List<StoredEndpoint> = endpoints.endpoints(peer)

    /** The owner typed an address for [peer]. It is stored only if it passes destination eligibility. */
    fun addUserEndpoint(peer: Pin, addr: String, port: Int, via: Via = Via.LAN): Destination {
        val d = DestinationEligibility.check(addr, port, EndpointSource.USER, overlaySelected = overlaySelected(), policy = LoopbackPolicy.addrPolicy())
        if (d == Destination.Eligible) {
            val keep = endpoints.endpoints(peer).filterNot { it.addr == addr && it.port == port && it.source == StoredEndpointSource.USER }
            endpoints.setEndpoints(peer, keep + StoredEndpoint(addr, port, via.wire, StoredEndpointSource.USER, null))
        }
        return d
    }

    /**
     * Endpoints a verified HELLO or HELLO_ACK announced replace the learned (`hello` and `lastKnown`) ones, but only those that pass destination eligibility; `qr`
     * and `user` endpoints stay. When none of them is eligible the old learned ones stay (a hostile peer cannot wipe the book by announcing junk).
     */
    internal fun learnEndpoints(peer: Pin, announced: List<Endpoint>) {
        val ok = announced.filter {
            DestinationEligibility.check(it.addr, it.port, EndpointSource.HELLO, overlaySelected = it.via == Via.OVERLAY && overlaySelected(), policy = LoopbackPolicy.addrPolicy()) == Destination.Eligible
        }
        if (ok.isEmpty()) return
        val keep = endpoints.endpoints(peer).filter { it.source == StoredEndpointSource.QR || it.source == StoredEndpointSource.USER }
        val now = clock.nowMs()
        endpoints.setEndpoints(peer, ok.map { StoredEndpoint(it.addr, it.port, it.via.wire, StoredEndpointSource.HELLO, now) } + keep)
    }

    private fun order(list: List<StoredEndpoint>): List<StoredEndpoint> {
        val rank = mapOf(StoredEndpointSource.HELLO to 0, StoredEndpointSource.LAST_KNOWN to 1, StoredEndpointSource.USER to 2, StoredEndpointSource.QR to 3)
        return list.sortedBy { rank[it.source] ?: 9 }
    }

    // ---------------------------------------------------------------------------------------------------------------- dialing

    /** A live, established, requester-side session to [peer], if one exists. */
    fun liveSession(peer: Pin): Session? =
        sessionNode.sessionsOf(peer).firstOrNull { it.role == PeerRole.TLS_CLIENT && it.established && !it.closed }

    /**
     * Gets a session to [peer]: a live one, or a new dial. [reason] is required (the quiescence law); null is refused with `NO_REASON` and nothing is written. Every
     * endpoint is tried in order; each goes through reason, destination eligibility, authorisation and the durable DIAL intent row before a socket opens.
     */
    fun sessionTo(peer: Pin, reason: ReasonToken?): SessionResult {
        if (reason == null) {
            gate.permit(null)
            return SessionResult(null, "NO_REASON")
        }
        if (!enabled) return SessionResult(null, "NODE_DISABLED")
        liveSession(peer)?.let { return SessionResult(it, "connected") }
        var last = "NO_ENDPOINT"
        val book = order(endpoints.endpoints(peer))
        val fingerprint = book.joinToString(",") { "${it.addr}:${it.port}:${it.source.wire}" }
        // Dial back-off: a peer whose every endpoint just failed is not dialled again by each request that wants it (hosted run 50456970804: 244 dials in 60 s toward the address B had left,
        // one per request). The wait doubles from 2 s to the 30 s cap of the peer transport breaker; it ends at once on a success, on a different endpoint book (a HELLO announced a
        // new address: that is the whole point of learning it) and for an owner act. Nothing is sent and no row is written while it holds: no network event takes place.
        if (reason != ReasonToken.USER_ACTION && dialBackoff.blocked(peer.nodeId, fingerprint, clock.nowMs())) return SessionResult(null, "DIAL_BACKOFF")
        var dialled = false
        for (ep in book) {
            val source = EndpointSource.entries.first { it.wire == ep.source.wire }
            val path = if (ep.via == Via.OVERLAY.wire) DialPath.OVERLAY else DialPath.LAN
            val refused = dialer.preflight(reason, peer, ep.addr, ep.port, source, path)
            if (refused != null) {
                last = refused.code
                continue
            }
            val dest = if (ep.addr.contains(':')) "[${ep.addr}]:${ep.port}" else "${ep.addr}:${ep.port}"
            dialled = true
            val report = try {
                sessionNode.dial(peer, dest, source.wire, Dialer { connectTls(peer, ep.addr, ep.port, path, ChainMode.ExpectPaired(peer)) })
            } catch (_: LedgerUnavailableException) {
                return SessionResult(null, "LEDGER_UNAVAILABLE")
            }
            if (report.connection != null) {
                dialBackoff.succeeded(peer.nodeId)
                val s = sessionNode.openDialed(report, peer)
                adopt(s)
                awaitEstablished(s)
                return SessionResult(s, if (s.established) "connected" else "not-established")
            }
            last = report.code
        }
        if (dialled) dialBackoff.failed(peer.nodeId, fingerprint, clock.nowMs())
        return SessionResult(null, last)
    }

    private fun awaitEstablished(s: Session, timeoutMs: Long = 6_000) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!s.established && !s.closed && System.nanoTime() < end) Thread.sleep(2)
    }

    private fun connectTls(peer: Pin, addr: String, port: Int, path: DialPath, expect: ChainMode, hold: Array<TlsMeshConnection?>? = null): ConnectResult {
        val c = dialer.connect(addr, port, path)
        val ch = c.channel ?: return ConnectResult(
            when (c.outcome) {
                "timeout" -> "timeout"
                "local-address-ineligible" -> "local-network-denied"
                else -> "refused"
            },
        )
        val conn = try {
            tls.dial(ch, identity(), expect, env())
        } catch (e: MeshTlsException) {
            return ConnectResult(DialOutcomes.of(e))
        } catch (_: Exception) {
            runCatching { ch.close() }
            return ConnectResult(DialOutcomes.REFUSED)
        }
        spkis[conn.verifiedPin.nodeId] = conn.peerNodeSpki
        hold?.set(0, conn)
        return ConnectResult(DialOutcomes.CONNECTED, decorate(conn, if (expect is ChainMode.ExpectPairing) "pairing-dialer" else "dialer"), if (path == DialPath.OVERLAY) PeerPath.OVERLAY else PeerPath.LAN)
    }

    // ---------------------------------------------------------------------------------------------------------------- state and manifests (requester side)

    /** Asks [peer] for its banded state. May dial only with [reason]; with no live session and no reason it does nothing. */
    fun requestState(peer: Pin, reason: ReasonToken?, timeoutMs: Long = 10_000): StateResult {
        val s = sessionTo(peer, reason).session ?: return StateResult.Lost
        val f = java.util.concurrent.CompletableFuture<StateResult>()
        s.requestState { f.complete(it) }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { StateResult.Lost }
    }

    /** Asks [peer] for its signed manifest with a fresh challenge; the manifest is verified against the key the TLS chain proved (`Mode.MESH`). */
    fun requestManifest(peer: Pin, reason: ReasonToken?, timeoutMs: Long = 10_000): ManifestResult {
        val s = sessionTo(peer, reason).session ?: return ManifestResult.Lost
        val f = java.util.concurrent.CompletableFuture<ManifestResult>()
        val challenge = ByteArray(32).also { rnd.nextBytes(it) }
        s.requestManifest(challenge) { f.complete(it) }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: Exception) { ManifestResult.Lost }
    }

    /** The digest of the manifest body this node would serve now: the owner approves exactly this value for a peer (Amendment 3 (iii)). Null when there is nothing to claim. */
    fun manifestBodyDigest(): String? {
        val claim = claimInputs.inputs() ?: return null
        val product = claim.source.bench() ?: return null
        val inputs = ManifestInputs(claim.producer.copy(harness = claim.producer.harness.copy(methodologyId = product.methodologyId)), claim.device, product.doc)
        return ManifestComposer(nik, config.manifestConfFloor, claim.knownBadConf, config.productionKeys).bodyDigest(inputs)
    }

    /** The owner approves the CURRENT manifest body for [peer]. A changed body needs a new approval. */
    fun approveManifestFor(peer: Pin): Boolean {
        val d = manifestBodyDigest() ?: return false
        approvals.approve(peer.nodeId, d)
        return true
    }

    private inner class FacadeManifestPort : ManifestPort {
        override fun present(challenge: ByteArray): ByteArray? = null

        override fun present(peer: Pin, challenge: ByteArray): ByteArray? {
            val claim = claimInputs.inputs() ?: return null
            val product = claim.source.bench() ?: return null
            val inputs = ManifestInputs(claim.producer.copy(harness = claim.producer.harness.copy(methodologyId = product.methodologyId)), claim.device, product.doc)
            val composer = ManifestComposer(nik, config.manifestConfFloor, claim.knownBadConf, config.productionKeys)
            val hasScope = registry.authorize(peer, "manifest") is xyz.mdhv.asom.mesh.trust.AuthDecision.Allow
            if (!approvals.mayServe(peer.nodeId, hasScope, composer.bodyDigest(inputs))) return null
            return try {
                composer.composeOwn(inputs, challenge, clock.nowMs(), claim.seqStore).container
            } catch (_: ManifestUnavailable) {
                null
            }
        }

        override fun contextFor(peer: Pin, challenge: ByteArray): VerifyContext = VerifyContext(
            Mode.MESH, pinnedSpki = spkis[peer.nodeId], expectedChallenge = challenge, confFloor = config.manifestConfFloor,
            productionKeys = config.productionKeys, nowMs = clock.nowMs(),
        )
    }

    // ---------------------------------------------------------------------------------------------------------------- registry operations

    fun peers(): List<PeerInfo> = peerStore.pins().map { p ->
        val st = (registry.statusLookup(p) as? xyz.mdhv.asom.mesh.trust.StatusLookup.Known)?.status
        PeerInfo(p, st, registry.granted(p), registry.authorizeOutbound(p) is OutboundDecision.Allow)
    }

    fun pausePeer(p: Pin): RegistryResult = registry.pause(p, clock.nowMs())
    fun restorePeer(p: Pin): RegistryResult = registry.restore(p, clock.nowMs())
    fun revokePeer(p: Pin): RegistryResult = registry.revoke(p, clock.nowMs()).also { approvals.revoke(p.nodeId) }
    fun revokeCorrupt(p: Pin): RegistryResult = registry.revokeCorrupt(p, clock.nowMs())
    fun forgetPeer(p: Pin): RegistryResult = registry.forget(p).also { endpoints.setEndpoints(p, emptyList()); approvals.revoke(p.nodeId) }
    fun setInboundScopes(p: Pin, s: Set<Scope>): RegistryResult = registry.setInboundScopes(p, s)
    fun setRoute(p: Pin, enabled: Boolean, ceiling: RouteCeiling = RouteCeiling.D1): RegistryResult = registry.setRoute(p, enabled, ceiling)

    // ---------------------------------------------------------------------------------------------------------------- pairing

    internal val pairing = PairingCoordinator(
        PairingHost(
            pin = pin, name = config.name, platform = config.platform.wire, keyTier = config.keyTier.wire, grants = config.pairingGrants,
            clock = clock, ids = ids, rnd = rnd, registry = registry, ledger = ledger, sessionNode = sessionNode, decorate = decorate,
            advertised = { advertised() }, worker = worker,
            dialPairing = { pinD, addr, port, source -> dialPairing(pinD, addr, port, source) },
            storeEndpoints = { p, eps -> storeQrEndpoints(p, eps) },
        ),
    )

    /** The owner opens the 120 s, single-use pairing window and gets the QR text to show. This node is D. Needs the listener to be bound (an enabled node with a confirmed network). */
    fun openPairingWindow(): PairingWindow = pairing.open()

    /**
     * The owner scanned [qr] on this node (this node is S): it dials the QR endpoints (an owner act, so the reason is [ReasonToken.USER_ACTION]) and runs the ceremony.
     * The returned handle shows the SAS to read to D's owner.
     */
    fun join(qr: String): PairingHandle = pairing.join(qr)

    /** The owner approves on this node. On D, [typedSas] is the code typed from S's screen (a wrong or missing code never counts, three wrong end the ceremony). */
    fun approve(typedSas: String? = null, approve: Boolean = true) = pairing.approve(typedSas, approve)

    fun cancelPairing() = pairing.cancel()

    val pairingHandle: PairingHandle? get() = pairing.handle

    /**
     * TEST-ONLY: the SAS that S shows, computed on D once S opened its commitment, so a labelled test binary can auto-approve a ceremony. Returns null unless the
     * test-only policy is on (the testkit sentinel on the class path AND `-Dasom.mesh.testLoopback=true`); a shipped node never answers.
     */
    fun testOnlyExpectedSas(): String? = if (LoopbackPolicy.allowed()) pairing.expectedSasForTests() else null

    private fun storeQrEndpoints(peer: Pin, eps: List<StoredEndpoint>) {
        val ok = eps.filter { DestinationEligibility.check(it.addr, it.port, EndpointSource.QR, overlaySelected = overlaySelected(), policy = LoopbackPolicy.addrPolicy()) == Destination.Eligible }
        endpoints.setEndpoints(peer, ok + endpoints.endpoints(peer).filter { e -> ok.none { it.addr == e.addr && it.port == e.port } })
    }

    internal fun dialPairing(pinD: Pin, addr: String, port: Int, source: EndpointSource): PairDial {
        val path = if (isOverlayRange(addr)) DialPath.OVERLAY else DialPath.LAN
        // the pairing dial is an owner act; it passes eligibility and the DIAL intent row like any other, but the pin is not yet in the registry
        val refused = DestinationEligibility.check(addr, port, source, overlaySelected = path == DialPath.OVERLAY, policy = LoopbackPolicy.addrPolicy())
        if (!gate.permit(ReasonToken.USER_ACTION)) return PairDial(null, null, null, "NO_REASON")
        if (refused is Destination.Refused) return PairDial(null, null, null, "DEST_" + refused.code)
        val hold = arrayOfNulls<TlsMeshConnection>(1)
        val dest = if (addr.contains(':')) "[$addr]:$port" else "$addr:$port"
        val report = try {
            sessionNode.dial(pinD, dest, source.wire, Dialer { connectTls(pinD, addr, port, path, ChainMode.ExpectPairing(pinD), hold) })
        } catch (_: LedgerUnavailableException) {
            return PairDial(null, null, null, "LEDGER_UNAVAILABLE")
        }
        val c = report.connection ?: return PairDial(null, null, null, report.code)
        return PairDial(c, hold[0]?.verifiedPin, report, report.code)
    }
}

/** A pairing dial's result: the connection, the pin TLS proved, the DIAL report (session id and handshake figure) and the outcome word. */
internal class PairDial(val conn: MeshConnection?, val presented: Pin?, val report: xyz.mdhv.asom.mesh.session.DialReport?, val code: String)

/** The dialer's row writer is not used by the facade (it writes its DIAL rows through the session node, which owns the session id); this keeps [MeshDialer] constructible. */
internal object DialRowsNoop : xyz.mdhv.asom.mesh.transport.DialRows {
    override fun intent(peer: Pin, destAddr: String, source: EndpointSource, path: DialPath) = Unit

    override fun outcome(peer: Pin, destAddr: String, code: String, handshakeBytes: Long?) = Unit
}

/**
 * The per-peer back-off of [MeshNode.sessionTo] after a round of dials in which no endpoint connected. It holds only while the endpoint book is the one that failed (`fingerprint`),
 * so a HELLO that announces a new address lifts it at once. Thread-safe; time is passed in.
 */
internal class DialBackoff(private val baseMs: Long = 2_000, private val capMs: Long = 30_000) {
    private class State(var failures: Int, var untilMs: Long, var fingerprint: String)

    private val peers = HashMap<String, State>()

    @Synchronized fun blocked(nodeId: String, fingerprint: String, nowMs: Long): Boolean {
        val st = peers[nodeId] ?: return false
        if (st.fingerprint != fingerprint) {
            peers.remove(nodeId)
            return false
        }
        return nowMs < st.untilMs
    }

    @Synchronized fun failed(nodeId: String, fingerprint: String, nowMs: Long) {
        val st = peers[nodeId]?.takeIf { it.fingerprint == fingerprint } ?: State(0, 0, fingerprint)
        st.failures++
        st.untilMs = nowMs + minOf(capMs, baseMs shl minOf(st.failures - 1, 20))
        peers[nodeId] = st
    }

    @Synchronized fun succeeded(nodeId: String) { peers.remove(nodeId) }
}
