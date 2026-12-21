package xyz.mdhv.asom.mesh.node

import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import xyz.mdhv.asom.mesh.ledger.NodeLedger
import xyz.mdhv.asom.mesh.net.EndpointSource
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.pairing.AbortReason
import xyz.mdhv.asom.mesh.pairing.DEvent
import xyz.mdhv.asom.mesh.pairing.DFsm
import xyz.mdhv.asom.mesh.pairing.DState
import xyz.mdhv.asom.mesh.pairing.MsgParse
import xyz.mdhv.asom.mesh.pairing.PairChallenge
import xyz.mdhv.asom.mesh.pairing.PairCommit
import xyz.mdhv.asom.mesh.pairing.PairCommitAck
import xyz.mdhv.asom.mesh.pairing.PairCrypto
import xyz.mdhv.asom.mesh.pairing.PairDecision
import xyz.mdhv.asom.mesh.pairing.PairEffect
import xyz.mdhv.asom.mesh.pairing.PairEndpoint
import xyz.mdhv.asom.mesh.pairing.PairFsmConfig
import xyz.mdhv.asom.mesh.pairing.PairHello
import xyz.mdhv.asom.mesh.pairing.PairMessages
import xyz.mdhv.asom.mesh.pairing.QrEndpoint
import xyz.mdhv.asom.mesh.pairing.QrParse
import xyz.mdhv.asom.mesh.pairing.QrPayload
import xyz.mdhv.asom.mesh.pairing.QrUri
import xyz.mdhv.asom.mesh.pairing.SEvent
import xyz.mdhv.asom.mesh.pairing.SFsm
import xyz.mdhv.asom.mesh.pairing.SState
import xyz.mdhv.asom.mesh.session.IdSource
import xyz.mdhv.asom.mesh.session.PairingChannel
import xyz.mdhv.asom.mesh.session.SessionIdClaims
import xyz.mdhv.asom.mesh.tls.TlsMeshConnection
import xyz.mdhv.asom.mesh.transport.MeshConnection
import xyz.mdhv.asom.mesh.trust.PairingCeremony
import xyz.mdhv.asom.mesh.trust.PeerClass
import xyz.mdhv.asom.mesh.trust.PeerRegistry
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.RegistryResult
import xyz.mdhv.asom.mesh.trust.Scope
import xyz.mdhv.asom.mesh.trust.StoredEndpoint
import xyz.mdhv.asom.mesh.trust.StoredEndpointSource
import xyz.mdhv.asom.mesh.wire.FrameTypes

/** What a platform shell watches while a ceremony runs. [state] is one of NEW, WINDOW_OPEN, DIALING, SHOW_SAS, AWAIT_TYPED_CODE, AWAIT_PEER, DONE, ABORTED. */
class PairingHandle internal constructor(val role: String) {
    @Volatile var state: String = "NEW"
        internal set

    /** On S: the code to read out to the owner of D (never shown on D, which asks for it to be typed). */
    @Volatile var sas: String? = null
        internal set

    @Volatile var peer: Pin? = null
        internal set

    @Volatile var detail: String? = null
        internal set
    private val done = CountDownLatch(1)

    val finished: Boolean get() = done.count == 0L

    internal fun finish(s: String, why: String? = null) {
        state = s
        detail = why
        done.countDown()
    }

    /** Waits until the ceremony ends or [timeoutMs] passes; returns [state]. */
    fun await(timeoutMs: Long): String {
        done.await(timeoutMs, TimeUnit.MILLISECONDS)
        return state
    }

    /** Waits until [state] is [target] or the ceremony ends. */
    fun awaitState(target: String, timeoutMs: Long): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            if (state == target) return true
            if (finished) return state == target
            Thread.sleep(2)
        }
        return state == target
    }
}

internal class PairingHost(
    val pin: Pin,
    val name: String,
    val platform: String,
    val keyTier: String,
    val grants: Set<Scope>,
    val clock: Clock,
    val ids: IdSource,
    val rnd: SecureRandom,
    val registry: PeerRegistry,
    val ledger: NodeLedger,
    val sessionNode: xyz.mdhv.asom.mesh.session.MeshNode,
    val decorate: (MeshConnection, String) -> MeshConnection,
    val advertised: () -> List<Pair<String, Int>>,
    val worker: ExecutorService,
    val dialPairing: (Pin, String, Int, EndpointSource) -> PairDial,
    val storeEndpoints: (Pin, List<StoredEndpoint>) -> Unit,
)

/**
 * The two pairing machines (D, the displayer, and S, the scanner) driven over [PairingChannel]s. Every machine step and every frame send runs on ONE thread
 * (a single-thread executor): a frame handed up by a channel's reader only enqueues an event, so a channel lock and the machine are never held in opposite order.
 * The machines themselves are pure ([DFsm], [SFsm]); this class turns their effects into frames, registry rows and the handle's state.
 */
internal class PairingCoordinator(private val h: PairingHost) {
    private val exec: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "asom-mesh-pairing").also { it.isDaemon = true } }
    private val dFsm = DFsm(PairFsmConfig(h.pin))
    private val sFsm = SFsm(PairFsmConfig(h.pin))

    @Volatile private var dState: DState = DState.Closed
    @Volatile private var sState: SState = SState.Idle
    @Volatile var handle: PairingHandle? = null
        private set
    private var chD: PairingChannel? = null
    private var chS: PairingChannel? = null
    private var connSeq = 0L
    private var helloPeer: Triple<Pin, String, String>? = null
    private var helloEndpoints: List<PairEndpoint> = emptyList()
    private var lastNonceD: ByteArray = ByteArray(32)
    private var sPayload: QrPayload? = null
    private var sPeerName: Pair<String, String> = "peer" to "linux"

    /** Read by the TLS verifier on any thread: is a pairing connection from an unknown pin admitted right now? */
    fun admits(nowMs: Long): Boolean = dFsm.admitsPairingConnection(dState, nowMs)

    /** Test-only (gated by the caller): the code S would show, once D holds S's opened nonce. */
    fun expectedSasForTests(): String? {
        val s = dState as? DState.AwaitDecisions ?: return null
        val reveal = s.reveal ?: return null
        return PairCrypto.sas(h.pin, s.pinS, reveal, s.nonceD)
    }

    private fun <T> onExec(block: () -> T): T = exec.submit<T> { block() }.get(30, TimeUnit.SECONDS)

    // ------------------------------------------------------------------------------------------------------------------ D

    fun open(): PairingWindow = onExec {
        val ends = h.advertised()
        check(ends.isNotEmpty()) { "NO_ENDPOINT: confirm a network and enable the mesh first" }
        val now = h.clock.nowMs()
        val secret = ByteArray(PairCrypto.SECRET_LENGTH).also { h.rnd.nextBytes(it) }
        val hd = PairingHandle("D").also { handle = it; it.state = "WINDOW_OPEN" }
        helloPeer = null
        dStep(DEvent.UserOpenWindow(secret, now))
        val payload = QrPayload(h.pin, ends.map { QrEndpoint(it.first, it.second, it.first.contains(':')) }, secret, now / 1000 + QrUri.WINDOW_SEC, h.name.codePoints().limit(32).toArray().let { String(it, 0, it.size) })
        hd.state = "WINDOW_OPEN"
        PairingWindow(QrUri.encode(payload), now + QrUri.WINDOW_SEC * 1000)
    }

    fun acceptD(tls: TlsMeshConnection, conn: MeshConnection) {
        exec.execute {
            val now = h.clock.nowMs()
            if (!dFsm.admitsPairingConnection(dState, now)) {
                runCatching { conn.close() }
                return@execute
            }
            val id = ++connSeq
            val ch = PairingChannel(h.ledger, conn, h.ids, SessionIdClaims { h.sessionNode.claimSessionId(it) })
            chD = ch
            val pinS = tls.verifiedPin
            ch.onFrame = { type, body -> exec.execute { fromS(pinS, type, body, id) } }
            Thread({ ch.runReadLoop(); exec.execute { if (chD === ch) dStep(DEvent.ConnectionLost) } }, "asom-mesh-pair-read-D").also { it.isDaemon = true; it.start() }
        }
    }

    private fun fromS(pinS: Pin, type: Int, body: ByteArray, conn: Long) {
        val now = h.clock.nowMs()
        when (type) {
            FrameTypes.PAIR_HELLO -> {
                val m = (PairMessages.parseHello(body) as? MsgParse.Ok)?.value ?: return
                helloPeer = Triple(pinS, m.name, m.platform)
                helloEndpoints = m.endpoints
                lastNonceD = ByteArray(32).also { h.rnd.nextBytes(it) }
                handle?.peer = pinS
                dStep(DEvent.HelloReceived(pinS, m.nonceS, m.proof, h.registry.statusLookup(pinS), lastNonceD, now, conn))
            }
            FrameTypes.PAIR_DECISION -> {
                val m = (PairMessages.parseDecision(body) as? MsgParse.Ok)?.value ?: return
                dStep(DEvent.RemoteDecision(m.approve, m.reveal, conn))
            }
            FrameTypes.PAIR_COMMIT_ACK -> {
                val m = (PairMessages.parseCommitAck(body) as? MsgParse.Ok)?.value ?: return
                dStep(DEvent.AckReceived(m.transcript, conn))
            }
        }
    }

    /**
     * A frame the machine wants to send after its channel has closed (the peer cancelled or dropped while this event sat in the queue) is not sent: the
     * channel's reader has already queued ConnectionLost behind it, which ends the ceremony. Throwing here would kill the pairing thread's task with the machine
     * state already advanced and the handle never finished (Windows three-nodes run 156310622314).
     */
    private fun PairingChannel?.sendOpen(type: Int, payload: ByteArray) {
        this?.sendIfOpen(type, payload)
    }

    private fun dStep(e: DEvent) {
        val before = dState
        val step = dFsm.step(dState, e)
        dState = step.state
        val ch = chD
        var challenged = false
        var wrote = false
        for (fx in step.effects) when (fx) {
            PairEffect.SendChallenge -> {
                ch.sendOpen(FrameTypes.PAIR_CHALLENGE, PairMessages.encodeChallenge(PairChallenge(lastNonceD, h.name, h.platform, h.keyTier)))
                challenged = true
            }
            is PairEffect.SendDecision -> ch.sendOpen(FrameTypes.PAIR_DECISION, PairMessages.encodeDecision(PairDecision(fx.approve, fx.reveal)))
            is PairEffect.SendCommit -> ch.sendOpen(FrameTypes.PAIR_COMMIT, PairMessages.encodeCommit(PairCommit(fx.transcript)))
            PairEffect.PromptTypedCode -> handle?.state = "AWAIT_TYPED_CODE"
            PairEffect.WritePairedRow -> wrote = true
            PairEffect.Done -> { handle?.finish("DONE"); ch?.close() }
            is PairEffect.Abort -> { handle?.finish("ABORTED", fx.reason.name); ch?.close() }
            else -> Unit
        }
        if (challenged) dStep(DEvent.ChallengeSent)
        if (wrote) {
            val c = before as? DState.AwaitDecisions
            val committing = dState as? DState.Committing
            val peer = helloPeer
            val ok = peer != null && committing != null && commit(peer.first, peer.second, peer.third, PairCrypto.transcript(h.pin, committing.pinS, committing.nonceS, committing.nonceD))
            if (ok) {
                h.storeEndpoints(peer!!.first, helloEndpoints.map { StoredEndpoint(it.addr, it.port, it.via, StoredEndpointSource.HELLO, null) })
                dStep(DEvent.RowDurable(h.clock.nowMs()))
            } else {
                dStep(DEvent.RowWriteFailed)
            }
            @Suppress("UNUSED_VARIABLE") val unused = c
        }
    }

    private fun commit(peer: Pin, name: String, platform: String, transcript: ByteArray): Boolean {
        val c = PairingCeremony(peer, name, platform, PeerClass.OWN, transcript, h.grants)
        c.localApprove()
        c.remoteApprove()
        return h.registry.commitPairing(c, h.clock.nowMs()) is RegistryResult.Changed
    }

    // ------------------------------------------------------------------------------------------------------------------ S

    fun join(qr: String): PairingHandle = onExec {
        val hs = PairingHandle("S").also { handle = it; it.state = "DIALING" }
        val now = h.clock.nowMs()
        val parsed = QrUri.parse(qr, now / 1000, LoopbackPolicy.addrPolicy())
        if (parsed is QrParse.Ok) {
            sPayload = parsed.payload
            hs.peer = parsed.payload.pinD
        }
        sState = SState.Idle
        sStep(SEvent.Scanned(parsed))
        if (sState is SState.ConfirmConnect) sStep(SEvent.UserConfirmConnect(true, now))
        hs
    }

    private fun sStep(e: SEvent) {
        val step = sFsm.step(sState, e)
        sState = step.state
        val ch = chS
        var wrote = false
        for (fx in step.effects) when (fx) {
            is PairEffect.ScanRejected -> handle?.finish("ABORTED", "QR_" + fx.code.name)
            is PairEffect.Dial -> dialS(fx.endpoint)
            is PairEffect.SendHello -> chS.sendOpen(
                FrameTypes.PAIR_HELLO,
                PairMessages.encodeHello(PairHello(fx.nonceS, fx.proof, h.name, h.platform, h.keyTier, h.advertised().take(4).map { PairEndpoint(it.first, it.second, "lan") })),
            )
            is PairEffect.ShowConsent -> handle?.let { it.sas = fx.sas; it.state = "SHOW_SAS" }
            is PairEffect.SendDecision -> ch.sendOpen(FrameTypes.PAIR_DECISION, PairMessages.encodeDecision(PairDecision(fx.approve, fx.reveal)))
            is PairEffect.SendAck -> ch.sendOpen(FrameTypes.PAIR_COMMIT_ACK, PairMessages.encodeCommitAck(PairCommitAck(fx.transcript)))
            PairEffect.WritePairedRow -> wrote = true
            PairEffect.Done -> { handle?.finish("DONE"); ch?.close() }
            is PairEffect.Abort -> { handle?.finish("ABORTED", fx.reason.name); ch?.close() }
            else -> Unit
        }
        if (wrote) {
            val w = sState as? SState.Writing
            val p = sPayload
            val ok = w != null && p != null && commit(p.pinD, sPeerName.first, sPeerName.second, w.transcript)
            if (ok) {
                h.storeEndpoints(p!!.pinD, p.endpoints.map { StoredEndpoint(it.addr, it.port, "lan", StoredEndpointSource.QR, null) })
                sStep(SEvent.RowDurable)
            } else {
                sStep(SEvent.RowWriteFailed)
            }
        }
    }

    private fun dialS(ep: QrEndpoint) {
        val p = sPayload ?: return
        val r = h.dialPairing(p.pinD, ep.addr, ep.port, EndpointSource.QR)
        val conn = r.conn
        if (conn == null || r.presented == null || r.report == null) {
            sStep(SEvent.DialResult(null, ByteArray(32), h.clock.nowMs()))
            return
        }
        val ch = PairingChannel(h.ledger, conn, h.ids, SessionIdClaims { h.sessionNode.claimSessionId(it) }, r.report.sessionId, r.report.handshakeRecorded)
        chS = ch
        ch.onFrame = { type, body -> exec.execute { fromD(type, body) } }
        Thread({ ch.runReadLoop(); exec.execute { if (chS === ch) sStep(SEvent.ConnectionLost) } }, "asom-mesh-pair-read-S").also { it.isDaemon = true; it.start() }
        val nonceS = ByteArray(32).also { h.rnd.nextBytes(it) }
        sStep(SEvent.DialResult(r.presented, nonceS, h.clock.nowMs()))
    }

    private fun fromD(type: Int, body: ByteArray) {
        val now = h.clock.nowMs()
        when (type) {
            FrameTypes.PAIR_CHALLENGE -> {
                val m = (PairMessages.parseChallenge(body) as? MsgParse.Ok)?.value ?: return
                sPeerName = m.name to m.platform
                sStep(SEvent.ChallengeReceived(m.nonceD, now))
            }
            FrameTypes.PAIR_DECISION -> {
                val m = (PairMessages.parseDecision(body) as? MsgParse.Ok)?.value ?: return
                sStep(SEvent.RemoteDecision(m.approve))
            }
            FrameTypes.PAIR_COMMIT -> {
                val m = (PairMessages.parseCommit(body) as? MsgParse.Ok)?.value ?: return
                sStep(SEvent.CommitReceived(m.transcript))
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------ user acts and timers

    fun approve(typedSas: String?, approve: Boolean) {
        onExec {
            when (handle?.role) {
                "D" -> dStep(DEvent.LocalDecision(approve, typedSas?.replace(" ", "")))
                "S" -> sStep(SEvent.LocalDecision(approve))
                else -> Unit
            }
        }
    }

    fun cancel() {
        runCatching {
            onExec {
                if (dState !is DState.Closed) dStep(DEvent.UserCancel)
                if (sState !is SState.Idle && sState !is SState.Done && sState !is SState.Failed) sStep(SEvent.UserCancel)
                chD?.close()
                chS?.close()
                handle?.let { if (!it.finished) it.finish("ABORTED", "CANCELLED") }
            }
        }
    }

    /** Local timers only (the 120 s window, the decision and acknowledgement deadlines). Never sends anything on its own. */
    fun tick(nowMs: Long) {
        if (dState is DState.Closed && (sState is SState.Idle || sState is SState.Done || sState is SState.Failed)) return
        exec.execute {
            if (dState !is DState.Closed) dStep(DEvent.Tick(nowMs))
            if (sState !is SState.Idle && sState !is SState.Done && sState !is SState.Failed) sStep(SEvent.Tick(nowMs))
            val hd = handle
            if (hd != null && !hd.finished && hd.role == "D" && dState is DState.Closed && hd.state == "WINDOW_OPEN") hd.finish("ABORTED", AbortReason.WINDOW_EXPIRED.name)
        }
    }
}
