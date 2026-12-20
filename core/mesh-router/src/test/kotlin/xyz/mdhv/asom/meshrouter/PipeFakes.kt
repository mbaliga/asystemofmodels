package xyz.mdhv.asom.meshrouter

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.node.Clock

/** A clock that starts where the hand-built worlds of [W] are (their peers' state was received at 1 000 000) and moves with real time, so watchdog delays are real but small. */
class WorldClock(private val base: Long = 1_000_500L) : Clock {
    private val start = System.nanoTime()
    private val extra = AtomicLong(0)

    override fun nowMs(): Long = base + (System.nanoTime() - start) / 1_000_000 + extra.get()

    fun advance(ms: Long) { extra.addAndGet(ms) }
}

/** A ledger that records every row and every event in one ordered log, and can be made to throw from the n-th append. */
class OrderedLedger(val events: MutableList<String> = CopyOnWriteArrayList()) : MeshLedgerSink {
    val rows = CopyOnWriteArrayList<RouteRecord>()

    @Volatile var failFrom: Int = Int.MAX_VALUE

    override fun append(r: RouteRecord) {
        if (rows.size >= failFrom) throw LedgerWriteException("injected: the ledger cannot write")
        rows += r
        events += "row:${r.phase ?: "v1"}:${r.attemptId ?: "-"}:${r.terminal ?: false}"
    }
}

fun servedRecord(egress: Egress, provider: String, model: String, req: MeshRequest, status: Int = 200, tokens: Long = 5) = RouteRecord(
    ts = 1, callerPkg = req.callerPkg, requestedModel = req.requestedModel, servedProvider = provider, servedModel = model, egress = egress, bytesOut = if (egress == Egress.LOCAL) 0 else req.body.size.toLong(),
    tokensIn = 3, tokensOut = tokens, costEst = null, costBasis = CostBasis.NONE, latencyMs = 5, status = status,
)

/** A peer executor whose behaviour per node is a lambda. It writes the attempt's own intent and outcome rows like a session does, and logs "content:<attempt>" when the body would leave. */
class FakePeers(
    private val ledger: OrderedLedger,
    private val aliasFor: (String) -> String = { "alias-" + it.take(6) },
    private val behaviour: suspend (nodeId: String, ctx: AttemptCtx) -> Behaviour,
) : PeerExecutor {
    sealed interface Behaviour {
        class Serve(val body: String = "ok", val chunks: List<String> = emptyList(), val delayMs: Long = 0, val model: String? = null) : Behaviour
        class FailBeforeContent(val status: String = "PEER_UNREACHABLE") : Behaviour
        class FailAfterContent(val status: String = "PEER_LOST", val lost: Boolean = true, val chunksFirst: List<String> = emptyList()) : Behaviour
        data object LedgerDown : Behaviour
        /** [lostStatus]: after the cancel the session turns out to be dead (the lender's address moved), so the attempt ends as a lost peer, not as a cancelled one. */
        class HangUntilCancelled(val firstByteAfterMs: Long = Long.MAX_VALUE, val lostStatus: String? = null) : Behaviour
    }

    val calls = CopyOnWriteArrayList<String>()
    val perNode = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()

    override fun describe(nodeId: String, callerPkg: String): PeerInfo = PeerInfo(nodeId.take(8), aliasFor(nodeId))

    private fun peerRow(ctx: AttemptCtx, phase: Phase, status: Int, node: String, code: String? = null) = RouteRecord(
        ts = 1, callerPkg = ctx.request.callerPkg, requestedModel = ctx.planned.file!!.modelId, egress = Egress.PEER, bytesOut = if (phase == Phase.OUTCOME) 100 else 0, latencyMs = 1, status = status,
        requestId = ctx.requestId, attemptId = ctx.attemptId, phase = phase, attemptIndex = ctx.index, peerNode = node.take(8), meshKind = MeshKind.INFER_SENT, meshCode = code,
    )

    override suspend fun execute(ctx: AttemptCtx): ExecResult {
        val node = ctx.planned.nodeId!!
        calls += node
        perNode.getOrPut(node) { AtomicInteger() }.incrementAndGet()
        val b = behaviour(node, ctx)
        if (b is Behaviour.LedgerDown) return ExecResult.LedgerUnavailable
        try { ledger.append(peerRow(ctx, Phase.INTENT, 0, node)) } catch (e: LedgerWriteException) { return ExecResult.LedgerUnavailable }
        val info = describe(node, ctx.request.callerPkg)
        when (b) {
            is Behaviour.Serve -> {
                ledger.events += "content:${ctx.attemptId}"
                if (b.delayMs > 0) delay(b.delayMs)
                ctx.progress.firstByte(1)
                b.chunks.forEach { ctx.out.chunk(it.toByteArray()) }
                ledger.append(peerRow(ctx, Phase.OUTCOME, 200, node))
                return ExecResult.Served(servedRecord(Egress.PEER, "peer:" + info.nodeTag, b.model ?: ctx.planned.file!!.modelId, ctx.request), body = b.body, peer = info, headModel = b.model ?: ctx.planned.file!!.modelId, tokensOut = 5, decodeMs = 100, droppedFields = null)
            }
            is Behaviour.FailBeforeContent -> {
                ledger.append(peerRow(ctx, Phase.OUTCOME, 503, node, b.status))
                return ExecResult.Failed(b.status, 503, contentLeft = false, peer = info)
            }
            is Behaviour.FailAfterContent -> {
                ledger.events += "content:${ctx.attemptId}"
                b.chunksFirst.forEach { ctx.out.chunk(it.toByteArray()) }
                ledger.append(peerRow(ctx, Phase.OUTCOME, 502, node, b.status))
                return ExecResult.Failed(b.status, 502, contentLeft = true, outcomeObserved = !b.lost, peer = info)
            }
            is Behaviour.HangUntilCancelled -> {
                ledger.events += "content:${ctx.attemptId}"
                var waited = 0L
                while (!ctx.cancel.isCancelled && waited < 5_000) { delay(5); waited += 5; if (waited >= b.firstByteAfterMs) ctx.progress.firstByte(1) }
                if (b.lostStatus != null) {
                    ledger.append(peerRow(ctx, Phase.OUTCOME, 599, node, "PEER_UNREACHABLE"))
                    return ExecResult.Failed(b.lostStatus, 502, contentLeft = true, outcomeObserved = false, peer = info)
                }
                ledger.append(peerRow(ctx, Phase.OUTCOME, 499, node, "CANCELLED"))
                return ExecResult.Failed(if (ctx.cancel.isCancelled) "PEER_CANCELLED" else "OFFER_TIMEOUT", 502, contentLeft = true, peer = info, breaker = false)
            }
            else -> error("unreachable")
        }
    }
}

class FakeLocal(private val ledger: OrderedLedger? = null, private val run: suspend (AttemptCtx) -> ExecResult = { ctx -> ExecResult.Served(servedRecord(Egress.LOCAL, "local", ctx.planned.file!!.modelId, ctx.request), body = "local-ok") }) : LocalExecutor {
    val calls = AtomicInteger()

    override suspend fun execute(ctx: AttemptCtx): ExecResult { calls.incrementAndGet(); return run(ctx) }
}

class FakeCloud(
    private val ledger: OrderedLedger,
    private val run: suspend (provider: String, ctx: AttemptCtx) -> ExecResult = { p, ctx -> ExecResult.Served(servedRecord(Egress.CLOUD, p, ctx.planned.cloud!!.modelId, ctx.request), body = "cloud-ok") },
) : CloudExecutor {
    val calls = CopyOnWriteArrayList<String>()

    override suspend fun execute(ctx: AttemptCtx): ExecResult {
        val p = ctx.planned.cloud!!.provider.id
        calls += p
        ledger.events += "content:${ctx.attemptId}"
        return run(p, ctx)
    }
}

/** Collects what the client saw. */
class RecordingClient : ClientChannel {
    val headers = java.util.concurrent.atomic.AtomicReference<Map<String, String>?>(null)
    val commits = AtomicInteger()
    val chunks = CopyOnWriteArrayList<String>()
    val interrupts = AtomicInteger()

    override fun commit(headers: Map<String, String>) { commits.incrementAndGet(); this.headers.set(headers) }
    override fun chunk(bytes: ByteArray) { chunks += String(bytes) }
    override fun interrupted() { interrupts.incrementAndGet() }
}
