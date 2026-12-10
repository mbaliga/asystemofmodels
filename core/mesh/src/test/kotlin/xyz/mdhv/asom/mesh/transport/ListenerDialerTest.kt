package xyz.mdhv.asom.mesh.transport

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.Es256
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.net.EndpointSource
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.net.NetworkConfirmations
import xyz.mdhv.asom.mesh.node.ReasonToken
import xyz.mdhv.asom.mesh.trust.InMemoryPeerStore
import xyz.mdhv.asom.mesh.trust.PeerRegistry
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.PinImport
import xyz.mdhv.asom.mesh.trust.StatusCodes
import xyz.mdhv.asom.mesh.trust.StoredRow

/** Listener and dialer eligibility on real sockets. Loopback is used only under the test-only policy (testkit sentinel + flag). */
class ListenerDialerTest {
    @BeforeTest fun on() { System.setProperty(LoopbackPolicy.FLAG, "true") }

    @AfterTest fun off() { System.clearProperty(LoopbackPolicy.FLAG) }

    private fun pin() = (Pin.fromSpki(Es256.generate().spki, true) as PinImport.Ok).pin

    private class Net(var ifaces: List<Iface>) : InterfaceProvider { override fun list() = ifaces }

    private fun lo(fp: String = Fingerprint.noGateway(IfaceKind.LOOPBACK, "127.0.0.0/8"), addrs: List<String> = listOf("127.0.0.1")) =
        Iface("ifindex:1", "lo", IfaceKind.LOOPBACK, addrs, fp)

    @Test
    fun `the listener refuses wildcard, public, cellular and (without the flag) loopback`() {
        val l = MeshListener(Net(emptyList()), NetworkConfirmations(), 0) { it.close() }
        l.start()
        assertEquals(BindRefusal.WILDCARD, l.bind("0.0.0.0").refusal)
        assertEquals(BindRefusal.WILDCARD, l.bind("::").refusal)
        assertEquals(BindRefusal.NOT_ELIGIBLE, l.bind("203.0.113.9").refusal)
        assertEquals(BindRefusal.NOT_ELIGIBLE, l.bind("8.8.8.8").refusal)
        assertEquals(BindRefusal.NOT_ELIGIBLE, l.bind("2001:db8::1").refusal)
        assertEquals(BindRefusal.NOT_ELIGIBLE, l.bind("224.0.0.251").refusal)
        // a cellular interface can never be confirmed, so its addresses are never eligible
        val cell = Iface("ifindex:9", "rmnet0", IfaceKind.CELLULAR, listOf("10.55.0.2"), Fingerprint.noGateway(IfaceKind.CELLULAR, "10.55.0.0/24"))
        val c = NetworkConfirmations()
        assertTrue(c.confirm(cell) is NetworkConfirmations.ConfirmResult.Refused)
        val l2 = MeshListener(Net(listOf(cell)), c, 0) { it.close() }
        assertTrue(l2.start().isEmpty())
        assertTrue(l.boundAddresses.isEmpty() && l2.boundAddresses.isEmpty())
        // loopback without the flag
        System.clearProperty(LoopbackPolicy.FLAG)
        assertEquals(BindRefusal.LOOPBACK_WITHOUT_TEST_POLICY, l.bind("127.0.0.1").refusal)
        assertTrue(c.confirm(lo()) is NetworkConfirmations.ConfirmResult.Refused)
        l.stop(); l2.stop()
    }

    @Test
    fun `with the sentinel and the flag loopback binds, accepts, and a fingerprint change closes the listener`() {
        val net = Net(listOf(lo()))
        val c = NetworkConfirmations()
        assertTrue(c.confirm(lo()) is NetworkConfirmations.ConfirmResult.Confirmed)
        val accepted = CountDownLatch(1)
        val l = MeshListener(net, c, 0) { it.close(); accepted.countDown() }
        val out = l.start()
        assertEquals(listOf("127.0.0.1"), out.map { it.address })
        assertTrue(out.single().refusal == null, "bound: $out")
        val port = l.boundPorts.single()
        SocketChannel.open(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)).close()
        assertTrue(accepted.await(3, TimeUnit.SECONDS))
        // the network changes: the listener must close until the owner reconfirms
        net.ifaces = listOf(lo(fp = Fingerprint.noGateway(IfaceKind.LOOPBACK, "10.9.9.0/24")))
        assertTrue(l.refresh().isEmpty())
        assertTrue(l.boundAddresses.isEmpty())
        // the JDK releases the descriptor once the thread blocked in accept() has left it: allow that a moment
        var refused = false
        val deadline = System.currentTimeMillis() + 3_000
        while (!refused && System.currentTimeMillis() < deadline) {
            refused = try { SocketChannel.open(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)).close(); Thread.sleep(50); false } catch (_: java.io.IOException) { true }
        }
        assertTrue(refused, "nothing listens after the fingerprint change")
        // reconfirm: it opens again
        assertTrue(c.confirm(net.ifaces.single()) is NetworkConfirmations.ConfirmResult.Confirmed)
        assertEquals(1, l.refresh().size)
        l.stop()
    }

    private class Rows : DialRows {
        val log = CopyOnWriteArrayList<String>()
        var failIntent = false
        override fun intent(peer: Pin, destAddr: String, source: EndpointSource, path: DialPath) {
            if (failIntent) throw LedgerWriteException("disk full")
            log += "intent:$destAddr:${source.wire}:${path.name}"
        }
        override fun outcome(peer: Pin, destAddr: String, code: String, handshakeBytes: Long?) { log += "outcome:$code" }
    }

    private fun pairedRegistry(p: Pin, routeEnabled: Int = 1): PeerRegistry {
        val store = InMemoryPeerStore()
        store.write(StoredRow(p, "peer", "linux", "own", StatusCodes.PAIRED, "[\"infer\"]", routeEnabled, "D2", null, true, "paired", 1L))
        return PeerRegistry(store)
    }

    @Test
    fun `the dialer applies eligibility to every source before the intent row, then the intent row before connect`() {
        val p = pin()
        val rows = Rows()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { srv ->
            val port = srv.localPort
            val dialer = MeshDialer(pairedRegistry(p), { listOf("127.0.0.1") }, rows)
            // ineligible endpoints from every source: refused, no intent row, no connection
            for (src in EndpointSource.entries) {
                for (bad in listOf("203.0.113.7", "0.0.0.0", "224.0.0.251", "::ffff:a00:1", "100.64.0.1")) {
                    val r = dialer.dial(ReasonToken.USER_ACTION, p, bad, port, src, DialPath.LAN)
                    assertTrue(r is DialResult.Refused && r.code.startsWith("DEST_"), "$bad from ${src.wire}: $r")
                }
            }
            assertTrue(rows.log.isEmpty(), "an ineligible endpoint writes no DIAL row and opens no socket: ${rows.log}")
            // eligible (loopback under the test policy), every source: intent first, then a connection
            for (src in EndpointSource.entries) {
                rows.log.clear()
                val r = dialer.dial(ReasonToken.USER_ACTION, p, "127.0.0.1", port, src, DialPath.LAN)
                assertTrue(r is DialResult.Connected, "$src: $r")
                (r as DialResult.Connected).channel.close()
                assertEquals("intent:127.0.0.1:${src.wire}:LAN", rows.log.first())
            }
            // without the flag the same endpoint is refused
            System.clearProperty(LoopbackPolicy.FLAG)
            assertTrue((dialer.dial(ReasonToken.USER_ACTION, p, "127.0.0.1", port, EndpointSource.USER, DialPath.LAN) as DialResult.Refused).code.startsWith("DEST_"))
        }
    }

    @Test
    fun `no authorisation and no durable intent row mean no connect`() {
        val p = pin()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { srv ->
            srv.soTimeout = 400
            val rows = Rows()
            // routing disabled: authorizeOutbound is a Deny
            val denied = MeshDialer(pairedRegistry(p, routeEnabled = 0), { listOf("127.0.0.1") }, rows).dial(ReasonToken.USER_ACTION, p, "127.0.0.1", srv.localPort, EndpointSource.QR, DialPath.LAN)
            assertEquals("NOT_AUTHORIZED", (denied as DialResult.Refused).code)
            // the intent row fails: LEDGER_UNAVAILABLE and no connect (nothing arrives at the server)
            rows.failIntent = true
            val failed = MeshDialer(pairedRegistry(p), { listOf("127.0.0.1") }, rows).dial(ReasonToken.USER_ACTION, p, "127.0.0.1", srv.localPort, EndpointSource.QR, DialPath.LAN)
            assertEquals("LEDGER_UNAVAILABLE", (failed as DialResult.Refused).code)
            val accepted = try { srv.accept().close(); true } catch (_: java.net.SocketTimeoutException) { false }
            assertTrue(!accepted, "no TCP connection was opened")
        }
    }

    @Test
    fun `a local address that is not an eligible confirmed address is refused after connect and before TLS`() {
        val p = pin()
        val rows = Rows()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { srv ->
            val r = MeshDialer(pairedRegistry(p), { listOf("192.168.1.5") }, rows).dial(ReasonToken.USER_ACTION, p, "127.0.0.1", srv.localPort, EndpointSource.USER, DialPath.LAN)
            assertEquals("LOCAL_ADDRESS_INELIGIBLE", (r as DialResult.Refused).code)
            assertEquals(listOf("intent:127.0.0.1:user:LAN", "outcome:local-address-ineligible"), rows.log.toList())
        }
    }

    @Test
    fun `a dial without a reason token is refused before anything is checked, written or opened`() {
        val p = pin()
        val rows = Rows()
        ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use { srv ->
            srv.soTimeout = 300
            val d = MeshDialer(pairedRegistry(p), { listOf("127.0.0.1") }, rows)
            assertEquals("NO_REASON", (d.dial(null, p, "127.0.0.1", srv.localPort, EndpointSource.QR, DialPath.LAN) as DialResult.Refused).code)
            assertEquals("NO_REASON", d.preflight(null, p, "127.0.0.1", srv.localPort, EndpointSource.QR, DialPath.LAN)?.code)
            assertTrue(rows.log.isEmpty())
            assertEquals(2L, d.gate.refusedCount)
            assertTrue(!(try { srv.accept().close(); true } catch (_: java.net.SocketTimeoutException) { false }))
        }
    }

    @Test
    fun `a refused inbound connection is counted as an INBOUND_REFUSED row`() {
        // the loopback interface of the test policy stands in for a LAN interface here
        val wifi = lo()
        val c = NetworkConfirmations()
        assertTrue(c.confirm(wifi) is NetworkConfirmations.ConfirmResult.Confirmed)
        val refused = java.util.concurrent.atomic.AtomicInteger()
        val accepted = java.util.concurrent.atomic.AtomicInteger()
        val l = MeshListener(Net(listOf(wifi)), c, 0, onRefused = { refused.incrementAndGet() }) { it.close(); accepted.incrementAndGet() }
        assertEquals(1, l.start().size)
        val port = l.boundPorts.single()
        // a loopback peer is eligible under the test policy: accepted, not counted
        SocketChannel.open(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)).close()
        val end = System.currentTimeMillis() + 3_000
        while (accepted.get() < 1 && System.currentTimeMillis() < end) Thread.sleep(5)
        assertEquals(1, accepted.get())
        assertEquals(0, refused.get())
        // without the test flag, the same loopback peer is ineligible: closed before any byte, and counted
        System.clearProperty(LoopbackPolicy.FLAG)
        SocketChannel.open(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)).close()
        val end2 = System.currentTimeMillis() + 3_000
        while (refused.get() < 1 && System.currentTimeMillis() < end2) Thread.sleep(5)
        assertEquals(1, refused.get(), "the ineligible remote address was counted")
        assertEquals(1, accepted.get(), "nothing was handed on")
        l.stop()
    }

    @Test
    fun `a 100_64 peer is refused on a LAN listener and the 100_64 range binds only on an overlay interface`() {
        // W10-style: the range is eligible only through the user-selected overlay interface
        val l = MeshListener(Net(emptyList()), NetworkConfirmations(), 0) { it.close() }
        l.start()
        assertEquals(BindRefusal.NOT_ELIGIBLE, l.bind("100.64.0.9", IfaceKind.WIFI).refusal)
        assertEquals(BindRefusal.NOT_ELIGIBLE, l.bind("100.127.255.254", IfaceKind.ETHERNET).refusal)
        assertEquals(BindRefusal.NOT_ELIGIBLE, l.bind("100.64.0.9").refusal, "an unknown kind is judged as a LAN interface")
        // the very test acceptLoop applies to the remote address of an accepted socket, per kind of the interface it is bound to
        for (kind in listOf(IfaceKind.WIFI, IfaceKind.ETHERNET, null)) assertTrue(!l.remoteEligible("100.64.1.2", kind), "100.64.1.2 on a $kind listener")
        assertTrue(l.remoteEligible("100.64.1.2", IfaceKind.OVERLAY))
        assertTrue(l.remoteEligible("192.168.1.7", IfaceKind.WIFI))
        assertTrue(!l.remoteEligible("203.0.113.7", IfaceKind.OVERLAY) && !l.remoteEligible("224.0.0.1", IfaceKind.OVERLAY))
        l.stop()
    }

    @Test
    fun `a failed connect leaves no open socket behind`() {
        val p = pin()
        val rows = Rows()
        // a port nobody listens on: bind and close to find a free one
        val free = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val before = openFds()
        val d = MeshDialer(pairedRegistry(p), { listOf("127.0.0.1") }, rows)
        repeat(40) {
            val r = d.dial(ReasonToken.USER_ACTION, p, "127.0.0.1", free, EndpointSource.QR, DialPath.LAN)
            assertEquals("UNREACHABLE", (r as DialResult.Refused).code)
        }
        val after = openFds()
        if (before >= 0) assertTrue(after - before < 10, "40 failed dials left ${after - before} descriptors open")
        assertEquals(40, rows.log.count { it == "outcome:unreachable" })
    }

    private fun openFds(): Int = java.io.File("/proc/self/fd").list()?.size ?: -1

    @Test
    fun `connect budgets are LAN 1_5 s and overlay 3 s`() {
        assertEquals(1_500, DialPath.LAN.connectBudgetMs)
        assertEquals(3_000, DialPath.OVERLAY.connectBudgetMs)
        assertEquals(11436, DEFAULT_MESH_PORT)
    }
}
