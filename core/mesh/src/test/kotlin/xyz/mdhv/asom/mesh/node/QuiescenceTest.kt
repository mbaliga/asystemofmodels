package xyz.mdhv.asom.mesh.node

import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.Es256
import xyz.mdhv.asom.mesh.net.EndpointSource
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.transport.DialPath
import xyz.mdhv.asom.mesh.transport.DialResult
import xyz.mdhv.asom.mesh.transport.DialRows
import xyz.mdhv.asom.mesh.transport.MeshDialer
import xyz.mdhv.asom.mesh.trust.InMemoryPeerStore
import xyz.mdhv.asom.mesh.trust.PeerRegistry
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.PinImport
import xyz.mdhv.asom.mesh.trust.StatusCodes
import xyz.mdhv.asom.mesh.trust.StoredRow

class QuiescenceTest {
    @BeforeTest fun on() { System.setProperty(LoopbackPolicy.FLAG, "true") }

    @AfterTest fun off() { System.clearProperty(LoopbackPolicy.FLAG) }

    @Test
    fun `a node with no reason sends nothing over sixty simulated seconds, and every reason opens the gate`() {
        val p = (Pin.fromSpki(Es256.generate().spki, true) as PinImport.Ok).pin
        val store = InMemoryPeerStore()
        store.write(StoredRow(p, "peer", "linux", "own", StatusCodes.PAIRED, "[\"infer\"]", 1, "D2", null, true, "paired", 1L))
        val gate = QuiescenceGate()
        val dialsOpened = java.util.concurrent.atomic.AtomicInteger()
        val rows = object : DialRows {
            override fun intent(peer: Pin, destAddr: String, source: EndpointSource, path: DialPath) { dialsOpened.incrementAndGet() }
            override fun outcome(peer: Pin, destAddr: String, code: String, handshakeBytes: Long?) {}
        }
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { srv ->
            srv.soTimeout = 200
            val dialer = MeshDialer(PeerRegistry(store), { listOf("127.0.0.1") }, rows)
            var now = 0L
            // an idle node: every timer tick (1 s for 60 s) that would "keep warm", retry, probe or refresh asks the gate with no reason
            while (now < 60_000) {
                if (gate.permit(null)) dialer.dial(p, "127.0.0.1", srv.localPort, EndpointSource.LAST_KNOWN, DialPath.LAN)
                now += 1_000
            }
            assertEquals(0L, gate.admittedCount)
            assertEquals(60L, gate.refusedCount)
            assertEquals(0, dialsOpened.get(), "no DIAL row, hence no dial")
            val accepted = try { srv.accept().close(); true } catch (_: java.net.SocketTimeoutException) { false }
            assertFalse(accepted, "no TCP connection reached the lender in 60 simulated seconds")
            // with a reason, the same call goes through
            for (r in ReasonToken.entries) assertTrue(gate.permit(r))
            val res = if (gate.permit(ReasonToken.LOCAL_CALLER_REQUEST)) dialer.dial(p, "127.0.0.1", srv.localPort, EndpointSource.LAST_KNOWN, DialPath.LAN) else null
            assertTrue(res is DialResult.Connected)
            (res as DialResult.Connected).channel.close()
        }
        assertEquals(setOf("LOCAL_CALLER_REQUEST", "USER_ACTION", "STATE_BAND_CHANGE", "APPROVED_MANIFEST_CHANGE", "ANSWER_TO_PEER"), ReasonToken.entries.map { it.name }.toSet())
    }
}
