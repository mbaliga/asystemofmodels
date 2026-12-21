package xyz.mdhv.asom.desktop.mesh

import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.desktop.DesktopPlatform
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.KeyStorage
import xyz.mdhv.asom.desktop.NodeConfig
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.desktop.NodeRuntime
import xyz.mdhv.asom.desktop.governor.LenderState
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.MeshListenerCheck
import xyz.mdhv.asom.desktop.vault.DesktopKeyVault
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.manifest.NikSigner
import xyz.mdhv.asom.mesh.identity.MemoryLeafStore
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.JvmInterfaceProvider
import xyz.mdhv.asom.mesh.net.NetworkConfirmation
import xyz.mdhv.asom.mesh.net.NetworkConfirmations
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.PairingHandle
import xyz.mdhv.asom.mesh.node.PeerInfo
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.SecureIds
import xyz.mdhv.asom.mesh.transport.MeshConnection
import xyz.mdhv.asom.mesh.trust.FileRegistryStore
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.RegistryResult
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.trust.StoreRead
import xyz.mdhv.asom.mesh.wire.KeyTier
import xyz.mdhv.asom.mesh.wire.Platform

/**
 * Seams a host or a test may replace. Production passes none: the real interface provider, the compiled-in catalogue, the wall clock, the node's own engine
 * as the lender's engine, no frame tap. The test launcher passes a loopback interface provider, a scripted lender engine and a frame tap (testkit only).
 */
class MeshHooks(
    /** Null: the host's own provider ([xyz.mdhv.asom.desktop.DesktopPlatform.interfaceProvider]), else core's [JvmInterfaceProvider]. */
    val interfaces: InterfaceProvider? = null,
    val decorate: (MeshConnection, String) -> MeshConnection = { c, _ -> c },
    val lenderEngine: EnginePort? = null,
    val heldShas: (() -> List<String>)? = null,
    val catalogue: () -> Catalogue = { StarterCatalogue.load() },
    val clock: Clock = Clock.SYSTEM,
    /** Builds the advisor's OWN engine instance for a model; null means it cannot (the advisor then stays `unavailable`). Never the serving engine. */
    val advisorEngineFactory: ((modelId: String) -> LocalEngine?)? = null,
    val deviceName: String? = null,
    /** Test seam: a stand-in for the node's own engine (a real node uses the engine the native library provides, or NoopEngine). */
    val localEngine: LocalEngine? = null,
    /** How long the node stays enabled after a borrow ended, so that a burst of requests reuses its sessions. */
    val borrowLingerMs: Long = 3_000,
    /** Test seam for `--interactive`: a scripted console. Null in production: the node's own real terminal ([SystemInteractiveConsole]) or a refusal. */
    val console: (() -> InteractiveConsole?)? = null,
    /** TEST ONLY: provider id to a loopback or fleet-internal base URL ([xyz.mdhv.asom.desktop.provider.ProviderOverride]). Production passes none: the provider's real https host. */
    val providerOverride: xyz.mdhv.asom.desktop.provider.ProviderOverride = xyz.mdhv.asom.desktop.provider.ProviderOverride.NONE,
    /** Test seam: the provider drivers (null: the `:server` OpenAI-compatible and Anthropic drivers). */
    val providerDrivers: ((xyz.mdhv.asom.catalogue.ProviderKind) -> xyz.mdhv.asom.server.driver.ProviderDriver)? = null,
) {
    /** The same hooks with a (validated, test-only) provider override; used by the node's start for `ASOM_TEST_PROVIDER_URLS`. */
    fun withProviderOverride(o: xyz.mdhv.asom.desktop.provider.ProviderOverride) = MeshHooks(
        interfaces, decorate, lenderEngine, heldShas, catalogue, clock, advisorEngineFactory, deviceName, localEngine, borrowLingerMs, console, o, providerDrivers,
    )
}

class MeshRefused(val code: String, message: String) : IllegalStateException(message)

/**
 * The mesh of one desktop node: [MeshNode] (pairing, registry, sessions, lender) and the router ([MeshBorrow]) behind one object that the control handler and
 * the desktop app both call.
 *
 * The listener rule (Amendment 3, S3_PLAN 4.6): the listener is opened only on a confirmed interface and only for a reason: lending (SERVING or DRAINING), an
 * open pairing ceremony, or a borrow in progress. [MeshNode] (core, not changed here) couples its listener to `enable()` and dialing needs the node enabled, so
 * a borrow keeps the confirmed-interface listener bound for the length of the request plus [MeshHooks.borrowLingerMs]. That is recorded as ERR-S3-DK-2 in
 * docs/s3/DESKTOP.md. Quiescence itself (no dial, no frame without a reason token) is core's.
 */
class MeshService(
    val paths: NodePaths,
    private val platform: DesktopPlatform,
    val config: NodeConfig,
    val runtime: NodeRuntime,
    private val engine: LocalEngine,
    private val ledger: JsonlLedgerSink,
    val vault: DesktopKeyVault,
    private val hooks: MeshHooks = MeshHooks(),
    /** What the node builds an advisor's own engine with when the hooks give none: a second engine instance over the same native runtime (see NodeMain). */
    val defaultAdvisorFactory: (modelId: String) -> LocalEngine? = { null },
) : AutoCloseable {
    internal fun advisorFactory(): (String) -> LocalEngine? = hooks.advisorEngineFactory ?: defaultAdvisorFactory

    private val interfaceProvider: InterfaceProvider = hooks.interfaces ?: platform.interfaceProvider() ?: JvmInterfaceProvider()

    /** One mesh service per state directory: a second holder (another process, or this one twice) is refused before it reads or writes any state. */
    private val instanceLock: java.nio.channels.FileChannel = acquireInstanceLock(paths)

    val stateFile = MeshStateFile(paths.stateDir.resolve("mesh-state.json"))
    private val registryStore = FileRegistryStore(paths.stateDir.resolve("mesh-registry.json"))
    private val baseEnginePort: EnginePort = hooks.lenderEngine ?: LocalEnginePort(engine, hooks.catalogue)
    private val countingPort = CountingEnginePort(baseEnginePort)
    private val enginePort: EnginePort get() = countingPort
    private val shaOf: (String) -> String = { id -> (baseEnginePort as? LocalEnginePort)?.shaOf(id) ?: runCatching { hooks.catalogue().model(id)?.files?.firstOrNull()?.sha256 }.getOrNull() ?: "0".repeat(64) }
    val ledgerSink = MeshLedgerSink { r ->
        try {
            runBlocking { ledger.append(r) }
        } catch (e: Exception) {
            throw LedgerWriteException("the desktop ledger did not take the row", e)
        }
    }

    @Volatile private var nodeRef: MeshNode? = null
    private val leases = AtomicInteger()
    @Volatile private var lingerUntilMs = 0L
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "asom-mesh-service").apply { isDaemon = true } }
    @Volatile private var ticks = 0L
    @Volatile private var closed = false
    private val confirmations = NetworkConfirmations(stateFile.read().confirmed.mapNotNull { c ->
        IfaceKind.entries.firstOrNull { it.name == c.kind }?.let { NetworkConfirmation(c.ifaceId, it, c.fingerprint) }
    })
    val borrow: MeshBorrow by lazy { MeshBorrow(this, engine, hooks, shaOf) }

    init {
      try {
        // a trace sink and an advisor are per-run: nothing reopens them at start, so the state file must not claim them
        runCatching { if (stateFile.read().let { it.trace || it.advisorModel != null }) stateFile.update { it.copy(trace = false, advisorModel = null) } }
        // a node the owner enabled earlier opens its identity again at start (never creates one: that is the first mesh-enable's act)
        if (stateFile.read().enabled) runCatching { openNode(create = false) }
        scheduler.scheduleWithFixedDelay({ runCatching { housekeeping() } }, 250, 250, TimeUnit.MILLISECONDS)
      } catch (t: Throwable) {
        runCatching { scheduler.shutdownNow() }
        runCatching { instanceLock.close() }
        throw t
      }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ node

    val node: MeshNode? get() = nodeRef

    /** The host's wire word for the identity's key storage (`file`, `os-keystore`, `tpm`, `secure-enclave`, `unknown`), for status and the Keys screen. */
    fun keyStorageWire(): String = runCatching { platform.nikStore(paths).keyStorage.wire }.getOrDefault("unknown")

    val platformId: String get() = platform.id

    val enabled: Boolean get() = stateFile.read().enabled && nodeRef != null

    fun nodeOrNull(): MeshNode? = nodeRef ?: openNode(false)

    @Synchronized private fun openNode(create: Boolean): MeshNode? {
        nodeRef?.let { return it }
        val store = platform.nikStore(paths)
        val nik: NikSigner = store.nikSigner(createIfAbsent = create) ?: return null
        val tier = when (store.keyStorage) {
            KeyStorage.SECURE_ENCLAVE -> KeyTier.SECURE_ENCLAVE
            KeyStorage.TPM -> KeyTier.TPM
            KeyStorage.OS_KEYSTORE -> KeyTier.OS_KEYSTORE
            else -> KeyTier.FILE
        }
        val plat = when (platform.id) { "windows" -> Platform.WINDOWS; "macos" -> Platform.MACOS; else -> Platform.LINUX }
        val name = (hooks.deviceName ?: defaultName()).take(32)
        val probe = DesktopSituationProbe(runtime, platform, engine, shaOf, hooks.heldShas)
        val n = MeshNode(
            xyz.mdhv.asom.mesh.node.MeshConfig(
                name, plat, tier, "asom-node/0.0.0", port = config.meshPort,
                pairingGrants = emptySet(), tickMs = 500, // T5: a fresh pairing grants nothing; the owner checks the boxes (infer, state) afterwards
            ),
            nik, MemoryLeafStore(), registryStore, ledgerSink, interfaceProvider, probe, countingPort, FsmLenderPolicy(runtime, engine),
            clock = hooks.clock, ids = SecureIds(), confirmations = confirmations, decorate = hooks.decorate,
        )
        nodeRef = n
        return n
    }

    private fun defaultName(): String {
        val host = runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull().orEmpty().substringBefore('.')
        val clean = host.filter { it.isLetterOrDigit() || it == '-' }.take(24)
        return if (clean.isEmpty()) "asom-node" else clean
    }

    /** `mesh-enable`: creates the identity (first time only) and turns the mesh on. Nothing listens yet: that needs a confirmed network and a reason. */
    fun meshEnable(): JsonObject {
        val n = openNode(create = true) ?: throw MeshRefused("NO_IDENTITY", "the identity could not be opened")
        stateFile.update { it.copy(enabled = true) }
        reconcile()
        return buildJsonObject { put("enabled", true); put("nodeTag", n.pin.nodeTag); put("listening", n.enabled) }
    }

    fun meshDisable(): JsonObject {
        runtime.disableLending()
        nodeRef?.cancelPairing()
        stateFile.update { it.copy(enabled = false) }
        reconcile()
        return buildJsonObject { put("enabled", false) }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ listener rule

    private fun lending(): Boolean = runtime.fsm.state.let { it == LenderState.SERVING || it == LenderState.DRAINING }

    /** Joins in flight: counted under this service's lock ([reconcile] runs under it) so a join's new handle can never be cancelled by a disable that decided before the handle existed. */
    private var joins = 0

    private fun pairingActive(): Boolean = joins > 0 || (nodeRef?.pairingHandle?.let { !it.finished } ?: false)

    @Volatile private var gateCache: Pair<Long, MeshListenerCheck>? = null

    /**
     * The host's gate (Windows: allow rule with the printed scopes and NLM category Private), cached for [GATE_TTL_MS] because the check may read the
     * firewall. A host that throws is closed: an unreadable condition never opens the listener.
     */
    fun hostGate(): MeshListenerCheck {
        val now = hooks.clock.nowMs()
        gateCache?.let { (at, v) -> if (now - at in 0 until GATE_TTL_MS) return v }
        val n = nodeRef ?: return MeshListenerCheck.Open
        val confirmedIds = n.confirmations.all().map { it.ifaceId }.toSet()
        val v = try {
            platform.meshListenerCheck(config.meshPort, listInterfaces().filter { it.id in confirmedIds })
        } catch (e: Exception) {
            MeshListenerCheck.Closed("GATE_UNREADABLE", e.message ?: e::class.simpleName.orEmpty())
        }
        gateCache = now to v
        return v
    }

    /** Why the listener may be open right now, or null when it must be closed. */
    fun listenerReason(): String? {
        val n = nodeRef ?: return null
        if (!stateFile.read().enabled) return null
        if (n.confirmations.all().isEmpty()) return null
        if (hostGate() !is MeshListenerCheck.Open) return null
        return when {
            lending() -> "lending"
            pairingActive() -> "pairing"
            leases.get() > 0 || hooks.clock.nowMs() < lingerUntilMs -> "borrow"
            else -> null
        }
    }

    @Synchronized fun reconcile() {
        val n = nodeRef ?: return
        val reason = listenerReason()
        if (reason != null && !n.enabled) n.enable() else if (reason == null && n.enabled) n.disable()
    }

    private fun housekeeping() {
        if (closed) return
        ticks++
        if ((ticks * 250) % maxOf(250L, config.sampleIntervalMs) < 250) runtime.tick()
        runtime.drainTick(countingPort.inflight)
        reconcile()
    }

    /** A borrow holds the node enabled for its length; the caller releases it. */
    fun <T> withBorrowLease(block: () -> T): T {
        val n = nodeOrNull() ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        if (!stateFile.read().enabled) throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        if (n.confirmations.all().isEmpty()) throw MeshRefused("NO_CONFIRMED_NETWORK", "no confirmed network: run `asom lan confirm <iface>`")
        leases.incrementAndGet()
        try {
            reconcile()
            return block()
        } finally {
            lingerUntilMs = hooks.clock.nowMs() + hooks.borrowLingerMs
            leases.decrementAndGet()
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ networks

    fun listInterfaces(): List<Iface> = interfaceProvider.list()

    fun confirmationStates(): Map<String, String> = (nodeRef?.confirmations ?: confirmations).states(listInterfaces()).mapValues { it.value.name }

    fun confirmNetwork(ifaceId: String): JsonObject {
        val n = nodeRef ?: throw MeshRefused("MESH_OFF", "enable the mesh first (asom mesh enable)")
        val r = n.confirmNetwork(ifaceId)
        return when (r) {
            is NetworkConfirmations.ConfirmResult.Confirmed -> {
                persistConfirmations(n)
                reconcile()
                buildJsonObject { put("confirmed", ifaceId); put("kind", r.confirmation.kind.name); put("fingerprint", r.confirmation.fingerprint) }
            }
            is NetworkConfirmations.ConfirmResult.Refused -> throw MeshRefused(r.code, "the network was not confirmed: ${r.code}")
        }
    }

    fun unconfirmNetwork(ifaceId: String) {
        val n = nodeRef ?: return
        n.unconfirmNetwork(ifaceId)
        persistConfirmations(n)
        reconcile()
    }

    private fun persistConfirmations(n: MeshNode) {
        stateFile.update { d -> d.copy(confirmed = n.confirmations.all().map { ConfirmedNet(it.ifaceId, it.kind.name, it.fingerprint) }) }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ lending

    fun setLending(on: Boolean): JsonObject {
        if (on) {
            if (nodeRef == null || !stateFile.read().enabled) throw MeshRefused("MESH_OFF", "enable the mesh first (asom mesh enable)")
            runtime.enableLending()
        } else {
            runtime.disableLending()
        }
        reconcile()
        return buildJsonObject {
            put("fsm", runtime.fsm.state.name)
            put("engine", engine.hasLocalEngine)
            put("note", if (on && !engine.hasLocalEngine) "this node has no local engine, so it offers no model to peers" else "")
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ pairing

    /** Pairing never bypasses the host's gate: a closed gate refuses with its code, and nothing is bound. */
    private fun requireHostGate() {
        (hostGate() as? MeshListenerCheck.Closed)?.let { throw MeshRefused(it.code, it.detail) }
    }

    fun openPairing(): xyz.mdhv.asom.mesh.node.PairingWindow {
        val n = nodeRef ?: throw MeshRefused("MESH_OFF", "enable the mesh first (asom mesh enable)")
        if (!stateFile.read().enabled) throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        if (n.confirmations.all().isEmpty()) throw MeshRefused("NO_CONFIRMED_NETWORK", "no confirmed network: run `asom lan confirm <iface>`")
        requireHostGate()
        // the window needs the listener bound; the 120 s clock starts when the window opens
        leases.incrementAndGet()
        try {
            reconcile()
            if (!n.enabled) n.enable()
            return try { n.openPairingWindow() } catch (e: IllegalStateException) { throw MeshRefused("NO_ENDPOINT", e.message ?: "no endpoint") }
        } finally {
            leases.decrementAndGet()
            lingerUntilMs = hooks.clock.nowMs() + 1_000
        }
    }

    fun joinPairing(qr: String): PairingHandle {
        val n = nodeRef ?: throw MeshRefused("MESH_OFF", "enable the mesh first (asom mesh enable)")
        if (!stateFile.read().enabled) throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        if (n.confirmations.all().isEmpty()) throw MeshRefused("NO_CONFIRMED_NETWORK", "no confirmed network: run `asom lan confirm <iface>`")
        requireHostGate()
        // reconcile() may be deciding right now, on the housekeeping tick after the previous ceremony ended, that nothing needs the listener; its disable cancels pairing. Count this join first
        // (the same lock), so that decision either completes before the join starts or sees it (a second pairing straight after a first lost its S handle as CANCELLED on a slow Windows host)
        synchronized(this) { joins++ }
        try {
            val h = n.join(qr)
            reconcile()
            return h
        } finally {
            synchronized(this) { joins-- }
        }
    }

    fun approvePairing(typedSas: String?, approve: Boolean) {
        nodeRef?.approve(typedSas, approve)
    }

    fun cancelPairing() {
        nodeRef?.cancelPairing()
    }

    val pairingHandle: PairingHandle? get() = nodeRef?.pairingHandle

    // ------------------------------------------------------------------------------------------------------------------------------------ peers

    class PeerRow(val pin: Pin, val label: String, val status: String, val inbound: List<String>, val route: Boolean, val outboundAllowed: Boolean, val platform: String = "")

    fun peers(): List<PeerRow> {
        val n = nodeRef ?: return emptyList()
        return n.peers().map { p: PeerInfo ->
            val row = (registryStore.read(p.pin) as? StoreRead.Present)?.row
            PeerRow(p.pin, row?.label ?: "", p.status?.name ?: "CORRUPT", p.granted.map { it.wire }, (row?.routeEnabled ?: 0) != 0, p.outboundAllowed, row?.platform.orEmpty())
        }
    }

    /** A peer by node id, tag or the displayed tag with dashes; ambiguous or unknown is refused. */
    fun resolvePeer(ref: String): Pin {
        val all = peers().map { it.pin }
        val key = ref.replace("-", "").lowercase()
        val hits = all.filter { it.nodeId == ref || it.nodeTag.lowercase() == key || it.nodeId.startsWith(ref) }
        return hits.singleOrNull() ?: throw MeshRefused(if (hits.isEmpty()) "NO_SUCH_PEER" else "AMBIGUOUS_PEER", if (hits.isEmpty()) "no paired device matches \"$ref\"" else "\"$ref\" matches several devices")
    }

    /** How a peer is shown to the owner in a confirmation: its tag and the name it reports about itself (self-reported, so quoted). Refuses an unknown or ambiguous reference. */
    fun describePeer(ref: String): String {
        val pin = resolvePeer(ref)
        val name = peers().firstOrNull { it.pin.nodeId == pin.nodeId }?.label.orEmpty()
        return "${pin.nodeTag}" + if (name.isNotEmpty()) " (calls itself \"${name.filter { !it.isISOControl() }.take(32)}\")" else ""
    }

    private fun result(r: RegistryResult): JsonObject = when (r) {
        is RegistryResult.Changed -> buildJsonObject { put("ok", true); put("to", r.change.to?.name ?: "forgotten") }
        is RegistryResult.Updated -> buildJsonObject { put("ok", true) }
        is RegistryResult.Refused -> throw MeshRefused(r.code.name, "refused: ${r.code.name}")
    }

    fun grant(ref: String, scopes: Set<Scope>, route: Boolean?): JsonObject {
        val n = nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        val p = resolvePeer(ref)
        var out = buildJsonObject { put("ok", true) }
        if (scopes.isNotEmpty()) out = result(n.setInboundScopes(p, scopes))
        if (route != null) out = result(n.setRoute(p, route))
        return out
    }

    /** Sets the inbound scopes of a peer to EXACTLY [scopes] (an empty set withdraws all), and the route flag. The Devices boxes use it so that unchecking really withdraws. */
    fun setScopesExact(ref: String, scopes: Set<Scope>, route: Boolean): JsonObject {
        val n = nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        val p = resolvePeer(ref)
        result(n.setInboundScopes(p, scopes))
        return result(n.setRoute(p, route))
    }

    fun revoke(ref: String): JsonObject = result((nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")).revokePeer(resolvePeer(ref)))

    fun suspend(ref: String): JsonObject = result((nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")).pausePeer(resolvePeer(ref)))

    fun restore(ref: String): JsonObject = result((nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")).restorePeer(resolvePeer(ref)))

    fun forget(ref: String): JsonObject = result((nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")).forgetPeer(resolvePeer(ref)))

    // ------------------------------------------------------------------------------------------------------------------------------------ manifest

    fun manifestShow(): JsonObject {
        val n = nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        val d = n.manifestBodyDigest()
        return buildJsonObject {
            put("available", d != null)
            put("bodyDigest", d)
            put("note", if (d == null) "no manifest: this node has no verified benchmark (S2 verify run) to claim; nothing is served" else "")
        }
    }

    fun manifestShare(ref: String): JsonObject {
        val n = nodeRef ?: throw MeshRefused("MESH_OFF", "the mesh is not enabled")
        val ok = n.approveManifestFor(resolvePeer(ref))
        if (!ok) throw MeshRefused("MANIFEST_UNAVAILABLE", "there is no manifest to approve for that device")
        return buildJsonObject { put("approved", true) }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ status

    fun status(): JsonObject = buildJsonObject {
        val st = stateFile.read()
        val n = nodeRef
        put("enabled", st.enabled)
        put("nodeTag", n?.pin?.nodeTag)
        put("hostLabel", paths.mode.label)
        put("fsm", runtime.fsm.state.name)
        put("engine", engine.hasLocalEngine)
        // LOCAL ONLY (LP-0, LP-1): this result goes to the owner's own control socket; waitingFor is never part of asom.state or a mesh frame.
        put("waitingFor", buildJsonArray { runtime.waitingFor().forEach { add(JsonPrimitive(it)) } })
        put("governorNotes", buildJsonArray { runtime.governorNotes().forEach { add(JsonPrimitive(it)) } })
        put("port", config.meshPort)
        put("listener", buildJsonObject {
            put("open", n?.enabled == true)
            (if (n != null) hostGate() else null).let { g ->
                put("gate", if (g is MeshListenerCheck.Closed) g.code else "open")
                if (g is MeshListenerCheck.Closed) put("gateDetail", g.detail)
            }
            put("reason", listenerReason())
            putJsonArray("bound") { n?.let { x -> x.boundAddresses.zip(x.boundPorts).forEach { add(JsonPrimitive("${it.first}:${it.second}")) } } }
        })
        val states = confirmationStates()
        put("networks", buildJsonArray {
            for (i in listInterfaces()) add(buildJsonObject {
                put("id", i.id); put("name", i.name); put("kind", i.kind.name); put("confirmation", states[i.id] ?: "NONE")
            })
        })
        put("peers", buildJsonArray {
            for (p in peers()) add(buildJsonObject {
                put("tag", p.pin.nodeTag); put("name", p.label); put("status", p.status)
                put("inbound", JsonArray(p.inbound.map { JsonPrimitive(it) })); put("route", p.route); put("selfReported", true)
            })
        })
        put("pairing", pairingHandle?.state)
        put("advisor", borrow.advisorStatus())
        put("trace", borrow.traceActive())
        // cloud members: class, provider id, model ids. No key, no key length, no endpoint (local control result only)
        put("cloudMembers", buildJsonArray {
            for (m in borrow.providers.members()) add(buildJsonObject {
                put("class", m.cls); put("provider", m.providerId); put("kind", m.kind)
                put("models", JsonArray(m.models.map { JsonPrimitive(it) }))
            })
        })
    }

    override fun close() {
        closed = true
        scheduler.shutdownNow()
        runCatching { runtime.disableLending() }
        nodeRef?.close()
        runCatching { borrow.close() }
        (baseEnginePort as? LocalEnginePort)?.close()
        runCatching { instanceLock.close() }
    }
}

internal const val NODE_ALREADY_RUNNING = "NODE_ALREADY_RUNNING"

private fun acquireInstanceLock(paths: NodePaths): java.nio.channels.FileChannel {
    java.nio.file.Files.createDirectories(paths.stateDir)
    val ch = java.nio.channels.FileChannel.open(
        paths.stateDir.resolve("node.lock"),
        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE,
    )
    val held = try {
        ch.tryLock() != null
    } catch (e: java.nio.channels.OverlappingFileLockException) {
        false
    } catch (e: java.io.IOException) {
        runCatching { ch.close() }
        throw e
    }
    if (!held) {
        runCatching { ch.close() }
        throw MeshRefused(NODE_ALREADY_RUNNING, "a node is already running for this user; use asom or stop it")
    }
    return ch
}

private const val GATE_TTL_MS = 2_000L

internal fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
internal fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content?.toBooleanStrictOrNull()
internal fun JsonElement?.prim(): JsonPrimitive? = this as? JsonPrimitive
