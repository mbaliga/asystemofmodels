package xyz.mdhv.asom.mesh.node

import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import xyz.mdhv.asom.mesh.session.AttemptListener
import xyz.mdhv.asom.mesh.session.AttemptOutcome
import xyz.mdhv.asom.mesh.session.OfferSpec
import xyz.mdhv.asom.mesh.session.Session
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.wire.CancelReason
import xyz.mdhv.asom.mesh.wire.InferAccept
import xyz.mdhv.asom.mesh.wire.InferHead
import xyz.mdhv.asom.mesh.wire.Terminal

/** How a peer attempt ended, typed. The byte counts are the ones the attempt's own outcome row carries (L-L15 adds them up to the socket). */
sealed interface PeerOutcome {
    /** The lender served it: [body] is every chunk, [head] the response head. */
    class Completed(val outcome: AttemptOutcome, val head: InferHead?, val body: ByteArray, val bytesOut: Long, val bytesIn: Long) : PeerOutcome

    /** The lender declined (busy, unavailable, model not offered, scope denied, duplicate). */
    class Declined(val outcome: AttemptOutcome, val bytesOut: Long, val bytesIn: Long) : PeerOutcome

    /** The attempt started and did not finish: cancelled, interrupted, an error frame, a lost session or a ledger stop. */
    class Failed(val outcome: AttemptOutcome, val head: InferHead?, val body: ByteArray, val bytesOut: Long, val bytesIn: Long) : PeerOutcome

    /** No attempt was made: no session could be had. [code] is a typed word (`NO_REASON`, `NOT_AUTHORIZED`, `DEST_*`, `timeout`, `refused`, `LEDGER_UNAVAILABLE`, ...). */
    class Unreachable(val code: String) : PeerOutcome
}

/** One running attempt on a peer. */
class PeerCall internal constructor(private val session: Session?, val attemptId: String?, private val result: CompletableFuture<PeerOutcome>) {
    /** Cancels the attempt (`CANCEL client-gone`); the outcome then arrives as [PeerOutcome.Failed] or a completed one if it had already ended. */
    fun cancel(reason: CancelReason = CancelReason.CLIENT_GONE) {
        val a = attemptId ?: return
        session?.cancel(a, reason)
    }

    fun await(timeoutMs: Long): PeerOutcome = try {
        result.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: java.util.concurrent.TimeoutException) {
        PeerOutcome.Unreachable("AWAIT_TIMEOUT")
    }

    val isDone: Boolean get() = result.isDone
}

/**
 * The requester's executor: offer, accept, body, stream, cancel over a session to one peer, with typed outcomes and byte counts. A call is always the answer to a
 * LOCAL caller's request (`ReasonToken.LOCAL_CALLER_REQUEST`): the body moves inside that request and nowhere else. It uses a live session when one exists and
 * otherwise dials (with the reason), through [MeshNode.sessionTo], so every dial passes the quiescence gate, destination eligibility and the DIAL intent row.
 *
 * `execute` returns at once; the attempt runs on the session's driver threads. [onChunk] receives each response chunk as it arrives (streaming).
 */
class PeerExecutor internal constructor(private val node: MeshNode) {
    fun execute(
        peer: Pin,
        spec: OfferSpec,
        body: ByteArray,
        reason: ReasonToken? = ReasonToken.LOCAL_CALLER_REQUEST,
        onAccepted: ((InferAccept) -> Boolean)? = null,
        onChunk: ((ByteArray) -> Unit)? = null,
    ): PeerCall {
        val result = CompletableFuture<PeerOutcome>()
        val got = node.sessionTo(peer, reason)
        val session = got.session
        if (session == null) {
            result.complete(PeerOutcome.Unreachable(got.code))
            return PeerCall(null, null, result)
        }
        val chunks = ByteArrayOutputStream()
        var head: InferHead? = null
        val listener = object : AttemptListener {
            override fun onAccepted(accept: InferAccept): Boolean = onAccepted?.invoke(accept) ?: true

            override fun onHead(head0: InferHead) { head = head0 }

            override fun onChunk(bytes: ByteArray) {
                synchronized(chunks) { chunks.write(bytes) }
                onChunk?.invoke(bytes)
            }

            override fun onFinished(outcome: AttemptOutcome) {
                val out = outcome.row?.bytesOut ?: 0L
                val inn = outcome.row?.bytesIn ?: 0L
                val data = synchronized(chunks) { chunks.toByteArray() }
                result.complete(
                    when {
                        outcome.decline != null -> PeerOutcome.Declined(outcome, out, inn)
                        outcome.terminal == Terminal.DONE && outcome.error == null -> PeerOutcome.Completed(outcome, head, data, out, inn)
                        else -> PeerOutcome.Failed(outcome, head, data, out, inn)
                    },
                )
            }
        }
        // sessionTo can hand back a session that closes a moment later (a revoke, a GOAWAY, a failed control row): the send is then refused with nothing sent.
        // That is "the peer is unreachable" for the caller (no content left), not an exception (hosted CI 2026-12-17: NodeFacadeTest after revokePeer).
        val id = try {
            session.offer(spec, body, listener)
        } catch (_: xyz.mdhv.asom.mesh.session.SessionClosedForSend) {
            result.complete(PeerOutcome.Unreachable("SESSION_CLOSED"))
            return PeerCall(null, null, result)
        }
        return PeerCall(session, id, result)
    }
}
