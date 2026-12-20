package xyz.mdhv.asom.meshrouter

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.Failover as FailoverHeader
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.Policy
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.routing.RouteQuery

/** What [MeshPipeline.handle] returns. [record] is THE record (invariant 9): the echo headers and the terminal ledger row both come from it. */
class MeshResult(
    val status: Int,
    val record: RouteRecord,
    /** The whole response for a non-stream request (null for a stream, whose bytes went through the [ClientChannel], and for an error). */
    val body: String?,
    /** The typed error, or null on a serve. Null with `status >= 400` is the D42(b) case: no code exists, the envelope carries none. */
    val errorCode: AsomErrorCode?,
    val errorMessage: String?,
    val headers: Map<String, String>,
    /** True when the response headers were committed to the stream (a later failure is the in-band interruption event, never a new status). */
    val committed: Boolean,
    val interrupted: Boolean,
    /** True when the terminal row could not be made durable after the content had already moved (the intent and attempt rows exist). */
    val terminalRowLost: Boolean,
    val attempts: Int,
    val adviceCode: String,
)

/**
 * The mesh pipeline: plan, advise within bounds, place with reservations, run attempts (<= 3 peer within <= 6 total, no hedging), fail over before commit with the
 * `X-Asom-Failover` header, interrupt in band after commit, and write the ledger exactly as design 8.4 says:
 *
 * - **Intent before content** (L-L17): a cloud attempt's intent row is durable before `CloudExecutor.execute`; a peer attempt's intent row is written by the session
 *   before `INFER_OFFER` ([PeerExecutor] reports FC-1 as [ExecResult.LedgerUnavailable]). A local attempt moves no content off the device and needs no intent.
 * - **One terminal row per request** (L-L5b): `terminal = true`, `egress = reach` (the furthest class that received this request's content), `servedClass` = the class of the
 *   serving attempt. The echo headers are built from the same record ([RouteRecord.toEchoHeaders]).
 * - **L-L18**: the terminal row's `servedProvider` is `peer:<peerNode>` for a peer serve and `attemptIndex` is 0-based and constant across an attempt's rows.
 * - **FC-1**: an intent that cannot be made durable sends nothing and tries no further peer or cloud candidate; a remaining local candidate still runs, otherwise the
 *   result is `LEDGER_UNAVAILABLE` (503).
 * - **D42(b)** (OD-S3-5, no new code): when every planned attempt failed, `ALL_PROVIDERS_COOLING` if the plan had cloud attempts and every one of them failed; in every other
 *   case no code exists, the status is 502 with an envelope that carries no `code`, and the row's `meshCode` says `all-attempts-failed` or `deadline`.
 * - **Mesh off** (`meshGlobalOn` false or the app's mesh toggle off): the records are exactly the executors' v1/S2 records, byte for byte, with every S3 field null.
 *
 * Time base: `clock.nowMs()` must be the clock the [SnapshotSource] stamps into `nowMonoMs`; reservations are read and decayed against it.
 */
class MeshPipeline(
    private val snapshots: SnapshotSource,
    private val local: LocalExecutor,
    private val peer: PeerExecutor,
    private val cloud: CloudExecutor,
    private val ledger: MeshLedgerSink,
    private val apps: AppMeshPolicy,
    private val clock: Clock,
    val cfg: MeshConfig = MeshConfig(),
    val book: ReservationBook = ReservationBook(cfg),
    val kicks: KickBook = KickBook(cfg),
    private val trace: MeshTrace? = null,
    private val advisor: Advisor? = null,
    private val advisorModel: String = "",
    private val occupancy: () -> EngineOccupancy = { EngineOccupancy.IDLE },
    private val ownNikPin: String? = null,
    private val ids: IdSource = IdSource.RANDOM,
    private val watchTickMs: Long = 100,
    private val onPeerOutcome: (nodeId: String, outcome: String) -> Unit = { _, _ -> },
) {
    private val router = MeshRouter()
    private val placement = Mutex()

    @Volatile private var advice: AdviceState? = null
    private val observedAt = ConcurrentHashMap<String, Long>()
    private val kickAdvisedAt = ConcurrentHashMap<String, Long>()
    private val observedPermille = ConcurrentHashMap<String, Long>()
    @Volatile private var lastAskMs: Long? = null
    private val advisorScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
    @Volatile private var advisorJob: Job? = null

    /** Waits for the advisor run started by the last request (tests; the server never waits). */
    suspend fun awaitAdvisor() { advisorJob?.join() }

    /** Stops the background advisor scope; call when the node shuts down. */
    fun close() { advisorScope.coroutineContext[Job]?.cancel() }

    /** Every row this pipeline appended, in order (the ledger of this requester as the pipeline wrote it). Tests read it; the ledger sink is the system of record. */
    val written: MutableList<RouteRecord> = java.util.Collections.synchronizedList(ArrayList())

    private fun append(r: RouteRecord) {
        ledger.append(r)
        written += r
    }

    private fun rank(e: Egress): Int = when (e) { Egress.LOCAL -> 0; Egress.PEER -> 1; Egress.CLOUD -> 2; else -> 0 }
    private fun egressOf(t: Tier): Egress = when (t) { Tier.SELF -> Egress.LOCAL; Tier.PEER -> Egress.PEER; Tier.CLOUD -> Egress.CLOUD }
    private fun furthest(a: Egress, b: Egress) = if (rank(b) > rank(a)) b else a

    private class Placed(val q: MeshQuery, val snap: MeshSnapshot, val plan: MeshPlan?, val error: MeshPlanException?, val advised: AdvisedPlan?, val firstAttemptId: String?)

    private fun withKicks(base: MeshSnapshot): MeshSnapshot {
        val now = base.nowMonoMs
        val peers = base.peers.map { p ->
            val k = kicks.view(p.nodeId, now) ?: return@map p
            val b = p.breaker
            p.copy(breaker = BreakerView(maxOf(b.coolingUntilMonoMs ?: 0, k.coolingUntilMonoMs ?: 0).takeIf { it > 0 }, b.declineBackoffUntilMonoMs, b.halfOpen || k.halfOpen && (b.coolingUntilMonoMs ?: 0) <= now))
        }
        return base.copy(peers = peers)
    }

    private fun queryOf(req: MeshRequest, app: AppPolicy): MeshQuery =
        MeshQuery(RouteQuery(req.requestedModel, req.policyHeader, req.fallback, req.noTrain), req.op, req.stream, req.promptTokens, req.promptBytes, req.maxTokens, app, cfg.deadlineFor(req.batch), req.embeddingIdentity)

    suspend fun handle(req: MeshRequest, client: ClientChannel = ClientChannel.NONE): MeshResult {
        val t0 = clock.nowMs()
        val requestId = ids.next()
        val app = apps.policyFor(req.callerPkg)
        val base = snapshots.base()
        val meshActive = base.meshGlobalOn && app.meshAllowed
        val placed = placement.withLock { place(req, app, base, requestId, meshActive) }
        val q = placed.q
        val snap = placed.snap
        if (placed.error != null) {
            trace?.plan(requestId, t0, q, snap, null, placed.error.code, null)
            return errorResult(req, t0, requestId, meshActive, codeOf(placed.error.code), placed.error.message ?: "no usable destination", false, Egress.LOCAL, 0, AdviceCodes.NONE, null)
        }
        val advised = placed.advised!!
        trace?.plan(requestId, t0, q, snap, placed.plan, null, advised) // outside the placement lock: digesting the frozen inputs is not part of placing
        val attempts = advised.plan.attempts
        val adviceCode = advised.code
        val adviceDetail = advised.detail

        var reach = Egress.LOCAL
        var peers = 0
        var total = 0
        var replaced = false
        var failover: FailoverHeader? = null
        var ledgerDown = false
        var cloudPlanned = attempts.count { it.tier == Tier.CLOUD }
        var cloudFailed = 0
        var deadlineHit = false
        val kickNotes = ArrayList<String>() // "EVICTED_TTFT:<node tag>": what the request's terminal row says about a lender this request kicked
        fun noteKick(a: PlannedAttempt, kind: KickKind, nowMs: Long) {
            applyKick(a.nodeId!!, kind, nowMs)
            kickNotes += kind.name + ":" + (peer.describe(a.nodeId, req.callerPkg)?.nodeTag ?: a.nodeId.take(8))
        }
        var committed = false
        var firstId = placed.firstAttemptId
        var live: LiveAttempt? = null // the attempt that is running now, for the rows a cancellation still owes

        try {
        // The offer-only probe of RP-2: the one probe-only peer whose score beats the first non-probe usable sovereign attempt is asked whether it would serve, and
        // moves to the front when it says yes. It is a peer attempt of its own (its own id and index, counted in the limits); no content leaves.
        var order = attempts
        val preFor = attempts.firstOrNull()
        val probe = placed.plan?.probeIndex?.let { placed.plan.attempts.getOrNull(it) }
        if (meshActive && probe != null && probe.tier == Tier.PEER && req.peerEligible && attempts.any { it === probe } && probeDue(probe.nodeId!!, q.deadlineMs, t0)) {
            val pid = ids.next()
            val pctx = AttemptCtx(requestId, pid, total, probe, req, out = { }, deadlineAtMs = t0 + q.deadlineMs)
            total++
            peers++
            lastProbeMs[probe.nodeId] = clock.nowMs()
            val ok = try { peer.probe(pctx) } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
            trace?.attempt(requestId, clock.nowMs(), pctx.index, probe.nodeId, if (ok) "probe-ok" else "probe-failed", adviceCode)
            if (ok) {
                kicks.probeAnswered(probe.nodeId)
                order = listOf(probe) + attempts.filter { it !== probe }
            } else {
                kicks.probeFailed(probe.nodeId, clock.nowMs())
            }
        }

        loop@ for (a in order) {
            if (total >= cfg.maxAttempts) break
            if (a.tier == Tier.PEER && (peers >= cfg.maxPeerAttempts || !req.peerEligible)) continue
            if (ledgerDown && a.tier != Tier.SELF) continue
            if (clock.nowMs() - t0 >= q.deadlineMs) { deadlineHit = true; break }
            val index = total
            total++
            if (a.tier == Tier.PEER) peers++
            val attemptId = if (firstId != null && a === preFor) firstId.also { firstId = null } else ids.next()
            val node = nodeKey(a)
            val deadlineAt = t0 + q.deadlineMs
            if (!reservedFirst.remove(attemptId)) book.reserve(attemptId, node, reserveMs(a, snap), deadlineAt)
            trace?.reservation(clock.nowMs(), "reserve", attemptId, node, reserveMs(a, snap))
            val cls = egressOf(a.tier)

            // Intent before content for a cloud attempt (L-L17). A peer's intent is the session's (reported as LedgerUnavailable).
            if (meshActive && a.tier == Tier.CLOUD) {
                try {
                    append(rowBase(req, a, cls, furthest(reach, cls), t0).copy(requestId = requestId, attemptId = attemptId, phase = Phase.INTENT, attemptIndex = index, status = 0, latencyMs = 0, bytesOut = 0, routeReason = a.reason, adviceCode = adviceCode, adviceDetail = adviceDetail))
                } catch (e: LedgerWriteException) {
                    book.release(attemptId)
                    ledgerDown = true
                    continue@loop
                }
            }

            val info = if (a.tier == Tier.PEER) peer.describe(a.nodeId!!, req.callerPkg) else null
            var headersCommitted = false
            val sink = object : ChunkSink {
                override fun chunk(bytes: ByteArray) {
                    // A non-stream request is answered whole from the result; nothing reaches the client before it, so nothing commits and a later failure may still fail over.
                    if (!req.stream) return
                    if (!headersCommitted) {
                        headersCommitted = true
                        committed = true
                        val view = commitView(req, a, cls, furthest(reach, cls), info, failover, meshActive, requestId, attemptId, index, adviceCode, adviceDetail, t0)
                        client.commit(view.toEchoHeaders())
                    }
                    client.chunk(bytes)
                }
            }
            // The lender serves `maxConcurrent` (1) attempts of this requester at a time and declines the rest with PEER_BUSY (design 7.4 row 7). The requester therefore queues its own
            // attempts per lender, in arrival order, which is the single-flight FIFO the reservation (E3) already charges for; the wait counts against the request's deadline.
            val gate = if (a.tier == Tier.PEER) gateFor(a.nodeId!!, snap) else null
            var gated = false
            if (gate != null) {
                gated = withTimeoutOrNull((deadlineAt - clock.nowMs()).coerceAtLeast(1)) { gate.acquire(); true } ?: false
                if (!gated) {
                    book.release(attemptId)
                    trace?.attempt(requestId, clock.nowMs(), index, node, "PEER_BUSY_LOCAL", adviceCode)
                    continue@loop
                }
            }
            val ctx = AttemptCtx(requestId, attemptId, index, a, req, out = sink, deadlineAtMs = deadlineAt)
            live = LiveAttempt(a, index, attemptId, cls, ctx)
            val startedAt = clock.nowMs()
            val kickBox = arrayOfNulls<KickDecision.Kick>(1)
            val result: ExecResult = try {
                coroutineScope {
                    val watch: Job? = if (a.tier == Tier.PEER) launch { watch(ctx, a, startedAt, replaced, kickBox, req.stream) } else null
                    try {
                        when (a.tier) {
                            Tier.SELF -> local.execute(ctx)
                            Tier.PEER -> peer.execute(ctx)
                            Tier.CLOUD -> cloud.execute(ctx)
                        }
                    } finally {
                        watch?.cancel()
                    }
                }
            } catch (e: CancellationException) {
                ctx.cancel.cancel()
                book.release(attemptId)
                throw e
            } catch (e: Exception) {
                ExecResult.Failed("EXECUTOR_ERROR", 502, contentLeft = a.tier != Tier.SELF, outcomeObserved = false)
            } finally {
                if (gated) gate!!.release()
            }
            live = null
            val ended = clock.nowMs()

            when (result) {
                is ExecResult.LedgerUnavailable -> {
                    book.release(attemptId)
                    ledgerDown = true
                    trace?.attempt(requestId, ended, index, node, "LEDGER_UNAVAILABLE", adviceCode)
                    continue@loop
                }
                is ExecResult.Served -> {
                    book.release(attemptId)
                    trace?.reservation(ended, "release", attemptId, node, 0)
                    if (a.tier != Tier.SELF) reach = furthest(reach, cls)
                    if (a.tier == Tier.PEER) {
                        observedAt[a.nodeId!!] = snap.nowMonoMs
                        onPeerOutcome(a.nodeId, "served")
                        if (a.probeOnly && kicks.strikes(a.nodeId) > 0) kicks.probeAnswered(a.nodeId)
                        if (result.decodeMs != null && result.tokensOut != null) {
                            // k3: a stream after its first byte is never re-placed; it is kicked afterwards if it ended below the ratio.
                            val est = a.estimate
                            if (est != null) {
                                if (result.tokensOut > 0 && result.decodeMs > 0) observedPermille[a.nodeId] = minOf(1_000L, Sat.floorDiv(Sat.mul(Sat.floorDiv(Sat.mul(result.tokensOut, 1_000_000), result.decodeMs), 1_000), maxOf(1L, est.decEff)))
                                val d = if (req.stream) KickPolicy.k3(result.tokensOut, result.decodeMs, est.decEff, cfg) else KickPolicy.k2(false, result.tokensOut, result.decodeMs, est.decEff, false, true, cfg)
                                if (d is KickDecision.Kick) noteKick(a, d.kind, ended)
                            }
                        }
                        if (kickBox[0] != null) noteKick(a, kickBox[0]!!.kind, ended)
                    }
                    trace?.attempt(requestId, ended, index, node, "ok", adviceCode)
                    val rec = terminalServed(req, a, cls, reach, result, requestId, attemptId, index, failover, meshActive, adviceCode, adviceDetail, t0, snap, committed, kickNotes.joinToString(";").ifEmpty { null })
                    val lost = tryTerminal(rec)
                    val st = rec.status
                    spawnAdvice(advised.plan, snap)
                    return MeshResult(st, rec, if (committed) null else result.body, null, null, rec.toEchoHeaders(), committed, false, lost, total, adviceCode)
                }
                is ExecResult.Relayed -> {
                    book.release(attemptId)
                    reach = furthest(reach, cls)
                    val rec = if (meshActive) result.record.copy(
                        egress = reach, reach = reach, terminal = true, servedClass = cls, requestId = requestId, attemptId = attemptId, phase = Phase.OUTCOME, attemptIndex = index,
                        routeReason = a.reason, failover = failover, adviceCode = adviceCode, adviceDetail = adviceDetail,
                    ) else result.record
                    val lost = tryTerminal(rec)
                    return MeshResult(result.httpStatus, rec, result.body, null, null, rec.toEchoHeaders(), committed, false, lost, total, adviceCode)
                }
                is ExecResult.Failed -> {
                    if (result.outcomeObserved) book.release(attemptId) else book.lost(attemptId, ended)
                    trace?.reservation(ended, if (result.outcomeObserved) "release" else "lost", attemptId, node, 0)
                    if (result.contentLeft && a.tier != Tier.SELF) reach = furthest(reach, cls)
                    trace?.attempt(requestId, ended, index, node, result.status, adviceCode)
                    if (a.tier == Tier.PEER) {
                        onPeerOutcome(a.nodeId!!, result.status)
                        observedAt[a.nodeId] = snap.nowMonoMs
                        // A TTFT kick says "this lender is slow". When the attempt then ended because the SESSION was lost with it open (`PEER_UNREACHABLE`, spelled `PEER_PEER_UNREACHABLE` when the session layer reports it: the transport died, as when the lender's
                        // address moved under a session that looked established), nothing says the lender is slow: that is a transport failure, which the breaker owns (k4), and a 5 minute kick
                        // would keep a lender that is back on its new address out of every plan (hosted run 50456970804: B kicked at +39 s, reachable again at +97 s, never planned again).
                        if (!result.status.endsWith("PEER_UNREACHABLE")) kickBox[0]?.let { noteKick(a, it.kind, ended) }
                    }
                    if (a.tier == Tier.CLOUD) cloudFailed++
                    if (meshActive && a.tier == Tier.CLOUD) {
                        // the attempt's own outcome row (the v1 attempt row, plus the S3 fields)
                        val v1 = result.row ?: rowBase(req, a, cls, reach, t0).copy(status = result.httpStatus, bytesOut = 0)
                        try { append(v1.copy(requestId = requestId, attemptId = attemptId, phase = Phase.OUTCOME, attemptIndex = index, reach = reach, routeReason = a.reason, meshCode = result.status, adviceCode = adviceCode, adviceDetail = adviceDetail)) } catch (_: LedgerWriteException) { ledgerDown = true }
                    } else if (!meshActive && result.row != null) {
                        try { append(result.row) } catch (_: LedgerWriteException) { /* v1 path: the attempt row is owed; nothing else depends on it */ }
                    }
                    if (committed) {
                        // The headers are on the wire: no other node may answer (two models under one header). The in-band event, never a new status.
                        client.interrupted()
                        val rec = interruptedRecord(req, a, cls, reach, requestId, attemptId, index, failover, meshActive, adviceCode, adviceDetail, t0, result, info, kickNotes.joinToString(";").ifEmpty { null })
                        val lost = tryTerminal(rec)
                        return MeshResult(rec.status, rec, null, null, "MESH_STREAM_INTERRUPTED", rec.toEchoHeaders(), true, true, lost, total, adviceCode)
                    }
                    if (a.tier == Tier.PEER) {
                        // A first failover records why: content gone and then lost, or never reached.
                        val lostAfterContent = result.contentLeft && (result.status.startsWith("PEER_LOST") || result.status.contains("INTERRUPTED"))
                        failover = if (failover == FailoverHeader.PEER_LOST || lostAfterContent) FailoverHeader.PEER_LOST else FailoverHeader.PEER_UNAVAILABLE
                    }
                    if (kickBox[0] != null && !replaced) replaced = true
                    continue@loop
                }
            }
        }

        // Nothing served.
        val fin = clock.nowMs()
        spawnAdvice(advised.plan, snap)
        if (ledgerDown) {
            return errorResult(req, t0, requestId, meshActive, AsomErrorCode.LEDGER_UNAVAILABLE, "the ledger is unavailable; no content was sent", false, reach, total, adviceCode, adviceDetail)
        }
        val allCloudFailed = cloudPlanned > 0 && cloudFailed == cloudPlanned
        val code = if (allCloudFailed) AsomErrorCode.ALL_PROVIDERS_COOLING else null
        val label = if (deadlineHit) "deadline" else "all-attempts-failed"
        trace?.attempt(requestId, fin, total, "-", label, adviceCode)
        return errorResult(req, t0, requestId, meshActive, code, if (code != null) "all candidate providers failed and are cooling down; retry later" else "no candidate could serve the request", cloudFailed > 0 || reach != Egress.LOCAL, reach, total, adviceCode, adviceDetail, label, 502, failover, kickNotes.joinToString(";").ifEmpty { null })
        } catch (e: CancellationException) {
            // The caller went away (or a write to it failed) once the request was under way. Egress that already happened is owed its rows (section 1.3), and a cancelled
            // coroutine cannot append them, so they are written non-cancellably before the cancellation continues (L-L5b: exactly one terminal row per request).
            withContext(NonCancellable) { cancelledRows(req, requestId, meshActive, t0, live, reach, total, adviceCode, adviceDetail, failover, kickNotes.joinToString(";").ifEmpty { null }) }
            throw e
        } finally {
            // a placement reservation that no attempt used (every candidate skipped) must not outlive the request
            firstId?.let { book.release(it); reservedFirst.remove(it) }
        }
    }

    private class LiveAttempt(val a: PlannedAttempt, val index: Int, val attemptId: String, val cls: Egress, val ctx: AttemptCtx)

    /**
     * The rows a cancelled request still owes. A cloud or peer attempt that had started is counted as content having left (a cloud intent row is already durable; a peer's
     * offer was made). With the mesh on: the cloud attempt's own outcome row, then the one terminal row (status 499, `meshCode` client-closed). With the mesh off: the
     * v1 row, only when content left, as the S2 path writes it.
     */
    private fun cancelledRows(
        req: MeshRequest, requestId: String, meshActive: Boolean, t0: Long, l: LiveAttempt?, reach: Egress, total: Int, adviceCode: String, adviceDetail: String?, failover: FailoverHeader?, detail: String?,
    ) {
        val left = l != null && l.a.tier != Tier.SELF
        val eff = if (left) furthest(reach, l!!.cls) else reach
        if (!meshActive && eff == Egress.LOCAL) return
        val now = clock.nowMs()
        val partial = l?.ctx?.partialRow
        val base = partial ?: l?.let { rowBase(req, it.a, it.cls, eff, t0).copy(bytesOut = 0) }
            ?: RouteRecord(ts = now, callerPkg = req.callerPkg, requestedModel = req.requestedModel, egress = eff, latencyMs = now - t0, status = 0)
        if (!meshActive) {
            try { append(base.copy(ts = now, egress = eff, latencyMs = now - t0, status = CLIENT_CLOSED_REQUEST)) } catch (_: LedgerWriteException) { /* nothing more to do for a hung-up caller */ }
            return
        }
        if (l != null && l.a.tier == Tier.CLOUD) {
            try {
                append(base.copy(
                    ts = now, egress = l.cls, reach = eff, status = CLIENT_CLOSED_REQUEST, latencyMs = now - t0, requestId = requestId, attemptId = l.attemptId, phase = Phase.OUTCOME,
                    attemptIndex = l.index, routeReason = l.a.reason, meshCode = CLIENT_CLOSED, adviceCode = adviceCode, adviceDetail = adviceDetail,
                ))
            } catch (_: LedgerWriteException) { /* the terminal row below is still tried */ }
        }
        try {
            append(base.copy(
                ts = now, egress = eff, reach = eff, terminal = true, status = CLIENT_CLOSED_REQUEST, latencyMs = now - t0, requestId = requestId, attemptId = null, phase = Phase.OUTCOME,
                attemptIndex = l?.index ?: maxOf(0, total - 1), servedClass = l?.cls, routeReason = l?.a?.reason, routeDetail = detail, meshCode = CLIENT_CLOSED, failover = failover,
                adviceCode = adviceCode, adviceDetail = adviceDetail,
            ))
        } catch (_: LedgerWriteException) { /* no terminal row can be made durable; the intent and attempt rows exist */ }
    }

    private val lastProbeMs = ConcurrentHashMap<String, Long>()
    private val gates = ConcurrentHashMap<String, Semaphore>()

    private fun gateFor(nodeId: String, s: MeshSnapshot): Semaphore =
        gates.getOrPut(nodeId) { Semaphore(maxOf(1, s.peers.firstOrNull { it.nodeId == nodeId }?.peer?.limits?.maxConcurrent ?: 1)) }

    private fun probeDue(node: String, deadlineMs: Long, t0: Long): Boolean {
        val last = lastProbeMs[node] ?: return true
        return clock.nowMs() - last >= cfg.probeIntervalMs
    }

    private val reservedFirst: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap())

    /** Under the placement lock: freeze, plan, advise, and reserve the first attempt, so that a burst of requests sees each other's placements. */
    private fun place(req: MeshRequest, app: AppPolicy, base: MeshSnapshot, requestId: String, meshActive: Boolean): Placed {
        val q = queryOf(req, app)
        val snap = SnapshotBuilder.freeze(withKicks(base), book, occupancy(), ownNikPin, advice)
        val plan = try { router.plan(q, snap) } catch (e: MeshPlanException) { return Placed(q, snap, null, e, null, null) }
        val advised = AdviceBounds.apply(plan, q, snap)
        // Accepted kicks are applied to future placements (the plan of this request is never changed by a kick).
        for (n in advised.kicks) { kickAdvisedAt[n] = snap.nowMonoMs; applyKick(n, KickKind.EVICTED_SLOW, snap.nowMonoMs) }
        val first = advised.plan.attempts.firstOrNull()
        var id: String? = null
        if (first != null) {
            id = ids.next()
            book.reserve(id, nodeKey(first), reserveMs(first, snap), clock.nowMs() + q.deadlineMs)
            reservedFirst += id
        }
        return Placed(q, snap, plan, null, advised, id)
    }

    private fun applyKick(node: String, kind: KickKind, nowMs: Long) {
        val until = kicks.kick(node, kind, nowMs)
        trace?.kick(nowMs, node, kind, until)
    }

    private fun nodeKey(a: PlannedAttempt): String = when (a.tier) {
        Tier.SELF -> ReservationBook.SELF
        Tier.PEER -> a.nodeId!!
        Tier.CLOUD -> ReservationBook.cloudNode(a.cloud!!.provider.id)
    }

    /**
     * What a placement reserves on its node: the attempt's OWN work, its estimated total minus the wait E3 that total already contains (a sovereign candidate), or the cloud
     * estimate (EWMA ttft plus decode at the cloud rate). Reserving the whole total would charge a node with k queued attempts k(k+1)/2 times the work (ROUTER.md erratum 1).
     */
    private fun reserveMs(a: PlannedAttempt, s: MeshSnapshot): Long {
        a.estimate?.let { return maxOf(1L, Sat.sub0(it.totalMs, it.queueMs)) }
        val c = a.cloud ?: return 1_000
        val ewma = s.cloud.ewmaMs[c.provider.id]?.let { Math.ceil(it).toLong() } ?: 1_000L
        val rate = s.cloud.cloudRateMilliTokPerSec[c.provider.id]?.takeIf { it > 0 } ?: s.config.cloudDecodePriorMilliTokPerSec
        return Sat.add(ewma, Sat.ceilDiv(Sat.mul(Estimator.outTokens(null, null, s.config) - 1, 1_000_000), rate))
    }

    /** k1 and k2 (S3_PLAN 4.4): a watchdog over one peer attempt. A kick cancels the attempt; the pipeline then places the request once more (only before the headers commit). */
    private suspend fun watch(ctx: AttemptCtx, a: PlannedAttempt, startedAt: Long, alreadyReplaced: Boolean, box: Array<KickDecision.Kick?>, stream: Boolean) {
        val est = a.estimate ?: return
        while (true) {
            delay(watchTickMs)
            val now = clock.nowMs()
            val fb = ctx.progress.firstByteAtMs
            val d: KickDecision = if (fb == null) {
                KickPolicy.k1(est.ttftMs, now - startedAt, false, alreadyReplaced, cfg)
            } else {
                val ds = ctx.progress.decodeStartMs ?: fb
                KickPolicy.k2(stream, ctx.progress.tokensSoFar, now - ds, est.decEff, false, alreadyReplaced, cfg)
            }
            if (d is KickDecision.Kick) {
                box[0] = d
                if (d.replace) ctx.cancel.cancel()
                return
            }
        }
    }

    private fun spawnAdvice(plan: MeshPlan, snap: MeshSnapshot) {
        val adv = advisor ?: return
        val now = snap.nowMonoMs
        if (!AdviceTrigger.shouldAsk(plan, now, lastAskMs, observedPermille, cfg)) return
        lastAskMs = now
        // Out of band and bounded: the advisor runs after the request is answered, on its own engine; its reply is frozen into the NEXT snapshot.
        val obs = observedAt.toSortedMap()
        val kk = kickAdvisedAt.toSortedMap()
        advisorJob = advisorScope.launch {
            val reply = try { adv.advise(AdviceTrigger.inputOf(plan, advisorModel, observedPermille.toSortedMap())) } catch (e: CancellationException) { throw e } catch (e: Exception) { AdvisorReply.Unavailable }
            advice = when (reply) {
                is AdvisorReply.Text -> AdviceState(now, advisorModel, reply.text, null, obs, kk)
                AdvisorReply.Timeout -> AdviceState(now, advisorModel, null, AdviceCodes.TIMEOUT, obs, kk)
                AdvisorReply.Unavailable -> { trace?.adviceUnavailable(clock.nowMs()); AdviceState(now, advisorModel, null, AdviceCodes.UNAVAILABLE, obs, kk) }
            }
        }
    }

    // ---- rows ----

    private fun rowBase(req: MeshRequest, a: PlannedAttempt, cls: Egress, reach: Egress, t0: Long): RouteRecord = RouteRecord(
        ts = clock.nowMs(), callerPkg = req.callerPkg, requestedModel = req.requestedModel,
        servedProvider = when (a.tier) { Tier.CLOUD -> a.cloud!!.provider.id; Tier.PEER -> "peer:" + (peer.describe(a.nodeId!!, req.callerPkg)?.nodeTag ?: a.nodeId); Tier.SELF -> "local" },
        servedModel = when (a.tier) { Tier.CLOUD -> a.cloud!!.modelId; else -> a.file?.modelId },
        egress = cls, reach = reach, latencyMs = clock.nowMs() - t0, status = 0,
    )

    private fun commitView(
        req: MeshRequest, a: PlannedAttempt, cls: Egress, reach: Egress, info: PeerInfo?, failover: FailoverHeader?, meshActive: Boolean, requestId: String, attemptId: String,
        index: Int, adviceCode: String, adviceDetail: String, t0: Long,
    ): RouteRecord {
        val b = rowBase(req, a, cls, reach, t0).copy(status = 200)
        if (!meshActive) return b.copy(reach = null)
        return b.copy(
            egress = reach, reach = reach, servedClass = cls, requestId = requestId, attemptId = attemptId, attemptIndex = index, phase = Phase.OUTCOME,
            peerAlias = info?.alias, peerNode = info?.nodeTag, peerPath = info?.path, failover = failover, adviceCode = adviceCode, adviceDetail = adviceDetail,
        )
    }

    private fun terminalServed(
        req: MeshRequest, a: PlannedAttempt, cls: Egress, reach: Egress, r: ExecResult.Served, requestId: String, attemptId: String, index: Int, failover: FailoverHeader?,
        meshActive: Boolean, adviceCode: String, adviceDetail: String, t0: Long, snap: MeshSnapshot, committed: Boolean, detail: String? = null,
    ): RouteRecord {
        if (!meshActive) return r.record
        var rec = r.record.copy(
            egress = reach, reach = reach, terminal = true, servedClass = cls, requestId = requestId, attemptId = attemptId, phase = Phase.OUTCOME, attemptIndex = index,
            routeReason = a.reason, routeDetail = detail, failover = failover, adviceCode = adviceCode, adviceDetail = adviceDetail,
        )
        if (a.tier == Tier.PEER && r.peer != null) {
            // L-L18: the terminal row names the one serving peer row.
            rec = rec.copy(servedProvider = "peer:" + r.peer.nodeTag, servedModel = r.headModel ?: rec.servedModel, peerNode = r.peer.nodeTag, peerAlias = r.peer.alias, peerPath = r.peer.path, bytesIn = r.bytesIn, droppedFields = r.droppedFields)
        }
        return rec
    }

    private fun interruptedRecord(
        req: MeshRequest, a: PlannedAttempt, cls: Egress, reach: Egress, requestId: String, attemptId: String, index: Int, failover: FailoverHeader?, meshActive: Boolean,
        adviceCode: String, adviceDetail: String, t0: Long, r: ExecResult.Failed, info: PeerInfo?, detail: String? = null,
    ): RouteRecord {
        val b = rowBase(req, a, cls, reach, t0).copy(status = 502, bytesOut = 0)
        if (!meshActive) return b.copy(egress = reach, reach = null)
        return b.copy(
            egress = reach, reach = reach, terminal = true, servedClass = cls, requestId = requestId, attemptId = attemptId, phase = Phase.OUTCOME, attemptIndex = index,
            routeReason = a.reason, routeDetail = detail, meshCode = r.status + "_MID_STREAM", peerNode = info?.nodeTag, peerAlias = info?.alias, peerPath = info?.path,
            failover = FailoverHeader.PEER_LOST, adviceCode = adviceCode, adviceDetail = adviceDetail,
        )
    }

    private fun errorResult(
        req: MeshRequest, t0: Long, requestId: String, meshActive: Boolean, code: AsomErrorCode?, message: String, contentLeft: Boolean, reach: Egress, attempts: Int,
        adviceCode: String, adviceDetail: String?, label: String? = null, httpStatus: Int? = null, failover: FailoverHeader? = null, detail: String? = null,
    ): MeshResult {
        val status = code?.httpStatus ?: httpStatus ?: 502
        val egress = if (meshActive) reach else if (contentLeft) Egress.CLOUD else Egress.LOCAL
        var rec = RouteRecord(ts = clock.nowMs(), callerPkg = req.callerPkg, requestedModel = req.requestedModel, egress = egress, latencyMs = clock.nowMs() - t0, status = status)
        if (meshActive) {
            rec = rec.copy(
                reach = reach, terminal = true, requestId = requestId, phase = Phase.OUTCOME, attemptIndex = maxOf(0, attempts - 1), meshCode = label ?: code?.name,
                failover = failover, adviceCode = adviceCode, adviceDetail = adviceDetail, routeDetail = detail,
            )
        }
        val lost = tryTerminal(rec)
        return MeshResult(status, rec, null, code, message, rec.toEchoHeaders(), false, false, lost, attempts, adviceCode)
    }

    /** Appends the terminal row; true when it could not be made durable. */
    private fun tryTerminal(r: RouteRecord): Boolean = try { append(r); false } catch (_: LedgerWriteException) { true }

    private fun codeOf(name: String): AsomErrorCode = AsomErrorCode.entries.firstOrNull { it.name == name }
        ?: if (name == "THERMAL_HOLD") AsomErrorCode.ALL_PROVIDERS_COOLING else AsomErrorCode.NO_PROVIDER_KEY

    /** A policy word as the wire says it (`auto`, `fastest`, ...), for callers that build a [MeshRequest] from a header. */
    fun policyOf(wire: String?): Policy? = wire?.let { Policy.fromWire(it) }

    private companion object {
        /** The S2 status for a caller that hung up (`AsomServer.CLIENT_CLOSED_REQUEST`). */
        const val CLIENT_CLOSED_REQUEST = 499
        const val CLIENT_CLOSED = "client-closed"
    }
}
