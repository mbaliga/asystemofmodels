package xyz.mdhv.asom.meshrouter

import java.util.SplittableRandom
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Seeded property tests of the S3 additions, 10 000 generated cases each (100 seeds x 100 worlds). The generators are hand-rolled (`SplittableRandom`, [WorldGen]);
 * no test library is added. Each prints `<name> seeds: 1..100 cases: <n> violations: <v>`.
 */
class S3PropertyTest {
    private val seeds = 1L..100L
    private val perSeed = 100

    /** Runs [body] until it has produced [perSeed] APPLICABLE cases (it returns false for a world the property does not apply to), at most 3000 tries. */
    private inline fun applicable(body: () -> Boolean) {
        var done = 0
        var tries = 0
        while (done < perSeed && tries < 3000) { tries++; if (body()) done++ }
    }

    private fun pinFor(r: SplittableRandom) = "pin-" + r.nextInt(1000)

    private val tokens = listOf("PREFER", "KICK", "NONE", "A", "B", "C", "D", "E", "F", "G", "H", "I", ",", " ", "A,B", "C,A", "H,G,F", "a", "", "\n", "KICK A", "PREFER A,B,C", "PREFER B,A KICK C", "PREFER H")

    private fun randomAdvice(r: SplittableRandom, nowMs: Long, peers: List<String>): AdviceState {
        val text = when (r.nextInt(4)) {
            0 -> "PREFER " + (0 until 1 + r.nextInt(8)).map { 'A' + r.nextInt(8) }.joinToString(",") + (if (r.nextBoolean()) " KICK " + (0 until 1 + r.nextInt(4)).map { 'A' + r.nextInt(8) }.joinToString(",") else "")
            1 -> "PREFER " + (0 until 1 + r.nextInt(3)).map { 'A' + r.nextInt(4) }.distinct().joinToString(",")
            2 -> (0 until 1 + r.nextInt(6)).joinToString(" ") { tokens[r.nextInt(tokens.size)] }
            else -> "PREFER " + ('A' + r.nextInt(8)) + " KICK " + ('A' + r.nextInt(8))
        }
        val obs = peers.filter { r.nextInt(3) == 0 }.associateWith { nowMs - r.nextLong(0, 900_000) }
        val kicked = peers.filter { r.nextInt(5) == 0 }.associateWith { nowMs - r.nextLong(0, 600_000) }
        return AdviceState(nowMs - r.nextLong(0, 90_000), "adv", if (r.nextInt(12) == 0) null else text, if (r.nextInt(2) == 0) "timeout" else "unavailable", obs, kicked)
    }

    private fun world(gen: WorldGen, r: SplittableRandom, withAdvice: Boolean): Pair<MeshQuery, MeshSnapshot> {
        val w = gen.world()
        var s = w.s.copy(requesterTieKey = if (r.nextInt(5) == 0) null else TieBreak.keyFor(pinFor(r)))
        if (r.nextInt(6) == 0) s = s.copy(config = s.config.copy(tieBandPermille = listOf(0L, 50L, 100L, 500L)[r.nextInt(4)], tieBandFloorMs = listOf(1L, 500L, 5_000L)[r.nextInt(3)]))
        if (withAdvice) s = s.copy(advice = randomAdvice(r, s.nowMonoMs, s.peers.map { it.nodeId } + s.self.nodeId))
        return w.q to s
    }

    private fun planOrNull(q: MeshQuery, s: MeshSnapshot): MeshPlan? = try { MeshRouter().plan(q, s) } catch (e: MeshPlanException) { null }

    private fun report(name: String, cases: Int, violations: List<String>) {
        println("$name seeds: ${seeds.first}..${seeds.last} cases: $cases violations: ${violations.size}")
        assertEquals(emptyList(), violations.take(5), "$name violated")
        assertTrue(cases >= 10_000, "$name ran only $cases cases")
    }

    @Test fun `determinism - the same inputs give the same plan, advised plan and digest`() {
        var cases = 0
        val bad = ArrayList<String>()
        for (seed in seeds) {
            val gen = WorldGen(seed * 31 + 1)
            val r = SplittableRandom(seed)
            repeat(perSeed) {
                val (q, s) = world(gen, r, true)
                val a = planOrNull(q, s)
                val b = planOrNull(q, s)
                cases++
                if (a != b) bad += "seed $seed: two plans differ"
                if (a != null) {
                    val x = AdviceBounds.apply(a, q, s)
                    val y = AdviceBounds.apply(b!!, q, s)
                    if (x != y || MeshTrace.adviceDigest(x) != MeshTrace.adviceDigest(y)) bad += "seed $seed: advised plans differ"
                    if (MeshTrace.planDigest(a, null) != MeshTrace.planDigest(b, null)) bad += "seed $seed: digests differ"
                }
            }
        }
        report("determinism", cases, bad)
    }

    @Test fun `peer order independence - the order peers are listed in never changes the plan, tie key included`() {
        var cases = 0
        val bad = ArrayList<String>()
        for (seed in seeds) {
            val gen = WorldGen(seed * 37 + 2)
            val r = SplittableRandom(seed + 1000)
            applicable {
                val (q, s) = world(gen, r, false)
                if (s.peers.size < 2) return@applicable false
                val perm = gen.shuffled(s.peers.size)
                val s2 = s.copy(peers = perm.map { s.peers[it] })
                val a = planOrNull(q, s)
                val b = planOrNull(q, s2)
                cases++
                if (a != b) bad += "seed $seed: the plan depends on the order peers are listed in"
                true
            }
        }
        report("peer-order-independence", cases, bad)
    }

    @Test fun `AdviceBounds never violates rules 1 to 6, and reach monotonicity holds for every pair`() {
        var cases = 0
        var nonNone = 0
        val bad = ArrayList<String>()
        val codes = HashMap<String, Int>()
        for (seed in seeds) {
            val gen = WorldGen(seed * 41 + 3)
            val r = SplittableRandom(seed + 2000)
            applicable {
                val (q, s) = world(gen, r, true)
                val plan = planOrNull(q, s) ?: return@applicable false
                val out = AdviceBounds.apply(plan, q, s)
                cases++
                codes.merge(out.code, 1, Int::plus)
                if (out.code != AdviceCodes.NONE) nonNone++
                if (out.code !in AdviceCodes.ALL) bad += "seed $seed: unknown code ${out.code}"
                val v = AdviceBounds.violations(plan.attempts, out.plan.attempts, q, s.config)
                if (v.isNotEmpty()) bad += "seed $seed: violated $v by ${s.advice?.text}"
                // (6) the advised first choice and every candidate moved ahead of a lower-reach one: class <= the deterministic top's, and pairwise
                val det = plan.attempts
                val adv = out.plan.attempts
                if (adv.size != det.size || adv.toSet().size != det.toSet().size && adv.size != det.size) bad += "seed $seed: the advised plan has other candidates"
                if (det.isNotEmpty() && reachClass(adv.first()) > reachClass(det.first())) bad += "seed $seed: the advised first choice has a higher reach class (${adv.first().tier} over ${det.first().tier})"
                // (4) cloud never moves, and nothing is added
                val detCloud = det.filter { it.tier == Tier.CLOUD }
                val advCloud = adv.filter { it.tier == Tier.CLOUD }
                if (detCloud.size != advCloud.size || detCloud.indices.any { detCloud[it] !== advCloud[it] }) bad += "seed $seed: the cloud order changed"
                if (q.v1.fallback.isNotEmpty() && adv.indices.any { adv[it] !== det[it] }) bad += "seed $seed: a Fallback request was reordered"
                // a request that bans the cloud or is local-only has no cloud in the plan to advance
                if ((q.app.cloudBanned || q.app.deviceOnly) && advCloud.isNotEmpty()) bad += "seed $seed: cloud present for a banned app"
                // (3) an unusable candidate never passes a usable one; a probe-only one never passes a non-probe one
                for (i in adv.indices) for (j in i + 1 until adv.size) {
                    val di = det.indexOfFirst { it === adv[i] }
                    val dj = det.indexOfFirst { it === adv[j] }
                    if (di > dj) {
                        if (adv[i].usable != adv[j].usable) bad += "seed $seed: usability block crossed"
                        if (adv[i].probeOnly && !adv[j].probeOnly) bad += "seed $seed: probe passed non-probe"
                    }
                }
                // (5) a kick is accepted only for a peer with an observation inside 10 minutes and none advised inside 5
                for (n in out.kicks) {
                    val obs = s.advice?.observedAtMonoMs?.get(n)
                    val last = s.advice?.kickAdvisedAtMonoMs?.get(n)
                    if (obs == null || s.nowMonoMs - obs > s.config.adviceKickObservationWindowMs) bad += "seed $seed: a kick without an observation"
                    if (last != null && s.nowMonoMs - last < s.config.adviceKickPerPeerIntervalMs) bad += "seed $seed: a second kick inside 5 minutes"
                    if (s.peers.none { it.nodeId == n }) bad += "seed $seed: a kick of a non-peer"
                }
                true
            }
        }
        println("advice codes seen: ${codes.toSortedMap()}")
        assertTrue(nonNone > 1_000, "only $nonNone cases carried advice")
        report("advice-bounds", cases, bad)
    }

    @Test fun `the tie-break never raises reach, never invents a candidate, and is the identity without a key`() {
        var cases = 0
        val bad = ArrayList<String>()
        for (seed in seeds) {
            val gen = WorldGen(seed * 43 + 4)
            val r = SplittableRandom(seed + 3000)
            applicable {
                val w = gen.world()
                val keyed = w.s.copy(requesterTieKey = TieBreak.keyFor(pinFor(r)))
                val a = planOrNull(w.q, w.s)
                val b = planOrNull(w.q, keyed)
                if (a == null || b == null) { if ((a == null) != (b == null)) bad += "seed $seed: the tie key changed whether a plan exists"; return@applicable false }
                cases++
                if (a.attempts.map { it.tier } != b.attempts.map { it.tier }) bad += "seed $seed: the tie-break changed the reach class sequence ${a.attempts.map { it.tier }} -> ${b.attempts.map { it.tier }}"
                if (a.excluded != b.excluded) bad += "seed $seed: the tie-break changed an exclusion"
                // with the band off or no key the plan is the lab plan
                val c = planOrNull(w.q, keyed.copy(config = keyed.config.copy(tieBandPermille = 0)))
                if (c != a) bad += "seed $seed: band 0 is not the lab plan"
                true
            }
        }
        report("tie-break-reach", cases, bad)
    }

    @Test fun `reservations - a live value never decays, a residue never grows and is gone after the cool-down`() {
        var cases = 0
        val bad = ArrayList<String>()
        for (seed in seeds) {
            val r = SplittableRandom(seed + 4000)
            repeat(perSeed) {
                val cfg = MeshConfig(coolDownMs = listOf(10_000L, 30_000L, 60_000L)[r.nextInt(3)])
                val b = ReservationBook(cfg)
                val ms = r.nextLong(0, 700_000)
                b.reserve("a", "n", ms)
                val live = (0..5).map { b.reservedMs("n", r.nextLong(0, 3_600_000)) }
                if (live.any { it != ms }) bad += "seed $seed: a live reservation changed"
                val tLost = r.nextLong(0, 1_000_000)
                b.lost("a", tLost)
                var prev = Long.MAX_VALUE
                var t = tLost
                repeat(8) { _ ->
                    val v = b.reservedMs("n", t)
                    if (v > prev || v > ms) bad += "seed $seed: a residue grew"
                    prev = v
                    t += r.nextLong(0, cfg.coolDownMs / 2)
                }
                if (b.reservedMs("n", tLost + cfg.coolDownMs) != 0L) bad += "seed $seed: residue not gone after the cool-down"
                if (b.reservedMs("n", tLost) != ms) bad += "seed $seed: residue at tLost is not r0"
                cases++
            }
        }
        report("reservations", cases, bad)
    }
}
