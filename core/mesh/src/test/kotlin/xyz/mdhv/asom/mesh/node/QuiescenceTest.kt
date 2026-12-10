package xyz.mdhv.asom.mesh.node

import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.manifest.Es256
import xyz.mdhv.asom.mesh.net.EndpointSource
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.testkit.FixedSituation
import xyz.mdhv.asom.mesh.testkit.ManualClock
import xyz.mdhv.asom.mesh.testkit.NodeKit
import xyz.mdhv.asom.mesh.transport.DialPath
import xyz.mdhv.asom.mesh.transport.DialResult
import xyz.mdhv.asom.mesh.transport.DialRows
import xyz.mdhv.asom.mesh.transport.MeshDialer
import xyz.mdhv.asom.mesh.trust.InMemoryPeerStore
import xyz.mdhv.asom.mesh.trust.PairingCeremony
import xyz.mdhv.asom.mesh.trust.PeerClass
import xyz.mdhv.asom.mesh.trust.PeerRegistry
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.PinImport
import xyz.mdhv.asom.mesh.trust.Scope

/**
 * The quiescence law (design 8.6) on the REAL node: with every timer running and no reason token, a node dials nothing and sends nothing. The reason token is an input
 * of [MeshDialer.dial] itself, so the gate cannot be skipped by a caller that "forgets" to ask it.
 */
class QuiescenceTest {
    @BeforeTest fun on() { System.setProperty(LoopbackPolicy.FLAG, "true") }

    @AfterTest fun off() { System.clearProperty(LoopbackPolicy.FLAG) }

    private fun pin() = (Pin.fromSpki(Es256.generate().spki, true) as PinImport.Ok).pin

    @Test
    fun `a real node over sixty simulated seconds of running timers dials nothing and sends nothing, and a dial needs a reason`() {
        val peer = pin()
        val clock = ManualClock()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { srv ->
            srv.soTimeout = 150
            val accepted = AtomicInteger()
            // An idle accept() times out (soTimeout 150): that must not end the thread, or on a slow runner (macOS Intel, CI 2026-12-10) the
            // later reasoned dial finds nobody accepting. Only a closed or interrupted socket ends it.
            val acceptor = Thread {
                while (!srv.isClosed && !Thread.currentThread().isInterrupted) {
                    try { srv.accept().close(); accepted.incrementAndGet() } catch (_: java.net.SocketTimeoutException) { } catch (_: Exception) { break }
                }
            }.also { it.isDaemon = true; it.start() }
            // a requester that KNOWS the peer: paired, routing on, an endpoint on file. Everything an eager node would "keep warm" is there.
            val r = NodeKit.build("idle", clock = clock, tickMs = 1)
            val c = PairingCeremony(peer, "peer", "linux", PeerClass.OWN, ByteArray(32) { 3 }, setOf(Scope.INFER, Scope.STATE, Scope.MANIFEST))
            c.localApprove(); c.remoteApprove()
            r.node.registry.commitPairing(c, clock.nowMs())
            r.node.setRoute(peer, true)
            r.node.addUserEndpoint(peer, "127.0.0.1", srv.localPort)
            // the lender's own situation changes during the minute: band changes are LOCAL events and must not send anything either
            var bands = 0
            r.node.statePublisher.onBandChange { bands++ }
            // the owner opens a pairing window: it LISTENS, it does not dial
            r.node.openPairingWindow()
            for (second in 1..60) {
                if (second % 15 == 0) r.situation.view = FixedSituation.serving(fsm = if ((second / 15) % 2 == 1) Fsm.DRAINING else Fsm.SERVING)
                clock.advance(1_000)
                r.node.tick()
                Thread.sleep(2) // the node's own housekeeping thread (tickMs = 1) runs as well
            }
            assertTrue(bands >= 2, "the situation changed ($bands band changes): that is a local event only")
            assertEquals(0L, r.node.gate.admittedCount, "no dial was even asked for")
            assertEquals(0, accepted.get(), "no TCP connection reached the peer's address in 60 simulated seconds")
            assertTrue(r.rows!!.rows.none { it.meshKind == MeshKind.DIAL || it.meshKind == MeshKind.CONTROL || it.meshKind == MeshKind.SESSION || it.meshKind == MeshKind.PAIRING }, "no DIAL row, no frame row: ${r.rows!!.rows.map { it.meshKind }}")
            assertEquals(0, r.node.sessions.openSessions().size)

            // a dial without a reason is refused by the node and by the dialer itself, and writes nothing
            val none = r.node.sessionTo(peer, null)
            assertNull(none.session)
            assertEquals("NO_REASON", none.code)
            assertEquals(0, accepted.get())
            assertTrue(r.rows!!.rows.none { it.meshKind == MeshKind.DIAL })
            val rowsSeen = AtomicInteger()
            val dialer = MeshDialer(PeerRegistry(InMemoryPeerStore()), { listOf("127.0.0.1") }, object : DialRows {
                override fun intent(peer: Pin, destAddr: String, source: EndpointSource, path: DialPath) { rowsSeen.incrementAndGet() }
                override fun outcome(peer: Pin, destAddr: String, code: String, handshakeBytes: Long?) { rowsSeen.incrementAndGet() }
            })
            assertEquals("NO_REASON", (dialer.dial(null, peer, "127.0.0.1", srv.localPort, EndpointSource.LAST_KNOWN, DialPath.LAN) as DialResult.Refused).code)
            assertEquals(0, rowsSeen.get())

            // with a reason (a local caller's request), the same node dials: the DIAL intent row is written and the peer sees a connection
            val some = r.node.sessionTo(peer, ReasonToken.LOCAL_CALLER_REQUEST)
            assertNull(some.session, "the peer is a plain socket: the handshake cannot succeed")
            assertTrue(r.rows!!.rows.any { it.meshKind == MeshKind.DIAL }, "a DIAL row exists: ${r.rows!!.rows.map { it.meshKind }}")
            val end = System.currentTimeMillis() + 3_000
            while (accepted.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(5)
            assertTrue(accepted.get() >= 1)
            assertTrue(r.node.gate.admittedCount >= 1)
            r.node.close()
            acceptor.interrupt()
        }
        assertEquals(setOf("LOCAL_CALLER_REQUEST", "USER_ACTION", "STATE_BAND_CHANGE", "APPROVED_MANIFEST_CHANGE", "ANSWER_TO_PEER"), ReasonToken.entries.map { it.name }.toSet())
    }
}
