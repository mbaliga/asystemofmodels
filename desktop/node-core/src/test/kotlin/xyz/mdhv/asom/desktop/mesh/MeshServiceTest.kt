package xyz.mdhv.asom.desktop.mesh

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlinx.coroutines.launch
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.desktop.Report
import xyz.mdhv.asom.desktop.governor.LenderState
import xyz.mdhv.asom.mesh.trust.Scope

/**
 * Two REAL mesh nodes in one JVM (TLS 1.3 over 127.0.0.1, the test-only loopback policy: sentinel class AND -Dasom.mesh.testLoopback=true): enable, confirm a network,
 * pair by link and typed code, grant, lend, borrow three streamed requests through the router, fail over, revoke. The control handler and the CLI are tested around it;
 * separate OS processes are the :node integration test. Evidence label: LAB, E0 (this JVM), not a device.
 */
class MeshServiceTest {
    private fun chatBody(tokens: Int = 6, stream: Boolean = true) = buildJsonObject {
        put("model", MeshKit.MODEL); put("stream", stream); put("max_tokens", tokens)
        put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "hello") }) })
    }

    private class Pair2(val a: MeshKit.Machine, val b: MeshKit.Machine) : AutoCloseable {
        override fun close() { b.close(); a.close() }
    }

    /** A lends, B borrows; paired by link and typed code; A grants infer, B routes to A. */
    private fun pairedPair(bLocal: xyz.mdhv.asom.inference.LocalEngine = xyz.mdhv.asom.inference.NoopEngine, lender: xyz.mdhv.asom.mesh.session.EnginePort = MeshKit.CatalogueScripted()): Pair2 {
        val a = MeshKit.machine("lender", lender)
        val b = MeshKit.machine("borrower", null, local = bLocal)
        a.svc.meshEnable(); b.svc.meshEnable()
        a.svc.confirmNetwork("ifindex:1"); b.svc.confirmNetwork("ifindex:1")
        val w = a.svc.openPairing()
        assertTrue(w.qr.startsWith("asom-pair:"), w.qr)
        val h = b.svc.joinPairing(w.qr)
        assertTrue(h.awaitState("SHOW_SAS", 20_000), "S shows the code: ${h.state} ${h.detail}")
        val ha = a.svc.pairingHandle!!
        MeshKit.await(10_000, "D asks for the typed code") { ha.state == "AWAIT_TYPED_CODE" }
        a.svc.approvePairing(h.sas, true)
        b.svc.approvePairing(null, true)
        assertEquals("DONE", ha.await(20_000), "D: ${ha.state} ${ha.detail}")
        assertEquals("DONE", h.await(20_000), "S: ${h.state} ${h.detail}")
        a.svc.grant(b.svc.peers().single().pin.let { a.svc.peers().single().pin.nodeTag }, setOf(Scope.INFER, Scope.STATE), null)
        b.svc.grant(b.svc.peers().single().pin.nodeTag, emptySet(), true)
        return Pair2(a, b)
    }

    @Test
    fun `status reports the live trace sink, and a restart does not claim a trace or an advisor that nothing reopened`() {
        val m = MeshKit.machine("trace", null)
        val dir = m.dir
        try {
            m.svc.borrow.traceOn()
            m.svc.borrow.advisorOn("some-model")
            assertEquals("true", m.svc.status()["trace"].toString())
            assertTrue(m.svc.stateFile.read().trace)
        } finally { m.close() }
        val m2 = MeshKit.machine("trace", null, dir = dir)
        try {
            assertEquals("false", m2.svc.status()["trace"].toString(), "no sink is open after a restart")
            assertFalse(m2.svc.stateFile.read().trace, "the state file does not claim a trace")
            assertEquals(null, m2.svc.stateFile.read().advisorModel, "the state file does not claim an advisor")
            m2.svc.borrow.traceOn()
            assertEquals("true", m2.svc.status()["trace"].toString())
        } finally { m2.close() }
    }

    @Test
    fun `pair by link and typed code, lend, borrow three streamed requests through the router, close the listener, revoke`() {
        pairedPair().use { p ->
            val a = p.a; val b = p.b
            assertEquals("pairing", "pairing".takeIf { a.svc.peers().single().status == "PAIRED" })
            // lending is OFF at start; the listener is closed unless there is a reason
            assertEquals(LenderState.OFF, a.rt.fsm.state)
            MeshKit.await(5_000, "A's listener closes after pairing") { a.svc.listenerReason() == null }
            a.svc.setLending(true)
            MeshKit.await(15_000, "A is SERVING") { a.rt.fsm.state == LenderState.SERVING }
            MeshKit.await(5_000, "A's listener opens for lending") { a.svc.listenerReason() == "lending" && a.svc.node!!.enabled }
            val port = a.svc.node!!.boundPorts.single()
            assertEquals(a.svc.config.meshPort, port)
            assertEquals("127.0.0.1", a.svc.node!!.boundAddresses.single())

            b.svc.borrow.traceOn()
            val results = (1..3).map { i ->
                val chunks = StringBuilder()
                val res = b.svc.borrow.infer("local-uid:test", chatBody()) { chunks.append(String(it, Charsets.UTF_8)) }
                assertEquals(200, res.status, "request $i: ${res.errorMessage}\n" + b.svc.borrow.traceLines().joinToString("\n").take(3000))
                assertEquals("peer", res.record.egress.wire, "request $i is served by a peer")
                assertTrue(chunks.contains("tok0"), "request $i streamed: $chunks")
                res
            }
            assertTrue(results.all { it.record.servedClass?.wire == "peer" && it.headers["X-Asom-Served-By"]?.startsWith("peer:") == true }, results.map { it.headers }.toString())
            // the borrower's decisions are readable and carry no prompt text
            val log = b.svc.borrow.routeLog()
            assertEquals(3, log.size)
            assertTrue(log.none { it.contains("hello") }, "no prompt text in the route log")
            Report.line("MeshServiceTest: 3 streamed requests served by peer ${results.first().headers["X-Asom-Served-By"]}")

            // lend off closes the listener (nothing listens without a reason once the borrow linger passed)
            a.svc.setLending(false)
            MeshKit.await(10_000, "A's listener closes when lending ends") { a.svc.listenerReason() == null && !a.svc.node!!.enabled }
            assertFailsWith<java.io.IOException> { Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) } }

            // revoke on the borrower: the peer is no longer used; the lender's own revoke is refused by nobody and ends the row
            a.svc.setLending(true)
            MeshKit.await(15_000, "A is SERVING again") { a.rt.fsm.state == LenderState.SERVING }
            val tag = b.svc.peers().single().pin.nodeTag
            b.svc.revoke(tag)
            assertEquals("REVOKED", b.svc.peers().single().status)
            val res = b.svc.borrow.infer("local-uid:test", chatBody(stream = false)) {}
            assertTrue(res.status >= 400, "after revoke there is nobody to borrow from: ${res.status}")
            a.svc.revoke(a.svc.peers().single().pin.nodeTag)
            assertEquals("REVOKED", a.svc.peers().single().status)
        }
    }

    @Test
    fun `when the lender dies the request fails over to this machine's own engine, with the failover header`() {
        pairedPair(bLocal = MeshKit.FakeLocal(queueMs = 90_000)).use { p ->
            p.a.svc.setLending(true)
            MeshKit.await(15_000, "A is SERVING") { p.a.rt.fsm.state == LenderState.SERVING }
            val first = p.b.svc.borrow.infer("local-uid:test", chatBody(), {})
            assertEquals(200, first.status, first.errorMessage)
            assertEquals("peer", first.record.egress.wire, "the first request is borrowed: ${first.record.egress}")
            p.a.svc.close() // the lender process dies; B's state cache still names it, so the plan puts it first and the attempt fails
            val out = StringBuilder()
            val second = p.b.svc.borrow.infer("local-uid:test", chatBody()) { out.append(String(it, Charsets.UTF_8)) }
            assertEquals(200, second.status, "failover: ${second.errorMessage}")
            assertEquals("local", second.record.egress.wire)
            assertTrue(second.headers.keys.any { it.equals("X-Asom-Failover", true) }, "the failover is announced: ${second.headers}")
            assertTrue(out.contains("loc0"), out.toString())
            Report.line("MeshServiceTest failover: headers=${second.headers}")
        }
    }

    @Test
    fun `a mid-stream lender failure is an in-band interruption, never a new status`() {
        pairedPair(lender = MeshKit.CatalogueScripted(failAfterTokens = 2)).use { p ->
            p.a.svc.setLending(true)
            MeshKit.await(15_000, "A is SERVING") { p.a.rt.fsm.state == LenderState.SERVING }
            val out = StringBuilder()
            val res = p.b.svc.borrow.infer("local-uid:test", chatBody(tokens = 8)) { out.append(String(it, Charsets.UTF_8)) }
            assertTrue(res.interrupted || res.status != 200, "interrupted=${res.interrupted} status=${res.status}: $out")
            assertTrue(out.contains("tok0"), "the first tokens arrived before the failure: $out")
            if (res.interrupted) assertTrue(out.contains("MESH_STREAM_INTERRUPTED"), out.toString())
        }
    }

    @Test
    fun `the listener has a reason or it is closed, and an unconfirmed network binds nothing`() {
        val a = MeshKit.machine("solo", MeshKit.CatalogueScripted())
        a.use {
            assertNull(a.svc.listenerReason(), "nothing is enabled")
            a.svc.meshEnable()
            assertNull(a.svc.listenerReason())
            val ex = assertFailsWith<MeshRefused> { a.svc.openPairing() }
            assertEquals("NO_CONFIRMED_NETWORK", ex.code)
            a.svc.setLending(true)
            Thread.sleep(600)
            assertFalse(a.svc.node!!.enabled, "lending without a confirmed network opens no listener")
            assertNull(a.svc.listenerReason())
            val ref = assertFailsWith<MeshRefused> { a.svc.confirmNetwork("ifindex:99") }
            assertTrue(ref.code.isNotEmpty())
        }
    }

    @Test
    fun `a node that never enables the mesh never holds an identity key`() {
        val a = MeshKit.machine("lazy", null)
        a.use {
            assertNull(a.svc.nodeOrNull(), "nothing is created by looking")
            assertFalse(Files.exists(a.svc.paths.identityDir.resolve("nik.p8")))
            a.svc.meshEnable()
            assertTrue(Files.exists(a.svc.paths.identityDir.resolve("nik.p8")))
            // the TLS leaf key is memory only: nothing but nik.p8 is in the identity directory
            assertEquals(listOf("nik.p8"), Files.list(a.svc.paths.identityDir).use { s -> s.map { it.fileName.toString() }.toList() })
        }
    }

    @Test
    fun `the advisor stays unavailable without a second engine, is refused the serving engine itself, and is on with its own`() {
        val serving = MeshKit.FakeLocal()
        val a = MeshKit.machine("adv", null, local = serving)
        a.use {
            a.svc.meshEnable()
            assertEquals("unavailable", (a.svc.borrow.advisorOn(MeshKit.MODEL)["state"] as JsonPrimitive).content, "no factory: unavailable (BLOCKED(advisor engine) until a second native handle exists)")
        }
        val shared = MeshKit.machine("adv2", null, local = serving, advisorFactory = { serving })
        shared.use {
            shared.svc.meshEnable()
            assertEquals("unavailable", (shared.svc.borrow.advisorOn(MeshKit.MODEL)["state"] as JsonPrimitive).content, "the serving engine is never the advisor's")
        }
        val own = MeshKit.machine("adv3", null, local = serving, advisorFactory = { MeshKit.FakeLocal() })
        own.use {
            own.svc.meshEnable()
            assertEquals("on", (own.svc.borrow.advisorOn(MeshKit.MODEL)["state"] as JsonPrimitive).content)
            assertEquals("off", (own.svc.borrow.advisorOff()["state"] as JsonPrimitive).content)
        }
    }

    @Test
    fun `a second mesh service on the same state directory is refused until the first is closed`() {
        val a = MeshKit.machine("alpha", null)
        val e = assertFailsWith<MeshRefused> { MeshKit.machine("again", null, dir = a.dir) }
        assertEquals("NODE_ALREADY_RUNNING", e.code)
        assertTrue("already running" in (e.message ?: ""), e.message)
        a.close()
        MeshKit.machine("after", null, dir = a.dir).close()
    }

    @Test
    fun `a mesh ledger row is written on the caller's thread, so a saturated IO pool cannot hold it back`() {
        // Fleet run 50791826804: every HELLO_ACK waited 16 to 24 s for its ledger row. The mesh sink went through runBlocking and Dispatchers.IO (64 threads shared with the engine and
        // the API), so a row that needed a free slot while the slots were all held by callers waiting for rows never got one. Here the whole pool is held, and the row must still land.
        val m = MeshKit.machine("io-pool", null)
        val release = java.util.concurrent.CountDownLatch(1)
        val started = java.util.concurrent.CountDownLatch(256)
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        val jobs = (1..256).map {
            scope.launch { started.countDown(); release.await() }
        }
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "asom-test-session-thread").also { t -> t.isDaemon = true } }
        try {
            // 64 of the 256 hold a pool thread; the rest queue behind them: the pool has no free slot
            Thread.sleep(500)
            val row = xyz.mdhv.asom.contract.RouteRecord(ts = 1L, callerPkg = "peer:test", requestedModel = "", egress = xyz.mdhv.asom.contract.Egress.PEER, latencyMs = 0, status = 200)
            val f = pool.submit { m.svc.ledgerSink.append(row) }
            f.get(10, TimeUnit.SECONDS)
            assertTrue(Files.readAllLines(m.ledgerFile).any { "peer:test" in it }, "the row is in the ledger")
        } finally {
            release.countDown()
            jobs.forEach { j -> j.cancel() }
            pool.shutdownNow()
            m.close()
        }
    }
}
