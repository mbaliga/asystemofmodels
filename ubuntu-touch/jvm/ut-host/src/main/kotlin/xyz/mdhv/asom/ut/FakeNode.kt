package xyz.mdhv.asom.ut

import xyz.mdhv.asom.desktop.MonotonicClock
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.contract.PeerPath

/**
 * `--fake-ui`: a scripted node for the QML tests (`tests/qml`). It speaks `asom-ut-ctl/1` through the real [NodeSession] and
 * the real lifecycle FSM, but its peers and answers are canned and nothing leaves the process. Model `fake` answers,
 * `fake-interrupt` answers half and then reports `MESH_STREAM_INTERRUPTED`, `fake-cooling` reports
 * `ALL_PROVIDERS_COOLING`, anything else `MODEL_UNKNOWN`.
 */
object FakeNode {
    private val PEERS = listOf(
        PeerView("fake-deck", setOf("fake", "fake-interrupt"), cooling = false),
        PeerView("fake-cooling-peer", setOf("fake-cooling"), cooling = true),
    )

    fun session(reader: LineReader, out: FrameSink, clock: MonotonicClock, diag: Diag): NodeSession =
        NodeSession(
            reader = reader,
            out = out,
            lifecycle = NodeLifecycle(clock),
            diag = diag,
            openLedger = { FakeLedger },
            selfTest = { fakeSelfTest() },
            requester = FakeRequester,
            peers = { PEERS },
            nodeTag = "fake0fake0fake0fa",
            keyStorage = "file",
            models = FakeModels(),
        )

    private fun fakeSelfTest(): JObject = JObject(listOf("selftest" to JString("ok"), "profile" to JString("fake-ui")))

    private object FakeLedger : LedgerPort {
        override fun rows(since: Long, limit: Int): List<JObject> = listOf(ContractRows.toRowObject(terminalRow("fake-1", "fake", 1_000L))).take(limit)
        override fun close() {}
    }

    fun terminalRow(rid: String, model: String, ts: Long): RouteRecord = RouteRecord(
        ts = ts, callerPkg = "self-ui:${UtPaths.PKG}", requestedModel = model, servedProvider = "peer", servedModel = "fake",
        egress = Egress.PEER, tokensIn = 3, tokensOut = 4, latencyMs = 12, status = 200, requestId = rid,
        reach = Egress.PEER, terminal = true, servedClass = Egress.PEER, peerNode = "fake0fake0fake0fa", peerAlias = "fake-deck",
        peerPath = PeerPath.LAN,
    )

    private object FakeRequester : Requester {
        override fun start(request: UiFrame.Borrow, sink: FrameSink) {
            sink.send(NodeFrame.Chunk(request.rid, "Hello "))
            if (request.model == "fake-interrupt") {
                sink.send(NodeFrame.Error(request.rid, UiErrorCode.MESH_STREAM_INTERRUPTED))
                return
            }
            sink.send(NodeFrame.Chunk(request.rid, "from the fake node."))
            sink.send(NodeFrame.End(request.rid, UiProjection.project(terminalRow(request.rid, request.model, 2_000L))))
        }

        override fun cancel(rid: String) {}
        override fun cancelAll() {}
        override fun closeSessions(closedBy: String) {}
        override fun writeInterruptedRows(attemptIds: List<String>) {}
    }
}

/**
 * The scripted model services of `--fake-ui` (the QML tests' ModelsPage, ConsentDialog and TryPage run against it, through
 * `tests/fake_node.py`, which tools/check_fake_nodes.py holds to the same frames). One small model fits, one big one does not;
 * a download "completes" at once; nothing touches the network or the disk.
 */
class FakeModels : ModelsPort {
    private lateinit var ctx: ModelsContext
    private val installed = linkedSetOf<String>()

    override fun bind(ctx: ModelsContext) {
        this.ctx = ctx
    }

    private fun model(id: String, bytes: Long, fit: Boolean, reasons: List<String>, need: Long, starter: Boolean) = JObject(
        listOf(
            "id" to JString(id), "bytes" to JInt(bytes), "licence" to JString("Apache-2.0"), "publisher" to JString("fake-publisher"),
            "revision" to JString(REVISION), "sha256" to JString(SHA), "shaSource" to JString("hashed"),
            "hosts" to JArray(listOf(JString("huggingface.co"), JString("*.hf.co"))), "fitOk" to JBool(fit),
            "fitReasons" to JArray(reasons.map { JString(it) }), "needRamBytes" to JInt(need), "starter" to JBool(starter),
            "ciOnly" to JBool(false), "state" to JString(if (id in installed) "verified" else "absent"), "partialBytes" to JInt(0),
        ),
    )

    override fun catalogue() {
        ctx.emit(
            NodeFrame.Catalogue(
                JObject(
                    listOf(
                        "class" to JString("phone"), "os" to JString("ubuntu-touch"), "arch" to JString("aarch64"),
                        "totalRamBytes" to JInt(6_000_000_000), "availableAppBytes" to JInt(3_000_000_000), "freeStorageBytes" to JInt(20_000_000_000),
                    ),
                ),
                listOf(
                    model("fake-small", 1000, true, emptyList(), 500_000_000, true),
                    model("fake-big", 9_000_000_000, false, listOf("needs 9400000000 bytes of RAM, limit is 4200000000 (700 permille of total)"), 9_400_000_000, false),
                ),
            ),
        )
    }

    override fun engineStatus() {
        ctx.emit(
            NodeFrame.EngineStatusReport(
                JObject(
                    listOf(
                        "present" to JBool(true), "backend" to JString("CPU"), "commit" to JString("fake"), "reason" to JString(""),
                        "nCtx" to JInt(2048), "installed" to JArray(installed.map { JString(it) }),
                    ),
                ),
            ),
        )
    }

    override fun downloadStart(f: UiFrame.DownloadStart): Boolean {
        fun done(result: String, detail: String): Boolean {
            ctx.emit(NodeFrame.DownloadDone(f.modelId, result, detail))
            return false
        }
        if (f.modelId != "fake-small") return done(DownloadResults.UNKNOWN_MODEL, "this model is not in the one-click list")
        if (f.bytes != 1000L || f.sha256 != SHA) return done(DownloadResults.CONSENT_MISMATCH, "the size or checksum shown to you is not the one this node would fetch")
        if ("fake-small" in installed) return done(DownloadResults.OK, "already installed; nothing was fetched")
        ctx.emit(NodeFrame.DownloadProgress(f.modelId, 500, 1000))
        ctx.emit(NodeFrame.DownloadProgress(f.modelId, 1000, 1000))
        installed += "fake-small"
        ctx.workFinished("dl:fake-small")
        ctx.emit(NodeFrame.DownloadDone(f.modelId, DownloadResults.OK, "verified 1000 bytes, sha256 matches"))
        return true
    }

    override fun downloadCancel(modelId: String) {}

    override fun verify(modelId: String): Boolean {
        if (modelId !in installed) {
            ctx.emit(NodeFrame.EngineVerified(modelId, false, emptyList(), null, "this model is not installed"))
            return false
        }
        ctx.workFinished("vf:$modelId")
        ctx.emit(
            NodeFrame.EngineVerified(
                modelId, true, listOf(JObject(listOf("id" to JString("C1"), "status" to JString("PASS"), "detail" to JString("model installed")))), 123, "",
            ),
        )
        return true
    }

    override fun generateStart(f: UiFrame.GenerateStart): Boolean {
        if (f.modelId !in installed) {
            ctx.emit(NodeFrame.Error(f.rid, UiErrorCode.MODEL_UNKNOWN))
            return false
        }
        ctx.emit(NodeFrame.GenerateToken(f.rid, "Hello "))
        ctx.emit(NodeFrame.GenerateToken(f.rid, "from the local engine."))
        val row = RouteRecord(
            ts = 3_000, callerPkg = "self-ui:${UtPaths.PKG}", requestedModel = f.modelId, servedProvider = "local", servedModel = f.modelId,
            egress = Egress.LOCAL, tokensIn = 3, tokensOut = 5, latencyMs = 12, status = 200, requestId = f.rid, reach = Egress.LOCAL,
            terminal = true, servedClass = Egress.LOCAL,
        )
        ctx.workFinished(f.rid)
        ctx.emit(NodeFrame.GenerateEnd(f.rid, UiProjection.project(row), 3, 5, 456, "stop"))
        return true
    }

    override fun generateCancel(rid: String) {}
    override fun cancelAll() {}
    override fun interrupt(ids: List<String>) {}
    override fun awaitIdle(timeoutMs: Long): Boolean = true

    private companion object {
        const val REVISION = "0123456789abcdef0123456789abcdef01234567"
        val SHA = "a".repeat(64)
    }
}
