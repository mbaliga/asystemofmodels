package xyz.mdhv.asom.loadgen

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.mdhv.asom.desktop.control.ControlCommand

/** What one request did, as the generator saw it. `servedBy`, `egress` and `failover` are the node's echo headers (design 8.4: one RouteRecord builds them and the ledger row). */
class Outcome(
    val index: Int,
    val phase: String,
    val stream: Boolean,
    val dueMs: Long,
    val startWallMs: Long,
    val queuedMs: Long,
    val totalMs: Long,
    val ttftMs: Long?,
    val status: Long,
    val servedBy: String?,
    val egress: String?,
    val failover: String?,
    val interrupted: Boolean,
    val attempts: Long?,
    val error: String?,
    val responseChars: Long,
) {
    fun toJson(): JsonObject = jobj(
        "idx" to jnum(index.toLong()), "phase" to JsonPrimitive(phase), "stream" to JsonPrimitive(stream), "dueMs" to jnum(dueMs), "startWallMs" to jnum(startWallMs),
        "queuedMs" to jnum(queuedMs), "totalMs" to jnum(totalMs), "ttftMs" to (ttftMs?.let { jnum(it) } ?: JsonNull), "status" to jnum(status),
        "servedBy" to jstr(servedBy), "egress" to jstr(egress), "failover" to jstr(failover), "interrupted" to JsonPrimitive(interrupted),
        "attempts" to (attempts?.let { jnum(it) } ?: JsonNull), "error" to jstr(error), "responseChars" to jnum(responseChars),
    )

    companion object {
        fun fromJson(o: JsonObject) = Outcome(
            (o.long("idx") ?: 0).toInt(), o.str("phase") ?: "", o.bool("stream") == true, o.long("dueMs") ?: 0, o.long("startWallMs") ?: 0, o.long("queuedMs") ?: 0, o.long("totalMs") ?: 0,
            o.long("ttftMs"), o.long("status") ?: 0, o.str("servedBy"), o.str("egress"), o.str("failover"), o.bool("interrupted") == true, o.long("attempts"), o.str("error"), o.long("responseChars") ?: 0,
        )
    }
}

/** Counts the requests in flight over ALL phases: a request waits until fewer than ITS phase's `concurrency` are in flight, so a phase boundary never lets the total exceed the larger of the two limits. */
private class Gate {
    private val lock = Object()
    private var inFlight = 0

    fun acquire(limit: Int) = synchronized(lock) {
        while (inFlight >= limit) lock.wait()
        inFlight++
    }

    fun release() = synchronized(lock) {
        inFlight--
        lock.notifyAll()
    }
}

class RunSummary(val planned: Int, val completed: Int, val ok: Int, val failed: Int, val startedWallMs: Long, val endedWallMs: Long, val scheduleDigest: String)

/**
 * Plays a [Schedule] against a node through a [NodeLink]. Arrivals are open-loop (a request is due at its scheduled offset whether or not earlier ones finished); the phase's
 * `concurrency` bounds the requests in flight (see [Gate]), and a request that waits for a slot records the wait as `queuedMs`. Every finished request is written to [sink] as one line at once, so a run
 * that dies halfway still leaves its evidence. The request body never appears in a result.
 */
class Runner(private val link: NodeLink, private val clock: LoadClock, private val sink: (String) -> Unit) {

    fun run(schedule: List<Planned>, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): RunSummary {
        val gate = Gate()
        val pool = Executors.newCachedThreadPool { r -> Thread(r, "asom-loadgen-worker").apply { isDaemon = true } }
        val latch = CountDownLatch(schedule.size)
        val done = AtomicInteger()
        val ok = AtomicInteger()
        val failed = AtomicInteger()
        val t0 = clock.monoMs()
        val wall0 = clock.nowMs()
        try {
            for (p in schedule) {
                val wait = p.atMs - (clock.monoMs() - t0)
                if (wait > 0) clock.sleepMs(wait)
                pool.execute {
                    try {
                        val o = one(p, gate, t0)
                        synchronized(sink) { sink(o.toJson().toString()) }
                        if (o.status in 200..299 && o.error == null) ok.incrementAndGet() else failed.incrementAndGet()
                        onProgress(done.incrementAndGet(), schedule.size)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            latch.await()
        } finally {
            pool.shutdown()
        }
        return RunSummary(schedule.size, done.get(), ok.get(), failed.get(), wall0, clock.nowMs(), Schedule.digest(schedule))
    }

    private fun one(p: Planned, gate: Gate, t0: Long): Outcome {
        gate.acquire(p.concurrency)
        try {
            val started = clock.monoMs()
            val queued = (started - t0 - p.atMs).coerceAtLeast(0)
            val wall = clock.nowMs()
            var first = -1L
            var chars = 0L
            return try {
                val r = link.call(ControlCommand.INFER, jobj("body" to p.body)) { c ->
                    if (first < 0 && c.isNotEmpty()) first = clock.monoMs() - started
                    chars += c.length
                }
                val total = clock.monoMs() - started
                val res = r.result
                val headers = res?.get("headers") as? JsonObject
                fun h(name: String): String? = headers?.entries?.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.let { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.content }
                val err = if (r.ok) res?.str("error") else (r.code?.name ?: "ERROR") + (r.message?.let { ": " + it.take(120) } ?: "")
                Outcome(
                    p.index, p.phase, p.stream, p.atMs, wall, queued, total, if (first >= 0) first else null, res?.long("status") ?: 0, h("X-Asom-Served-By"),
                    h("X-Asom-Egress") ?: res?.str("egress"), h("X-Asom-Failover"), res?.bool("interrupted") == true, res?.long("attempts"), err, chars,
                )
            } catch (e: IOException) {
                Outcome(p.index, p.phase, p.stream, p.atMs, wall, queued, clock.monoMs() - started, null, 0, null, null, null, false, null, "NODE_UNREACHABLE: " + (e.message ?: "").take(120), chars)
            }
        } finally {
            gate.release()
        }
    }
}
