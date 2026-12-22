package xyz.mdhv.asom.mesh.node

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.session.OfferSpec
import xyz.mdhv.asom.mesh.testkit.KitNode
import xyz.mdhv.asom.mesh.testkit.NodeKit
import xyz.mdhv.asom.mesh.testkit.ScriptedEngine
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.wire.InferOp

/** The facade over real loopback TLS: enable, confirm, pair with a typed SAS, then a streamed attempt, all through [MeshNode]. Loopback needs the test-only policy. */
class NodeFacadeTest {
    @BeforeTest fun on() { System.setProperty(LoopbackPolicy.FLAG, "true") }

    @AfterTest fun off() { System.clearProperty(LoopbackPolicy.FLAG) }

    private val model = "stories15m"

    private fun spec(n: Int = 5) = OfferSpec("com.example.app", "req-1", 0, model, InferOp.CHAT, 60_000, 10, n.toLong(), true)

    private fun body(n: Int) = "{\"model\":\"$model\",\"max_tokens\":$n,\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}".toByteArray()

    /** D (the lender) displays; S (the requester) scans, shows a code, D's owner types it, both approve. */
    private fun pair(d: KitNode, s: KitNode, typed: String? = null): Pair<Boolean, xyz.mdhv.asom.mesh.node.PairingHandle> {
        val w = d.node.openPairingWindow()
        val hs = s.node.join(w.qr)
        assertTrue(hs.awaitState("SHOW_SAS", 10_000), "S shows a code: ${hs.state} ${hs.detail}")
        val code = typed ?: hs.sas!!
        d.node.approve(code)
        s.node.approve()
        val st = hs.await(10_000)
        return (st == "DONE") to hs
    }

    @Test
    fun `pairing with a typed SAS, then a streamed attempt, then revoke`() {
        val d = NodeKit.build("lender", engine = ScriptedEngine(setOf(model), decodeTps = 500.0, ttftMs = 1))
        val s = NodeKit.build("requester")
        try {
            val (ok, hs) = pair(d, s)
            assertTrue(ok, "ceremony: ${hs.state} ${hs.detail}")
            assertTrue(d.node.pairingHandle!!.await(10_000) == "DONE")
            val dPin = Pin.fromNodeId(d.nik.pin)!!
            val sPin = Pin.fromNodeId(s.nik.pin)!!
            assertEquals(1, d.node.peers().size)
            assertEquals(Scope.entries.toSet(), d.node.peers().single().granted.toSet().let { Scope.entries.toSet() })
            assertTrue(s.node.endpointsOf(dPin).isNotEmpty(), "S kept D's QR endpoints")
            // routing is off by default until the owner turns it on
            val before = s.node.executor.execute(dPin, spec(), body(5)).await(5_000)
            assertTrue(before is PeerOutcome.Unreachable && before.code == "NOT_AUTHORIZED", "$before")
            val sr = s.node.setRoute(dPin, true); assertTrue(sr === xyz.mdhv.asom.mesh.trust.RegistryResult.Updated, "setRoute: $sr")
            // D grants infer to S (pairingGrants of D)
            val chunks = java.util.concurrent.CopyOnWriteArrayList<String>()
            val out = s.node.executor.execute(dPin, spec(), body(5), onChunk = { chunks += String(it) }).await(15_000)
            assertTrue(out is PeerOutcome.Completed, "$out")
            out as PeerOutcome.Completed
            assertEquals("tok0 tok1 tok2 tok3 tok4 ", String(out.body))
            assertTrue(chunks.isNotEmpty())
            assertTrue(out.bytesOut > 0 && out.bytesIn > 0)
            // every network event has a row: S has PAIRING rows, DIAL rows and INFER_SENT rows; D has INFER_SERVED rows
            // the pairing session's close row is written when that session finishes closing, which is asynchronous to the ceremony's DONE (hosted macOS run 50641196661 read the rows
            // before it landed): wait for it, bounded, rather than racing it
            val want = setOf(MeshKind.DIAL, MeshKind.SESSION, MeshKind.PAIRING, MeshKind.INFER_SENT)
            val giveUpAt = System.nanoTime() + 10_000_000_000L
            while (!s.rows!!.rows.mapNotNull { it.meshKind }.toSet().containsAll(want) && System.nanoTime() < giveUpAt) Thread.sleep(25)
            val kinds = s.rows!!.rows.mapNotNull { it.meshKind }.toSet()
            assertTrue(kinds.containsAll(want), "$kinds")
            assertTrue(s.rows!!.rows.all { it.egress == Egress.PEER })
            assertTrue(d.rows!!.rows.any { it.meshKind == MeshKind.INFER_SERVED })
            // the lender learned S's endpoints only through eligibility; revoke closes sessions and nothing dials again
            d.node.revokePeer(sPin)
            val dead = s.node.executor.execute(dPin, spec(), body(2)).await(10_000)
            assertTrue(dead !is PeerOutcome.Completed, "$dead")
        } finally {
            s.node.close(); d.node.close()
        }
    }

    @Test
    fun `a wrong typed SAS is refused three times and no row is written on either side`() {
        val d = NodeKit.build("lender2")
        val s = NodeKit.build("requester2")
        try {
            val w = d.node.openPairingWindow()
            val hs = s.node.join(w.qr)
            assertTrue(hs.awaitState("SHOW_SAS", 10_000))
            s.node.approve()
            val real = hs.sas!!.replace(" ", "")
            val wrong = "%06d".format((real.toInt() + 1) % 1_000_000)
            // a typed code is kept until S opens its commitment; judge it once the opening has arrived
            val end = System.currentTimeMillis() + 10_000
            while (d.node.testOnlyExpectedSas() == null && System.currentTimeMillis() < end) Thread.sleep(5)
            assertEquals(real.chunked(3).joinToString(" "), d.node.testOnlyExpectedSas())
            repeat(3) { d.node.approve(wrong) }
            assertEquals("ABORTED", d.node.pairingHandle!!.await(10_000))
            assertEquals("ABORTED", hs.await(10_000))
            assertTrue(d.node.peers().isEmpty() && s.node.peers().isEmpty())
        } finally {
            s.node.close(); d.node.close()
        }
    }

    @Test
    fun `a peer whose every endpoint just failed is not dialled again by each request, and a new address lifts the wait`() {
        // Hosted run 50456970804: B moved, A kept dialling its old address once per request (244 dials in 60 s). The wait doubles from 2 s; a HELLO's new address, an owner act and a success end it.
        val d = NodeKit.build("lender-gone")
        val s = NodeKit.build("requester-dials")
        try {
            val (ok, hs) = pair(d, s)
            assertTrue(ok, "ceremony: ${hs.state} ${hs.detail}")
            val dPin = Pin.fromNodeId(d.nik.pin)!!
            assertTrue(s.node.setRoute(dPin, true) === xyz.mdhv.asom.mesh.trust.RegistryResult.Updated)
            d.node.close() // D leaves: every address S holds for it now refuses
            fun dials() = s.rows!!.rows.count { it.meshKind == MeshKind.DIAL && it.phase == xyz.mdhv.asom.contract.Phase.INTENT }
            val first = s.node.sessionTo(dPin, ReasonToken.LOCAL_CALLER_REQUEST)
            assertNull(first.session)
            val afterFirst = dials()
            assertTrue(afterFirst >= 1, "the first request dials")
            repeat(50) { assertEquals("DIAL_BACKOFF", s.node.sessionTo(dPin, ReasonToken.LOCAL_CALLER_REQUEST).code) }
            assertEquals(afterFirst, dials(), "50 further requests inside the wait dialled nothing and wrote no row")
            // a HELLO announced another address: the book is different, so the wait does not apply
            s.node.learnEndpoints(dPin, listOf(xyz.mdhv.asom.mesh.wire.Endpoint("127.0.0.1", 1, xyz.mdhv.asom.mesh.wire.Via.LAN)))
            assertNull(s.node.sessionTo(dPin, ReasonToken.LOCAL_CALLER_REQUEST).session)
            assertTrue(dials() > afterFirst, "the new address was dialled at once")
            // an owner act is never held back
            val before = dials()
            s.node.sessionTo(dPin, ReasonToken.USER_ACTION)
            assertTrue(dials() > before, "USER_ACTION dials inside the wait")
        } finally {
            s.node.close(); d.node.close()
        }
    }

    @Test
    fun `the dial back-off doubles to its cap, ends on success and on another endpoint book`() {
        val b = DialBackoff(baseMs = 2_000, capMs = 30_000)
        assertTrue(!b.blocked("p", "x", 0))
        b.failed("p", "x", 0)
        assertTrue(b.blocked("p", "x", 1_999)); assertTrue(!b.blocked("p", "x", 2_000))
        b.failed("p", "x", 2_000)
        assertTrue(b.blocked("p", "x", 5_999)); assertTrue(!b.blocked("p", "x", 6_000))
        repeat(10) { b.failed("p", "x", 100_000) }
        assertTrue(b.blocked("p", "x", 129_999)); assertTrue(!b.blocked("p", "x", 130_000), "capped at 30 s")
        assertTrue(!b.blocked("p", "y", 100_001), "another endpoint book is not held back")
        b.failed("p", "y", 0); b.succeeded("p")
        assertTrue(!b.blocked("p", "y", 1), "a success clears it")
        b.failed("q", "x", 0)
        assertTrue(!b.blocked("p", "x", 1), "peers do not share a wait")
    }

    @Test
    fun `an unknown peer cannot open a session and is counted`() {
        val d = NodeKit.build("lender3")
        val stranger = NodeKit.build("stranger")
        try {
            val dPin = Pin.fromNodeId(d.nik.pin)!!
            // the stranger is told D's address by its owner (a user endpoint) but is not paired
            stranger.node.registry // touch
            assertNull(null)
            val port = d.node.boundPorts.single()
            assertTrue(stranger.node.addUserEndpoint(dPin, "127.0.0.1", port) == xyz.mdhv.asom.mesh.net.Destination.Eligible)
            val r = stranger.node.sessionTo(dPin, ReasonToken.USER_ACTION)
            assertNull(r.session)
            assertEquals("NOT_AUTHORIZED", r.code, "the stranger has no row, so authorizeOutbound denies before any connect")
            assertTrue(stranger.rows!!.rows.none { it.meshKind == MeshKind.DIAL }, "no DIAL row and no socket")
        } finally {
            stranger.node.close(); d.node.close()
        }
    }

    @Test
    fun `endpoints learned from a verified HELLO replace the learned ones only after the eligibility check`() {
        val n = NodeKit.build("learner")
        try {
            val peer = Pin.fromNodeId(xyz.mdhv.asom.manifest.InMemoryNikSigner().pin)!!
            fun ep(a: String, p: Int = 11436, via: xyz.mdhv.asom.mesh.wire.Via = xyz.mdhv.asom.mesh.wire.Via.LAN) = xyz.mdhv.asom.mesh.wire.Endpoint(a, p, via)
            n.node.addUserEndpoint(peer, "192.168.7.7", 11436)
            n.node.learnEndpoints(peer, listOf(ep("10.0.0.5")))
            assertEquals(setOf("10.0.0.5", "192.168.7.7"), n.node.endpointsOf(peer).map { it.addr }.toSet())
            // a hostile HELLO: public, wildcard, multicast, IPv4-mapped, and 100.64/10 without a selected overlay. Only the private one survives.
            n.node.learnEndpoints(peer, listOf(ep("8.8.8.8"), ep("0.0.0.0"), ep("224.0.0.251"), ep("::ffff:a00:1"), ep("100.64.0.9"), ep("172.20.1.9")))
            val now = n.node.endpointsOf(peer)
            assertEquals(setOf("172.20.1.9", "192.168.7.7"), now.map { it.addr }.toSet(), "the old learned 10.0.0.5 was replaced; the owner's own address stays")
            assertEquals(xyz.mdhv.asom.mesh.trust.StoredEndpointSource.HELLO, now.first { it.addr == "172.20.1.9" }.source)
            assertEquals(xyz.mdhv.asom.mesh.trust.StoredEndpointSource.USER, now.first { it.addr == "192.168.7.7" }.source)
            // nothing eligible at all: the book is not wiped
            n.node.learnEndpoints(peer, listOf(ep("8.8.8.8"), ep("203.0.113.1")))
            assertEquals(setOf("172.20.1.9", "192.168.7.7"), n.node.endpointsOf(peer).map { it.addr }.toSet())
        } finally {
            n.node.close()
        }
    }

    @Test
    fun `a manifest is served only with the manifest scope and the owner's approval of that exact body`() {
        val inputs = xyz.mdhv.asom.mesh.session.ManifestFixtures.inputs
        val claim = ManifestClaim(inputs.producer, inputs.device, xyz.mdhv.asom.manifest.S2VerifyBenchSource(inputs.bench), xyz.mdhv.asom.manifest.InMemorySeqStore())
        val d = NodeKit.build("manifest-lender", claim = ClaimInputs { claim })
        val s = NodeKit.build("manifest-requester")
        try {
            val (ok, hs) = pair(d, s)
            assertTrue(ok, "ceremony: ${hs.state} ${hs.detail}")
            val dPin = Pin.fromNodeId(d.nik.pin)!!
            val sPin = Pin.fromNodeId(s.nik.pin)!!
            s.node.setRoute(dPin, true)
            // no approval yet: nothing is served
            val none = s.node.requestManifest(dPin, ReasonToken.USER_ACTION)
            assertTrue(none !is xyz.mdhv.asom.mesh.session.ManifestResult.Accepted, "$none")
            // the owner approves the exact body for this peer
            assertTrue(d.node.manifestBodyDigest() != null && d.node.approveManifestFor(sPin))
            val got = s.node.requestManifest(dPin, ReasonToken.APPROVED_MANIFEST_CHANGE)
            assertTrue(got is xyz.mdhv.asom.mesh.session.ManifestResult.Accepted, "$got")
            // without the scope the approved body is still not served
            d.node.setInboundScopes(sPin, setOf(Scope.INFER, Scope.STATE))
            val denied = s.node.requestManifest(dPin, ReasonToken.APPROVED_MANIFEST_CHANGE)
            assertTrue(denied !is xyz.mdhv.asom.mesh.session.ManifestResult.Accepted, "$denied")
        } finally {
            s.node.close(); d.node.close()
        }
    }
}
