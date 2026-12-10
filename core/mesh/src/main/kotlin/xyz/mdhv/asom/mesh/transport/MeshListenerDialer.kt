package xyz.mdhv.asom.mesh.transport

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import xyz.mdhv.asom.mesh.net.Destination
import xyz.mdhv.asom.mesh.net.DestinationEligibility
import xyz.mdhv.asom.mesh.net.EndpointSource
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.net.NetworkConfirmations
import xyz.mdhv.asom.mesh.trust.OutboundDecision
import xyz.mdhv.asom.mesh.trust.PeerRegistry
import xyz.mdhv.asom.mesh.trust.Pin

/** The default peer port (design 4.3). A node may configure another; endpoints carry their own port. */
const val DEFAULT_MESH_PORT = 11436

/** Why a bind was not made. */
enum class BindRefusal { WILDCARD, LOOPBACK_WITHOUT_TEST_POLICY, NOT_ELIGIBLE, BIND_FAILED }

class BindOutcome(val address: String, val refusal: BindRefusal?, val boundPort: Int?)

/**
 * The peer listener. It is separate from the app API (which stays on 127.0.0.1) and OFF until [start] is called. It binds only the
 * [NetworkConfirmations.eligible] addresses of user-confirmed interfaces, on the node's configured port. It never binds a wildcard, never a
 * public or cellular address, and loopback only under [LoopbackPolicy] (the testkit sentinel AND the flag). [refresh] re-reads the interfaces:
 * a fingerprint change (or a vanished interface) closes every socket until the owner reconfirms; an address change within the same network
 * rebinds without reconfirming.
 *
 * Accepted peers are judged by their remote address too: a connection from an address that fails the destination test is closed before
 * any byte is read, and nothing is handed to [onAccept].
 */
class MeshListener(
    private val interfaces: InterfaceProvider,
    private val confirmations: NetworkConfirmations,
    private val port: Int = DEFAULT_MESH_PORT,
    private val onAccept: (SocketChannel) -> Unit,
) {
    private class Bound(val address: String, val channel: ServerSocketChannel, val thread: Thread)

    private val bound = CopyOnWriteArrayList<Bound>()
    private val running = AtomicBoolean(false)

    val boundAddresses: List<String> get() = bound.map { it.address }

    /** The ports actually bound (differs from [port] only when [port] is 0, which only tests use). */
    val boundPorts: List<Int> get() = bound.map { (it.channel.localAddress as InetSocketAddress).port }

    /** Applies the confirmations to the current interfaces; returns one outcome per address that was considered. */
    @Synchronized fun start(): List<BindOutcome> {
        running.set(true)
        return refresh()
    }

    @Synchronized fun refresh(): List<BindOutcome> {
        if (!running.get()) return emptyList()
        val e = confirmations.eligible(interfaces.list())
        if (e.mustClose) {
            closeAll()
            return emptyList()
        }
        val outcomes = ArrayList<BindOutcome>()
        // close what is no longer eligible
        for (b in bound.toList()) if (b.address !in e.addresses) close(b)
        for (addr in e.addresses) {
            if (bound.any { it.address == addr }) continue
            outcomes += bind(addr)
        }
        return outcomes
    }

    /** Bind one specific address (also used to prove the refusals). The same gates as [refresh] apply. */
    @Synchronized fun bind(addr: String): BindOutcome {
        val refusal = refusalFor(addr)
        if (refusal != null) return BindOutcome(addr, refusal, null)
        return try {
            val ch = ServerSocketChannel.open()
            ch.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            ch.bind(InetSocketAddress(InetAddress.getByName(addr), port))
            val t = Thread({ acceptLoop(ch) }, "asom-mesh-accept-$addr").also { it.isDaemon = true }
            val b = Bound(addr, ch, t)
            bound += b
            t.start()
            BindOutcome(addr, null, (ch.localAddress as InetSocketAddress).port)
        } catch (_: IOException) {
            BindOutcome(addr, BindRefusal.BIND_FAILED, null)
        }
    }

    private fun refusalFor(addr: String): BindRefusal? {
        val t = addr.lowercase()
        if (t == "0.0.0.0" || t == "::" || t == "0:0:0:0:0:0:0:0") return BindRefusal.WILDCARD
        val loop = t.startsWith("127.") || t == "::1"
        if (loop) return if (LoopbackPolicy.allowed()) null else BindRefusal.LOOPBACK_WITHOUT_TEST_POLICY
        val d = DestinationEligibility.check(t, 1, EndpointSource.USER, overlaySelected = true, policy = LoopbackPolicy.addrPolicy())
        return if (d == Destination.Eligible) null else BindRefusal.NOT_ELIGIBLE
    }

    private fun acceptLoop(ch: ServerSocketChannel) {
        while (ch.isOpen) {
            val s = try {
                ch.accept()
            } catch (_: IOException) {
                return
            }
            // A listener that was closed (fingerprint change, stop) hands nothing on, even for a connection the kernel had already queued.
            if (bound.none { it.channel === ch }) {
                try { s.close() } catch (_: IOException) { /* closing */ }
                return
            }
            val remote = (s.remoteAddress as? InetSocketAddress)?.address?.hostAddress?.substringBefore('%')
            val ok = remote != null && DestinationEligibility.check(remote, 1, EndpointSource.HELLO, overlaySelected = true, policy = LoopbackPolicy.addrPolicy()) == Destination.Eligible
            if (!ok) {
                try { s.close() } catch (_: IOException) { /* nothing more to do */ }
                continue
            }
            onAccept(s)
        }
    }

    @Synchronized fun stop() {
        running.set(false)
        closeAll()
    }

    private fun closeAll() { bound.toList().forEach { close(it) } }

    private fun close(b: Bound) {
        bound.remove(b)
        try { b.channel.close() } catch (_: IOException) { /* already closed */ }
    }
}

/** The ledger side of a dial, supplied by the node: [intent] is written BEFORE any connect and may throw (fail closed). */
interface DialRows {
    @Throws(xyz.mdhv.asom.mesh.ledger.LedgerWriteException::class)
    fun intent(peer: Pin, destAddr: String, source: EndpointSource, path: DialPath)

    fun outcome(peer: Pin, destAddr: String, code: String, handshakeBytes: Long? = null)
}

enum class DialPath(val connectBudgetMs: Int) { LAN(1_500), OVERLAY(3_000) }

sealed interface DialResult {
    /** A TCP connection whose local address passed the check, ready for the TLS handshake. */
    class Connected(val channel: SocketChannel) : DialResult

    /** Nothing was sent and, for the eligibility and authorisation codes, nothing was written. */
    class Refused(val code: String) : DialResult
}

/**
 * The dialer's gates, in order: (1) destination eligibility for EVERY endpoint source, (2) `authorizeOutbound == Allow`, (3) the DIAL intent
 * row is durable (a throw means no connect: `LEDGER_UNAVAILABLE`), (4) connect within the budget (LAN 1.5 s, overlay 3 s), (5) the local address
 * is one of the eligible local addresses (checked after connect and before TLS), (6) the outcome row. TLS is the caller's next step.
 */
class MeshDialer(
    private val registry: PeerRegistry,
    private val eligibleLocal: () -> List<String>,
    private val rows: DialRows,
) {
    fun dial(peer: Pin, addr: String, port: Int, source: EndpointSource, path: DialPath): DialResult {
        val overlay = path == DialPath.OVERLAY
        when (val d = DestinationEligibility.check(addr, port, source, overlaySelected = overlay, policy = LoopbackPolicy.addrPolicy())) {
            is Destination.Refused -> return DialResult.Refused("DEST_" + d.code)
            Destination.Eligible -> Unit
        }
        if (registry.authorizeOutbound(peer) !is OutboundDecision.Allow) return DialResult.Refused("NOT_AUTHORIZED")
        try {
            rows.intent(peer, addr, source, path)
        } catch (_: xyz.mdhv.asom.mesh.ledger.LedgerWriteException) {
            return DialResult.Refused("LEDGER_UNAVAILABLE")
        }
        val ch = try {
            SocketChannel.open().also { c ->
                c.socket().connect(InetSocketAddress(InetAddress.getByName(addr), port), path.connectBudgetMs)
            }
        } catch (e: java.net.SocketTimeoutException) {
            rows.outcome(peer, addr, "timeout")
            return DialResult.Refused("TIMEOUT")
        } catch (e: IOException) {
            rows.outcome(peer, addr, "unreachable")
            return DialResult.Refused("UNREACHABLE")
        }
        val local = (ch.localAddress as? InetSocketAddress)?.address?.hostAddress?.substringBefore('%')
        if (local == null || !DestinationEligibility.localAddressAllowed(local, eligibleLocal())) {
            try { ch.close() } catch (_: IOException) { /* closing */ }
            rows.outcome(peer, addr, "local-address-ineligible")
            return DialResult.Refused("LOCAL_ADDRESS_INELIGIBLE")
        }
        return DialResult.Connected(ch)
    }
}
