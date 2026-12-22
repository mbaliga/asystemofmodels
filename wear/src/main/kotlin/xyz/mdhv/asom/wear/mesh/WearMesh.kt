package xyz.mdhv.asom.wear.mesh

import android.content.Context
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.ledger.LedgerDao
import xyz.mdhv.asom.mesh.android.AndroidMeshInputs
import xyz.mdhv.asom.mesh.android.AndroidMeshNode
import xyz.mdhv.asom.mesh.android.AndroidMeshNodeFactory
import xyz.mdhv.asom.mesh.android.AndroidNikStore
import xyz.mdhv.asom.mesh.android.AndroidSituationProbe
import xyz.mdhv.asom.mesh.android.MeshSnapshotSource
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.PeerInfo
import xyz.mdhv.asom.mesh.session.NoopEngine
import xyz.mdhv.asom.mesh.session.ServingView
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.meshrouter.AppPolicy
import xyz.mdhv.asom.meshrouter.AttemptCtx
import xyz.mdhv.asom.meshrouter.CloudExecutor
import xyz.mdhv.asom.meshrouter.ExecResult
import xyz.mdhv.asom.meshrouter.FileKey
import xyz.mdhv.asom.meshrouter.FileKind
import xyz.mdhv.asom.meshrouter.FrozenCloudView
import xyz.mdhv.asom.meshrouter.LocalExecutor
import xyz.mdhv.asom.meshrouter.MeshNodePeerExecutor
import xyz.mdhv.asom.meshrouter.MeshPipeline
import xyz.mdhv.asom.meshrouter.MeshRequest
import xyz.mdhv.asom.meshrouter.PeerAlias
import xyz.mdhv.asom.meshrouter.SelfSituation
import xyz.mdhv.asom.mesh.policy.Governor

/** What the watch's Devices screen shows. No key, no token; the pairing code is the only secret-ish text and is shown on purpose. */
data class WearMeshUi(
    val on: Boolean = false,
    val nodeEnabled: Boolean = false,
    val ifaces: List<Iface> = emptyList(),
    val confirmed: Set<String> = emptySet(),
    val reconfirm: List<String> = emptyList(),
    val peers: List<PeerInfo> = emptyList(),
    val qr: String? = null,
    val qrExpiresAtMs: Long = 0,
    val pairingState: String? = null,
    val message: String? = null,
)

/** One answer of the watch's Try through the mesh pipeline, with the echo headers built from the SAME record the ledger got. */
data class WearTryResult(val status: Int, val text: String, val egress: String?, val servedBy: String?, val failover: String?)

/**
 * The watch as a mesh REQUESTER (S3 brief D). It never lends (its lender policy never serves, its engine port offers nothing, and nothing here opens a listener
 * except the 120 s pairing window the owner opened on the confirmed address, which is the D role of the ceremony), holds no cloud key (the pipeline's cloud
 * tier is empty and its executor refuses) and keeps its identity key in the TEE (no StrongBox is requested). Every row goes to Room, fail-closed.
 *
 * Try goes through [MeshPipeline] exactly like a phone's request: SELF (the in-process engine), then the paired devices the owner turned "Send my apps' requests to this
 * device" on for. The caller is `self-ui:wear`: the watch's own screen driving the requester built into the same app (ERRATA in docs/s3/ANDROID.md: A10 lists `ut|ios`).
 */
class WearMesh(
    private val ctx: Context,
    private val prefs: android.content.SharedPreferences,
    private val ledgerDao: () -> LedgerDao,
    private val engine: () -> LocalEngine,
    private val catalogue: () -> Catalogue,
    private val onLedgerDegraded: () -> Unit = {},
) {
    private class Built(val mesh: AndroidMeshNode, val snapshots: MeshSnapshotSource, val pipeline: MeshPipeline, val ledger: MeshLedgerSink)

    private val built = AtomicReference<Built?>(null)
    private val _ui = MutableStateFlow(WearMeshUi(on = prefs.getBoolean(KEY_ON, false)))
    val ui: StateFlow<WearMeshUi> get() = _ui
    @Volatile private var pairingOpenUntilMs = 0L
    @Volatile private var borrowPins: Set<String> = emptySet()

    val node: MeshNode? get() = built.get()?.mesh?.node

    @Synchronized fun enable(): String? = try {
        ensureBuilt()
        prefs.edit().putBoolean(KEY_ON, true).apply()
        refresh()
        null
    } catch (e: Exception) {
        prefs.edit().putBoolean(KEY_ON, false).apply()
        "could not create the device key (${e.javaClass.simpleName})"
    }

    @Synchronized fun resume() {
        if (!prefs.getBoolean(KEY_ON, false)) return
        try { if (AndroidNikStore(tryStrongBox = false).exists()) ensureBuilt() } catch (_: Exception) { }
        reevaluate()
    }

    @Synchronized fun disable() {
        prefs.edit().putBoolean(KEY_ON, false).apply()
        node?.let { if (it.enabled) it.disable() }
        pairingOpenUntilMs = 0
        refresh()
    }

    private fun ensureBuilt(): Built {
        built.get()?.let { return it }
        val nik = AndroidNikStore(tryStrongBox = false).openOrCreate()
        val probe = AndroidSituationProbe(ctx, lending = { false })
        val mesh = AndroidMeshNodeFactory.build(
            AndroidMeshInputs(
                context = ctx, deviceName = prefs.getString("name", null) ?: android.os.Build.MODEL.take(32), nik = nik, ledgerDao = ledgerDao(),
                engine = NoopEngine, lenderPolicy = { ServingView(servingConditionsOk = false, presenceActive = false) }, situation = probe,
                serveWhileLocked = { false }, onLedgerDegraded = onLedgerDegraded, sw = "asom-wear",
            ),
        )
        val sink: MeshLedgerSink = xyz.mdhv.asom.mesh.android.RoomMeshLedgerSink(ledgerDao(), onLedgerDegraded)
        val snapshots = MeshSnapshotSource(
            node = mesh.node, selfFiles = { selfFiles() }, selfPriors = { emptyMap() }, selfSituation = { selfSituation() },
            platformOf = { null }, monoMs = { System.nanoTime() / 1_000_000 },
        )
        val clock = Clock { System.nanoTime() / 1_000_000 }
        val aliasKey = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val peerExec = MeshNodePeerExecutor(mesh.node, { pkg, pin -> PeerAlias.of(aliasKey, pkg, pin.nodeId) })
        val pipeline = MeshPipeline(
            snapshots = { snapshots.snapshot(FrozenCloudView(catalogue(), emptySet(), emptyMap(), emptyMap()), engine().hasLocalEngine) },
            local = LocalOnEngine(engine), peer = peerExec, cloud = NoCloud, ledger = sink,
            // the watch's own requester: mesh on for itself (devices the owner allowed), never any cloud
            apps = { pkg -> AppPolicy(pkg, meshAllowed = true, cloudBanned = true, deviceOnly = false, allowMeshOnMetered = false, neverCloudWhenDevicesCanAnswer = false) },
            clock = clock, occupancy = { engine().occupancy() }, ownNikPin = mesh.node.pin.nodeId,
        )
        return Built(mesh, snapshots, pipeline, sink).also { built.set(it) }
    }

    private fun selfFiles(): List<FileKey> = engine().installedModels().mapNotNull { m ->
        val e = catalogue().model(m.id) ?: return@mapNotNull null
        val f = e.files.firstOrNull() ?: return@mapNotNull null
        FileKey(m.id, f.sha256, f.quant, f.bytes, e.rank, FileKind.CHAT, e.ctx)
    }

    private fun selfSituation(): SelfSituation = SelfSituation(
        batteryPermille = null, charging = false, onBattery = true, saver = false, batteryDesignMilliWh = null, thermalCode = 0, governor = Governor.RUN, availBytes = null,
        loaded = emptySet(), userActive = true, busyForMs = 0, hasEngine = engine().hasLocalEngine, backend = "cpu",
    )

    /** Local state only. The node is on only while a pairing window is open or at least one paired device is allowed for borrowing, on a confirmed, unchanged network. */
    @Synchronized fun reevaluate() {
        val b = built.get()
        if (b == null || !prefs.getBoolean(KEY_ON, false)) { refresh(); return }
        val n = b.mesh.node
        val borrowing = n.peers().any { it.outboundAllowed }
        val want = !b.mesh.watch.needsReconfirm && b.mesh.confirmations.all().isNotEmpty() && (System.currentTimeMillis() < pairingOpenUntilMs || borrowing)
        if (want && !n.enabled) runCatching { n.enable() }
        if (!want && n.enabled) n.disable()
        if (n.enabled) runCatching { n.tick() }
        refresh()
    }

    fun refresh() {
        val b = built.get()
        if (b == null) { _ui.value = WearMeshUi(on = prefs.getBoolean(KEY_ON, false)); return }
        val n = b.mesh.node
        _ui.update {
            WearMeshUi(
                on = prefs.getBoolean(KEY_ON, false), nodeEnabled = n.enabled, ifaces = runCatching { n.listInterfaces() }.getOrDefault(emptyList()),
                confirmed = b.mesh.confirmations.all().map { c -> c.ifaceId }.toSet(), reconfirm = b.mesh.watch.pending().map { p -> p.why }, peers = n.peers(),
                qr = it.qr?.takeIf { System.currentTimeMillis() < pairingOpenUntilMs }, qrExpiresAtMs = pairingOpenUntilMs, pairingState = n.pairingHandle?.state, message = it.message,
            )
        }
    }

    fun confirm(ifaceId: String) { node?.confirmNetwork(ifaceId); reevaluate() }

    /** D role: opens the 120 s window on the confirmed address and returns the text to show (the watch has no camera: the other device pastes or scans it). */
    @Synchronized fun showCode(): String? {
        val b = built.get() ?: return null
        if (b.mesh.confirmations.all().isEmpty() || b.mesh.watch.needsReconfirm) { _ui.update { it.copy(message = "Confirm your network first.") }; return null }
        pairingOpenUntilMs = System.currentTimeMillis() + 120_000
        reevaluate()
        if (!b.mesh.node.enabled) { pairingOpenUntilMs = 0; _ui.update { it.copy(message = "The window could not open.") }; return null }
        return runCatching { b.mesh.node.openPairingWindow().qr }.onSuccess { q -> _ui.update { it.copy(qr = q, message = null) } }.getOrNull()
    }

    /** D role: the code typed from the other device's screen. A wrong code is refused by the core (three end the ceremony). */
    fun approve(typed: String) { node?.approve(typed); reevaluate() }

    fun cancelPairing() { node?.cancelPairing(); pairingOpenUntilMs = 0; _ui.update { it.copy(qr = null) }; reevaluate() }

    fun revoke(pin: Pin) { node?.revokePeer(pin); reevaluate() }

    /** T5, the one box that matters on a watch: "Send my apps' requests to this device". The watch never grants inbound inference. */
    fun setBorrow(pin: Pin, on: Boolean) { node?.setRoute(pin, on); reevaluate() }

    /** Try through the pipeline. The request and answer stay in memory; rows go to Room. */
    suspend fun tryVia(model: String, prompt: String): WearTryResult {
        val b = built.get() ?: return WearTryResult(503, "The mesh is off.", null, null, null)
        val body = Json.encodeToString(JsonObject.serializer(), WearPresentationBody.chat(model, prompt)).toByteArray()
        return try {
            val r = b.pipeline.handle(MeshRequest(callerPkg = "self-ui:wear", requestedModel = model, op = "chat", stream = false, body = body, promptTokens = prompt.length / 4 + 1))
            val text = r.body?.let { contentOf(it) } ?: (r.errorMessage ?: "")
            WearTryResult(r.status, text, r.headers["X-Asom-Egress"], r.headers["X-Asom-Served-By"], r.headers["X-Asom-Failover"])
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            WearTryResult(500, e.message ?: e.javaClass.simpleName, null, null, null)
        } finally {
            refresh()
        }
    }

    companion object {
        private const val KEY_ON = "wear_mesh_on"

        /** `choices[0].message.content` of a chat completion, or the raw text when it is not one. */
        fun contentOf(body: String): String = try {
            Json.parseToJsonElement(body).jsonObject["choices"]!!.let { c -> (c as kotlinx.serialization.json.JsonArray)[0] }.jsonObject["message"]!!.jsonObject["content"]!!
                .let { (it as kotlinx.serialization.json.JsonPrimitive).content }
        } catch (_: Exception) {
            body
        }
    }
}

/** The request body of the watch's Try (non-stream, short). */
internal object WearPresentationBody {
    fun chat(model: String, prompt: String): JsonObject = kotlinx.serialization.json.buildJsonObject {
        put("model", kotlinx.serialization.json.JsonPrimitive(model))
        put("stream", kotlinx.serialization.json.JsonPrimitive(false))
        put("max_tokens", kotlinx.serialization.json.JsonPrimitive(48))
        put("messages", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.buildJsonObject { put("role", kotlinx.serialization.json.JsonPrimitive("user")); put("content", kotlinx.serialization.json.JsonPrimitive(prompt)) }) })
    }
}

/** SELF: the in-process engine. */
private class LocalOnEngine(private val engine: () -> LocalEngine) : LocalExecutor {
    override suspend fun execute(ctx: AttemptCtx): ExecResult {
        val modelId = ctx.planned.file!!.modelId
        val req = ctx.request
        val body = JsonObject(Json.parseToJsonElement(String(req.body, Charsets.UTF_8)).jsonObject + ("model" to kotlinx.serialization.json.JsonPrimitive(modelId)))
        val t0 = System.currentTimeMillis()
        return try {
            val resp = engine().chatCompletion(body)
            ExecResult.Served(
                RouteRecord(ts = System.currentTimeMillis(), callerPkg = req.callerPkg, requestedModel = req.requestedModel, servedProvider = "local", servedModel = modelId, egress = Egress.LOCAL,
                    costBasis = CostBasis.NONE, latencyMs = System.currentTimeMillis() - t0, status = 200),
                body = resp.toString(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ExecResult.Failed("LOCAL_ERROR", 500, contentLeft = false, breaker = false)
        }
    }
}

/** The watch holds no cloud key; the pipeline's cloud tier is empty, and this refuses if it were ever asked. */
private object NoCloud : CloudExecutor {
    override suspend fun execute(ctx: AttemptCtx): ExecResult = ExecResult.Failed("NO_PROVIDER_KEY", 503, contentLeft = false, breaker = false)
}
