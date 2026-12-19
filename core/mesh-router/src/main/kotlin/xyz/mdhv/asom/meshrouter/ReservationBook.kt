package xyz.mdhv.asom.meshrouter

import xyz.mdhv.asom.inference.EngineOccupancy

/**
 * The requester's reservations (S3_PLAN 4.1; ARCHITECTURE line 163).
 *
 * - **Live.** [reserve] at placement charges `estTotalMs` to a node (SELF, a peer, or `cloud:<provider>`). It is held at its FULL value, with no decay, until that attempt's
 *   outcome ([release]: INFER_END, error, cancel, kick), and is then 0. A long live attempt therefore never decays: a 600 s batch job keeps its node busy for 600 s.
 * - **Lost.** When the outcome is never observed (the session was lost without INFER_END, [lost], or the attempt's deadline passed) the live value becomes the residue `r0` at
 *   `tLost` and decays linearly: `floor(r0 * max(0, coolDownMs - (now - tLost)) / coolDownMs)`. "Idle" means `now - tLost` and nothing else. A live attempt whose deadline has
 *   passed is read as lost at its deadline, with no mutation, so a read is a pure function of the book and `now`.
 * - **E3.** The router reads `max(queue-band start, reservedMs(node))`; the book supplies the second term ([SnapshotBuilder]).
 * - **Cloud.** A provider takes [MeshConfig.cloudConcurrency] concurrent attempts before its E3 grows ([cloudQueueMs]).
 *
 * Thread-safe (every method is `synchronized`). No clock: every method that depends on time takes `nowMs`.
 */
class ReservationBook(private val cfg: MeshConfig = MeshConfig()) {
    private class Live(val attemptId: String, val node: String, val estTotalMs: Long, val deadlineAtMs: Long?)
    private class Residue(val node: String, val r0: Long, val tLost: Long)

    private val live = LinkedHashMap<String, Live>()
    private val residues = ArrayList<Residue>()

    /** A second reserve with the same attempt id replaces the first (an attempt is placed once). */
    @Synchronized fun reserve(attemptId: String, node: String, estTotalMs: Long, deadlineAtMs: Long? = null) {
        live[attemptId] = Live(attemptId, node, estTotalMs.coerceAtLeast(0), deadlineAtMs)
    }

    /** The outcome was observed: the reservation is released to 0, with no residue. Idempotent. */
    @Synchronized fun release(attemptId: String) {
        live.remove(attemptId)
    }

    /** The outcome was never observed: the live value becomes residue at [nowMs]. Idempotent. */
    @Synchronized fun lost(attemptId: String, nowMs: Long) {
        val l = live.remove(attemptId) ?: return
        residues += Residue(l.node, l.estTotalMs, nowMs)
    }

    /** `floor(r0 * max(0, coolDownMs - dt) / coolDownMs)`, the integer form of `r0 * max(0, 1 - dt/coolDownMs)`. */
    fun decay(r0: Long, tLost: Long, nowMs: Long): Long {
        val dt = (nowMs - tLost).coerceAtLeast(0)
        val left = (cfg.coolDownMs - dt).coerceAtLeast(0)
        return Sat.floorDiv(Sat.mul(r0, left), cfg.coolDownMs)
    }

    /** Live plus residue on [node] at [nowMs]. */
    @Synchronized fun reservedMs(node: String, nowMs: Long): Long {
        var sum = 0L
        for (l in live.values) {
            if (l.node != node) continue
            val dl = l.deadlineAtMs
            sum = Sat.add(sum, if (dl != null && dl <= nowMs) decay(l.estTotalMs, dl, nowMs) else l.estTotalMs)
        }
        for (r in residues) if (r.node == node) sum = Sat.add(sum, decay(r.r0, r.tLost, nowMs))
        return sum
    }

    /** Attempts of this requester live on [node] at [nowMs] (a past-deadline attempt is no longer live). */
    @Synchronized fun liveCount(node: String, nowMs: Long): Int = live.values.count { it.node == node && (it.deadlineAtMs == null || it.deadlineAtMs > nowMs) }

    /**
     * The E3 of a cloud provider: 0 below [MeshConfig.cloudConcurrency] live attempts; at or above it, the work beyond the free slots drains at `cloudConcurrency` in parallel:
     * `ceil((live - concurrency + 1) * meanLiveMs / concurrency)`. Deterministic, integer.
     */
    @Synchronized fun cloudQueueMs(provider: String, nowMs: Long): Long {
        val node = cloudNode(provider)
        val ls = live.values.filter { it.node == node && (it.deadlineAtMs == null || it.deadlineAtMs > nowMs) }
        if (ls.size < cfg.cloudConcurrency) return 0
        val mean = Sat.floorDiv(ls.fold(0L) { a, l -> Sat.add(a, l.estTotalMs) }, ls.size.toLong())
        return Sat.ceilDiv(Sat.mul((ls.size - cfg.cloudConcurrency + 1).toLong(), mean), cfg.cloudConcurrency.toLong())
    }

    /** Drops residues that decayed to 0 (housekeeping only; a read does not depend on it). */
    @Synchronized fun prune(nowMs: Long) {
        residues.removeAll { decay(it.r0, it.tLost, nowMs) == 0L }
    }

    @Synchronized fun liveAttempts(): Int = live.size

    companion object {
        const val SELF = "self"
        fun cloudNode(provider: String) = "cloud:$provider"
    }
}

/** The SELF queue term from the local engine's occupancy (S3 work item B). */
object SelfQueue {
    /** `max(engine's own estimate or (waiting + running) * selfQueueItemMs, this requester's reservations on SELF)`: the engine already counts attempts it holds, so the two are not added. */
    fun queueMs(occ: EngineOccupancy, selfReservedMs: Long, cfg: MeshConfig): Long {
        val engine = occ.estQueueMs ?: Sat.mul((occ.queued + if (occ.running) 1 else 0).toLong(), cfg.selfQueueItemMs)
        return maxOf(engine, selfReservedMs)
    }
}

/** Freezes the live inputs of this requester into a snapshot (design 7.9): every mutable thing (book, occupancy, tie key, advice) is read once, here, and `plan()` sees values only. */
object SnapshotBuilder {
    fun freeze(
        base: MeshSnapshot,
        book: ReservationBook,
        occupancy: EngineOccupancy,
        ownNikPin: String?,
        advice: AdviceState?,
    ): MeshSnapshot {
        val now = base.nowMonoMs
        val cfg = base.config
        val peers = base.peers.map { p -> p.copy(ownReservationsMs = book.reservedMs(p.nodeId, now)) }
        val selfSit = base.self.self?.let { it.copy(localQueueMs = SelfQueue.queueMs(occupancy, book.reservedMs(ReservationBook.SELF, now), cfg)) }
        val self = base.self.copy(self = selfSit)
        val providers = base.cloud.keysPresent.toSortedSet()
        val q = providers.associateWith { book.cloudQueueMs(it, now) }.filterValues { it > 0 }
        return base.copy(
            peers = peers, self = self, cloud = base.cloud.copy(queueMs = q),
            requesterTieKey = ownNikPin?.let { TieBreak.keyFor(it) }, advice = advice,
        )
    }
}
