package xyz.mdhv.asom.desktop.mesh

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.provider.ProviderSeam
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.mesh.node.ReasonToken
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.policy.BatteryBand
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.mesh.policy.StateDoc
import xyz.mdhv.asom.mesh.session.StateResult
import xyz.mdhv.asom.mesh.policy.PeerStatus
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.meshrouter.AdviceCodes
import xyz.mdhv.asom.meshrouter.Advisor
import xyz.mdhv.asom.meshrouter.AdvisorEngine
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
import xyz.mdhv.asom.meshrouter.LocalModelAdvisor
import xyz.mdhv.asom.meshrouter.MeshPipeline
import xyz.mdhv.asom.meshrouter.MeshRequest
import xyz.mdhv.asom.meshrouter.MeshResult
import xyz.mdhv.asom.meshrouter.MeshSnapshot
import xyz.mdhv.asom.meshrouter.MeshTrace
import xyz.mdhv.asom.meshrouter.FileTraceSink
import xyz.mdhv.asom.meshrouter.MeshNodePeerExecutor
import xyz.mdhv.asom.meshrouter.NodeView
import xyz.mdhv.asom.meshrouter.PeerAlias
import xyz.mdhv.asom.meshrouter.PeerBody
import xyz.mdhv.asom.meshrouter.PeerLimits
import xyz.mdhv.asom.meshrouter.PeerRowView
import xyz.mdhv.asom.meshrouter.PriorSources
import xyz.mdhv.asom.meshrouter.SelfSituation
import xyz.mdhv.asom.meshrouter.Tier
import xyz.mdhv.asom.meshrouter.TraceSink

/**
 * Borrowing: a local caller's request goes through [MeshPipeline] (plan, advise within bounds, place with reservations, fail over before commit, interrupt in
 * band after commit) with three executors: this machine's engine, a paired peer (over [xyz.mdhv.asom.mesh.node.MeshNode]) and the cloud tier.
 *
 * CLOUD MEMBERS (owner directive 2026-12-08, item 3): the providers this node holds a key for in its own vault are members of its own router ([providers], a
 * [ProviderSeam]); a cloud attempt runs through the `:server` drivers with that key, after the pipeline's durable intent row. Cloud members are local to this
 * node's router: no frame, state or manifest carries them, so a peer cannot borrow them and no key can travel (docs/s3/DESKTOP.md "Cloud members").
 *
 * Peer files are known only through the lender's banded STATE `held` list (catalogue file hashes) mapped through the requester's catalogue; the priors are the
 * DECLARED class priors (origin DECLARED). A requester does not fetch manifests in this stage.
 */
class MeshBorrow(
    private val svc: MeshService,
    private val engine: LocalEngine,
    private val hooks: MeshHooks,
    private val shaOf: (String) -> String,
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true }
    private val clock: Clock = hooks.clock
    private val traceOn = java.util.concurrent.atomic.AtomicReference<FileTraceSink?>(null)
    private val forwarding = TraceSink { line -> traceOn.get()?.write(line) }
    private val trace = MeshTrace(forwarding)
    private val book = xyz.mdhv.asom.meshrouter.ReservationBook(xyz.mdhv.asom.meshrouter.MeshConfig())
    private val kicks = xyz.mdhv.asom.meshrouter.KickBook(xyz.mdhv.asom.meshrouter.MeshConfig())
    @Volatile private var advisor: Advisor? = null
    @Volatile private var advisorModel: String = ""
    @Volatile private var advisorState: String = "off"
    @Volatile private var pipelineRef: MeshPipeline? = null
    private val stateCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, StateDoc>>()

    /** This node's cloud members: the providers it holds a key for in its OWN vault (never the wire, never node.json), executed through the `:server` drivers. */
    val providers = ProviderSeam(svc.vault, hooks.catalogue, hooks.providerOverride, hooks.providerDrivers ?: ProviderSeam.DEFAULT_DRIVERS, clock = { clock.nowMs() })

    private val pipeline: MeshPipeline
        @Synchronized get() = pipelineRef ?: build().also { pipelineRef = it }

    private fun ownPin(): String = svc.nodeOrNull()?.pin?.nodeId ?: ""

    private fun build(): MeshPipeline = MeshPipeline(
        snapshots = { snapshot() },
        local = LocalExec(),
        peer = MeshNodePeerExecutor(requireNotNull(svc.nodeOrNull()) { "mesh node is not open" }, { pkg, pin -> PeerAlias.of(svc.stateFile.aliasKey(), pkg, pin.nodeId) }, { clock.nowMs() }),
        cloud = providers.executor(),
        ledger = svc.ledgerSink,
        apps = { pkg -> AppPolicy(pkg, meshAllowed = true, cloudBanned = false, deviceOnly = false, allowMeshOnMetered = true, neverCloudWhenDevicesCanAnswer = false) },
        clock = clock,
        book = book,
        kicks = kicks,
        trace = trace,
        advisor = advisor,
        advisorModel = advisorModel,
        occupancy = { engine.occupancy() },
        ownNikPin = ownPin(),
    )

    // ------------------------------------------------------------------------------------------------------------------------------------ snapshot

    private fun catalogue(): Catalogue = hooks.catalogue()

    private fun fileOf(modelId: String, sha: String): FileKey? {
        val m = catalogue().model(modelId) ?: return null
        val f = m.files.firstOrNull { it.sha256 == sha } ?: return null
        return FileKey(m.id, f.sha256, f.quant, f.bytes, m.rank, FileKind.CHAT, m.ctx ?: ctxOf(m))
    }

    /** The catalogue states a context only for some models; a desktop engine runs every model at the desktop class context (RamRule), which is what the node really serves. */
    private fun ctxOf(m: xyz.mdhv.asom.catalogue.ModelEntry): Long = m.ctx ?: xyz.mdhv.asom.desktop.engine.EngineWiring.DESKTOP_NCTX.toLong()

    private fun filesFor(held: List<String>): List<FileKey> =
        catalogue().models.flatMap { m -> m.files.filter { it.sha256 in held }.map { f -> FileKey(m.id, f.sha256, f.quant, f.bytes, m.rank, FileKind.CHAT, ctxOf(m)) } }

    private fun tieKey(pin: String): String = MessageDigest.getInstance("SHA-256").digest(("asom-tie/1" + pin).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun selfView(now: Long): NodeView {
        val n = svc.nodeOrNull()
        val id = n?.pin?.nodeId ?: ""
        val models = runCatching { engine.installedModels() }.getOrDefault(emptyList())
        val files = models.mapNotNull { m -> catalogue().model(m.id)?.files?.firstOrNull()?.let { f -> fileOf(m.id, f.sha256) } }
        val occ = engine.occupancy()
        val power = runCatching { svc.runtime.platform.power().read() }.getOrNull()
        val thermal = runCatching { svc.runtime.platform.thermal().read() }.getOrNull()
        val cls = if (power?.hasBattery == true) DeviceClass.LAPTOP else DeviceClass.DESKTOP
        val priors = PriorSources.priorsOf(PriorSources.declared(id, cls, "cpu", files))
        return NodeView(
            nodeId = id, nodeTag = n?.pin?.nodeTag ?: "self", tier = Tier.SELF, deviceClass = cls, peer = null, files = files, priors = priors,
            self = SelfSituation(
                batteryPermille = power?.batteryPercent?.let { it * 10 }, charging = power?.charging ?: true, onBattery = power?.source?.wire == "battery", saver = power?.saver ?: false,
                batteryDesignMilliWh = null, thermalCode = thermal?.band ?: 0, governor = when (thermal?.band ?: 0) { 0 -> Governor.RUN; 1 -> Governor.QUEUE; else -> Governor.HOLD },
                availBytes = runCatching { xyz.mdhv.asom.desktop.engine.DesktopMemoryProbe.availableBytes() }.getOrNull(), loaded = models.filter { it.loaded }.map { it.id }.toSet(),
                userActive = false, busyForMs = 0, hasEngine = engine.hasLocalEngine, backend = "cpu", localQueueMs = occ.estQueueMs ?: 0,
            ),
            state = null, stateRxMonoMs = null, sessionOpen = false, goawaySeen = false, link = null, breaker = BreakerView(null, null), lastSameFileMonoMs = emptyMap(), ownReservationsMs = 0,
        )
    }

    private fun peerView(pin: Pin, now: Long): NodeView? {
        val n = svc.nodeOrNull() ?: return null
        val cached = stateCache[pin.nodeId]?.takeIf { now - it.first < STATE_TTL_MS }
        val doc = cached?.second ?: (n.requestState(pin, ReasonToken.LOCAL_CALLER_REQUEST, 4_000) as? StateResult.Ok)?.doc?.also { stateCache[pin.nodeId] = now to it } ?: return null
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
        val n = svc.nodeOrNull()
        val routable = svc.peers().filter { it.status == PeerStatus.PAIRED.name && it.route && it.outboundAllowed }
        val peers = routable.mapNotNull { p -> runCatching { peerView(p.pin, now) }.getOrNull() }
        val cloud = providers.frozenCloud()
        return MeshSnapshot(
            nowMonoMs = now, wallNowMs = now, meshGlobalOn = true, self = selfView(now), peers = peers, cloud = cloud, tracker = emptyMap(), caps = emptyMap(), appEwmaOut = emptyMap(),
            config = xyz.mdhv.asom.meshrouter.MeshConfig(), requesterTieKey = n?.pin?.nodeId?.let { tieKey(it) },
        )
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ executors

    private inner class LocalExec : LocalExecutor {
        override suspend fun execute(ctx: AttemptCtx): ExecResult {
            val modelId = ctx.planned.file!!.modelId
            val req = ctx.request
            val parsed = json.parseToJsonElement(String(req.body, Charsets.UTF_8)).jsonObject
            val body = JsonObject(parsed + ("model" to JsonPrimitive(modelId)))
            val t0 = clock.nowMs()
            fun record(tokensOut: Long?) = RouteRecord(
                ts = clock.nowMs(), callerPkg = req.callerPkg, requestedModel = req.requestedModel, servedProvider = "local", servedModel = modelId, egress = Egress.LOCAL,
                costBasis = CostBasis.NONE, latencyMs = clock.nowMs() - t0, status = 200, tokensOut = tokensOut,
            )
            return try {
                if (!req.stream) {
                    val resp = engine.chatCompletion(body)
                    ExecResult.Served(record(null), body = resp.toString())
                } else {
                    var n = 0L
                    engine.streamChatCompletion(body).collect { chunk ->
                        n++
                        ctx.progress.firstByte(clock.nowMs())
                        ctx.out.chunk("data: $chunk\n\n".toByteArray(Charsets.UTF_8))
                    }
                    ctx.out.chunk("data: [DONE]\n\n".toByteArray(Charsets.UTF_8))
                    ExecResult.Served(record(n))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ExecResult.Failed("LOCAL_ENGINE_ERROR", 503, contentLeft = false, breaker = false)
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ infer

    class Outcome(val result: MeshResult)

    /**
     * Runs one caller request. [onChunk] receives response bytes as they arrive (a stream) or once (a non-stream body). The caller is named by the daemon from the
     * socket's peer credentials (`local-uid:<user>`), never by the request.
     */
    fun infer(callerPkg: String, body: JsonObject, onChunk: (ByteArray) -> Unit): MeshResult = svc.withBorrowLease {
        val model = (body["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw MeshRefused("BAD_REQUEST", "the request has no model")
        val stream = (body["stream"] as? JsonPrimitive)?.booleanOrNull == true
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val maxTokens = ((body["max_tokens"] ?: body["max_completion_tokens"]) as? JsonPrimitive)?.intOrNull
        val req = MeshRequest(
            callerPkg = callerPkg, requestedModel = model, op = "chat", stream = stream, body = bytes, promptTokens = (bytes.size / 4).coerceAtLeast(1),
            promptBytes = bytes.size.toLong(), maxTokens = maxTokens, peerEligible = !PeerBody.needsUnsupported(body),
        )
        val client = object : ClientChannel {
            override fun commit(headers: Map<String, String>) {}
            override fun chunk(bytes: ByteArray) = onChunk(bytes)
            override fun interrupted() = onChunk(INTERRUPTED_EVENT)
        }
        val res = runBlocking { pipeline.handle(req, client) }
        if (!stream && res.body != null) onChunk(res.body!!.toByteArray(Charsets.UTF_8))
        res
    }

    /**
     * Why a request for [model] would go where it would: the plan (tier, node tag, score reason) and every exclusion with its filter code (`F4_MODEL`, `F9_AVAILABILITY`, ...).
     * Local reads only: it builds the snapshot the router would use (which may ask a peer for its banded state, as any request does) and sends no content.
     */
    fun explain(model: String): List<String> = svc.withBorrowLease {
        val body = buildJsonObject { put("model", model); put("max_tokens", 16) }
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val app = AppPolicy("local-uid:explain", meshAllowed = true, cloudBanned = false, deviceOnly = false, allowMeshOnMetered = true, neverCloudWhenDevicesCanAnswer = false)
        val q = xyz.mdhv.asom.meshrouter.MeshQuery(xyz.mdhv.asom.routing.RouteQuery(model, null, emptyList(), false), "chat", true, (bytes.size / 4).coerceAtLeast(1), bytes.size.toLong(), 16, app, 60_000)
        val snap = snapshot()
        val out = ArrayList<String>()
        try {
            val plan = xyz.mdhv.asom.meshrouter.MeshRouter().plan(q, snap)
            plan.attempts.forEachIndexed { i, a -> out += "attempt $i: ${a.tier} ${a.nodeId?.let { id -> snap.peers.firstOrNull { it.nodeId == id }?.nodeTag } ?: "-"} usable=${a.usable} ${a.reason}" }
            plan.excluded.forEach { out += "excluded: ${it.tier} ${snap.peers.firstOrNull { p -> p.nodeId == it.nodeId }?.nodeTag ?: "self"} ${it.code} ${it.detail ?: ""}".trim() }
        } catch (e: xyz.mdhv.asom.meshrouter.MeshPlanException) {
            out += "no plan: ${e.code}: ${e.message}"
            e.excluded.forEach { out += "excluded: ${it.tier} ${it.code} ${it.detail ?: ""}".trim() }
        }
        out += "peers considered: ${snap.peers.size} (routable paired peers whose state could be read)"
        out
    }

    /** The last [limit] terminal rows this node's pipeline wrote (decisions), newest last, as JSONL. */
    fun routeLog(limit: Int = 20): List<String> =
        pipeline.written.filter { it.terminal == true }.takeLast(limit).map { JsonlLedgerSink.JSON.encodeToString(RouteRecord.serializer(), it) }

    // ------------------------------------------------------------------------------------------------------------------------------------ advisor and trace

    fun advisorStatus(): JsonObject = buildJsonObject {
        put("state", advisorState)
        put("model", advisorModel.ifEmpty { null })
    }

    /**
     * `advisor on <model>`: builds a SECOND engine instance restricted to the advisor model. If the host cannot (no native runtime, no second handle) the advisor
     * stays `unavailable` and nothing is shared with the serving engine.
     */
    @Synchronized fun advisorOn(model: String): JsonObject {
        // the advisor's engine is never the serving engine, nor the engine the serving wrapper counts (the same native handle under another object)
        val serving = (engine as? QueueCountingEngine)?.inner
        val dedicated = AdvisorEngine.dedicated(engine, { true }) { svc.advisorFactory()(model)?.takeIf { it !== serving && it.hasLocalEngine } }
        if (dedicated.engine() == null) {
            advisor = null
            advisorModel = model
            advisorState = "unavailable"
        } else {
            advisor = LocalModelAdvisor(dedicated, model, svc.ledgerSink, { clock.nowMs() })
            advisorModel = model
            advisorState = "on"
        }
        svc.stateFile.update { it.copy(advisorModel = model) }
        rebuild()
        return advisorStatus()
    }

    @Synchronized fun advisorOff(): JsonObject {
        advisor = null
        advisorModel = ""
        advisorState = "off"
        svc.stateFile.update { it.copy(advisorModel = null) }
        rebuild()
        return advisorStatus()
    }

    private fun rebuild() {
        pipelineRef?.close()
        pipelineRef = null
    }

    fun traceActive(): Boolean = traceOn.get() != null

    @Synchronized fun traceOn() {
        if (traceOn.get() == null) traceOn.set(FileTraceSink(svc.paths.stateDir))
        svc.stateFile.update { it.copy(trace = true) }
    }

    @Synchronized fun traceOff() {
        traceOn.getAndSet(null)?.close()
        svc.stateFile.update { it.copy(trace = false) }
    }

    fun traceFile(): Path = svc.paths.stateDir.resolve(FileTraceSink.FILE_NAME)

    fun traceLines(): List<String> {
        val f = traceFile()
        if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        return Files.readAllLines(f, Charsets.UTF_8)
    }

    override fun close() {
        traceOn.getAndSet(null)?.close()
        pipelineRef?.close()
    }

    private companion object {
        const val STATE_TTL_MS = 5_000L
        val INTERRUPTED_EVENT: ByteArray = "data: {\"error\":{\"message\":\"the peer stream was interrupted\",\"type\":\"server_error\",\"code\":\"MESH_STREAM_INTERRUPTED\"}}\n\n".toByteArray(Charsets.UTF_8)
    }
}
