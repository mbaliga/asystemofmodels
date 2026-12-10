package xyz.mdhv.asom.meshrouter

import xyz.mdhv.asom.contract.Policy
import xyz.mdhv.asom.mesh.policy.Freshness

/**
 * AD-14 advice, frozen into the snapshot so that `plan()` stays pure (S3_PLAN 4.5).
 *
 * [text] is the advisor's raw reply (null when it produced none, then [failure] is `timeout` or `unavailable`). [observedAtMonoMs] is the last time this requester observed
 * each peer itself (rule 5) and [kickAdvisedAtMonoMs] the last time an advised kick of each peer was accepted.
 */
data class AdviceState(
    val atMonoMs: Long,
    val model: String,
    val text: String?,
    val failure: String? = null,
    val observedAtMonoMs: Map<String, Long> = emptyMap(),
    val kickAdvisedAtMonoMs: Map<String, Long> = emptyMap(),
)

object AdviceCodes {
    const val NONE = "none"
    const val FOLLOWED = "followed"
    const val PARTLY = "partly-followed"
    const val CLAMPED = "clamped"
    const val REJECTED_INVALID = "rejected-invalid"
    const val STALE = "stale"
    const val TIMEOUT = "timeout"
    const val UNAVAILABLE = "unavailable"
    val ALL = setOf(NONE, FOLLOWED, PARTLY, CLAMPED, REJECTED_INVALID, STALE, TIMEOUT, UNAVAILABLE)
}

/** What [AdviceBounds.apply] returns: the plan after the bounds, the code and detail for every row, and the kicks accepted (to hand to the [KickBook]). */
data class AdvisedPlan(val plan: MeshPlan, val code: String, val detail: String, val kicks: List<String> = emptyList())

/** The reach class of an attempt: local (SELF) < peer < cloud. */
fun reachClass(a: PlannedAttempt): Int = when (a.tier) {
    Tier.SELF -> 0
    Tier.PEER -> 1
    Tier.CLOUD -> 2
}

/**
 * The bounds of S3_PLAN 4.5. The advisor can reorder; it cannot add, revive, promote cloud or raise reach.
 *
 * 1. Reorder only candidates already in the plan, within one merge block (a maximal run of the same kind and usability: sovereign usable, sovereign unusable, cloud).
 * 2. A candidate moved ahead of another has an estimated finish `<= best * 1.25` and `<= the deadline`.
 * 3. Never revive: an unusable candidate never passes a usable one, a probe-only one never passes a non-probe one, an UNVERIFIED claim never passes a non-UNVERIFIED usable
 *    one (the 1-in-4 cap), and no candidate that is not in the plan (cooling, kicked, backed off) can be named at all.
 * 4. Never add or advance cloud: cloud attempts never move (v1's cloud order is kept) and nothing moves ahead of one across a block; a request with `X-Asom-Fallback` is not
 *    advised at all. A cloud-banned or `local-only` plan has no cloud to advance.
 * 5. A kick is accepted only for a peer with at least one OWN observation in the last 10 minutes, at most once per peer per 5 minutes.
 * 6. REACH MONOTONICITY: a candidate may move ahead of another only if its reach class (local < peer < cloud) is `<=` that one's. So the advised first choice is never of a
 *    higher class than the deterministic top, and no candidate passes a lower-reach one it was behind.
 */
object AdviceBounds {
    /** The grammar the advisor's reply must match (S3_PLAN 4.5). */
    val REPLY = Regex("^PREFER [A-H](,[A-H]){0,7}( KICK ([A-H](,[A-H]){0,3}|NONE))?$")

    fun letter(i: Int): Char = 'A' + i

    private fun block(a: PlannedAttempt): Int = when {
        a.tier == Tier.CLOUD -> 2
        a.usable -> 0
        else -> 1
    }

    private fun detail(model: String, want: String, applied: String, why: List<String>) = "m=$model;want=$want;applied=$applied;why=${if (why.isEmpty()) "none" else why.joinToString(",")}"

    private fun passthrough(plan: MeshPlan, code: String, model: String, why: String) = AdvisedPlan(plan, code, detail(model, "", "", listOf(why)))

    fun apply(plan: MeshPlan, q: MeshQuery, s: MeshSnapshot): AdvisedPlan {
        val adv = s.advice ?: return AdvisedPlan(plan, AdviceCodes.NONE, detail("", "", "", emptyList()))
        val cfg = s.config
        if (adv.text == null) {
            val code = if (adv.failure == AdviceCodes.TIMEOUT) AdviceCodes.TIMEOUT else AdviceCodes.UNAVAILABLE
            return passthrough(plan, code, adv.model, code)
        }
        if (s.nowMonoMs - adv.atMonoMs > cfg.adviceTtlMs || adv.atMonoMs > s.nowMonoMs) return passthrough(plan, AdviceCodes.STALE, adv.model, "ttl")
        val text = adv.text
        if (!REPLY.matches(text)) return passthrough(plan, AdviceCodes.REJECTED_INVALID, adv.model, "grammar")
        val parsed = parse(text)
        val attempts = plan.attempts
        if (parsed.prefer.any { it >= attempts.size } || parsed.prefer.toSet().size != parsed.prefer.size || parsed.kick.any { it >= attempts.size } || parsed.kick.toSet().size != parsed.kick.size) {
            return passthrough(plan, AdviceCodes.REJECTED_INVALID, adv.model, "letters")
        }
        val want = parsed.prefer.map { letter(it) }.joinToString("") + if (parsed.kick.isNotEmpty()) "|kick:" + parsed.kick.map { letter(it) }.joinToString("") else ""
        if (q.v1.fallback.isNotEmpty()) {
            return AdvisedPlan(plan, AdviceCodes.CLAMPED, detail(adv.model, want, attempts.indices.map { letter(it) }.joinToString(""), listOf("r4-fallback")))
        }
        val why = LinkedHashSet<String>()
        val bestSov = attempts.filter { it.tier != Tier.CLOUD && it.estimate != null }.minOfOrNull { it.estimate!!.totalMs }

        // The proposal: the preferred letters in order, then the rest in the deterministic order.
        val proposed = parsed.prefer + attempts.indices.filter { it !in parsed.prefer }
        val remaining = attempts.indices.toMutableList()
        val result = ArrayList<Int>()
        for (x in parsed.prefer) {
            val pos = remaining.indexOf(x)
            if (pos < 0) continue
            val jumped = remaining.subList(0, pos).map { attempts[it] }
            val denial = if (jumped.isEmpty()) null else denial(attempts[x], jumped, bestSov, q, cfg)
            if (denial != null) {
                why += denial
            } else {
                remaining.removeAt(pos)
                result += x
            }
        }
        result += remaining
        val reordered = result.map { attempts[it] }
        // Safety net: the final order must satisfy every pairwise bound; if it cannot (it cannot by construction), the deterministic plan stands.
        if (violations(attempts, reordered, q, cfg, bestSov).isNotEmpty()) {
            return AdvisedPlan(plan, AdviceCodes.CLAMPED, detail(adv.model, want, attempts.indices.map { letter(it) }.joinToString(""), listOf("r6-reach")))
        }

        // Kicks (rule 5).
        val kicks = ArrayList<String>()
        var kicksDenied = false
        for (k in parsed.kick) {
            val a = attempts[k]
            val node = a.nodeId
            val obs = node?.let { adv.observedAtMonoMs[it] }
            val last = node?.let { adv.kickAdvisedAtMonoMs[it] }
            when {
                a.tier != Tier.PEER || node == null -> { why += "r5-kick-not-peer"; kicksDenied = true }
                obs == null || s.nowMonoMs - obs > cfg.adviceKickObservationWindowMs || obs > s.nowMonoMs -> { why += "r5-kick-no-observation"; kicksDenied = true }
                last != null && s.nowMonoMs - last < cfg.adviceKickPerPeerIntervalMs -> { why += "r5-kick-rate"; kicksDenied = true }
                else -> kicks += node
            }
        }
        val changed = result != attempts.indices.toList()
        val code = when {
            !changed && proposed == attempts.indices.toList() && !kicksDenied -> AdviceCodes.FOLLOWED
            result == proposed && !kicksDenied -> AdviceCodes.FOLLOWED
            changed || kicks.isNotEmpty() -> AdviceCodes.PARTLY
            else -> AdviceCodes.CLAMPED
        }
        val applied = result.map { letter(it) }.joinToString("") + if (parsed.kick.isNotEmpty()) "|kick:" + parsed.kick.filter { attempts[it].nodeId in kicks }.map { letter(it) }.joinToString("") else ""
        return AdvisedPlan(plan.copy(attempts = reordered), code, detail(adv.model, want, applied, why.toList()), kicks.sorted())
    }

    /** The first bound that stops [x] from moving ahead of [jumped], or null. */
    private fun denial(x: PlannedAttempt, jumped: List<PlannedAttempt>, bestSov: Long?, q: MeshQuery, cfg: MeshConfig): String? {
        if (x.tier == Tier.CLOUD) return "r4-cloud"
        for (y in jumped) {
            if (block(x) != block(y)) return if (y.tier == Tier.CLOUD) "r4-cloud" else "r1-block"
            if (reachClass(x) > reachClass(y)) return "r6-reach"
            if (x.probeOnly && !y.probeOnly) return "r3-probe"
            if (x.claimState == ClaimState.UNVERIFIED && y.claimState != ClaimState.UNVERIFIED && y.usable) return "r3-cap"
        }
        val est = x.estimate ?: return "r2-no-estimate"
        if (est.totalMs > q.deadlineMs) return "r2-deadline"
        if (bestSov != null && Sat.mul(est.totalMs, 1_000) > Sat.mul(bestSov, cfg.adviceSlackPermille)) return "r2-slack"
        return null
    }

    /**
     * An independent check of the pairwise bounds on a final order, used as the oracle of the property tests and as the safety net of [apply]. Returns the violated rules
     * ("r1", "r2", "r3", "r4", "r6"); empty means the advised order is within bounds of the deterministic one.
     */
    fun violations(det: List<PlannedAttempt>, advised: List<PlannedAttempt>, q: MeshQuery, cfg: MeshConfig, bestSov: Long? = det.filter { it.tier != Tier.CLOUD && it.estimate != null }.minOfOrNull { it.estimate!!.totalMs }): Set<String> {
        val out = LinkedHashSet<String>()
        val posDet = java.util.IdentityHashMap<PlannedAttempt, Int>()
        det.forEachIndexed { i, a -> posDet[a] = i }
        if (advised.size != det.size || advised.any { it !in posDet } || advised.map { posDet.getValue(it) }.toSet().size != det.size) {
            out += "r1"
            return out
        }
        for (i in advised.indices) for (j in i + 1 until advised.size) {
            val x = advised[i]
            val y = advised[j]
            if (posDet.getValue(x) <= posDet.getValue(y)) continue // x was already ahead of y: not an inversion
            // x moved ahead of y
            if (x.tier == Tier.CLOUD || (q.v1.fallback.isNotEmpty())) out += "r4"
            if (block(x) != block(y)) out += "r1"
            if (reachClass(x) > reachClass(y)) out += "r6"
            if ((x.probeOnly && !y.probeOnly) || (x.claimState == ClaimState.UNVERIFIED && y.claimState != ClaimState.UNVERIFIED && y.usable)) out += "r3"
            val est = x.estimate
            if (est == null || est.totalMs > q.deadlineMs || (bestSov != null && Sat.mul(est.totalMs, 1_000) > Sat.mul(bestSov, cfg.adviceSlackPermille))) out += "r2"
        }
        return out
    }

    private class Parsed(val prefer: List<Int>, val kick: List<Int>)

    private fun parse(text: String): Parsed {
        val kickAt = text.indexOf(" KICK ")
        val preferPart = (if (kickAt >= 0) text.substring(0, kickAt) else text).removePrefix("PREFER ")
        val kickPart = if (kickAt >= 0) text.substring(kickAt + 6) else "NONE"
        fun letters(p: String) = if (p == "NONE") emptyList() else p.split(",").map { it[0] - 'A' }
        return Parsed(letters(preferPart), letters(kickPart))
    }

    /** True when [policy] is one under which advice may reach a different peer; used only by the trigger (top-2 sovereign). */
    fun adviceApplies(policy: Policy): Boolean = policy != Policy.LOCAL_ONLY

    internal fun freshnessOk(f: Freshness?): Boolean = f != Freshness.EXPIRED
}
