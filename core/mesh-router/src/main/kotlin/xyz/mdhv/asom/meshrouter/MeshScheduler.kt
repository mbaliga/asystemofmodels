package xyz.mdhv.asom.meshrouter

enum class WorkPriority { INTERACTIVE, BATCH }

/** One node a chunk may run on. [speedPermille] is its speed relative to the reference the work was estimated on (1000 = the reference). */
data class SchedNode(val id: String, val speedPermille: Long)

/** [workMs] is the estimated work of the chunk on the reference node. */
data class Chunk(val id: String, val workMs: Long)

data class Assignment(val chunkId: String, val nodeId: String, val estMs: Long, val startAfterMs: Long)

/**
 * `MeshScheduler` (S3_PLAN 4.9; ARCHITECTURE line 163): list scheduling for divisible work (bench sweeps, embedding batches, multi-document summaries). It is a LIBRARY for the
 * loadgen's batch mode and for S4. It is NOT wired to `/v1/embeddings`, because RC-8 is not approved.
 *
 * - Chunks of at most [maxChunkMs] (10 s) of estimated work ([split]).
 * - Longest chunk first (ties by id); each next chunk goes to `argmin(reservedMs(n) + estChunkMs(n))` (ties by node id); the placement reserves `estChunkMs` on that node.
 * - `priority = BATCH` is admitted only when no interactive work is queued; otherwise [plan] returns null and nothing is reserved.
 * - Re-planned after every completion ([complete] releases the finished chunk's reservation, and [replan] re-places the chunks that have not started).
 */
class MeshScheduler(private val book: ReservationBook, private val interactiveQueued: () -> Int, private val maxChunkMs: Long = 10_000) {
    private val placed = LinkedHashMap<String, String>()

    /** Splits [totalWorkMs] into chunks of at most [maxChunkMs], the last one holding the remainder. Ids are `<prefix>-<n>`. */
    fun split(prefix: String, totalWorkMs: Long): List<Chunk> {
        require(totalWorkMs >= 0)
        val out = ArrayList<Chunk>()
        var left = totalWorkMs
        var n = 0
        while (left > 0) {
            val w = minOf(left, maxChunkMs)
            out += Chunk("$prefix-${n++}", w)
            left -= w
        }
        return out
    }

    fun estChunkMs(c: Chunk, n: SchedNode): Long = Sat.ceilDiv(Sat.mul(c.workMs, 1_000), maxOf(1L, n.speedPermille))

    /** Null when [priority] is BATCH and interactive work is queued. Deterministic: the same book, chunks and nodes give the same assignments. */
    @Synchronized fun plan(chunks: List<Chunk>, nodes: List<SchedNode>, nowMs: Long, priority: WorkPriority): List<Assignment>? {
        if (nodes.isEmpty()) return emptyList()
        if (priority == WorkPriority.BATCH && interactiveQueued() > 0) return null
        val sortedNodes = nodes.sortedBy { it.id }
        val out = ArrayList<Assignment>()
        for (c in chunks.sortedWith(compareByDescending<Chunk> { it.workMs }.thenBy { it.id })) {
            var best: SchedNode? = null
            var bestFinish = Long.MAX_VALUE
            var bestBefore = 0L
            for (n in sortedNodes) {
                val before = book.reservedMs(n.id, nowMs)
                val finish = Sat.add(before, estChunkMs(c, n))
                if (finish < bestFinish) { best = n; bestFinish = finish; bestBefore = before }
            }
            val node = best!!
            val est = estChunkMs(c, node)
            book.reserve(c.id, node.id, est)
            placed[c.id] = node.id
            out += Assignment(c.id, node.id, est, bestBefore)
        }
        return out
    }

    /** The chunk finished (or failed): its reservation is released to 0. */
    @Synchronized fun complete(chunkId: String) {
        book.release(chunkId)
        placed.remove(chunkId)
    }

    /** Re-planned after every completion: the chunks that have not started give their reservations back and are placed again against the new book. */
    @Synchronized fun replan(notStarted: List<Chunk>, nodes: List<SchedNode>, nowMs: Long, priority: WorkPriority): List<Assignment>? {
        for (c in notStarted) { book.release(c.id); placed.remove(c.id) }
        return plan(notStarted, nodes, nowMs, priority)
    }

    @Synchronized fun placementOf(chunkId: String): String? = placed[chunkId]
}
