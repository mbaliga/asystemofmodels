package xyz.mdhv.asom.mesh.testkit

import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.util.SplittableRandom
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.mesh.integration.DialOutcomes
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.node.ReasonToken
import xyz.mdhv.asom.mesh.tls.HostileCerts
import xyz.mdhv.asom.mesh.tls.Hostile
import xyz.mdhv.asom.mesh.tls.HostileChain
import xyz.mdhv.asom.mesh.tls.HostileContext
import xyz.mdhv.asom.mesh.tls.HostileSpec
import xyz.mdhv.asom.mesh.tls.Loop
import xyz.mdhv.asom.mesh.tls.MeshTlsRefusal
import xyz.mdhv.asom.mesh.tls.RawHello
import xyz.mdhv.asom.mesh.tls.RecordTap
import xyz.mdhv.asom.mesh.tls.SocketNet
import xyz.mdhv.asom.mesh.tls.TestNode
import xyz.mdhv.asom.mesh.trust.ChainReject
import xyz.mdhv.asom.mesh.trust.PairingCeremony
import xyz.mdhv.asom.mesh.trust.PeerClass
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.Scope

/**
 * W08 (LAB_SPEC 7.4), live through the NODE FACADE in BOTH roles, on loopback only (test policy). The honest side is a real [xyz.mdhv.asom.mesh.node.MeshNode]
 * (its listener when the hostile node is the TLS client, its dialer when it is the TLS server); the hostile side is the HostileKit. Expected: no bad chain is ever
 * accepted, no honest ClientHello carries `pre_shared_key` or `early_data`, every refusal is typed (and counted in the `INBOUND_REFUSED` row when it was inbound),
 * and every dial that opened a socket has its DIAL intent and outcome rows. Evidence label: LAB, oracle: self, NOT DEVICE EVIDENCE.
 */
class W08Server(private val say: (String) -> Unit = ::println) {
    /** A typed expectation about the honest side's refusal. */
    private class E(val refusal: MeshTlsRefusal, val chain: ChainReject? = null) {
        fun matches(r: String, c: String?) = r == refusal.name && (chain == null || c == chain.name)
        override fun toString() = "$refusal${chain?.let { "/$it" } ?: ""}"
    }

    val cases = AtomicInteger()
    val acceptedBadChains = AtomicInteger()
    val honestClientHellos = AtomicInteger()
    val honestPskClientHellos = AtomicInteger()
    val hostilePskClientHellos = AtomicInteger()
    val hostileEarlyDataClientHellos = AtomicInteger()
    val refusalRows = AtomicInteger()
    val dialRowPairs = AtomicInteger()
    val exercised: MutableSet<String> = TreeSet()
    val refusals: MutableMap<String, Int> = TreeMap()
    val failures = ArrayList<String>()
    private val rnd = SplittableRandom(808)
    private val now get() = TestNode.NOW.epochSecond
    private val jdk = Runtime.version().feature()

    private fun fail(msg: String) { failures += msg; say("W08-FAIL | $msg") }

    private fun pair(honest: KitNode, p: Pin) {
        val c = PairingCeremony(p, "hostile-test", "linux", PeerClass.OWN, ByteArray(32) { 5 }, setOf(Scope.INFER, Scope.STATE))
        c.localApprove(); c.remoteApprove()
        honest.node.registry.commitPairing(c, System.currentTimeMillis())
        honest.node.setRoute(p, true)
    }

    private fun newHonest() = NodeKit.build("honest", handshakeLimits = false, tickMs = 100)

    private fun record(kind: String, role: String, label: String, outcome: String) {
        cases.incrementAndGet()
        exercised += "$kind/$role"
        say("W08-case | jdk $jdk | $kind | $role | $label | $outcome")
    }

    // ------------------------------------------------------------------------------------------- the honest node is the LISTENER (hostile client)

    private fun lenderCase(kind: String, label: String, allowed: List<E>, spec: (TestNode, TestNode) -> HostileSpec, tweak: (KitNode, Pin) -> Unit = { _, _ -> }) {
        val honest = newHonest()
        try {
            val hn = TestNode.fresh("hostile-client")
            val stranger = TestNode.fresh("stranger")
            pair(honest, hn.pin)
            tweak(honest, hn.pin)
            val ch = SocketChannel.open(InetSocketAddress(Loop.ADDRESS, honest.node.boundPorts.single()))
            val tap = RecordTap(SocketNet(ch))
            val s = spec(hn, stranger)
            Hostile.run(tap, client = true, spec = s)
            hostilePskClientHellos.addAndGet(tap.pskClientHellos)
            hostileEarlyDataClientHellos.addAndGet(tap.earlyDataClientHellos)
            val end = System.currentTimeMillis() + 15_000
            while (honest.node.inboundRefusals.isEmpty() && honest.node.sessions.openSessions().isEmpty() && System.currentTimeMillis() < end) Thread.sleep(5)
            if (honest.node.sessions.openSessions().isNotEmpty() || honest.node.inboundRefusals.isEmpty()) {
                acceptedBadChains.incrementAndGet()
                fail("$kind/lender $label: the honest listener did not refuse (sessions=${honest.node.sessions.openSessions().size})")
                return
            }
            val r = honest.node.inboundRefusals.first()
            refusals.merge(r.refusal, 1, Int::plus)
            if (allowed.none { it.matches(r.refusal, r.chainReject) }) fail("$kind/lender $label: refused ${r.refusal}/${r.chainReject}, allowed ${allowed.joinToString(" or ")}")
            // the refusal is a network event: it has its (counted) INBOUND_REFUSED row
            honest.node.sessions.inboundRefused.flush(force = true)
            val row = honest.rows!!.rows.lastOrNull { it.meshKind == MeshKind.INBOUND_REFUSED }
            if (row == null || row.meshCode != "refused:1") fail("$kind/lender $label: no counted INBOUND_REFUSED row (${honest.rows!!.rows.map { it.meshKind }})") else refusalRows.incrementAndGet()
            record(kind, "LENDER", label, "refused ${r.refusal}${r.chainReject?.let { "/$it" } ?: ""}")
        } finally {
            honest.node.close()
        }
    }

    // ------------------------------------------------------------------------------------------- the honest node is the DIALER (hostile server)

    private fun requesterCase(kind: String, label: String, allowedRefusals: List<E>, spec: (TestNode, TestNode) -> HostileSpec, tweak: (KitNode, Pin) -> Unit = { _, _ -> }, expectNoSocket: Boolean = false) {
        val honest = newHonest()
        val hn = TestNode.fresh("hostile-server")
        val stranger = TestNode.fresh("stranger")
        ServerSocketChannel.open().use { server ->
            server.bind(InetSocketAddress(Loop.ADDRESS, 0))
            try {
                pair(honest, hn.pin)
                tweak(honest, hn.pin)
                honest.node.addUserEndpoint(hn.pin, "127.0.0.1", (server.localAddress as InetSocketAddress).port)
                var tap: RecordTap? = null
                val t = Thread {
                    try {
                        server.configureBlocking(true)
                        val ch = server.accept()
                        tap = RecordTap(SocketNet(ch))
                        Hostile.run(tap!!, client = false, spec = spec(hn, stranger))
                    } catch (_: Exception) {
                    }
                }.also { it.isDaemon = true; it.start() }
                val r = honest.node.sessionTo(hn.pin, ReasonToken.USER_ACTION)
                if (expectNoSocket) {
                    server.close()
                    t.join(2_000)
                    if (r.session != null || tap != null) { acceptedBadChains.incrementAndGet(); fail("$kind/requester $label: a socket was opened or a session made (${r.code})") }
                    else if (r.code != "NOT_AUTHORIZED") fail("$kind/requester $label: expected NOT_AUTHORIZED, got ${r.code}")
                    else if (honest.rows!!.rows.any { it.meshKind == MeshKind.DIAL }) fail("$kind/requester $label: a DIAL row was written for a refused authorisation")
                    else record(kind, "REQUESTER", label, "NOT_AUTHORIZED, no DIAL row, no socket")
                    return
                }
                t.join(10_000)
                tap?.let {
                    honestClientHellos.addAndGet(it.clientHellos.size)
                    honestPskClientHellos.addAndGet(it.pskClientHellos)
                    if (it.earlyDataClientHellos > 0) fail("$kind/requester $label: the honest dialler sent early_data")
                }
                if (r.session != null && r.session.established) { acceptedBadChains.incrementAndGet(); fail("$kind/requester $label: the honest dialler established a session with a hostile server"); return }
                val allowedCodes = allowedRefusals.map { DialOutcomes.of(it.refusal) }.toSet()
                if (r.code !in allowedCodes) fail("$kind/requester $label: dial code ${r.code}, allowed $allowedCodes (${allowedRefusals.joinToString(" or ")})")
                val dial = honest.rows!!.rows.filter { it.meshKind == MeshKind.DIAL }
                if (dial.size != 2 || dial[0].phase != xyz.mdhv.asom.contract.Phase.INTENT || dial[1].meshCode != r.code) fail("$kind/requester $label: DIAL rows ${dial.map { it.phase to it.meshCode }}, expected intent then outcome ${r.code}") else dialRowPairs.incrementAndGet()
                refusals.merge(r.code, 1, Int::plus)
                record(kind, "REQUESTER", label, "dial ${r.code}")
            } finally {
                honest.node.close()
            }
        }
    }

    private fun chainRejected(c: ChainReject) = E(MeshTlsRefusal.PEER_CHAIN_REJECTED, c)

    private fun defect(kind: String, build: (TestNode) -> HostileChain, code: ChainReject, serverAlt: List<E> = emptyList(), clientAlt: List<E> = emptyList()) {
        requesterCase(kind, "hostile server chain", listOf(chainRejected(code)) + serverAlt, { h, _ -> HostileSpec(build(h)) })
        lenderCase(kind, "hostile client chain", listOf(chainRejected(code)) + clientAlt, { h, _ -> HostileSpec(build(h)) })
    }

    /** Runs the suite for [role] (`lender`, `requester` or `both`). The honest side is the node facade; true when nothing failed. */
    fun run(role: String): Boolean {
        require(LoopbackPolicy.allowed()) { "W08ServerMain is TEST-ONLY: start it with -D${LoopbackPolicy.FLAG}=true" }
        val lender = role == "lender" || role == "both"
        val requester = role == "requester" || role == "both"
        val hs = E(MeshTlsRefusal.PEER_ALERT)
        if (requester) {
            requesterCase("WRONG_CHAIN", "valid chain, other pin", listOf(chainRejected(ChainReject.PIN_MISMATCH)), { _, st -> HostileSpec(HostileCerts.unpaired(st)) })
            requesterCase("WRONG_CHAIN", "leaf of one node under another node cert", listOf(chainRejected(ChainReject.ISSUER_MISMATCH)), { h, st -> HostileSpec(HostileCerts.mismatchedPair(h, st)) })
            requesterCase("WRONG_CHAIN", "leaf only", listOf(chainRejected(ChainReject.CHAIN_LENGTH)), { h, _ -> HostileSpec(HostileCerts.leafOnly(h)) })
            requesterCase("MISSING_CHAIN", "server with nothing to present", listOf(hs, E(MeshTlsRefusal.PEER_CLOSED)), { _, _ -> HostileSpec(HostileCerts.nothing()) })
            requesterCase("REVOKED_PIN", "dialler's registry says REVOKED", emptyList(), { h, _ -> HostileSpec(HostileCerts.honest(h)) }, { n, p -> n.node.revokePeer(p) }, expectNoSocket = true)
            requesterCase("SUSPENDED_PIN", "dialler's registry says SUSPENDED", emptyList(), { h, _ -> HostileSpec(HostileCerts.honest(h)) }, { n, p -> n.node.pausePeer(p) }, expectNoSocket = true)
            requesterCase("WRONG_ALPN", "server speaks h2 only", listOf(hs), { h, _ -> HostileSpec(HostileCerts.honest(h), alpn = arrayOf("h2")) })
            requesterCase("NO_ALPN", "server selects no ALPN", listOf(E(MeshTlsRefusal.ALPN_MISSING)), { h, _ -> HostileSpec(HostileCerts.honest(h), alpn = null) })
            requesterCase("TLS12_ONLY", "server only speaks TLS 1.2", listOf(hs), { h, _ -> HostileSpec(HostileCerts.honest(h), protocols = arrayOf("TLSv1.2")) })
        }
        if (lender) {
            lenderCase("WRONG_CHAIN", "valid chain, unknown pin", listOf(chainRejected(ChainReject.PIN_UNKNOWN)), { _, st -> HostileSpec(HostileCerts.unpaired(st)) })
            lenderCase("WRONG_CHAIN", "leaf of one node under another node cert", listOf(chainRejected(ChainReject.ISSUER_MISMATCH)), { h, st -> HostileSpec(HostileCerts.mismatchedPair(h, st)) })
            lenderCase("WRONG_CHAIN", "leaf only", listOf(chainRejected(ChainReject.CHAIN_LENGTH)), { h, _ -> HostileSpec(HostileCerts.leafOnly(h)) })
            lenderCase("MISSING_CHAIN", "client with nothing to present", listOf(E(MeshTlsRefusal.PEER_CERTIFICATE_MISSING)), { _, _ -> HostileSpec(HostileCerts.nothing()) })
            lenderCase("NO_CLIENT_CERT", "client with no key manager at all", listOf(E(MeshTlsRefusal.PEER_CERTIFICATE_MISSING)), { _, _ -> HostileSpec(HostileCerts.nothing(), noKeyManager = true) })
            lenderCase("REVOKED_PIN", "listener's registry says REVOKED", listOf(chainRejected(ChainReject.PIN_REVOKED)), { h, _ -> HostileSpec(HostileCerts.honest(h)) }, { n, p -> n.node.revokePeer(p) })
            lenderCase("SUSPENDED_PIN", "listener's registry says SUSPENDED", listOf(chainRejected(ChainReject.PIN_SUSPENDED)), { h, _ -> HostileSpec(HostileCerts.honest(h)) }, { n, p -> n.node.pausePeer(p) })
            lenderCase("WRONG_ALPN", "client offers h2 only", listOf(E(MeshTlsRefusal.ALPN_MISMATCH)), { h, _ -> HostileSpec(HostileCerts.honest(h), alpn = arrayOf("h2")) })
            lenderCase("NO_ALPN", "client offers no ALPN", listOf(E(MeshTlsRefusal.ALPN_MISSING)), { h, _ -> HostileSpec(HostileCerts.honest(h), alpn = null) })
            lenderCase("TLS12_ONLY", "client only speaks TLS 1.2", listOf(E(MeshTlsRefusal.PROTOCOL_VERSION)), { h, _ -> HostileSpec(HostileCerts.honest(h), protocols = arrayOf("TLSv1.2")) })
        }
        // certificate faults, each in the roles asked for
        fun faults(r: (String, (TestNode) -> HostileChain, ChainReject, List<E>, List<E>) -> Unit) {
            r("CA_LEAF", { HostileCerts.caLeaf(it, rnd, now) }, ChainReject.LEAF_IS_CA, emptyList(), emptyList())
            r("P384_KEY", { HostileCerts.p384Leaf(it, rnd, now) }, ChainReject.KEY_UNSUPPORTED, emptyList(), emptyList())
            r("RSA_KEY", { HostileCerts.rsaLeaf(it, rnd, now) }, ChainReject.KEY_UNSUPPORTED, listOf(hs), listOf(E(MeshTlsRefusal.PEER_CERTIFICATE_MISSING)))
            r("SHA1_SIGNATURE", { HostileCerts.sha1Leaf(it, rnd, now) }, ChainReject.SIG_ALG_UNSUPPORTED, emptyList(), emptyList())
            r("EXPIRED_LEAF", { HostileCerts.expiredLeaf(it, rnd, now) }, ChainReject.CLOCK_SKEW, emptyList(), emptyList())
            val other = TestNode.fresh("other-nik")
            r("LEAF_SIGNED_BY_OTHER_NIK", { HostileCerts.leafSignedByOtherKey(it, other, rnd, now) }, ChainReject.BAD_SIGNATURE, emptyList(), emptyList())
        }
        faults { kind, build, code, sAlt, cAlt ->
            if (requester) requesterCase(kind, "hostile server chain", listOf(chainRejected(code)) + sAlt, { h, _ -> HostileSpec(build(h)) })
            if (lender) lenderCase(kind, "hostile client chain", listOf(chainRejected(code)) + cAlt, { h, _ -> HostileSpec(build(h)) })
        }
        if (lender) resumptionAndEarlyDataAsListener()
        if (requester) resumptionAndEarlyDataAsDialler()
        return summary(lender, requester)
    }

    /** A hostile client comes back with a session ticket (PSK) and with early data: the honest listener resumes nothing and accepts no early data. */
    private fun resumptionAndEarlyDataAsListener() {
        val honest = newHonest()
        try {
            val hn = TestNode.fresh("hostile-resumer")
            pair(honest, hn.pin)
            val ctx = HostileContext(HostileCerts.honest(hn))
            val taps = ArrayList<RecordTap>()
            repeat(2) {
                val ch = SocketChannel.open(InetSocketAddress(Loop.ADDRESS, honest.node.boundPorts.single()))
                val tap = RecordTap(SocketNet(ch))
                taps += tap
                Hostile.run(tap, client = true, spec = HostileSpec(HostileCerts.honest(hn), peerHost = "127.0.0.1", context = ctx))
            }
            val second = taps[1]
            hostilePskClientHellos.addAndGet(second.pskClientHellos)
            if (second.pskClientHellos < 1) fail("RESUMPTION_ATTEMPT/lender: the tap never saw the hostile pre_shared_key")
            if (second.serverHellos.any { it.hasPsk }) fail("RESUMPTION_ATTEMPT/lender: the honest listener resumed a session")
            record("RESUMPTION_ATTEMPT", "LENDER", "ClientHello with pre_shared_key", "not resumed: full handshake, ServerHello without pre_shared_key")
            // early data: a hand-built ClientHello with early_data and a bogus PSK, then an early record
            val hello = RawHello(earlyData = true, pskIdentity = ByteArray(16) { (it * 3).toByte() }, seed = 31).record()
            val ch = SocketChannel.open(InetSocketAddress(Loop.ADDRESS, honest.node.boundPorts.single()))
            val tap = RecordTap(SocketNet(ch))
            tap.write(ByteBuffer.wrap(hello), 5_000)
            tap.write(ByteBuffer.wrap(byteArrayOf(23, 3, 3, 0, 40) + ByteArray(40) { 1 }), 5_000)
            val buf = ByteBuffer.allocate(8192)
            val end = System.nanoTime() + 2_000_000_000L
            while (tap.serverHellos.isEmpty() && System.nanoTime() < end) {
                buf.clear()
                val n = try { tap.read(buf, 300) } catch (_: java.net.SocketTimeoutException) { continue } catch (_: java.io.IOException) { break }
                if (n < 0) break
            }
            hostileEarlyDataClientHellos.addAndGet(tap.earlyDataClientHellos)
            hostilePskClientHellos.addAndGet(tap.pskClientHellos)
            tap.close()
            if (tap.earlyDataClientHellos < 1) fail("EARLY_DATA_ATTEMPT/lender: the tap never saw the hostile early_data")
            if (tap.serverHellos.any { it.hasPsk }) fail("EARLY_DATA_ATTEMPT/lender: the honest listener selected the PSK")
            record("EARLY_DATA_ATTEMPT", "LENDER", "ClientHello with early_data and a bogus PSK, then an early record", "refused; ServerHello without pre_shared_key")
        } finally {
            honest.node.close()
        }
    }

    /** The honest dialler dials a ticket-issuing hostile server three times: it never offers a PSK and never sends early_data. */
    private fun resumptionAndEarlyDataAsDialler() {
        val honest = newHonest()
        val hn = TestNode.fresh("ticket-server")
        ServerSocketChannel.open().use { server ->
            server.bind(InetSocketAddress(Loop.ADDRESS, 0))
            try {
                pair(honest, hn.pin)
                honest.node.addUserEndpoint(hn.pin, "127.0.0.1", (server.localAddress as InetSocketAddress).port)
                val ctx = HostileContext(HostileCerts.honest(hn))
                repeat(3) { i ->
                    var tap: RecordTap? = null
                    val t = Thread {
                        try {
                            val ch = server.accept()
                            tap = RecordTap(SocketNet(ch))
                            Hostile.run(tap!!, client = false, spec = HostileSpec(HostileCerts.honest(hn), context = ctx))
                        } catch (_: Exception) {
                        }
                    }.also { it.isDaemon = true; it.start() }
                    val r = honest.node.sessionTo(hn.pin, ReasonToken.USER_ACTION)
                    t.join(10_000)
                    r.session?.close()
                    honestClientHellos.addAndGet(tap?.clientHellos?.size ?: 0)
                    honestPskClientHellos.addAndGet(tap?.pskClientHellos ?: 0)
                    if ((tap?.earlyDataClientHellos ?: 0) > 0) fail("EARLY_DATA_ATTEMPT/requester: the honest dialler sent early_data (dial $i)")
                    if (tap == null || tap!!.clientHellos.isEmpty()) fail("RESUMPTION_ATTEMPT/requester: the tap saw no ClientHello of the honest dialler (dial $i, ${r.code})")
                }
                record("RESUMPTION_ATTEMPT", "REQUESTER", "ticket-issuing server dialled 3 times", "no pre_shared_key in any honest ClientHello")
                record("EARLY_DATA_ATTEMPT", "REQUESTER", "honest dialler against a ticket-issuing server", "ClientHello without early_data")
            } finally {
                honest.node.close()
            }
        }
    }

    private fun summary(lender: Boolean, requester: Boolean): Boolean {
        val kinds = listOf(
            "WRONG_CHAIN", "MISSING_CHAIN", "CA_LEAF", "P384_KEY", "RSA_KEY", "SHA1_SIGNATURE", "EXPIRED_LEAF", "LEAF_SIGNED_BY_OTHER_NIK", "NO_CLIENT_CERT", "WRONG_ALPN", "NO_ALPN",
            "RESUMPTION_ATTEMPT", "EARLY_DATA_ATTEMPT", "TLS12_ONLY", "REVOKED_PIN", "SUSPENDED_PIN",
        )
        val required = TreeSet<String>()
        for (k in kinds) {
            if (lender) required += "$k/LENDER"
            if (requester && k != "NO_CLIENT_CERT") required += "$k/REQUESTER"
        }
        val missing = required - exercised
        if (missing.isNotEmpty()) fail("kinds never exercised: $missing")
        if (acceptedBadChains.get() != 0) fail("accepted bad chains: ${acceptedBadChains.get()}")
        if (honestPskClientHellos.get() != 0) fail("an honest ClientHello carried pre_shared_key: ${honestPskClientHellos.get()}")
        if (lender && hostilePskClientHellos.get() < 1) fail("the tap never saw a hostile pre_shared_key")
        if (lender && hostileEarlyDataClientHellos.get() < 1) fail("the tap never saw a hostile early_data")
        if (requester && honestClientHellos.get() < 1) fail("the tap saw no honest ClientHello")
        say("W08-server: roles=${listOfNotNull(if (lender) "lender" else null, if (requester) "requester" else null)}; cases=${cases.get()}; accepted bad chains=${acceptedBadChains.get()}; " +
            "honest ClientHellos=${honestClientHellos.get()} with pre_shared_key=${honestPskClientHellos.get()}; hostile pre_shared_key seen=${hostilePskClientHellos.get()}, early_data seen=${hostileEarlyDataClientHellos.get()}; " +
            "counted INBOUND_REFUSED rows=${refusalRows.get()}; DIAL intent+outcome pairs=${dialRowPairs.get()}; refusals=$refusals")
        say(if (failures.isEmpty()) "W08-server: PASS" else "W08-server: FAIL (${failures.size})")
        return failures.isEmpty()
    }
}

/** `W08ServerMain [--role lender|requester|both]`: runs W08 against a real node in the role(s) given, prints one line per case and a summary, exits 1 on any failure. TEST-ONLY. */
object W08ServerMain {
    @JvmStatic fun main(args: Array<String>) {
        if (System.getProperty(LoopbackPolicy.FLAG) != "true") {
            println("REFUSED: W08ServerMain is a TEST-ONLY binary; start it with -D${LoopbackPolicy.FLAG}=true")
            exitProcess(2)
        }
        val role = args.indexOf("--role").let { if (it >= 0) args.getOrElse(it + 1) { "both" } else "both" }
        require(role in setOf("lender", "requester", "both")) { "--role is lender, requester or both" }
        exitProcess(if (W08Server().run(role)) 0 else 1)
    }
}
