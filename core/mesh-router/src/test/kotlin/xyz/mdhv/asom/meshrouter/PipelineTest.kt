package xyz.mdhv.asom.meshrouter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.Failover as FailoverHeader
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.node.Clock

/** The pipeline over fake executors: the ledger choreography of design 8.4, FC-1, failover, interruption, D42(b), kicks, spread. */
class PipelineTest {
    private val model = "llama-3.3-70b"
    private val json = Json { encodeDefaults = true }

    private fun peers(vararg ids: String, decode: Long = 12_000, prefill: Long = 60_000, ttft0: Long = 300) = ids.map { id ->
        W.peer(id, files = listOf(W.file(model = model)), prior = W.prior(prefill = prefill, decode = decode, steady = decode, ttft0 = ttft0), lastSame = mapOf(W.SHA_A to 1_000_000L))
    }

    private fun req(stream: Boolean = false, fallback: List<String> = emptyList(), policy: xyz.mdhv.asom.contract.Policy? = null) =
        MeshRequest("app.a", model, "chat", stream, "{\"model\":\"$model\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"user\":\"u1\"}".toByteArray(), 100, maxTokens = 60, fallback = fallback, policyHeader = policy)

    private class Rig(
        val clock: Clock,
        val ledger: OrderedLedger,
        val peerEx: FakePeers,
        val local: FakeLocal,
        val cloud: FakeCloud,
        val pipe: MeshPipeline,
    )

    private fun rig(
        peerList: List<NodeView>,
        meshOn: Boolean = true,
        keys: Set<String> = emptySet(),
        selfEngine: Boolean = false,
        cfg: MeshConfig = MeshConfig(),
        pin: String? = "pin-self",
        clock: Clock = WorldClock(),
        ledger: OrderedLedger = OrderedLedger(),
        trace: MeshTrace? = null,
        advisor: Advisor? = null,
        cloudRun: (suspend (String, AttemptCtx) -> ExecResult)? = null,
        localRun: (suspend (AttemptCtx) -> ExecResult)? = null,
        behaviour: suspend (String, AttemptCtx) -> FakePeers.Behaviour = { _, _ -> FakePeers.Behaviour.Serve() },
        watchTickMs: Long = 100,
    ): Rig {
        val self = W.self(files = listOf(W.file(model = model)), situation = W.selfSituation(engine = selfEngine, loaded = setOf(W.SHA_A)))
        val src = SnapshotSource { W.snapshot(self = self, peers = peerList, now = clock.nowMs(), meshOn = meshOn, cloud = W.cloud(keys = keys), config = cfg) }
        val p = FakePeers(ledger, behaviour = behaviour)
        val l = if (localRun != null) FakeLocal(ledger, localRun) else FakeLocal(ledger)
        val c = if (cloudRun != null) FakeCloud(ledger, cloudRun) else FakeCloud(ledger)
        val pipe = MeshPipeline(src, l, p, c, ledger, { W.app }, clock, cfg, trace = trace, advisor = advisor, advisorModel = "adv", ownNikPin = pin, ids = seqIds(), watchTickMs = watchTickMs)
        return Rig(clock, ledger, p, l, c, pipe)
    }

    private fun seqIds(): IdSource { val n = AtomicLongBox(); return IdSource { "id" + n.next() } }

    private class AtomicLongBox { private val a = java.util.concurrent.atomic.AtomicLong(); fun next() = a.incrementAndGet() }

    /** L-L5, L-L5b, L-L17 and L-L18 over one request's rows and the headers the client saw. */
    private fun assertLedgerLaws(r: Rig, res: MeshResult, headers: Map<String, String>) {
        val rows = r.ledger.rows.filter { it.requestId == res.record.requestId }
        val terminals = rows.filter { it.terminal == true }
        assertEquals(1, terminals.size, "exactly one terminal row per request (L-L5b): ${rows.map { it.phase to it.terminal }}")
        val t = terminals.single()
        assertEquals(headers["X-Asom-Egress"], t.egress.wire, "L-L5: the echo header equals the terminal row's egress")
        assertEquals(t.reach, t.egress)
        assertEquals(res.record, t)
        // L-L17: every content transmission is preceded by a durable intent row of the same request and attempt
        val ev = r.ledger.events
        ev.forEachIndexed { i, e ->
            if (e.startsWith("content:")) {
                val id = e.removePrefix("content:")
                assertTrue(ev.take(i).any { it.startsWith("row:INTENT:$id:") }, "content of $id was sent before its intent row was durable: $ev")
            }
        }
        // L-L18: attemptIndex is 0-based and constant across an attempt's rows
        rows.filter { it.attemptId != null }.groupBy { it.attemptId }.forEach { (_, rs) -> assertEquals(1, rs.mapNotNull { it.attemptIndex }.toSet().size) }
        assertTrue(rows.mapNotNull { it.attemptIndex }.all { it >= 0 })
        if (t.servedClass == Egress.PEER) {
            val serving = rows.single { it.attemptId == t.attemptId && it.phase == Phase.OUTCOME && it.meshKind != null && it.egress == Egress.PEER }
            assertEquals("peer:" + serving.peerNode, t.servedProvider, "L-L18")
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------ mesh off

    @Test fun `with the mesh off the records are exactly the executors' v1 records, byte for byte`() = runBlocking {
        val ledger = OrderedLedger()
        val attemptRow = RouteRecord(ts = 7, callerPkg = "app.a", requestedModel = model, servedProvider = "openrouter", servedModel = model, egress = Egress.CLOUD, bytesOut = 80, latencyMs = 3, status = 503)
        val served = { c: String, ctx: AttemptCtx -> servedRecord(Egress.CLOUD, c, ctx.planned.cloud!!.modelId, ctx.request) }
        var first = true
        val r = rig(emptyList(), meshOn = false, keys = setOf("openrouter", "groq"), ledger = ledger, cloudRun = { p, ctx ->
            if (first) { first = false; ExecResult.Failed("UPSTREAM_503", 503, contentLeft = true, row = attemptRow) } else ExecResult.Served(served(p, ctx), body = "{}")
        })
        val res = r.pipe.handle(req())
        assertEquals(2, ledger.rows.size, "the v1 attempt row and the v1 terminal row, nothing else")
        assertEquals(attemptRow, ledger.rows[0])
        val v1 = servedRecord(Egress.CLOUD, "groq", model, req())
        assertEquals(json.encodeToString(RouteRecord.serializer(), v1), json.encodeToString(RouteRecord.serializer(), res.record), "byte-identical to the S2 record")
        assertEquals(json.encodeToString(RouteRecord.serializer(), ledger.rows[1]), json.encodeToString(RouteRecord.serializer(), res.record))
        assertTrue(ledger.rows.all { it.requestId == null && it.attemptId == null && it.phase == null && it.reach == null && it.terminal == null && it.adviceCode == null && it.failover == null })
        assertEquals(res.record.toEchoHeaders(), res.headers)
        assertEquals("cloud", res.headers["X-Asom-Egress"])
        assertEquals(200, res.status)
    }

    // ------------------------------------------------------------------------------------------------------------------------ peer serve

    @Test fun `a peer serve writes one terminal row, peer reach, peer Served-By, and the headers equal the row`() = runBlocking {
        val r = rig(peers("peer-a"))
        val res = r.pipe.handle(req())
        assertEquals(200, res.status)
        assertEquals("peer", res.headers["X-Asom-Egress"])
        assertEquals("peer:alias-peer-a/$model", res.headers["X-Asom-Served-By"])
        assertEquals(Egress.PEER, res.record.servedClass)
        assertEquals(Egress.PEER, res.record.reach)
        assertEquals(0, res.record.attemptIndex)
        assertNull(res.headers["X-Asom-Failover"])
        assertLedgerLaws(r, res, res.headers)
        assertEquals(0, r.pipe.book.reservedMs("peer-a", r.clock.nowMs()), "the reservation is released to 0 at INFER_END")
        assertEquals("none", res.adviceCode)
    }

    @Test fun `this device serving keeps egress local and no intent row exists`() = runBlocking {
        val r = rig(peers("peer-a", decode = 1_000), selfEngine = true)
        val res = r.pipe.handle(req())
        assertEquals("local", res.headers["X-Asom-Egress"])
        assertEquals(Egress.LOCAL, res.record.servedClass)
        assertTrue(r.ledger.rows.none { it.phase == Phase.INTENT })
        assertLedgerLaws(r, res, res.headers)
    }

    @Test fun `peer-body fields outside the allow-list are named on the terminal row and never forwarded`() {
        val body = kotlinx.serialization.json.Json.parseToJsonElement("{\"model\":\"auto\",\"messages\":[],\"user\":\"u\",\"metadata\":{},\"store\":true,\"tools\":[],\"zzz\":1,\"max_tokens\":5}") as kotlinx.serialization.json.JsonObject
        val n = PeerBody.normalise(body, "m1")
        assertEquals(listOf("metadata", "store", "tools", "user", "zzz"), n.dropped)
        assertEquals(setOf("model", "messages", "max_tokens"), n.body.keys)
        assertEquals("m1", (n.body["model"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertTrue(PeerBody.needsUnsupported(body))
    }

    // ------------------------------------------------------------------------------------------------------------------------ failover

    @Test fun `a peer that was never reached fails over to the next with X-Asom-Failover peer-unavailable`() = runBlocking {
        val r = rig(peers("peer-a", "peer-b"), behaviour = { node, _ -> if (node == "peer-a") FakePeers.Behaviour.FailBeforeContent() else FakePeers.Behaviour.Serve() })
        val res = r.pipe.handle(req())
        assertEquals(200, res.status)
        assertEquals(listOf("peer-a", "peer-b"), r.peerEx.calls.toList())
        assertEquals("peer-unavailable", res.headers["X-Asom-Failover"])
        assertEquals(FailoverHeader.PEER_UNAVAILABLE, res.record.failover)
        assertEquals(1, res.record.attemptIndex)
        assertLedgerLaws(r, res, res.headers)
    }

    @Test fun `a peer lost after the body left fails over with peer-lost, and its reservation becomes decaying residue`() = runBlocking {
        val clock = WorldClock()
        val r = rig(peers("peer-a", "peer-b"), clock = clock, behaviour = { node, _ -> if (node == "peer-a") FakePeers.Behaviour.FailAfterContent("PEER_LOST", lost = true) else FakePeers.Behaviour.Serve() })
        val res = r.pipe.handle(req())
        assertEquals("peer-lost", res.headers["X-Asom-Failover"])
        val now = clock.nowMs()
        val r0 = r.pipe.book.reservedMs("peer-a", now)
        assertTrue(r0 > 0, "a lost outcome leaves residue")
        clock.advance(15_000)
        assertTrue(r.pipe.book.reservedMs("peer-a", clock.nowMs()) in 1 until r0, "and it decays")
        clock.advance(20_000)
        assertEquals(0, r.pipe.book.reservedMs("peer-a", clock.nowMs()))
        assertLedgerLaws(r, res, res.headers)
    }

    @Test fun `after both peers fail the cloud serves, reach is cloud, and its intent row came first`() = runBlocking {
        val r = rig(peers("peer-a", "peer-b"), keys = setOf("openrouter"), behaviour = { _, _ -> FakePeers.Behaviour.FailBeforeContent() })
        val res = r.pipe.handle(req())
        assertEquals(200, res.status)
        assertEquals("cloud", res.headers["X-Asom-Egress"])
        assertEquals(Egress.CLOUD, res.record.servedClass)
        assertEquals(listOf("openrouter"), r.cloud.calls.toList())
        assertEquals("peer-unavailable", res.headers["X-Asom-Failover"])
        assertTrue(r.ledger.rows.any { it.phase == Phase.INTENT && it.egress == Egress.CLOUD && it.status == 0 && it.adviceCode == "none" }, "the advice code is on the cloud attempt's own rows too")
        assertLedgerLaws(r, res, res.headers)
    }

    @Test fun `reach is the furthest class that received content even when a later local attempt serves`() = runBlocking {
        val r = rig(peers("peer-a", decode = 100_000), selfEngine = true, behaviour = { _, _ -> FakePeers.Behaviour.FailAfterContent("PEER_ERROR", lost = false) })
        val res = r.pipe.handle(req())
        assertEquals(200, res.status)
        assertEquals(Egress.PEER, res.record.egress, "the content reached a peer, so the header says peer")
        assertEquals(Egress.LOCAL, res.record.servedClass)
        assertEquals("peer", res.headers["X-Asom-Egress"])
        assertLedgerLaws(r, res, res.headers)
    }

    @Test fun `at most three peer attempts and six attempts in all`() = runBlocking {
        val r = rig(peers("p1", "p2", "p3", "p4", "p5"), behaviour = { _, _ -> FakePeers.Behaviour.FailBeforeContent() })
        val res = r.pipe.handle(req())
        assertEquals(3, r.peerEx.calls.size)
        assertNull(res.errorCode)
        assertEquals(502, res.status)
    }

    // ------------------------------------------------------------------------------------------------------------------------ commit and interruption

    @Test fun `a stream that fails after its headers committed ends with the in-band event and no other node answers`() = runBlocking {
        val client = RecordingClient()
        val r = rig(peers("peer-a", "peer-b"), keys = setOf("openrouter"), behaviour = { node, _ -> if (node == "peer-a") FakePeers.Behaviour.FailAfterContent("PEER_LOST", lost = true, chunksFirst = listOf("data: {\"x\":1}\n\n")) else FakePeers.Behaviour.Serve() })
        val res = r.pipe.handle(req(stream = true), client)
        assertEquals(1, client.commits.get())
        assertEquals(1, client.interrupts.get(), "MESH_STREAM_INTERRUPTED, no [DONE]")
        assertEquals(listOf("data: {\"x\":1}\n\n"), client.chunks.toList())
        assertEquals(listOf("peer-a"), r.peerEx.calls.toList(), "no second node after the commit")
        assertTrue(r.cloud.calls.isEmpty())
        assertTrue(res.committed && res.interrupted)
        assertEquals("peer", client.headers.get()!!["X-Asom-Egress"])
        assertEquals("MESH_STREAM_INTERRUPTED", res.errorMessage)
        assertEquals(FailoverHeader.PEER_LOST, res.record.failover)
        assertLedgerLaws(r, res, client.headers.get()!!)
    }

    @Test fun `a stream that completes commits its headers before the first byte, from the same record family`() = runBlocking {
        val client = RecordingClient()
        val r = rig(peers("peer-a"), behaviour = { _, _ -> FakePeers.Behaviour.Serve(chunks = listOf("data: a\n\n", "data: b\n\n")) })
        val res = r.pipe.handle(req(stream = true), client)
        assertEquals(1, client.commits.get())
        assertEquals(listOf("data: a\n\n", "data: b\n\n"), client.chunks.toList())
        assertEquals(0, client.interrupts.get())
        assertEquals(client.headers.get()!!["X-Asom-Egress"], res.headers["X-Asom-Egress"])
        assertEquals(client.headers.get()!!["X-Asom-Served-By"], res.headers["X-Asom-Served-By"])
        assertNull(res.body)
        assertLedgerLaws(r, res, client.headers.get()!!)
    }

    // ------------------------------------------------------------------------------------------------------------------------ cancellation (the caller hangs up)

    @Test fun `a committed cloud stream cancelled by the caller still writes the attempt outcome row and exactly one terminal row`() = runBlocking {
        val client = RecordingClient()
        val r = rig(emptyList(), keys = setOf("openrouter"), cloudRun = { p, ctx ->
            ctx.out.chunk("data: {\"x\":1}\n\n".toByteArray())
            ctx.partialRow = servedRecord(Egress.CLOUD, p, ctx.planned.cloud!!.modelId, ctx.request, status = 499, tokens = 7)
            awaitCancellation()
        })
        val job = launch(Dispatchers.Default) { r.pipe.handle(req(stream = true), client) }
        withTimeout(5_000) { while (client.chunks.isEmpty()) delay(5) }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        val terminals = r.ledger.rows.filter { it.terminal == true }
        assertEquals(1, terminals.size, "exactly one terminal row: ${r.ledger.events}")
        val t = terminals.single()
        assertEquals(499, t.status)
        assertEquals("client-closed", t.meshCode)
        assertEquals(Egress.CLOUD, t.egress)
        assertEquals(Egress.CLOUD, t.reach)
        assertEquals(7L, t.tokensOut, "what the executor had seen is on the row")
        val outcome = r.ledger.rows.single { it.phase == Phase.OUTCOME && it.terminal != true }
        assertEquals(499, outcome.status)
        assertEquals(r.ledger.rows.single { it.phase == Phase.INTENT }.attemptId, outcome.attemptId)
        assertEquals(0, r.pipe.book.liveAttempts(), "the reservation is released")
    }

    @Test fun `a committed peer stream cancelled by the caller writes exactly one terminal row with peer reach`() = runBlocking {
        val client = RecordingClient()
        val r2 = rig(peers("peer-a"), behaviour = { _, ctx -> ctx.out.chunk("data: a\n\n".toByteArray()); FakePeers.Behaviour.HangUntilCancelled() })
        val job = launch(Dispatchers.Default) { r2.pipe.handle(req(stream = true), client) }
        withTimeout(5_000) { while (client.chunks.isEmpty()) delay(5) }
        job.cancel()
        job.join()
        val terminals = r2.ledger.rows.filter { it.terminal == true }
        assertEquals(1, terminals.size, "exactly one terminal row: ${r2.ledger.events}")
        assertEquals(499, terminals.single().status)
        assertEquals(Egress.PEER, terminals.single().reach)
        assertEquals("client-closed", terminals.single().meshCode)
    }

    // ------------------------------------------------------------------------------------------------------------------------ FC-1

    @Test fun `FC-1 an intent that cannot be made durable sends nothing and tries no cloud candidate`() = runBlocking {
        val ledger = OrderedLedger()
        val r = rig(peers("peer-a"), keys = setOf("openrouter"), ledger = ledger, behaviour = { _, _ -> FakePeers.Behaviour.LedgerDown })
        val res = r.pipe.handle(req())
        assertEquals(AsomErrorCode.LEDGER_UNAVAILABLE, res.errorCode)
        assertEquals(503, res.status)
        assertTrue(r.cloud.calls.isEmpty(), "no cloud candidate after a failed intent")
        assertTrue(ledger.events.none { it.startsWith("content:") })
    }

    @Test fun `FC-1 on a cloud intent the executor is never called`() = runBlocking {
        val ledger = OrderedLedger().also { it.failFrom = 0 }
        val r = rig(emptyList(), keys = setOf("openrouter"), ledger = ledger)
        val res = r.pipe.handle(req())
        assertEquals(AsomErrorCode.LEDGER_UNAVAILABLE, res.errorCode)
        assertTrue(r.cloud.calls.isEmpty())
        assertTrue(res.terminalRowLost, "even the terminal row could not be written")
    }

    @Test fun `FC-1 with a local candidate left it still serves and the request does not fail`() = runBlocking {
        val r = rig(peers("peer-a"), selfEngine = true, behaviour = { _, _ -> FakePeers.Behaviour.LedgerDown })
        val res = r.pipe.handle(req())
        assertEquals(200, res.status)
        assertEquals(Egress.LOCAL, res.record.servedClass)
        assertEquals(1, r.local.calls.get())
    }

    @Test fun `a terminal row that cannot be written after the content moved is reported, the response still goes out`() = runBlocking {
        val ledger = OrderedLedger()
        val r = rig(emptyList(), keys = setOf("openrouter"), ledger = ledger)
        ledger.failFrom = 1 // the cloud intent lands, the terminal row does not
        val res = r.pipe.handle(req())
        assertEquals(200, res.status)
        assertTrue(res.terminalRowLost)
    }

    // ------------------------------------------------------------------------------------------------------------------------ D42(b)

    @Test fun `D42(b) peers all failed and no cloud in the plan gives 502 with no error code`() = runBlocking {
        val r = rig(peers("peer-a", "peer-b"), behaviour = { _, _ -> FakePeers.Behaviour.FailBeforeContent("PEER_BUSY") })
        val res = r.pipe.handle(req())
        assertEquals(502, res.status)
        assertNull(res.errorCode)
        assertEquals("all-attempts-failed", res.record.meshCode)
        assertEquals(1, r.ledger.rows.count { it.terminal == true })
    }

    @Test fun `D42(b) every cloud attempt failed gives ALL_PROVIDERS_COOLING`() = runBlocking {
        val r = rig(emptyList(), keys = setOf("openrouter", "groq"), cloudRun = { _, _ -> ExecResult.Failed("UPSTREAM_503", 503, contentLeft = true) })
        val res = r.pipe.handle(req())
        assertEquals(AsomErrorCode.ALL_PROVIDERS_COOLING, res.errorCode)
        assertEquals(503, res.status)
        assertEquals(2, r.cloud.calls.size)
    }

    @Test fun `a plan error is the v1 error and writes a terminal row with nothing sent`() = runBlocking {
        val r = rig(emptyList(), keys = emptySet())
        val res = r.pipe.handle(req())
        assertNotNull(res.errorCode)
        assertEquals(Egress.LOCAL, res.record.egress)
        assertEquals(1, r.ledger.rows.size)
    }

    // ------------------------------------------------------------------------------------------------------------------------ kicks

    @Test fun `k1 a lender that sends no first byte is cancelled, the request is placed again once, and the lender is kicked`() = runBlocking {
        val cfg = MeshConfig(kickTtftFloorMs = 150)
        val n = java.util.concurrent.atomic.AtomicInteger()
        val r = rig(peers("peer-a", "peer-b", prefill = 2_000_000, ttft0 = 10), cfg = cfg, watchTickMs = 10, behaviour = { _, _ -> if (n.getAndIncrement() == 0) FakePeers.Behaviour.HangUntilCancelled() else FakePeers.Behaviour.Serve() })
        val res = r.pipe.handle(req())
        val first = r.peerEx.calls.first()
        assertEquals(2, r.peerEx.calls.size, "placed again once: ${r.peerEx.calls}")
        assertEquals(200, res.status)
        assertEquals(1, r.pipe.kicks.strikes(first), "the lender that stalled is kicked")
        assertEquals(KickKind.EVICTED_TTFT, r.pipe.kicks.kindOf(first))
        assertTrue(res.record.routeDetail!!.startsWith("EVICTED_TTFT:"), "the terminal row says which lender was evicted and why: ${res.record.routeDetail}")
        val view = r.pipe.kicks.view(first, r.clock.nowMs())!!
        assertTrue(view.coolingUntilMonoMs!! > r.clock.nowMs() + 290_000)
        assertLedgerLaws(r, res, res.headers)
    }

    @Test fun `k1 on a lender whose session then proves dead is a transport failure, not a 5 minute kick`() = runBlocking {
        // Hosted run 50456970804: B moved to another address, A's session to it looked established, the offer got no first byte, k1 fired, and the attempt ended only when the session was
        // lost (PEER_PEER_UNREACHABLE). A 300 s kick then kept B, reachable again 58 s later, out of every plan until the load had ended.
        val cfg = MeshConfig(kickTtftFloorMs = 150)
        val n = java.util.concurrent.atomic.AtomicInteger()
        val r = rig(peers("peer-a", "peer-b", prefill = 2_000_000, ttft0 = 10), cfg = cfg, watchTickMs = 10, behaviour = { _, _ -> if (n.getAndIncrement() == 0) FakePeers.Behaviour.HangUntilCancelled(lostStatus = "PEER_PEER_UNREACHABLE") else FakePeers.Behaviour.Serve() })
        val res = r.pipe.handle(req())
        val first = r.peerEx.calls.first()
        assertEquals(200, res.status, "the request is placed again and served")
        assertEquals(0, r.pipe.kicks.strikes(first), "a lender whose session died is not kicked: the breaker owns transport failures")
        assertEquals(null, r.pipe.kicks.view(first, r.clock.nowMs()))
    }

    // ------------------------------------------------------------------------------------------------------------------------ spread

    @Test fun `a burst over three equal nodes spreads, no node takes more than 60 percent, and every reservation is released`() = runBlocking {
        val r = rig(peers("peer-a", "peer-b", "peer-c"), behaviour = { _, _ -> FakePeers.Behaviour.Serve(delayMs = 15) })
        val n = 30
        val results = (1..n).map { async(kotlinx.coroutines.Dispatchers.Default) { r.pipe.handle(req()) } }.awaitAll()
        assertTrue(results.all { it.status == 200 })
        val counts = r.peerEx.perNode.mapValues { it.value.get() }
        println("burst spread: ${counts.toSortedMap()} of $n, max share ${counts.values.max() * 100 / n}%")
        assertEquals(n, counts.values.sum())
        assertTrue(counts.values.max() * 100 <= 60 * n, "no node above 60%: $counts")
        assertEquals(3, counts.size)
        assertEquals(0, r.pipe.book.liveAttempts())
    }

    @Test fun `two requesters with equal snapshots choose different lenders inside the tie band`() = runBlocking {
        val ps = peers("peer-a", "peer-b", "peer-c", "peer-d")
        val pins = (0 until 8).map { "requester-$it" }
        val tops = pins.associateWith { pin ->
            val r = rig(ps, pin = pin)
            r.pipe.handle(req())
            r.peerEx.calls.first()
        }
        println("tie-break tops by requester: ${tops.toSortedMap()}")
        assertTrue(tops.values.toSet().size >= 2, "different requesters spread over different lenders: $tops")
    }

    // ------------------------------------------------------------------------------------------------------------------------ advice

    @Test fun `advice within bounds is followed, recorded on the terminal row, and never raises reach`() = runBlocking {
        val adviceFirst = FixedAdvisor(AdvisorReply.Text("PREFER B"))
        val r = rig(peers("peer-a", "peer-b"), advisor = adviceFirst, keys = setOf("openrouter"))
        r.pipe.handle(req())
        r.pipe.awaitAdvisor()
        val r2 = r.pipe.handle(req())
        assertTrue(r2.adviceCode in setOf("followed", "clamped", "partly-followed"), r2.adviceCode)
        assertEquals(r2.adviceCode, r2.record.adviceCode)
        assertNotNull(r2.record.adviceDetail)
        assertTrue(r2.record.adviceDetail!!.startsWith("m=adv;want=B;applied="), r2.record.adviceDetail)
        assertEquals("peer", r2.headers["X-Asom-Egress"], "advice stayed within peer reach")
    }

    @Test fun `hostile advice that promotes cloud ahead of peers is clamped and the request still goes to a peer`() = runBlocking {
        val r = rig(peers("peer-a", "peer-b"), advisor = FixedAdvisor(AdvisorReply.Text("PREFER C,B,A")), keys = setOf("openrouter"))
        r.pipe.handle(req())
        r.pipe.awaitAdvisor()
        val res = r.pipe.handle(req())
        assertTrue(r.cloud.calls.isEmpty(), "the cloud was never asked")
        assertEquals("peer", res.headers["X-Asom-Egress"])
        assertTrue(res.adviceCode == "clamped" || res.adviceCode == "partly-followed", res.adviceCode)
    }

    @Test fun `an advisor that has no engine is off, with code unavailable, and the trace logs it once per minute`() = runBlocking {
        val sink = MemoryTraceSink()
        val clock = WorldClock()
        val adv = LocalModelAdvisor(AdvisorEngine.NONE, "m", { }, { clock.nowMs() })
        val r = rig(peers("peer-a", "peer-b"), advisor = adv, clock = clock, trace = MeshTrace(sink), keys = setOf("openrouter"))
        repeat(3) { r.pipe.handle(req()); r.pipe.awaitAdvisor(); clock.advance(31_000) }
        val res = r.pipe.handle(req())
        assertEquals("unavailable", res.adviceCode)
        val unavailableLines = sink.lines.count { it.contains("\"kind\":\"advice-unavailable\"") }
        assertTrue(unavailableLines in 1..3, "logged $unavailableLines times, not once per request: ${sink.lines.size} lines")
        assertTrue(unavailableLines < sink.lines.count { it.contains("\"kind\":\"plan\"") })
    }

    // ------------------------------------------------------------------------------------------------------------------------ trace

    @Test fun `every placement is traced and replays to the same plan, the same advice, and an intact chain`() {
        val sink = MemoryTraceSink()
        val trace = MeshTrace(sink)
        val inputs = HashMap<String, Pair<MeshQuery, MeshSnapshot>>()
        val advice = AdviceState(1_000_400, "adv", "PREFER B")
        for (i in 0 until 6) {
            val q = W.query(model = model, stream = i % 2 == 0)
            val s = W.snapshot(peers = peers("peer-a", "peer-b", "peer-c")).copy(requesterTieKey = TieBreak.keyFor("pin-$i"), advice = advice)
            val plan = MeshRouter().plan(q, s)
            val adv = AdviceBounds.apply(plan, q, s)
            trace.plan("req$i", 1_000_500L + i, q, s, plan, null, adv)
            inputs["req$i"] = q to s
        }
        val report = Replay.verify(sink.lines) { inputs[it] }
        assertTrue(report.ok, report.mismatches.toString())
        assertEquals(6, report.checked)
        // a changed snapshot is caught, a reordered or edited line breaks the chain
        val tampered = HashMap(inputs)
        tampered["req2"] = inputs["req2"]!!.let { (q, s) -> q to s.copy(nowMonoMs = s.nowMonoMs + 1) }
        assertTrue(Replay.verify(sink.lines) { tampered[it] }.mismatches.any { it.contains("snapshot digest differs") })
        val swapped = sink.lines.toMutableList().also { val t = it[1]; it[1] = it[2]; it[2] = t }
        assertTrue(Replay.verify(swapped) { inputs[it] }.mismatches.any { it.contains("chain broken") })
        val edited = sink.lines.toMutableList().also { it[3] = it[3].replace("\"kind\":\"plan\"", "\"kind\":\"plan\" ") }
        assertTrue(Replay.verify(edited) { inputs[it] }.mismatches.isNotEmpty())
        println("replay equality: ${report.checked} placements replayed, ${report.mismatches.size} mismatches")
    }

    @Test fun `the trace file lives in the state directory with mode 0600 and takes no path argument`() {
        val dir = java.nio.file.Files.createTempDirectory("asom-trace")
        FileTraceSink(dir).use { s ->
            MeshTrace(s).kick(5, "n", KickKind.EVICTED_SLOW, 9)
        }
        val f = dir.resolve(FileTraceSink.FILE_NAME)
        assertTrue(java.nio.file.Files.isRegularFile(f))
        if (java.nio.file.Files.getFileStore(dir).supportsFileAttributeView("posix")) {
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(f)))
        }
        assertTrue(java.nio.file.Files.readAllLines(f).single().contains("\"kind\":\"kick\""))
        // opening again repairs a loosened mode
        if (java.nio.file.Files.getFileStore(dir).supportsFileAttributeView("posix")) {
            java.nio.file.Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-rw-"))
            FileTraceSink(dir).close()
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(java.nio.file.Files.getPosixFilePermissions(f)))
        }
        // the sink class has exactly one public constructor, and it takes a directory
        assertEquals(listOf(java.nio.file.Path::class.java), FileTraceSink::class.java.constructors.single().parameterTypes.toList())
    }
}
