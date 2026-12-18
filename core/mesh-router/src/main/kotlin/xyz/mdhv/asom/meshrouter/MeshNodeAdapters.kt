package xyz.mdhv.asom.meshrouter

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.PeerPath
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.node.MeshNode
import xyz.mdhv.asom.mesh.node.PeerOutcome
import xyz.mdhv.asom.mesh.session.OfferSpec
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.wire.CancelReason
import xyz.mdhv.asom.mesh.wire.InferOp
import xyz.mdhv.asom.mesh.wire.Terminal

/**
 * The [PeerExecutor] over a real [MeshNode]: one offer, accept, body, stream attempt over a live (or freshly dialled) session. The attempt's own intent and outcome rows are the
 * SESSION's (design 8.4: the requester's intent is durable before `INFER_OFFER`); a ledger that cannot take that intent comes back as [PeerOutcome.Unreachable]
 * `LEDGER_UNAVAILABLE`, which is FC-1 ([ExecResult.LedgerUnavailable]). The body that leaves is the T16 allow-list only ([PeerBody]); the dropped names go to the terminal row.
 *
 * [aliasOf] is the per-app alias of `X-Asom-Served-By: peer:<alias>/<model>` ([PeerAlias.of]); the pairing layer owns the alias key and the app pairing id.
 */
class MeshNodePeerExecutor(
    private val node: MeshNode,
    private val aliasOf: (callerPkg: String, pin: Pin) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) : PeerExecutor {
    override fun describe(nodeId: String, callerPkg: String): PeerInfo? {
        val pin = Pin.fromNodeId(nodeId) ?: return null
        return PeerInfo(pin.nodeTag, aliasOf(callerPkg, pin), PeerPath.LAN)
    }

    override suspend fun execute(ctx: AttemptCtx): ExecResult = withContext(Dispatchers.IO) {
        val a = ctx.planned
        val req = ctx.request
        val pin = Pin.fromNodeId(a.nodeId!!) ?: return@withContext ExecResult.Failed("PEER_UNREACHABLE", 502, contentLeft = false)
        val info = describe(a.nodeId, req.callerPkg)!!
        val offered = a.file!!.modelId
        val parsed = try { Json.parseToJsonElement(String(req.body, Charsets.UTF_8)).jsonObject } catch (e: Exception) { JsonObject(emptyMap()) }
        val norm = PeerBody.normalise(parsed, offered)
        val body = norm.body.toString().toByteArray(Charsets.UTF_8)
        val op = when (req.op) { "embeddings" -> InferOp.EMBEDDINGS; "completions" -> InferOp.COMPLETIONS; else -> InferOp.CHAT }
        val remaining = (ctx.deadlineAtMs - clock()).coerceAtLeast(1)
        val spec = OfferSpec(req.callerPkg, ctx.requestId, ctx.index, offered, op, remaining, req.promptTokens.toLong(), (req.maxTokens ?: 0).toLong(), req.stream)
        val t0 = clock()
        // The request body is sent only AFTER the peer accepts the offer (the probe below cancels on accept for that reason). Once accepted, the prompt has left
        // this device whatever the attempt's end status is (a connection lost mid-stream is recorded as 599): the record's egress must say PEER (hosted fleet
        // run 2026-12-17, law L-L18: a terminal row said LOCAL for an attempt that had returned 786 bytes).
        val accepted = java.util.concurrent.atomic.AtomicBoolean(false)
        val call = node.executor.execute(pin, spec, body, onAccepted = { accepted.set(true); true }, onChunk = { bytes ->
            ctx.progress.firstByte(clock())
            ctx.progress.tokens(ctx.progress.tokensSoFar + estimateTokens(bytes.size))
            ctx.out.chunk(bytes)
        })
        ctx.cancel.onCancel { call.cancel() }
        val out = call.await(remaining)
        val dt = clock() - t0
        when (out) {
            is PeerOutcome.Completed -> {
                val tokens = estimateTokens(out.body.size)
                ExecResult.Served(
                    record = RouteRecord(
                        ts = clock(), callerPkg = req.callerPkg, requestedModel = req.requestedModel, servedProvider = "peer:" + info.nodeTag, servedModel = out.head?.servedModel ?: offered,
                        egress = Egress.PEER, bytesOut = out.bytesOut, tokensOut = tokens, costBasis = CostBasis.NONE, latencyMs = dt, status = 200,
                    ),
                    body = if (req.stream) null else String(out.body, Charsets.UTF_8), peer = info, headModel = out.head?.servedModel, tokensOut = tokens,
                    decodeMs = (dt - (ctx.progress.firstByteAtMs?.let { it - t0 } ?: 0)).coerceAtLeast(1), bytesIn = out.bytesIn, droppedFields = norm.dropped.takeIf { it.isNotEmpty() },
                )
            }
            is PeerOutcome.Declined -> ExecResult.Failed(out.outcome.meshCode ?: "PEER_UNAVAILABLE", 503, contentLeft = false, peer = info)
            is PeerOutcome.Failed -> {
                val t = out.outcome.terminal
                val lost = t == null && out.outcome.error == null
                val sent = out.head != null || out.body.isNotEmpty() || t != null || lost
                ExecResult.Failed(
                    status = out.outcome.meshCode?.let { "PEER_$it" } ?: if (lost) "PEER_LOST" else "PEER_ERROR", httpStatus = 502, contentLeft = (sent && out.outcome.status != 599) || accepted.get(),
                    outcomeObserved = !lost, peer = info, breaker = t != Terminal.CANCELLED,
                )
            }
            is PeerOutcome.Unreachable -> {
                // `await` answers Unreachable("AWAIT_TIMEOUT") when the deadline passes while the attempt is still running: a lender that accepted the offer and streamed bytes and then
                // went silent ends here, NOT as PeerOutcome.Failed (hosted fleet run 2026-12-17, L-L18: terminal rows said LOCAL for attempts that had taken 805 / 556 bytes). The offer was
                // accepted, so the body left this device: content left whatever the typed word says. The still-running attempt is cancelled so the lender does not keep generating.
                val left = accepted.get()
                if (out.code == "AWAIT_TIMEOUT") call.cancel(CancelReason.DEADLINE)
                if (out.code == "LEDGER_UNAVAILABLE") ExecResult.LedgerUnavailable else ExecResult.Failed("PEER_UNREACHABLE", 502, contentLeft = left, outcomeObserved = !left, peer = info)
            }
        }
    }

    /** Offer, and cancel on accept: the peer is asked whether it would serve, and no content leaves. */
    override suspend fun probe(ctx: AttemptCtx): Boolean = withContext(Dispatchers.IO) {
        val a = ctx.planned
        val req = ctx.request
        val pin = Pin.fromNodeId(a.nodeId!!) ?: return@withContext false
        val offered = a.file!!.modelId
        val op = when (req.op) { "embeddings" -> InferOp.EMBEDDINGS; "completions" -> InferOp.COMPLETIONS; else -> InferOp.CHAT }
        val remaining = minOf(5_000L, (ctx.deadlineAtMs - clock()).coerceAtLeast(1))
        val spec = OfferSpec(req.callerPkg, ctx.requestId, ctx.index, offered, op, remaining, req.promptTokens.toLong(), (req.maxTokens ?: 0).toLong(), req.stream)
        var accepted = false
        val call = node.executor.execute(pin, spec, ByteArray(0), onAccepted = { accepted = true; false })
        call.await(remaining)
        accepted
    }

    private fun estimateTokens(bytes: Int): Long = ((bytes + 3) / 4).toLong()
}
