package xyz.mdhv.asom.meshrouter

import java.util.SplittableRandom
import kotlin.test.Test
import kotlin.test.assertTrue
import xyz.mdhv.asom.inference.EngineOccupancy

/**
 * SIMULATED, NOT DEVICE EVIDENCE. oracle: self. A discrete-event queue simulation of one requester and three single-flight lenders of unequal speed, driven by the REAL
 * [MeshRouter] and [ReservationBook]: earliest-estimated-finish placement against round-robin, on the same seeded arrivals and the same seeded service-time jitter. The
 * service model is the router's own estimate (without its queue wait) times a factor in 0.8..1.2, so the simulation shows the placement policy, not any device.
 */
class EefSimulationTest {
    private val model = "llama-3.3-70b"
    private val rates = listOf(24_000L, 12_000L, 6_000L)

    private fun world() = W.snapshot(
        peers = rates.mapIndexed { i, r -> W.peer("peer-$i", files = listOf(W.file(model = model)), prior = W.prior(decode = r, steady = r), lastSame = mapOf(W.SHA_A to 1_000_000L)) },
        now = 1_000_600,
    )

    private class Sim(val latencies: ArrayList<Long> = ArrayList())

    private fun simulate(seed: Long, requests: Int, gapMs: Long, eef: Boolean): List<Long> {
        val r = SplittableRandom(seed)
        val base = world()
        val q = W.query(model = model, stream = false, cap = 60, prompt = 100, bytes = 400, deadline = 3_600_000)
        val book = ReservationBook()
        val freeAt = LongArray(rates.size)
        val completions = java.util.PriorityQueue<Triple<Long, String, Int>>(compareBy { it.first })
        val lat = ArrayList<Long>()
        // service times of one request on each node (the router's estimate without its wait), measured once on an idle snapshot
        val idle = MeshRouter().plan(q, SnapshotBuilder.freeze(base, ReservationBook(), EngineOccupancy.IDLE, null, null)).attempts
        val service = rates.indices.associate { i -> i to idle.first { it.nodeId == "peer-$i" }.estimate!!.let { it.totalMs - it.queueMs } }
        var t = 0L
        var rr = 0
        for (k in 0 until requests) {
            t += r.nextLong(gapMs / 2, gapMs * 3 / 2 + 1)
            while (completions.isNotEmpty() && completions.peek().first <= t) book.release(completions.poll().second)
            val node = if (eef) {
                val snap = SnapshotBuilder.freeze(base, book, EngineOccupancy.IDLE, null, null)
                MeshRouter().plan(q, snap).attempts.first().nodeId!!.removePrefix("peer-").toInt()
            } else {
                (rr++ % rates.size)
            }
            val work = (service.getValue(node) * (800 + r.nextInt(401)) / 1000).coerceAtLeast(1)
            val start = maxOf(t, freeAt[node])
            val end = start + work
            freeAt[node] = end
            val id = "r$k"
            book.reserve(id, "peer-$node", service.getValue(node))
            completions += Triple(end, id, node)
            lat += end - t
        }
        return lat
    }

    private fun p95(xs: List<Long>): Long = xs.sorted()[(xs.size * 95 / 100).coerceAtMost(xs.size - 1)]

    @Test fun `earliest estimated finish beats round-robin at p95 on three unequal lenders`() {
        println("SIMULATED - NOT DEVICE EVIDENCE. oracle: self. 3 single-flight lenders (decode 24, 12, 6 tok/s), seeded arrivals and service jitter, real MeshRouter + ReservationBook")
        var wins = 0
        for ((gap, n) in listOf(2_500L to 300, 3_000L to 300, 4_000L to 300)) {
            for (seed in 1L..5L) {
                val e = simulate(seed, n, gap, eef = true)
                val rr = simulate(seed, n, gap, eef = false)
                val pe = p95(e)
                val pr = p95(rr)
                println("  gap ${gap} ms seed $seed: p95 EEF ${pe} ms vs round-robin ${pr} ms (mean ${e.average().toLong()} vs ${rr.average().toLong()})")
                if (pe < pr) wins++
                assertTrue(pe <= pr, "EEF p95 $pe is worse than round-robin $pr (seed $seed gap $gap)")
            }
        }
        println("  EEF p95 better in $wins of 15 simulated runs")
        assertTrue(wins >= 12)
    }
}
