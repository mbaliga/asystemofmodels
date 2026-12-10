package xyz.mdhv.asom.meshrouter

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import xyz.mdhv.asom.contract.Policy

/**
 * The deterministic per-requester tie-break of S3_PLAN 4.2.
 *
 * All candidates whose estimated finish lies within `max(floorMs, best * permille / 1000)` of the best are ordered by `HMAC-SHA256(requesterTieKey, candidateKey)`.
 * `requesterTieKey = SHA-256("asom-tie/1" || own NIK pin)` is part of the snapshot, so the order is deterministic and replayable, and it differs between requesters, so
 * two requesters with equal snapshots do not both pick the same lender (cross-requester herding).
 *
 * The group is the leading run of the sovereign block that has ONE reach class (SELF is local; a peer is peer), one usability and one probe state. The tie-break therefore
 * never mixes reach classes and never moves a candidate across a class boundary: it can only reorder candidates that were already adjacent and of equal reach, so it can
 * never raise reach (the invariant that AD-14 rule (6) also states for advice). Pure: no clock, no I/O, no randomness, no hash-map iteration.
 */
class TieBreak(private val keyHex: String, private val permille: Long, private val floorMs: Long) {
    private val mac: ByteArray = keyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** `max(floorMs, best * permille / 1000)`, saturating. */
    fun band(bestFinishMs: Long): Long = maxOf(floorMs, Sat.floorDiv(Sat.mul(bestFinishMs, permille), 1_000))

    /** The ordering value of one candidate: lower-case hex of the HMAC, so that the string order is the byte order. */
    fun rank(candidateKey: String): String {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(mac, "HmacSHA256"))
        return hex(m.doFinal(candidateKey.toByteArray(Charsets.UTF_8)))
    }

    /**
     * [sorted] is one sovereign block in merge order. [primary] is the policy key of the block (rank or cost for `cheapest` and `best-reasoning`, where equal primary keys are
     * required; a constant for `auto`, `fastest` and `local-only`).
     */
    fun order(sorted: List<Scored>, primary: (Scored) -> Long): List<Scored> {
        if (sorted.size < 2) return sorted
        val top = sorted[0]
        val limit = Sat.add(top.estimate.totalMs, band(top.estimate.totalMs))
        var end = 1
        while (end < sorted.size && sameGroup(top, sorted[end], limit, primary)) end++
        if (end < 2) return sorted
        val group = sorted.subList(0, end).sortedWith(compareBy<Scored> { rank(candidateKey(it)) }.thenBy { candidateKey(it) })
        return group + sorted.subList(end, sorted.size)
    }

    private fun sameGroup(top: Scored, c: Scored, limit: Long, primary: (Scored) -> Long): Boolean =
        c.tier == top.tier && c.usable == top.usable && c.probeOnly == top.probeOnly && primary(c) == primary(top) && c.estimate.totalMs <= limit

    companion object {
        const val DOMAIN = "asom-tie/1"

        /** `SHA-256("asom-tie/1" || pin)` as lower-case hex; [pin] is the node id text of the own NIK. */
        fun keyFor(ownNikPin: String): String = hex(MessageDigest.getInstance("SHA-256").digest((DOMAIN + ownNikPin).toByteArray(Charsets.UTF_8)))

        fun candidateKey(c: Scored): String = c.nodeId + "/" + c.file.fileSha256

        fun of(s: MeshSnapshot): TieBreak? {
            val k = s.requesterTieKey ?: return null
            if (s.config.tieBandPermille <= 0) return null
            return TieBreak(k, s.config.tieBandPermille, s.config.tieBandFloorMs)
        }

        /** The primary key a tie group must share: none for `auto`, `fastest` and `local-only`; the policy key for the other two. */
        fun primaryFor(policy: Policy): (Scored) -> Long = when (policy) {
            Policy.CHEAPEST -> { c -> Sat.add(c.score.s2Battery, c.score.s3Heat) }
            Policy.BEST_REASONING -> { c -> (c.file.catalogueRank ?: Int.MAX_VALUE).toLong() }
            else -> { _ -> 0L }
        }

        private fun hex(b: ByteArray): String {
            val sb = StringBuilder(b.size * 2)
            for (x in b) sb.append("0123456789abcdef"[(x.toInt() shr 4) and 15]).append("0123456789abcdef"[x.toInt() and 15])
            return sb.toString()
        }
    }
}
