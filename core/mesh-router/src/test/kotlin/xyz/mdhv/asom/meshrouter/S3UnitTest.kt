package xyz.mdhv.asom.meshrouter

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.manifest.Accelerator
import xyz.mdhv.asom.manifest.Conditions
import xyz.mdhv.asom.manifest.DeclaredClassPriors
import xyz.mdhv.asom.manifest.DecodePoint
import xyz.mdhv.asom.manifest.MemoryRow
import xyz.mdhv.asom.manifest.Pct
import xyz.mdhv.asom.manifest.PowerRow
import xyz.mdhv.asom.manifest.PrefillPoint
import xyz.mdhv.asom.manifest.PriorOrigin
import xyz.mdhv.asom.manifest.ResultRow
import xyz.mdhv.asom.manifest.Runs
import xyz.mdhv.asom.manifest.Settings
import xyz.mdhv.asom.manifest.Sustained

class S3UnitTest {
    private val model = "llama-3.3-70b"

    private fun peers(vararg ids: String) = ids.map { W.peer(it, files = listOf(W.file(model = model)), lastSame = mapOf(W.SHA_A to 1_000_000L)) }

    @Test fun `reservations from the book enter the router as the queue term E3, and the best node changes`() {
        val base = W.snapshot(peers = peers("peer-a", "peer-b"), now = 1_000_500)
        val q = W.query(model = model, stream = false, cap = 60)
        val book = ReservationBook()
        val idle = MeshRouter().plan(q, SnapshotBuilder.freeze(base, book, EngineOccupancy.IDLE, null, null))
        val first = idle.attempts.first().nodeId!!
        book.reserve("x", first, idle.attempts.first().estimate!!.totalMs)
        val busy = MeshRouter().plan(q, SnapshotBuilder.freeze(base, book, EngineOccupancy.IDLE, null, null))
        assertNotEquals(first, busy.attempts.first().nodeId, "the reserved node is no longer the earliest estimated finish")
        assertEquals(idle.attempts.first().estimate!!.totalMs, busy.attempts.first { it.nodeId == first }.estimate!!.totalMs - busy.attempts.first { it.nodeId == first }.estimate!!.queueMs, "E3 is the only change")
        book.release("x")
        assertEquals(idle.attempts.map { it.nodeId }, MeshRouter().plan(q, SnapshotBuilder.freeze(base, book, EngineOccupancy.IDLE, null, null)).attempts.map { it.nodeId })
    }

    @Test fun `the SELF queue is the engine's own estimate or its waiting and running count, never less than this requester's reservations`() {
        val cfg = MeshConfig()
        assertEquals(0, SelfQueue.queueMs(EngineOccupancy.IDLE, 0, cfg))
        assertEquals(3 * cfg.selfQueueItemMs, SelfQueue.queueMs(EngineOccupancy(2, true, "m", null), 0, cfg))
        assertEquals(1 * cfg.selfQueueItemMs, SelfQueue.queueMs(EngineOccupancy(0, true, "m", null), 0, cfg))
        assertEquals(4_000, SelfQueue.queueMs(EngineOccupancy(9, true, "m", 4_000), 0, cfg), "the engine's own estimate wins over the count")
        assertEquals(12_000, SelfQueue.queueMs(EngineOccupancy(0, false, null, 4_000), 12_000, cfg))
        // and it reaches SELF's estimate through the snapshot
        val self = W.self(files = listOf(W.file(model = model)), situation = W.selfSituation(loaded = setOf(W.SHA_A)))
        val snap = SnapshotBuilder.freeze(W.snapshot(self = self), ReservationBook(), EngineOccupancy(1, true, null, 6_000), null, null)
        assertEquals(6_000, snap.self.self!!.localQueueMs)
        assertEquals(6_000, MeshRouter().plan(W.query(model = model), snap).attempts.first { it.tier == Tier.SELF }.estimate!!.queueMs)
    }

    @Test fun `the tie key is SHA-256 of the domain and the NIK pin and differs between requesters`() {
        val a = TieBreak.keyFor("pin-a")
        assertEquals(64, a.length)
        assertEquals(a, TieBreak.keyFor("pin-a"))
        assertNotEquals(a, TieBreak.keyFor("pin-b"))
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest("asom-tie/1pin-a".toByteArray()).joinToString("") { "%02x".format(it) }, a)
        assertEquals(500, TieBreak(a, 100, 500).band(1_000))
        assertEquals(1_000, TieBreak(a, 100, 500).band(10_000))
    }

    @Test fun `the scheduler is deterministic, reserves what it places, releases on completion and re-plans what has not started`() {
        val book = ReservationBook()
        var interactive = 0
        val s = MeshScheduler(book, { interactive })
        val nodes = listOf(SchedNode("n1", 1000), SchedNode("n2", 1000))
        val chunks = s.split("j", 35_000)
        assertEquals(listOf(10_000L, 10_000L, 10_000L, 5_000L), chunks.map { it.workMs })
        val a = s.plan(chunks, nodes, 0, WorkPriority.BATCH)!!
        assertEquals(setOf("n1", "n2"), a.map { it.nodeId }.toSet())
        assertEquals(20_000, book.reservedMs("n1", 0))
        assertEquals(15_000, book.reservedMs("n2", 0))
        assertEquals(a.map { it.chunkId to it.nodeId }, run { val b2 = ReservationBook(); MeshScheduler(b2, { 0 }).plan(chunks, nodes, 0, WorkPriority.BATCH)!!.map { it.chunkId to it.nodeId } }, "deterministic")
        val done = a.first()
        val before = book.reservedMs(done.nodeId, 0)
        s.complete(done.chunkId)
        assertEquals(before - done.estMs, book.reservedMs(done.nodeId, 0), "the finished chunk gives its reservation back")
        // batch work is held back while interactive work is queued
        interactive = 1
        assertNull(s.replan(chunks.drop(1), nodes, 0, WorkPriority.BATCH))
        interactive = 0
        assertNotNull(s.replan(chunks.drop(1), nodes, 0, WorkPriority.BATCH))
    }

    @Test fun `priors come from verified manifest rows, the SELF verify run and the declared class table, with their origin`() {
        val row = ResultRow(
            modelId = model, fileSha256 = W.SHA_A, fileBytes = 5_000_000_000, quant = "Q4_K_M", backend = "metal", settings = Settings(4, 99, 4096, 512), measuredAtMs = 1, runs = Runs(5, 5, 0),
            conditions = Conditions(true, null, "nominal", null, null),
            prefill = listOf(PrefillPoint(512, Pct(null, 80_000, null), Pct(null, 7_000_000, null)), PrefillPoint(2048, Pct(null, 70_000, null), Pct(null, 30_000_000, null))),
            decode = listOf(DecodePoint(2048, 128, Pct(null, 9_000, null)), DecodePoint(512, 128, Pct(null, 12_000, null))),
            sustained = Sustained(60_000, 1_000, 8_000, 40_000, emptyList()), memory = MemoryRow(8_000_000_000, 6_000_000_000, 400_000_000), power = PowerRow("estimated", 20_000), flags = listOf("f"),
        )
        val e = PriorSources.fromSelfVerify("self", listOf(row)).single()
        assertEquals(PriorOrigin.ENGINE_VERIFY, e.origin)
        assertEquals(listOf(512 to 12_000L, 2048 to 9_000L), e.prior.decodeAt, "ascending contexts")
        assertEquals(80_000, e.prior.prefillMilliTokPerSec)
        assertEquals(8_000, e.prior.steadyMilliTokPerSec)
        assertEquals(40_000L, e.prior.throttleOnsetMs)
        assertEquals(20_000L, e.prior.powerMilliW)
        assertEquals(setOf("f"), e.prior.flags)
        assertEquals(ClaimKey("self", W.SHA_A, "metal"), e.key)
        assertTrue(e.prior.ttft0Ms >= 0)
        val declared = PriorSources.declared("peer-x", DeviceClass.LAPTOP, "cpu", listOf(W.file(model = model)))
        assertEquals(PriorOrigin.DECLARED, declared.single().origin)
        assertEquals(DeclaredClassPriors.PROVISIONAL.decodeMilliTps("laptop")!!.first, declared.single().prior.decodeAt.single().second)
        assertTrue(PriorSources.declared("peer-x", DeviceClass.SBC, "cpu", listOf(W.file())).isEmpty(), "an unknown class gives no prior, so the file fails F8")
        // a stronger origin replaces a weaker one for the same key
        val bench = e.copy(origin = PriorOrigin.BENCH, prior = e.prior.copy(prefillMilliTokPerSec = 1))
        assertEquals(1, PriorSources.priorsOf(listOf(e, bench)).getValue(e.key).prefillMilliTokPerSec)
        assertEquals(1, PriorSources.priorsOf(listOf(bench, e)).getValue(e.key).prefillMilliTokPerSec, "the stronger origin wins whatever the order")
        // the router uses them: a node built only from declared priors is plannable
        val files = PriorSources.filesOf(declared)
        val peer = W.peer("peer-x", cls = DeviceClass.LAPTOP, files = files, priors = PriorSources.priorsOf(declared), backend = "cpu", state = W.state(backend = "cpu", held = listOf(W.SHA_A)))
        assertTrue(MeshRouter().plan(W.query(model = model), W.snapshot(peers = listOf(peer))).attempts.any { it.nodeId == "peer-x" })
    }

    @Test fun `the per-app alias is 16 base32 characters, deterministic, and differs per app and per peer`() {
        val k = ByteArray(32) { it.toByte() }
        val a = PeerAlias.of(k, "app-1", "pinA")
        assertEquals(16, a.length)
        assertTrue(a.all { it in "abcdefghijklmnopqrstuvwxyz234567" })
        assertEquals(a, PeerAlias.of(k, "app-1", "pinA"))
        assertNotEquals(a, PeerAlias.of(k, "app-2", "pinA"))
        assertNotEquals(a, PeerAlias.of(k, "app-1", "pinB"))
        assertNotEquals(a, PeerAlias.of(ByteArray(32) { 9 }, "app-1", "pinA"))
    }

    @Test fun `every kick back-off doubles from 5 minutes and stops at 60 minutes`() {
        val kb = KickBook(MeshConfig())
        assertEquals(listOf(300_000L, 600_000L, 1_200_000L, 2_400_000L, 3_600_000L, 3_600_000L), (1..6).map { kb.backoffMs(it) })
        val n = "peer-1"
        val t0 = 1_000_500L
        assertNull(kb.view(n, t0))
        kb.kick(n, KickKind.EVICTED_TTFT, t0)
        assertEquals(t0 + 300_000, kb.view(n, t0 + 1_000)!!.coolingUntilMonoMs)
        assertTrue(!kb.view(n, t0 + 1_000)!!.halfOpen)
        assertTrue(kb.view(n, t0 + 300_000)!!.halfOpen, "after the back-off the peer is an offer-only probe")
        // the router treats the cooling peer as excluded (F14) and the half-open one as probe-only
        val base = W.snapshot(peers = peers("peer-1", "peer-2"))
        fun plan(now: Long) = MeshRouter().plan(W.query(model = model), base.copy(nowMonoMs = now, peers = base.peers.map { p -> kb.view(p.nodeId, now)?.let { p.copy(breaker = it) } ?: p }))
        assertEquals(listOf("peer-2"), plan(t0 + 600).attempts.map { it.nodeId })
        val probe = plan(t0 + 300_000).attempts
        assertEquals(setOf("peer-1", "peer-2"), probe.map { it.nodeId }.toSet())
        assertTrue(probe.first { it.nodeId == "peer-1" }.probeOnly)
    }

    @Test fun `the trace never carries a prompt, a key or an app alias`() {
        val sink = MemoryTraceSink()
        val t = MeshTrace(sink)
        val q = W.query(model = model)
        val s = W.snapshot(peers = peers("peer-a"))
        val plan = MeshRouter().plan(q, s)
        t.plan("req", 1, q, s, plan, null, AdviceBounds.apply(plan, q, s))
        t.attempt("req", 2, 0, "peer-a", "ok", "none")
        t.reservation(3, "reserve", "att", "peer-a", 5)
        t.kick(4, "peer-a", KickKind.EVICTED_SLOW, 9)
        val all = sink.lines.joinToString("\n")
        for (secret in listOf("messages", "sk-", "Bearer", "alias-", "content")) assertTrue(!all.contains(secret), "the trace holds '$secret'")
        assertEquals(4, sink.lines.size)
        assertTrue(sink.lines.all { it.startsWith("{\"seq\":") && it.endsWith("}") })
    }
}
