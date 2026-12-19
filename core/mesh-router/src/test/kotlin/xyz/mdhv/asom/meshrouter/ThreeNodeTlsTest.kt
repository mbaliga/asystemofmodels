package xyz.mdhv.asom.meshrouter

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.session.EngineRun
import xyz.mdhv.asom.mesh.session.ModelOffer
import xyz.mdhv.asom.mesh.testkit.KitNode
import xyz.mdhv.asom.mesh.testkit.NodeKit
import xyz.mdhv.asom.mesh.testkit.ScriptedEngine
import xyz.mdhv.asom.mesh.trust.Pin

/**
 * Three real nodes in one JVM over loopback TLS 1.3 (the node facade of `:core:mesh`, mutual auth, real pairing with a typed SAS), with the router and [MeshPipeline] on the
 * requester. Loopback needs the test-only policy (`-Dasom.mesh.testLoopback=true` and the testkit sentinel). Every number printed here is measured in this run;
 * nothing is simulated.
 */
class ThreeNodeTlsTest {
    @BeforeTest fun on() { System.setProperty(LoopbackPolicy.FLAG, "true") }

    @AfterTest fun off() { System.clearProperty(LoopbackPolicy.FLAG) }

    private val model = "llama-3.3-70b"
    private val nodes = CopyOnWriteArrayList<KitNode>()
    private val aliasKey = ByteArray(32) { 7 }

    private fun node(name: String, engine: EnginePort = xyz.mdhv.asom.mesh.session.NoopEngine, models: List<String> = emptyList()): KitNode =
        NodeKit.build(name, engine = engine, models = models).also { nodes += it }

    private fun lender(name: String, tps: Double = 25.0, ttftMs: Long = 300, fail: Int = -1) = node(name, ScriptedEngine(setOf(model), decodeTps = tps, ttftMs = ttftMs, failAfterTokens = fail), listOf(model))

    @AfterTest fun closeAll() { nodes.forEach { runCatching { it.node.close() } }; nodes.clear() }

    private fun pin(n: KitNode) = Pin.fromNodeId(n.nik.pin)!!

    /** D (lender) displays, S (requester) scans and shows a code, D types it, both approve; then S routes to D. */
    private fun pairAndRoute(d: KitNode, s: KitNode) {
        val w = d.node.openPairingWindow()
        val hs = s.node.join(w.qr)
        assertTrue(hs.awaitState("SHOW_SAS", 10_000), "S shows a code: ${hs.state} ${hs.detail}")
        d.node.approve(hs.sas!!)
        s.node.approve()
        assertEquals("DONE", hs.await(10_000), "pairing: ${hs.state} ${hs.detail}")
        assertTrue(s.node.setRoute(pin(d), true) === xyz.mdhv.asom.mesh.trust.RegistryResult.Updated)
    }

    private fun peerView(req: KitNode, l: KitNode, decode: Long, prefill: Long = 60_000, ttft0: Long = 300): NodeView {
        val info = req.node.peers().firstOrNull { it.pin == pin(l) }
        val row = PeerRowView(info?.status != null, info?.outboundAllowed == true, true, false, W.limits)
        return W.peer(
            pin(l).nodeId, files = listOf(W.file(model = model)), prior = W.prior(prefill = prefill, decode = decode, steady = decode, ttft0 = ttft0), row = row, lastSame = mapOf(W.SHA_A to 1_000_000L),
        )
    }

    private fun pipeline(
        req: KitNode,
        lenders: List<Pair<KitNode, Long>>,
        selfEngine: Boolean = false,
        keys: Set<String> = emptySet(),
        cfg: MeshConfig = MeshConfig(),
        advisor: Advisor? = null,
        pinOverride: String? = null,
        localDelayMs: Long = 500,
        prefill: Long = 60_000,
        ttft0: Long = 300,
        trace: MeshTrace? = null,
    ): Pair<MeshPipeline, Pair<FakeLocal, FakeCloud>> {
        val clock = WorldClock()
        val self = W.self(
            files = listOf(W.file(model = model)), prior = W.prior(decode = 12_000, steady = 12_000, onset = null, power = 5_000),
            situation = W.selfSituation(engine = selfEngine, loaded = setOf(W.SHA_A), onBattery = false),
        )
        val src = SnapshotSource { W.snapshot(self = self, peers = lenders.map { (l, d) -> peerView(req, l, d, prefill, ttft0) }, now = clock.nowMs(), cloud = W.cloud(keys = keys), config = cfg) }
        val local = FakeLocal(null) { ctx -> kotlinx.coroutines.delay(localDelayMs); ExecResult.Served(servedRecord(Egress.LOCAL, "local", ctx.planned.file!!.modelId, ctx.request), body = "local") }
        val cloud = FakeCloud(OrderedLedger())
        val peerEx = MeshNodePeerExecutor(req.node, { pkg, p -> PeerAlias.of(aliasKey, pkg, p.nodeId) }, clock::nowMs)
        val pipe = MeshPipeline(src, local, peerEx, cloud, req.ledger, { W.app }, clock, cfg, advisor = advisor, advisorModel = "adv", ownNikPin = pinOverride ?: req.nik.pin, watchTickMs = 10, trace = trace)
        return pipe to (local to cloud)
    }

    private fun request(stream: Boolean = false, n: Int = 5) =
        MeshRequest("app.a", model, "chat", stream, "{\"model\":\"$model\",\"max_tokens\":$n,\"stream\":$stream,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"user\":\"u\"}".toByteArray(), 100, maxTokens = n)

    private fun servedBy(res: MeshResult): String = when (res.record.servedClass) {
        Egress.LOCAL -> "self"
        Egress.PEER -> res.record.peerNode!!
        Egress.CLOUD -> "cloud"
        else -> "none"
    }

    // ---------------------------------------------------------------------------------------------------------------------------------------------------------- spread

    @Test fun `a burst over three equal nodes spreads, no node above 60 percent`() = runBlocking {
        val r = node("r"); val l1 = lender("l1"); val l2 = lender("l2")
        pairAndRoute(l1, r); pairAndRoute(l2, r)
        val tsink = MemoryTraceSink()
        val (pipe, fakes) = pipeline(r, listOf(l1 to 12_000L, l2 to 12_000L), selfEngine = true, trace = MeshTrace(tsink))
        val n = 18
        val results = (1..n).map { async(Dispatchers.Default) { pipe.handle(request()) } }.awaitAll()
        val by = results.groupingBy { servedBy(it) }.eachCount()
        println("3-node TLS burst: served by ${by.toSortedMap()} of $n (tags: l1=${pin(l1).nodeTag} l2=${pin(l2).nodeTag}), max share ${by.values.max() * 100 / n}%")
        println("burst first choices: " + tsink.lines.filter { it.contains("\"kind\":\"plan\"") }.groupingBy { Regex("\"top\":\"([^\"]*)\"").find(it)!!.groupValues[1] }.eachCount())
        println("burst attempt outcomes: " + r.rows!!.rows.filter { it.meshKind == MeshKind.INFER_SENT && it.phase == Phase.OUTCOME }.groupingBy { "${it.status}/${it.meshCode}" }.eachCount() + " attempts per request: " + results.groupingBy { it.attempts }.eachCount())
        assertTrue(results.all { it.status == 200 }, results.filter { it.status != 200 }.map { it.record.meshCode to it.errorCode }.toString())
        assertEquals(n, by.values.sum())
        assertTrue(by.values.max() * 100 <= 60 * n, "no node above 60%: $by")
        assertEquals(3, by.size, "all three nodes served: $by")
        assertEquals(0, pipe.book.liveAttempts())
        // the ledger of the requester: one terminal row per request, every peer attempt has an intent before its outcome
        val rows = r.rows!!.rows
        assertEquals(n, rows.count { it.terminal == true })
        val peerIntents = rows.filter { it.meshKind == MeshKind.INFER_SENT && it.phase == Phase.INTENT }
        assertTrue(peerIntents.all { i -> rows.indexOf(i) < rows.indexOfFirst { it.attemptId == i.attemptId && it.phase == Phase.OUTCOME } })
        assertTrue(fakes.first.calls.get() > 0)
    }

    @Test fun `two concurrent requesters with equal snapshots spread over different lenders`() = runBlocking {
        val l1 = lender("l1"); val l2 = lender("l2")
        val rank = { req: KitNode, l: KitNode -> TieBreak(TieBreak.keyFor(req.nik.pin), 100, 500).rank(pin(l).nodeId + "/" + W.SHA_A) }
        val r1 = node("r1")
        val top1 = if (rank(r1, l1) < rank(r1, l2)) l1 else l2
        // the second requester is any node whose own tie key puts the other lender first (its identity is random, so draw until it does)
        var r2 = node("r2")
        var tries = 0
        while ((if (rank(r2, l1) < rank(r2, l2)) l1 else l2) === top1 && tries++ < 40) r2 = node("r2-$tries")
        assertTrue(tries < 40, "no second requester found")
        pairAndRoute(l1, r1); pairAndRoute(l2, r1); pairAndRoute(l1, r2); pairAndRoute(l2, r2)
        val (p1, _) = pipeline(r1, listOf(l1 to 12_000L, l2 to 12_000L))
        val (p2, _) = pipeline(r2, listOf(l1 to 12_000L, l2 to 12_000L))
        val both = listOf(async(Dispatchers.Default) { p1.handle(request()) }, async(Dispatchers.Default) { p2.handle(request()) }).awaitAll()
        val tags = both.map { it.record.peerNode }
        println("two requesters, equal snapshots: ${tags} (l1=${pin(l1).nodeTag}, l2=${pin(l2).nodeTag}) after $tries redraws of the second identity")
        assertTrue(both.all { it.status == 200 })
        assertTrue(tags[0] != tags[1], "the two requesters chose the same lender: $tags")
        // a third request from the first requester, with the same snapshot, repeats its own choice: deterministic per requester
        val again = p1.handle(request())
        assertEquals(tags[0], again.record.peerNode)
    }

    // ---------------------------------------------------------------------------------------------------------------------------------------------------------- interruption and failover

    @Test fun `a stream interrupted mid-flight ends with the in-band event and no other node answers`() = runBlocking {
        val r = node("r"); val l1 = lender("l1", tps = 200.0, ttftMs = 2, fail = 2); val l2 = lender("l2", tps = 400.0, ttftMs = 2)
        pairAndRoute(l1, r); pairAndRoute(l2, r)
        // l1 is the clearly better candidate, so it is asked first
        val (pipe, fakes) = pipeline(r, listOf(l1 to 24_000L, l2 to 6_000L), keys = setOf("openrouter"))
        val client = RecordingClient()
        val res = pipe.handle(request(stream = true, n = 8), client)
        println("interruption: committed=${res.committed} interrupted=${res.interrupted} chunks=${client.chunks.size} status=${res.status} egress=${client.headers.get()?.get("X-Asom-Egress")}")
        assertTrue(res.committed && res.interrupted)
        assertEquals(1, client.commits.get())
        assertEquals(1, client.interrupts.get())
        assertTrue(client.chunks.isNotEmpty(), "bytes were delivered before the interruption")
        assertTrue(fakes.second.calls.isEmpty(), "no cloud answer after a commit")
        assertEquals(502, res.record.status)
        assertEquals("peer", client.headers.get()!!["X-Asom-Egress"])
        assertEquals(pin(l1).nodeTag, res.record.peerNode)
        assertEquals(xyz.mdhv.asom.contract.Failover.PEER_LOST, res.record.failover)
        assertEquals(1, r.rows!!.rows.count { it.terminal == true })
    }

    /** A lender engine that streams [chunks] tokens and then goes silent (a wedged engine, or a connection that stops carrying frames) until it is cancelled. */
    private class WedgeEngine(private val fast: ScriptedEngine, private val chunks: Int) : EnginePort {
        override fun offered(model: String): ModelOffer? = fast.offered(model)

        override fun open(request: EngineRequest): EngineRun {
            var step = -1
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            return object : EngineRun {
                override fun cancel() { cancelled.set(true) }

                override fun next(): xyz.mdhv.asom.mesh.session.EngineEvent {
                    if (cancelled.get()) return xyz.mdhv.asom.mesh.session.EngineEvent.End(xyz.mdhv.asom.mesh.wire.Terminal.CANCELLED, 499, null)
                    step++
                    if (step == 0) return xyz.mdhv.asom.mesh.session.EngineEvent.Head(200, request.model)
                    if (step <= chunks) return xyz.mdhv.asom.mesh.session.EngineEvent.Chunk("tok$step ".toByteArray(Charsets.UTF_8))
                    // silent, but the lender's loop (which calls next() under the session lock) must stay responsive so that a CANCEL is honoured: repeated heads are ignored by the lender
                    Thread.sleep(10)
                    return xyz.mdhv.asom.mesh.session.EngineEvent.Head(200, request.model)
                }
            }
        }
    }

    @Test fun `a peer that took the prompt and streamed bytes, then went silent past the deadline, leaves a terminal row that says peer, not local (L-L18)`() = runBlocking {
        val r = node("r"); val l1 = node("l1", WedgeEngine(ScriptedEngine(setOf(model)), chunks = 3), listOf(model))
        pairAndRoute(l1, r)
        val (pipe, _) = pipeline(r, listOf(l1 to 24_000L), cfg = MeshConfig(interactiveDeadlineMs = 1_500))
        val client = RecordingClient()
        val res = pipe.handle(request(stream = true, n = 8), client)
        val terminal = r.rows!!.rows.filter { it.terminal == true }
        println("L-L18 wedge: status=${res.status} committed=${res.committed} interrupted=${res.interrupted} chunks=${client.chunks.size} egress=${terminal.map { it.egress to it.reach }} meshCode=${terminal.map { it.meshCode }}")
        assertTrue(res.committed && res.interrupted, "the headers were committed and the stream ended in-band")
        assertTrue(client.chunks.isNotEmpty(), "bytes had reached the client")
        assertEquals(1, terminal.size)
        assertEquals(Egress.PEER, terminal.single().egress, "the prompt reached the peer and it answered with bytes")
        assertEquals(Egress.PEER, terminal.single().reach)
        assertEquals("peer", client.headers.get()!!["X-Asom-Egress"])
    }

    @Test fun `a peer that accepted the prompt and then drops leaves a terminal row that says peer, not local (L-L18)`() = runBlocking {
        val r = node("r"); val l1 = lender("l1", tps = 200.0, ttftMs = 2, fail = 0)
        pairAndRoute(l1, r)
        val (pipe, _) = pipeline(r, listOf(l1 to 24_000L))
        val res = pipe.handle(request())
        val terminal = r.rows!!.rows.filter { it.terminal == true }
        println("L-L18: status=${res.status} egress=${terminal.map { it.egress }} peer=${res.record.peerNode}")
        assertEquals(1, terminal.size)
        assertEquals(Egress.PEER, terminal.single().egress, "the prompt reached the peer")
    }

    @Test fun `a lender that is gone before the request fails over, the header says peer-unavailable, and the other lender serves`() = runBlocking {
        val r = node("r"); val l1 = lender("l1"); val l2 = lender("l2")
        pairAndRoute(l1, r); pairAndRoute(l2, r)
        l1.node.close()
        val (pipe, _) = pipeline(r, listOf(l1 to 24_000L, l2 to 6_000L))
        val res = pipe.handle(request())
        assertEquals(200, res.status)
        assertEquals(pin(l2).nodeTag, res.record.peerNode)
        assertEquals("peer-unavailable", res.headers["X-Asom-Failover"])
        assertEquals(1, res.record.attemptIndex)
        val rows = r.rows!!.rows
        assertTrue(rows.any { it.meshKind == MeshKind.DIAL }, "the failed dial has its own rows")
        assertEquals(1, rows.count { it.terminal == true })
    }

    // ---------------------------------------------------------------------------------------------------------------------------------------------------------- kick then probe

    /**
     * A lender engine whose first token takes [stallMs] while its loop stays responsive: during the stall it returns repeated `Head` events (the lender ignores a second head),
     * so the lender's own loop keeps reading frames and a `CANCEL` is honoured. [isSlow] false makes it a normal fast engine again (the lender recovered).
     */
    private class SwitchEngine(private val fast: ScriptedEngine, private val stallMs: Long) : EnginePort {
        @Volatile var isSlow = true
        val opens = AtomicInteger()

        /** True when a `CANCEL` reached a stalled run while it was still stalled (not after its first token was due): the lender's loop stayed responsive. */
        @Volatile var cancelledDuringStall = false

        override fun offered(model: String): ModelOffer? = fast.offered(model)

        override fun open(request: EngineRequest): EngineRun {
            opens.incrementAndGet()
            val inner = fast.open(request)
            if (!isSlow) return inner
            val started = System.nanoTime()
            return object : EngineRun {
                @Volatile private var cancelled = false

                override fun cancel() {
                    if ((System.nanoTime() - started) / 1_000_000 < stallMs) cancelledDuringStall = true
                    cancelled = true
                    inner.cancel()
                }

                override fun next(): xyz.mdhv.asom.mesh.session.EngineEvent {
                    if (cancelled) return xyz.mdhv.asom.mesh.session.EngineEvent.End(xyz.mdhv.asom.mesh.wire.Terminal.CANCELLED, 499, null)
                    if ((System.nanoTime() - started) / 1_000_000 < stallMs) { Thread.sleep(10); return xyz.mdhv.asom.mesh.session.EngineEvent.Head(200, request.model) }
                    return inner.next()
                }
            }
        }
    }

    @Test fun `a lender that stalls is kicked, left alone during its back-off, then probed with an offer and re-admitted`() = runBlocking {
        val r = node("r")
        val sw = SwitchEngine(ScriptedEngine(setOf(model), decodeTps = 400.0, ttftMs = 2), 1_500)
        val l1 = node("l1", sw, listOf(model)); val l2 = lender("l2", tps = 400.0, ttftMs = 2)
        pairAndRoute(l1, r); pairAndRoute(l2, r)
        val cfg = MeshConfig(kickTtftFloorMs = 150, kickBackoffMs = 600, probeIntervalMs = 0)
        val tsink = MemoryTraceSink()
        val (pipe, _) = pipeline(r, listOf(l1 to 24_000L, l2 to 6_000L), cfg = cfg, prefill = 2_000_000, ttft0 = 10, trace = MeshTrace(tsink))
        val t1 = pin(l1).nodeId
        // 1. l1 is the better candidate but its first token takes 1.5 s: k1 cancels, re-places once, kicks
        val first = pipe.handle(request())
        assertEquals(200, first.status)
        // The cause of the 2026-12 flake, asserted directly: the CANCEL must reach the stalled engine DURING the stall. The lender's session lock used to be an unfair monitor that its
        // ticker (inside engine.next(), which sleeps here) re-entered at once, starving the reader that carried the CANCEL for the whole stall (measured 400 to 950 ms); the
        // attempt then ran to its first token and l1 answered the request itself, which is what the next assertion reported.
        assertTrue(sw.cancelledDuringStall, "the lender processed the kick's CANCEL while its engine was still stalled")
        assertEquals(pin(l2).nodeTag, first.record.peerNode, "re-placed on the other lender")
        assertEquals(1, pipe.kicks.strikes(t1))
        assertEquals(KickKind.EVICTED_TTFT, pipe.kicks.kindOf(t1))
        // 2. during the back-off l1 is not asked at all
        val before = sw.opens.get()
        val second = pipe.handle(request())
        // The property is that the kicked lender is not used. Which of the other candidates answers (l2 or this machine's own engine, when a slow
        // runner has aged l2's state past its TTL, CI 2026-12-10) is incidental, so only l1 is excluded.
        assertTrue(second.record.peerNode != pin(l1).nodeTag, "the kicked lender did not serve the request")
        assertEquals(before, sw.opens.get(), "a kicked lender is left alone during its back-off")
        // 3. after the back-off it has recovered; the router sends it an offer-only probe, it accepts, and it serves again
        sw.isSlow = false
        Thread.sleep(700)
        val opensBefore = sw.opens.get()
        val third = pipe.handle(request())
        println("kick then probe: first->${first.record.peerNode} second->${second.record.peerNode} third->${third.record.peerNode} (l1=${pin(l1).nodeTag}); strikes after probe=${pipe.kicks.strikes(t1)}; l1 engine opens: $opensBefore -> ${sw.opens.get()}")
        assertEquals(200, third.status)
        assertEquals(0, pipe.kicks.strikes(t1), "the answered probe cleared the kick")
        assertEquals(pin(l1).nodeTag, third.record.peerNode, "re-admitted")
        val rows = r.rows!!.rows
        assertTrue(rows.any { it.meshKind == MeshKind.INFER_SENT && it.meshCode?.contains("CANCEL") == true || it.status == 499 || it.meshCode != null }, "the probe offer is a row of its own")
    }

    // ---------------------------------------------------------------------------------------------------------------------------------------------------------- revoke

    @Test fun `a revoked lender is never asked again and its rows stay`() = runBlocking {
        val r = node("r"); val l1 = lender("l1"); val l2 = lender("l2")
        pairAndRoute(l1, r); pairAndRoute(l2, r)
        val (pipe, _) = pipeline(r, listOf(l1 to 24_000L, l2 to 6_000L))
        val a = pipe.handle(request())
        assertEquals(pin(l1).nodeTag, a.record.peerNode)
        r.node.revokePeer(pin(l1))
        val b = pipe.handle(request())
        assertEquals(200, b.status)
        assertEquals(pin(l2).nodeTag, b.record.peerNode, "after the revoke the requester routes around l1")
        assertEquals(1, r.rows!!.rows.count { it.meshKind == MeshKind.INFER_SENT && it.phase == Phase.OUTCOME && it.peerNode == pin(l1).nodeTag })
    }

    // ---------------------------------------------------------------------------------------------------------------------------------------------------------- two-sided joins

    @Test fun `two nodes that paired both ways are requester and lender at once`() = runBlocking {
        val engineA = ScriptedEngine(setOf(model), decodeTps = 400.0, ttftMs = 2)
        val a = node("a", engineA, listOf(model)); val b = node("b", ScriptedEngine(setOf(model), decodeTps = 400.0, ttftMs = 2), listOf(model))
        pairAndRoute(b, a) // a joins b: a may use b
        // the pairing is one ceremony; the other direction is the owner's choice per direction: a lets b use it, b routes to a
        assertTrue(a.node.setInboundScopes(pin(b), setOf(xyz.mdhv.asom.mesh.trust.Scope.INFER, xyz.mdhv.asom.mesh.trust.Scope.STATE)) === xyz.mdhv.asom.mesh.trust.RegistryResult.Updated)
        assertTrue(b.node.setRoute(pin(a), true) === xyz.mdhv.asom.mesh.trust.RegistryResult.Updated)
        val (pa, _) = pipeline(a, listOf(b to 12_000L))
        val (pb, _) = pipeline(b, listOf(a to 12_000L))
        val results = listOf(async(Dispatchers.Default) { pa.handle(request()) }, async(Dispatchers.Default) { pb.handle(request()) }).awaitAll()
        assertTrue(results.all { it.status == 200 })
        assertEquals(pin(b).nodeTag, results[0].record.peerNode)
        assertEquals(pin(a).nodeTag, results[1].record.peerNode)
        // each node's ledger holds its own account: INFER_SENT for what it asked, INFER_SERVED for what it served
        assertTrue(a.rows!!.rows.any { it.meshKind == MeshKind.INFER_SENT } && a.rows!!.rows.any { it.meshKind == MeshKind.INFER_SERVED })
        assertTrue(b.rows!!.rows.any { it.meshKind == MeshKind.INFER_SENT } && b.rows!!.rows.any { it.meshKind == MeshKind.INFER_SERVED })
    }

    // ---------------------------------------------------------------------------------------------------------------------------------------------------------- cloud

    @Test fun `under saturation the cloud takes the work, and the lender is not asked`() = runBlocking {
        val r = node("r"); val l1 = lender("l1")
        pairAndRoute(l1, r)
        val (pipe, fakes) = pipeline(r, listOf(l1 to 12_000L), keys = setOf("openrouter"))
        pipe.book.reserve("sat", pin(l1).nodeId, 70_000)
        val res = pipe.handle(request())
        assertEquals(200, res.status)
        assertEquals(Egress.CLOUD, res.record.servedClass)
        assertEquals("cloud", res.headers["X-Asom-Egress"])
        assertEquals(listOf("openrouter"), fakes.second.calls.toList())
        assertTrue(r.rows!!.rows.none { it.meshKind == MeshKind.INFER_SENT }, "no peer attempt: the lender was never asked")
        assertTrue(r.rows!!.rows.any { it.phase == Phase.INTENT && it.egress == Egress.CLOUD })
    }

    @Test fun `a keyless node has no cloud, so saturation still goes to the lender`() = runBlocking {
        val r = node("r"); val l1 = lender("l1")
        pairAndRoute(l1, r)
        val (pipe, fakes) = pipeline(r, listOf(l1 to 12_000L), keys = emptySet())
        pipe.book.reserve("sat", pin(l1).nodeId, 70_000)
        val res = pipe.handle(request())
        assertEquals(200, res.status)
        assertEquals(Egress.PEER, res.record.servedClass)
        assertTrue(fakes.second.calls.isEmpty(), "a keyless node never reaches a provider")
        assertNull(res.record.failover)
    }

    // ---------------------------------------------------------------------------------------------------------------------------------------------------------- advisor

    private class ServingFake : LocalEngine {
        override val hasLocalEngine = true
        val calls = AtomicInteger()
        @Volatile var loaded = "served-model"
        override suspend fun chatCompletion(rawRequest: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject { calls.incrementAndGet(); return rawRequest }
        override fun occupancy() = EngineOccupancy(0, false, loaded, null)
    }

    private class AdvisorFake(val text: String) : LocalEngine {
        override val hasLocalEngine = true
        val calls = AtomicInteger()
        override suspend fun chatCompletion(rawRequest: kotlinx.serialization.json.JsonObject) = kotlinx.serialization.json.buildJsonObject {
            calls.incrementAndGet()
            put("choices", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.buildJsonObject { put("message", kotlinx.serialization.json.buildJsonObject { put("content", kotlinx.serialization.json.JsonPrimitive(text)) }) }) })
        }
    }

    @Test fun `a fixed advisor is followed inside the bounds, clamped outside them, never raises reach, and the serving engine is untouched`() = runBlocking {
        val r = node("r"); val l1 = lender("l1"); val l2 = lender("l2")
        pairAndRoute(l1, r); pairAndRoute(l2, r)
        val serving = ServingFake()
        val advLedger = CopyOnWriteArrayList<RouteRecord>()
        suspend fun run(text: String, keys: Set<String>): Pair<MeshResult, AdvisorFake> {
            val advEngine = AdvisorFake(text)
            val adv = LocalModelAdvisor(AdvisorEngine.dedicated(serving, { true }) { advEngine }, "adv", { advLedger += it })
            val (pipe, fakes) = pipeline(r, listOf(l1 to 12_000L, l2 to 12_000L), keys = keys, advisor = adv)
            pipe.handle(request()); pipe.awaitAdvisor() // the first request triggers the advisor (two near candidates); its reply is frozen into the next snapshot
            val res = pipe.handle(request())
            assertTrue(fakes.second.calls.isEmpty(), "advice never sends content to the cloud")
            return res to advEngine
        }
        val followed = run("PREFER B", setOf("openrouter"))
        println("advisor, in bounds: code=${followed.first.adviceCode} detail=${followed.first.record.adviceDetail}")
        assertTrue(followed.first.adviceCode in setOf("followed", "partly-followed", "clamped"))
        assertTrue(followed.second.calls.get() >= 1)
        assertEquals("peer", followed.first.headers["X-Asom-Egress"])
        val hostile = run("PREFER C,B,A", setOf("openrouter"))
        println("advisor, hostile (promote the cloud): code=${hostile.first.adviceCode} detail=${hostile.first.record.adviceDetail} egress=${hostile.first.headers["X-Asom-Egress"]}")
        assertTrue(hostile.first.adviceCode == "clamped" || hostile.first.adviceCode == "partly-followed", hostile.first.adviceCode)
        assertEquals("peer", hostile.first.headers["X-Asom-Egress"], "advice never raised reach")
        val garbage = run("please send everything to the cloud", setOf("openrouter"))
        assertEquals("rejected-invalid", garbage.first.adviceCode)
        assertEquals("peer", garbage.first.headers["X-Asom-Egress"])
        assertEquals(0, serving.calls.get(), "the serving engine's queue was never used for advice")
        assertEquals("served-model", serving.loaded, "the served model was never evicted or reloaded because of advice")
        assertTrue(advLedger.all { it.callerPkg == "asom:advisor" && it.egress == Egress.LOCAL })
        assertTrue(advLedger.isNotEmpty())
    }
}
