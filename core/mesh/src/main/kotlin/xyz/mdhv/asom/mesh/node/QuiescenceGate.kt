package xyz.mdhv.asom.mesh.node

import java.util.concurrent.atomic.AtomicLong

/**
 * Why a dial or a frame may be sent (design 8.6, the quiescence law). Peer traffic exists only for these reasons: content moves only inside a
 * local caller's request ([LOCAL_CALLER_REQUEST]); the only automatic flows are banded state ([STATE_BAND_CHANGE], state scope) and an approved
 * manifest body ([APPROVED_MANIFEST_CHANGE], manifest scope); everything else is an explicit foreground owner act ([USER_ACTION]), such as
 * pairing, or the answer to a peer's own request ([ANSWER_TO_PEER]) on a connection that peer opened.
 */
enum class ReasonToken { LOCAL_CALLER_REQUEST, USER_ACTION, STATE_BAND_CHANGE, APPROVED_MANIFEST_CHANGE, ANSWER_TO_PEER }

/**
 * Every dial needs a reason token. A timer, a retry loop or a "keep warm" thread has none, so on an idle node this gate admits nothing:
 * zero dials, hence zero frames (S3 acceptance: 0 frames over 60 s without a reason).
 */
class QuiescenceGate {
    private val admitted = AtomicLong()
    private val refused = AtomicLong()

    /** True when a dial or send may go ahead. A null token is the idle case and is always refused. */
    fun permit(reason: ReasonToken?): Boolean {
        if (reason == null) {
            refused.incrementAndGet()
            return false
        }
        admitted.incrementAndGet()
        return true
    }

    val admittedCount: Long get() = admitted.get()
    val refusedCount: Long get() = refused.get()
}
