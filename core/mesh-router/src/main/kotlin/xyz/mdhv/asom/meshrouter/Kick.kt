package xyz.mdhv.asom.meshrouter

/** Why a lender was kicked; the word goes in the attempt row's `routeReason` (S3_PLAN 4.4). */
enum class KickKind { EVICTED_TTFT, EVICTED_SLOW }

sealed interface KickDecision {
    data object None : KickDecision

    /** [replace] is true when the attempt may be CANCELLED and the request placed once more (only before the response headers are committed). */
    data class Kick(val kind: KickKind, val replace: Boolean) : KickDecision

    /** k4: a failure goes through the breaker (the v1 and peer curves of [Failover]); it is not a kick. */
    data object Breaker : KickDecision
}

/**
 * The kick rules of S3_PLAN 4.4, as pure functions of what the requester observed. Every number is in [MeshConfig].
 *
 * - **k1** time to first token `> max(2 x estimate, 8 000 ms)` before the first token: CANCEL, re-place once (only before headers commit), kick the lender.
 * - **k2** a non-stream attempt with `>= 32` tokens decoding below 40% of its estimate: CANCEL, re-place once, kick.
 * - **k3** a stream after its first byte is never re-placed; it is kicked afterwards if it ended below the ratio.
 * - **k4** failures go through the breaker.
 */
object KickPolicy {
    /** [estTtftMs] is the attempt's own estimate E-ttft; [elapsedMs] is the time since the offer left without a first token. */
    fun k1(estTtftMs: Long, elapsedMs: Long, headersCommitted: Boolean, alreadyReplaced: Boolean, cfg: MeshConfig): KickDecision {
        val limit = maxOf(Sat.mul(cfg.kickTtftMultiplier, estTtftMs), cfg.kickTtftFloorMs)
        if (elapsedMs <= limit) return KickDecision.None
        return KickDecision.Kick(KickKind.EVICTED_TTFT, replace = !headersCommitted && !alreadyReplaced)
    }

    /** The measured decode rate is `tokens * 10^6 / decodeMs` milliTok/s; [estDecMilliTokPerSec] is the estimate's `decEff`. */
    fun belowRatio(tokens: Long, decodeMs: Long, estDecMilliTokPerSec: Long, cfg: MeshConfig): Boolean {
        if (decodeMs <= 0 || estDecMilliTokPerSec <= 0) return false
        val measured = Sat.floorDiv(Sat.mul(tokens, 1_000_000), decodeMs)
        return Sat.mul(measured, 1_000) < Sat.mul(estDecMilliTokPerSec, cfg.kickSlowPermille)
    }

    fun k2(stream: Boolean, tokens: Long, decodeMs: Long, estDecMilliTokPerSec: Long, headersCommitted: Boolean, alreadyReplaced: Boolean, cfg: MeshConfig): KickDecision {
        if (stream || tokens < cfg.kickMinTokens || !belowRatio(tokens, decodeMs, estDecMilliTokPerSec, cfg)) return KickDecision.None
        return KickDecision.Kick(KickKind.EVICTED_SLOW, replace = !headersCommitted && !alreadyReplaced)
    }

    /** k3: a stream that has produced its first byte is never re-placed; once it has ended it is kicked if it ran below the ratio. */
    fun k3(tokens: Long, decodeMs: Long, estDecMilliTokPerSec: Long, cfg: MeshConfig): KickDecision =
        if (tokens >= cfg.kickMinTokens && belowRatio(tokens, decodeMs, estDecMilliTokPerSec, cfg)) KickDecision.Kick(KickKind.EVICTED_SLOW, replace = false) else KickDecision.None

    fun k4(): KickDecision = KickDecision.Breaker
}

/**
 * The requester's kick back-off: 5 minutes, doubled per repeat, capped at 60 minutes, then an offer-only half-open probe (the router's `probeOnly`). A probe that is
 * answered clears the peer; a probe that is not is a repeat. Thread-safe; time is passed in.
 */
class KickBook(private val cfg: MeshConfig = MeshConfig()) {
    private class State(var strikes: Int, var untilMonoMs: Long, var kind: KickKind)

    private val peers = HashMap<String, State>()

    fun backoffMs(strikes: Int): Long {
        if (strikes <= 0) return 0
        var d = cfg.kickBackoffMs
        repeat(strikes - 1) { d = minOf(cfg.kickBackoffCapMs, Sat.mul(d, 2)) }
        return minOf(d, cfg.kickBackoffCapMs)
    }

    @Synchronized fun kick(nodeId: String, kind: KickKind, nowMonoMs: Long): Long {
        val st = peers.getOrPut(nodeId) { State(0, 0, kind) }
        st.strikes++
        st.kind = kind
        st.untilMonoMs = Sat.add(nowMonoMs, backoffMs(st.strikes))
        return st.untilMonoMs
    }

    /** The offer-only probe was answered: the peer is a normal candidate again. */
    @Synchronized fun probeAnswered(nodeId: String) {
        peers.remove(nodeId)
    }

    /** The probe was not answered: a repeat kick, with the longer back-off. */
    @Synchronized fun probeFailed(nodeId: String, nowMonoMs: Long) {
        val k = peers[nodeId]?.kind ?: KickKind.EVICTED_SLOW
        kick(nodeId, k, nowMonoMs)
    }

    @Synchronized fun strikes(nodeId: String): Int = peers[nodeId]?.strikes ?: 0

    @Synchronized fun kindOf(nodeId: String): KickKind? = peers[nodeId]?.kind

    /** The breaker view the snapshot carries: cooling while the back-off runs, then half-open (offer-only) until the probe is answered. */
    @Synchronized fun view(nodeId: String, nowMonoMs: Long): BreakerView? {
        val st = peers[nodeId] ?: return null
        return if (nowMonoMs < st.untilMonoMs) BreakerView(st.untilMonoMs, null) else BreakerView(st.untilMonoMs, null, halfOpen = true)
    }
}
