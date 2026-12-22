package xyz.mdhv.asom.loadgen

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

/** One phase of a profile: an open-loop arrival process at [rps] for [durationMs], served by at most [concurrency] workers. */
data class Phase(
    val name: String,
    val durationMs: Long,
    val rps: Double,
    val concurrency: Int,
    /** Parts per thousand of requests that stream. */
    val streamPermille: Int,
    val promptTokens: IntRange,
    val maxTokens: IntRange,
)

/** `asom.loadgen-profile/1`. [model] is the raw `model` field of every request (a concrete id or a virtual policy). */
data class Profile(val name: String, val model: String, val phases: List<Phase>) {
    val totalMs: Long get() = phases.sumOf { it.durationMs }

    /** Overrides from the command line. [durationMs] rescales every phase in proportion; [rps] and [concurrency] replace every phase's value. */
    fun with(durationMs: Long?, rps: Double?, concurrency: Int?, model: String?): Profile {
        val scale = if (durationMs != null && totalMs > 0) durationMs.toDouble() / totalMs else 1.0
        return copy(
            model = model ?: this.model,
            phases = phases.map {
                it.copy(
                    durationMs = if (durationMs != null) maxOf(1L, Math.round(it.durationMs * scale)) else it.durationMs,
                    rps = rps ?: it.rps,
                    concurrency = concurrency ?: it.concurrency,
                )
            },
        )
    }

    companion object {
        const val SCHEMA = "asom.loadgen-profile/1"

        /**
         * 600 s at 2.5 requests per second (about 1 500 requests) with 6 workers: the fleet job's `builtin:sustained`. The offered load is meant to exceed what one node's single-flight engine
         * answers, so that the requester's own queue grows and the router has a reason to place on peers (a first fleet run at 1.2 requests per second and 8 to 48 output tokens was answered
         * 92% by the requesters' own engines: docs/s3/FLEET.md "Findings").
         */
        val SUSTAINED = Profile("sustained", "stories15m", listOf(Phase("steady", 600_000, 2.5, 6, 700, 16..160, 32..96)))

        /** A quiet start, a 20 s burst at 8 requests per second that exceeds one lender's single flight, then a tail. */
        val BURST = Profile(
            "burst", "stories15m",
            listOf(
                Phase("quiet", 10_000, 0.5, 2, 500, 16..64, 8..24),
                Phase("burst", 20_000, 8.0, 16, 800, 32..200, 16..64),
                Phase("tail", 10_000, 0.5, 2, 500, 16..64, 8..24),
            ),
        )

        /** Alternating 30 s of light and heavy load, streaming and not, short and long prompts. */
        val MIXED = Profile(
            "mixed", "stories15m",
            List(6) { i -> if (i % 2 == 0) Phase("light-$i", 30_000, 1.0, 4, 600, 8..96, 8..32) else Phase("heavy-$i", 30_000, 4.0, 12, 800, 64..400, 16..96) },
        )

        fun builtin(name: String): Profile? = when (name) {
            "sustained" -> SUSTAINED
            "burst" -> BURST
            "mixed" -> MIXED
            else -> null
        }

        /** `builtin:<name>` or a path to a profile JSON file. */
        fun resolve(spec: String): Profile {
            if (spec.startsWith("builtin:")) return builtin(spec.removePrefix("builtin:")) ?: throw IllegalArgumentException("unknown builtin profile '${spec.removePrefix("builtin:")}' (sustained, burst, mixed)")
            return parse(Files.readString(Path.of(spec), Charsets.UTF_8))
        }

        fun parse(text: String): Profile {
            val o = Json.parseToJsonElement(text) as? JsonObject ?: throw IllegalArgumentException("a profile is a JSON object")
            require(o.str("schema") == SCHEMA) { "profile schema must be $SCHEMA" }
            val phases = (o["phases"] as? JsonArray)?.map { e ->
                val p = e as? JsonObject ?: throw IllegalArgumentException("a phase is an object")
                fun range(k: String, d: IntRange): IntRange {
                    val a = p[k] as? JsonArray ?: return d
                    require(a.size == 2) { "$k is [min,max]" }
                    val lo = (a[0] as JsonPrimitive).content.toInt(); val hi = (a[1] as JsonPrimitive).content.toInt()
                    require(lo in 1..hi) { "$k must satisfy 1 <= min <= max" }
                    return lo..hi
                }
                Phase(
                    p.str("name") ?: "phase", p.long("durationMs") ?: throw IllegalArgumentException("durationMs is required"),
                    (p["rps"] as? JsonPrimitive)?.doubleOrNull ?: throw IllegalArgumentException("rps is required"),
                    (p.long("concurrency") ?: 4L).toInt(), (p.long("streamPermille") ?: 700L).toInt(), range("promptTokens", 16..160), range("maxTokens", 8..48),
                )
            } ?: throw IllegalArgumentException("phases is required")
            require(phases.isNotEmpty()) { "at least one phase" }
            phases.forEach { require(it.durationMs > 0 && it.rps > 0 && it.concurrency in 1..256 && it.streamPermille in 0..1000) { "phase '${it.name}' is out of range" } }
            return Profile(o.str("name") ?: "custom", o.str("model") ?: "stories15m", phases)
        }
    }
}
