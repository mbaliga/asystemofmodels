package xyz.mdhv.asom.mesh.session

import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs
import xyz.mdhv.asom.mesh.ledger.MeshKind
import xyz.mdhv.asom.mesh.policy.Quiescence
import xyz.mdhv.asom.mesh.policy.StateBuilder
import xyz.mdhv.asom.mesh.transport.MeshConnection
import xyz.mdhv.asom.mesh.trust.AuthDecision
import xyz.mdhv.asom.mesh.trust.GoawayReason as RegistryGoaway
import xyz.mdhv.asom.mesh.trust.NetworkEvent
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.SessionDecision
import xyz.mdhv.asom.mesh.wire.Cancel
import xyz.mdhv.asom.mesh.wire.GoAway
import xyz.mdhv.asom.mesh.wire.GoAwayReason
import xyz.mdhv.asom.mesh.wire.Handshake
import xyz.mdhv.asom.mesh.wire.HelloAck
import xyz.mdhv.asom.mesh.wire.AckDecision
import xyz.mdhv.asom.mesh.wire.Hello
import xyz.mdhv.asom.mesh.wire.HelloDecision
import xyz.mdhv.asom.mesh.wire.Inbound
import xyz.mdhv.asom.mesh.wire.InferAccept
import xyz.mdhv.asom.mesh.wire.InferBody
import xyz.mdhv.asom.mesh.wire.InferChunk
import xyz.mdhv.asom.mesh.wire.InferDecline
import xyz.mdhv.asom.mesh.wire.InferEnd
import xyz.mdhv.asom.mesh.wire.InferHead
import xyz.mdhv.asom.mesh.wire.InferOffer
import xyz.mdhv.asom.mesh.wire.Limits
import xyz.mdhv.asom.mesh.wire.ManifestMsg
import xyz.mdhv.asom.mesh.wire.ManifestReq
import xyz.mdhv.asom.mesh.wire.MeshError
import xyz.mdhv.asom.mesh.wire.Message
import xyz.mdhv.asom.mesh.wire.MessageCodec
import xyz.mdhv.asom.mesh.wire.Parsed
import xyz.mdhv.asom.mesh.wire.PeerError
import xyz.mdhv.asom.mesh.wire.PeerRole
import xyz.mdhv.asom.mesh.wire.RawFrame
import xyz.mdhv.asom.mesh.wire.RevokeNotice
import xyz.mdhv.asom.mesh.wire.Scope
import xyz.mdhv.asom.mesh.wire.StateMsg
import xyz.mdhv.asom.mesh.wire.StateReq
import xyz.mdhv.asom.mesh.wire.St
import xyz.mdhv.asom.mesh.wire.WireRefusal

/** Callbacks the host may want. Every one is invoked after the rows it depends on are durable. */
interface SessionListener {
    fun onEstablished() {}

    fun onGoAway(reason: GoAwayReason) {}

    fun onRevokeNotice() {}

    fun onClosed() {}

    /** The endpoints the peer announced in its verified HELLO or HELLO_ACK, in wire form. The host judges them (destination eligibility) before it keeps any. */
    fun onPeerEndpoints(endpoints: List<xyz.mdhv.asom.mesh.wire.Endpoint>) {}

    companion object {
        val NONE: SessionListener = object : SessionListener {}
    }
}

/**
 * One peer session over a [MeshConnection], in either TLS role: the TLS client is the requester (it sends HELLO, offers, asks for state and manifests) and
 * the TLS server is the lender (LAB_SPEC 7.2 fixes the direction of every frame). Everything is single-threaded in effect: every entry point holds the
 * session lock, and the engine and the transport are driven by the host through [pumpAvailable], [onBytes] and [advance].
 *
 * Durable before: a per-frame row is appended (force included) before the frame's first byte is handed to the transport, and a received frame's row is
 * appended before any reply (LAB_SPEC 7.6). A control-row failure runs FC-2: nothing further is sent, the connection is closed, the SESSION close row is
 * attempted.
 */
class Session private constructor(
    internal val node: MeshNode,
    conn: MeshConnection,
    val peer: Pin,
    sessionId: String,
    handshakeRecorded: Long,
    peerPath: xyz.mdhv.asom.mesh.ledger.PeerPath?,
) {
    internal enum class Phase { NEW, AWAIT_HELLO, HELLO_SENT, ESTABLISHED, CLOSED }

    /**
     * FAIR on purpose: the lender's ticker holds this lock across `engine.next()` (which may block while an engine waits for its first token) and re-enters it at once;
     * an unfair monitor lets that thread starve the reader that carries a `CANCEL` for the whole wait (measured: the reader waited 400 to 950 ms, and a cancelled
     * attempt still ran to its end). A fair lock hands the lock to the longest waiter, so a frame is read between two engine steps.
     */
    private val lock = ReentrantLock(true)
    val role: PeerRole = conn.role
    internal val wire = Wire(conn)
    internal val rows = SessionRows(node.ledger, sessionId, if (conn.role == PeerRole.TLS_CLIENT) sessionId else null, peer.nodeTag, peerPath, wire, handshakeRecorded) { failClosedNow() }
    @Volatile
    internal var phase: Phase = if (role == PeerRole.TLS_SERVER) Phase.AWAIT_HELLO else Phase.NEW
        private set
    internal val lender = LenderSide(this)
    internal val requester = RequesterSide(this)
    private val usedStreams = HashSet<Long>()
    private var failClosedDone = false
    private var frameSkipped = false
    private val earlyExtensions = ArrayList<Long>()
    private val startedAt = node.ledger.now()
    private var establishedAt = 0L

    /** The node-clock time the last frame of any kind arrived on this session (its start before the first). The requester's silent-peer bound reads it ([RequesterSide.expire]). */
    @Volatile
    internal var lastInboundAt: Long = startedAt
        private set
    private val posted = AtomicReference<PostedGoAway?>(null)

    /** The last moment a stream was open or an ACCEPTED frame of a stream (not of stream 0) moved either way: the idle timer runs from here (trust.md 3.3, ERRATA ERR-PI-3, ERR-FX2-1). */
    internal var lastStreamActivity = 0L
        private set

    var listener: SessionListener = SessionListener.NONE

    /** What the lender granted us (requester role), from `HELLO_ACK`. */
    var granted: Set<Scope> = emptySet()
        private set
    var limits: Limits? = null
        private set

    val established: Boolean get() = phase == Phase.ESTABLISHED
    val closed: Boolean get() = phase == Phase.CLOSED
    val sessionId: String get() = rows.sessionId

    /** True when the SESSION close row was written because of a ledger failure (FC-2). */
    val closedByLedgerFailure: Boolean get() = failClosedDone

    // ------------------------------------------------------------------------------------------------------------ driving

    private fun <T> guarded(default: T, block: () -> T): T = lock.withLock {
        try {
            block()
        } catch (e: FailClosed) {
            default
        } catch (e: IOException) {
            try {
                closeNow()
            } catch (_: FailClosed) {
            }
            default
        }
    }

    /** The dialer sends `HELLO` (its session id is the nonce). */
    fun start() = guarded(Unit) {
        check(role == PeerRole.TLS_CLIENT && phase == Phase.NEW) { "only a new dialed session starts" }
        val c = node.cfg
        val hello = Hello(c.currentEndpoints(), c.features, c.keyTier, c.versions.minV, c.versions.maxV, c.name, c.pin.nodeId, c.platform, rows.sessionId, c.sw, node.ledger.now(), c.versions.maxV)
        sendControl(hello, 0)
        phase = Phase.HELLO_SENT
    }

    /** Bytes arrived from the transport. Any chunking gives the same result. */
    fun onBytes(buf: ByteArray, off: Int = 0, len: Int = buf.size - off) = guarded(Unit) {
        if (phase == Phase.CLOSED || revoked()) return@guarded
        for (ev in wire.decoder.feed(buf, off, len)) {
            if (phase == Phase.CLOSED) break
            when (ev) {
                is Inbound.Frame -> frame(ev.frame)
                is Inbound.ExtIgnored -> extension(ev)
                is Inbound.Failure -> fail(Refusal.ofDecoder(ev.reason), ev.error)
            }
        }
    }

    /** Reads what the transport has ready (at most [maxChunk] bytes) and processes it. Returns the number of bytes read. */
    fun pumpAvailable(maxChunk: Int = 4096): Int {
        val buf: ByteArray
        val n: Int
        lock.withLock {
            if (phase == Phase.CLOSED) return 0
            val avail = wire.input.available()
            if (avail <= 0) return 0
            buf = ByteArray(minOf(avail, maxChunk))
            n = wire.input.read(buf, 0, buf.size)
        }
        if (n > 0) onBytes(buf, 0, n)
        return maxOf(n, 0)
    }

    /** The blocking loop a real transport uses: read until the peer closes or the session ends. */
    fun runReadLoop(chunk: Int = 16_384) {
        val buf = ByteArray(chunk)
        while (!closed) {
            val n = try {
                wire.input.read(buf, 0, buf.size)
            } catch (e: IOException) {
                -1
            }
            if (n < 0) {
                onTransportClosed()
                return
            }
            onBytes(buf, 0, n)
        }
    }

    /** The peer closed the transport. A frame cut in half is a typed refusal (counted); there is nobody to send an ERROR to. */
    fun onTransportClosed() = guarded(Unit) {
        if (phase == Phase.CLOSED) return@guarded
        wire.decoder.finish()?.let { node.counters.count(Refusal.TRUNCATED) }
        closeNow()
    }

    /** Lets the engine of a served attempt produce one event. Returns the number of events handled. */
    fun advance(): Int = guarded(0) {
        if (runPosted()) return@guarded 1
        if (phase == Phase.ESTABLISHED) lender.advance() else 0
    }

    /** The handshake timeout (LAB_SPEC trust.md 5.1: 5 s): a session that has not established by then is closed without a word. */
    fun tick(nowMs: Long) = guarded(Unit) {
        runPosted()
        when (phase) {
            Phase.CLOSED -> Unit
            Phase.ESTABLISHED -> timers(nowMs)
            else -> if (nowMs - startedAt > node.cfg.handshakeTimeoutMs) closeNow()
        }
    }

    /**
     * The timers of an established session, on the injected clock: an accepted attempt whose body never came expires (lender), a session with no stream for
     * [SessionLimits.IDLE_MS] says `GOAWAY idle`, and one older than [SessionLimits.MAX_AGE_MS] says `GOAWAY max-age` at the first moment it has no stream.
     * The age is a HARD cap (ERRATA ERR-FX4-LD-3): from that moment neither side opens a new stream, streams still open get [SessionLimits.MAX_AGE_GRACE_MS], and then the
     * session says `GOAWAY max-age` anyway, which cancels them. Before the age an open stream keeps the session alive: it is the attempt's own deadline that ends it. On
     * the requester the bounds of [RequesterSide.expire] guarantee that no unanswered request or stalled attempt stays open for ever (ERRATA ERR-FX2-2).
     */
    private fun timers(now: Long) {
        if (role == PeerRole.TLS_SERVER) lender.expireBodies(now) else requester.expire(now)
        if (phase != Phase.ESTABLISHED) return
        val age = now - establishedAt
        if (age >= SessionLimits.MAX_AGE_MS) {
            if (openStreams() == 0 || age >= SessionLimits.MAX_AGE_MS + SessionLimits.MAX_AGE_GRACE_MS) goAway(GoAwayReason.MAX_AGE)
            return
        }
        if (openStreams() > 0) {
            lastStreamActivity = now
            return
        }
        if (now - lastStreamActivity >= SessionLimits.IDLE_MS) goAway(GoAwayReason.IDLE)
    }

    /** False once the session has reached its maximum age: it opens no new stream, and the lender declines new offers. Read on the node's clock. */
    internal fun acceptsNewAttempts(now: Long): Boolean = phase != Phase.ESTABLISHED || Quiescence.mayAcceptNewAttempt(now - establishedAt)

    internal fun openStreams(): Int = lender.openCount() + requester.openCount()

    private fun established() {
        phase = Phase.ESTABLISHED
        establishedAt = node.ledger.now()
        lastStreamActivity = establishedAt
    }

    // ------------------------------------------------------------------------------------------------------------ the requester API

    fun offer(spec: OfferSpec, body: ByteArray, listener: AttemptListener): String = lock.withLock {
        try {
            if (phase == Phase.CLOSED || revoked()) throw SessionClosedForSend()
            check(phase == Phase.ESTABLISHED && role == PeerRole.TLS_CLIENT) { "offers go from an established requester session" }
            if (!acceptsNewAttempts(node.ledger.now())) throw SessionClosedForSend()
            requester.offer(spec, body, listener)
        } catch (e: FailClosed) {
            throw SessionClosedForSend()
        } catch (e: IOException) {
            try {
                closeNow()
            } catch (_: FailClosed) {
            }
            throw SessionClosedForSend()
        }
    }

    fun cancel(attemptId: String, reason: xyz.mdhv.asom.mesh.wire.CancelReason) = guarded(Unit) {
        if (phase == Phase.CLOSED || revoked()) return@guarded
        requester.cancel(attemptId, reason)
    }

    fun requestState(cb: (StateResult) -> Unit) = guarded(Unit) {
        if (phase == Phase.CLOSED || revoked()) return@guarded cb(StateResult.Lost)
        check(phase == Phase.ESTABLISHED && role == PeerRole.TLS_CLIENT)
        if (!acceptsNewAttempts(node.ledger.now())) return@guarded cb(StateResult.Lost)
        requester.requestState(cb)
    }

    fun requestManifest(challenge: ByteArray, cb: (ManifestResult) -> Unit) = guarded(Unit) {
        if (phase == Phase.CLOSED || revoked()) return@guarded cb(ManifestResult.Lost)
        check(phase == Phase.ESTABLISHED && role == PeerRole.TLS_CLIENT)
        if (!acceptsNewAttempts(node.ledger.now())) return@guarded cb(ManifestResult.Lost)
        requester.requestManifest(challenge, cb)
    }

    /** A courtesy only: the local revoke is authoritative (LAB_SPEC 7.2). A closed session sends nothing. */
    fun sendRevokeNotice() = guarded(Unit) {
        if (phase == Phase.CLOSED) return@guarded
        check(phase == Phase.ESTABLISHED)
        sendControl(RevokeNotice, 0)
    }

    /** A graceful close that the host starts (shutdown, idle, network change, max age): `GOAWAY`, then the TLS close. */
    fun goAway(reason: GoAwayReason) = guarded(Unit) {
        if (phase == Phase.CLOSED) return@guarded
        if (phase == Phase.ESTABLISHED) sendControl(GoAway(reason), 0)
        closeNow()
    }

    private class PostedGoAway(val reason: GoAwayReason, val atNanos: Long)

    /**
     * A registry change reaches the session here (trust.md R4-T-08 "Registry listeners", ERRATA ERR-R4B-ST-2): it records the reason and returns, taking no lock and
     * writing nothing, so the thread that revoked never waits for a socket. The session's driver writes the `GOAWAY` and closes ([runPosted], from [advance] and
     * [tick]). The first reason wins, as it did when the frame was written inline.
     */
    internal fun postGoAwayForRegistry(g: RegistryGoaway) {
        if (phase == Phase.CLOSED) return
        val reason = GoAwayReason.entries.first { it.wire == g.wire }
        posted.compareAndSet(null, PostedGoAway(reason, System.nanoTime()))
    }

    internal val goAwayPosted: Boolean get() = posted.get() != null && phase != Phase.CLOSED

    /** Real milliseconds a posted `GOAWAY` has waited for the driver, or -1 when none is waiting. The driver's watchdog reads it without the session lock. */
    internal fun goAwayPostedForMs(): Long {
        val p = posted.get() ?: return -1
        return if (phase == Phase.CLOSED) -1 else (System.nanoTime() - p.atNanos) / 1_000_000L
    }

    /** Applies a posted `GOAWAY` on the calling thread, which is never the thread that revoked. True when it did (the session closed, so the caller has nothing further to do). */
    private fun runPosted(): Boolean {
        val p = posted.get() ?: return false
        if (phase == Phase.CLOSED) return false
        goAway(p.reason)
        return true
    }

    /**
     * The registry's word on this peer, applied under the session lock at every entry point that would move a frame or take one as a success (ERRATA ERR-FX3-SS-1;
     * trust.md 8.1 step 4). A posted `GOAWAY` is written now if no driver has yet; a requester also reads [PeerRegistry.sessionDecision] itself, as the lender reads
     * `authorize` per frame, so that a revoke that was never posted (it landed before the session was registered) still ends the session. True when the session closed.
     */
    internal fun revoked(): Boolean {
        if (runPosted()) return true
        if (role != PeerRole.TLS_CLIENT || phase == Phase.CLOSED) return false
        val d = node.registry.sessionDecision(peer) as? SessionDecision.Goaway ?: return false
        goAway(GoAwayReason.entries.first { it.wire == d.reason.wire })
        return true
    }

    /**
     * Closes the transport without the session lock, for a driver whose own thread is stalled in a write that holds it (a peer that does not read): the closed
     * connection wakes that writer with a typed refusal, and the session then closes through its ordinary I/O-failure path. No `GOAWAY` is written.
     */
    internal fun abortTransport() {
        wire.conn.close()
    }

    /** Closes without a `GOAWAY` (the transport is gone). */
    fun close() = guarded(Unit) { closeNow() }

    // ------------------------------------------------------------------------------------------------------------ inbound dispatch

    private fun frame(f: RawFrame) {
        node.observer?.inbound(this, f.type, f.stream, f.payload.size)
        wire.noteReceived(appBytes(f))
        lastInboundAt = node.ledger.now()
        frameSkipped = false
        dispatch(f)
        if (!frameSkipped) touch(f.stream)
    }

    /** The frame was ignored or refused: it does not restart the idle timer (ERRATA ERR-FX2-1). */
    internal fun ignoreFrame() {
        frameSkipped = true
    }

    /** A host callback never takes the session down with it: a throw is contained and counted (ERRATA ERR-FX2-8). A ledger failure still propagates. */
    internal fun <T> hostCall(default: T, block: () -> T): T = try {
        block()
    } catch (e: FailClosed) {
        throw e
    } catch (e: RuntimeException) {
        node.callbackErrors.incrementAndGet()
        default
    }

    private fun dispatch(f: RawFrame) {
        val msg = when (val p = MessageCodec.parse(f)) {
            is Parsed.Ok -> p.message
            is Parsed.Reject -> return fail(Refusal.BAD_PAYLOAD, p.error)
        }
        when (phase) {
            Phase.AWAIT_HELLO -> if (msg is Hello) onHello(f, msg) else fail(Refusal.FRAME_BEFORE_HELLO)
            Phase.HELLO_SENT -> when (msg) {
                is HelloAck -> onAck(f, msg)
                is PeerError -> onError(f, msg)
                else -> fail(Refusal.FRAME_BEFORE_HELLO)
            }
            Phase.ESTABLISHED -> established(f, msg)
            Phase.NEW, Phase.CLOSED -> Unit
        }
    }

    private fun extension(e: Inbound.ExtIgnored) {
        node.observer?.inbound(this, e.type, e.stream, (e.appBytes - 9).toInt())
        wire.noteReceived(e.appBytes)
        if (role == PeerRole.TLS_SERVER && !rows.opened) {
            if (earlyExtensions.size >= SessionLimits.MAX_EARLY_EXTENSIONS) return fail(Refusal.FRAME_BEFORE_HELLO)
            earlyExtensions += e.appBytes
            return
        }
        rows.control(rows.frameRow(MeshKind.CONTROL, "EXT_IGNORED", inn = e.appBytes))
    }

    private fun established(f: RawFrame, msg: Message) {
        when (msg) {
            is Hello, is HelloAck -> fail(Refusal.SECOND_HELLO)
            is GoAway -> onGoAway(f, msg)
            is PeerError -> onError(f, msg)
            is RevokeNotice -> {
                recvControl(f, msg)
                node.registry.onNetworkEvent(NetworkEvent.RevokeNotice(peer))
                listener.onRevokeNotice()
            }
            else -> if (role == PeerRole.TLS_SERVER) lender.onFrame(f, msg) else requester.onFrame(f, msg)
        }
    }

    private fun onHello(f: RawFrame, h: Hello) {
        check(!rows.opened) { "the session id is fixed once the SESSION open row is written" }
        if (!node.claimSessionId(h.sessionNonce)) {
            openIfListener()
            recvControl(f, h)
            return fail(Refusal.HELLO_NODE_MISMATCH)
        }
        rows.sessionId = h.sessionNonce
        rows.joinId = h.sessionNonce
        openIfListener()
        recvControl(f, h)
        val c = node.cfg
        when (val d = Handshake.onHello(c.versions, c.features, h, peer.nodeId)) {
            is HelloDecision.Refuse -> fail(if (d.error.code == MeshError.VERSION_UNSUPPORTED) Refusal.HELLO_BAD_VERSION else Refusal.HELLO_NODE_MISMATCH)
            is HelloDecision.Established -> {
                if (abs(h.ts - node.ledger.now()) > c.clockSkewMs) return fail(Refusal.CLOCK_SKEW)
                if (node.registry.sessionDecision(peer) !is SessionDecision.Keep) return fail(Refusal.PEER_NOT_PAIRED)
                val granted = node.registry.granted(peer).mapNotNull { g -> Scope.entries.firstOrNull { it.wire == g.wire } }.toSet()
                val ack = Handshake.ack(d, c.pin.nodeId, c.currentEndpoints(), granted, c.limits, stIfGranted(), node.ledger.now())
                sendControl(ack, 0)
                established()
                hostCall(Unit) { listener.onPeerEndpoints(h.endpoints) }
                listener.onEstablished()
            }
        }
    }

    private fun onAck(f: RawFrame, ack: HelloAck) {
        recvControl(f, ack)
        val c = node.cfg
        when (val d = Handshake.onAck(c.versions, c.features, ack, peer.nodeId)) {
            is AckDecision.Refuse -> fail(if (d.error.code == MeshError.VERSION_UNSUPPORTED) Refusal.HELLO_BAD_VERSION else Refusal.HELLO_NODE_MISMATCH)
            is AckDecision.Established -> {
                if (abs(ack.ts - node.ledger.now()) > c.clockSkewMs) return fail(Refusal.CLOCK_SKEW)
                if (node.registry.sessionDecision(peer) !is SessionDecision.Keep) return fail(Refusal.PEER_NOT_PAIRED)
                granted = d.granted
                limits = d.limits
                established()
                hostCall(Unit) { listener.onPeerEndpoints(ack.endpoints) }
                listener.onEstablished()
            }
        }
    }

    private fun onGoAway(f: RawFrame, g: GoAway) {
        recvControl(f, g)
        listener.onGoAway(g.reason)
        closeNow()
    }

    private fun onError(f: RawFrame, e: PeerError) {
        if (e.attemptId != null) {
            if (role == PeerRole.TLS_CLIENT && phase == Phase.ESTABLISHED) requester.onAttemptError(f, e) else fail(Refusal.UNSOLICITED_REPLY)
            return
        }
        recvControl(f, e)
        if (role == PeerRole.TLS_CLIENT && f.stream != 0L && e.effective in STREAM_LEVEL && requester.onStreamError(f.stream, e.effective)) return
        closeNow()
    }

    // ------------------------------------------------------------------------------------------------------------ the one place a per-frame row precedes a frame

    /** A per-frame row, then the frame. The row is durable before the first byte leaves; a failed row sends nothing (FC-2). */
    internal fun sendControl(msg: Message, stream: Long, routeDetail: String? = null) {
        val frame = MessageCodec.frame(msg, stream)
        sendControl(frame, msg, routeDetail)
    }

    internal fun sendControl(frame: RawFrame, msg: Message, routeDetail: String? = null) {
        val shape = checkNotNull(RowTable.of(msg, sent = true)) { "attempt frames do not go through sendControl" }
        rows.control(rows.frameRow(shape.kind, shape.code, out = appBytes(frame), routeDetail = routeDetail))
        wire.write(frame)
        touch(frame.stream)
    }

    /** A frame of a stream moved: the idle timer starts again. Connection-level frames (stream 0) do not count, so a flood of extension frames cannot keep a session alive. */
    private fun touch(stream: Long) {
        if (stream != 0L) lastStreamActivity = node.ledger.now()
    }

    /** The row of a received per-frame class, durable before the caller replies. [verdict] names a received manifest. */
    internal fun recvControl(f: RawFrame, msg: Message, verdict: String? = null) {
        val shape = checkNotNull(RowTable.of(msg, sent = false, verdict = verdict)) { "attempt frames are covered by attempt rows" }
        rows.control(rows.frameRow(shape.kind, shape.code, inn = appBytes(f)))
    }

    /** An attempt frame leaves; its covering attempt row was written by the caller. */
    internal fun writeAttemptFrame(frame: RawFrame) {
        wire.write(frame)
        touch(frame.stream)
    }

    /** The listener's `SESSION` open row. Extension frames that came before the session had a name are rowed right after it, under the same id (ERRATA ERR-FX2-7). */
    internal fun openIfListener() {
        if (role == PeerRole.TLS_SERVER && !rows.opened) {
            rows.open("established")
            val early = earlyExtensions.toList()
            earlyExtensions.clear()
            for (bytes in early) rows.control(rows.frameRow(MeshKind.CONTROL, "EXT_IGNORED", inn = bytes))
        }
    }

    /** A typed refusal on the connection: `ERROR`, then (for a closing refusal) the close. Counted. */
    internal fun fail(refusal: Refusal, error: MeshError = refusal.error) {
        node.counters.count(refusal)
        if (phase == Phase.CLOSED) return
        openIfListener()
        sendControl(PeerError(error), 0)
        if (refusal.closes) closeNow()
    }

    /** Refuses a new stream id that was used before. */
    internal fun useStream(stream: Long): Boolean {
        if (usedStreams.add(stream)) return true
        fail(Refusal.STREAM_REUSE)
        return false
    }

    /** The `st` digest for this peer, or none when it holds no `state` scope or the host's live state cannot be read: an omitted `st` is always legal. */
    internal fun stIfGranted(): St? {
        if (node.registry.authorize(peer, "state") !is AuthDecision.Allow) return null
        return try {
            val v = node.live.view()
            St(v.fsm, v.governor, StateBuilder.queueBucket(v.localQueued, v.peerQueued), node.nextSeqFor(peer), v.thermalBand)
        } catch (e: RuntimeException) {
            node.callbackErrors.incrementAndGet()
            null
        }
    }

    // ------------------------------------------------------------------------------------------------------------ closing

    /**
     * Ends the session after a normal or protocol close: attempts are finished (their outcome rows written), the TLS connection closed, the SESSION close row
     * written, and only then do the host callbacks run, each contained, so that none of them can stop the close (ERRATA ERR-FX2-8).
     */
    internal fun closeNow(code: String = "close", status: Int = 200) {
        if (phase == Phase.CLOSED) return
        phase = Phase.CLOSED
        try {
            openIfListener()
        } catch (e: FailClosed) {
            return
        }
        lender.abortAll()
        requester.abortAll()
        wire.kill()
        rows.close(code, status)
        node.unregister(this)
        requester.runDeferred()
        hostCall(Unit) { listener.onClosed() }
    }

    /** FC-2. Nothing further is sent (not even GOAWAY), the connection closes, the ledger is already marked unavailable by the failed append, the close row is attempted. */
    internal fun failClosedNow() {
        if (failClosedDone) return
        failClosedDone = true
        phase = Phase.CLOSED
        wire.kill()
        lender.abortAll()
        requester.abortAll()
        rows.close("close:ledger-failure", 503)
        node.unregister(this)
        requester.runDeferred()
        hostCall(Unit) { listener.onClosed() }
    }

    companion object {
        /** Error codes that answer one stream and leave the session open when they are the reply to a request. */
        private val STREAM_LEVEL = setOf(MeshError.SCOPE_DENIED, MeshError.MANIFEST_UNAVAILABLE, MeshError.PEER_UNAVAILABLE)

        internal fun listener(node: MeshNode, conn: MeshConnection, peer: Pin, peerPath: xyz.mdhv.asom.mesh.ledger.PeerPath?): Session {
            val id = node.ids.b64(16)
            node.claimSessionId(id)
            val s = Session(node, conn, peer, id, 0, peerPath)
            node.register(s)
            return s
        }

        internal fun dialer(node: MeshNode, conn: MeshConnection, peer: Pin, sessionId: String, handshakeRecorded: Long, peerPath: xyz.mdhv.asom.mesh.ledger.PeerPath?): Session {
            val s = Session(node, conn, peer, sessionId, handshakeRecorded, peerPath)
            node.register(s)
            return s
        }
    }
}

/** An offer or a request could not be sent because the session is closed (a failed control row closes it). */
class SessionClosedForSend : Exception("the session is closed; nothing was sent")
