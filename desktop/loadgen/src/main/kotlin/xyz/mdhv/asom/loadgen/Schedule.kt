package xyz.mdhv.asom.loadgen

import java.security.MessageDigest
import java.util.SplittableRandom
import kotlin.math.ln
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** One request of a schedule: when it is due, which phase it belongs to, and its body. The body is generated from the seed alone. */
class Planned(val index: Int, val atMs: Long, val phase: String, val concurrency: Int, val stream: Boolean, val promptTokens: Int, val maxTokens: Int, val body: JsonObject)

/**
 * The seeded, deterministic schedule: the same profile and seed give byte-identical requests at identical offsets, on every machine (a `SplittableRandom` stream, no clock,
 * no host state). Arrivals are an open-loop Poisson process per phase, so a slow node does not slow the offered load (queueing shows up as `queuedMs`).
 */
object Schedule {
    private val WORDS = listOf(
        "river", "lantern", "orbit", "copper", "meadow", "signal", "harbor", "violet", "granite", "ember", "quartz", "willow", "compass", "marble", "falcon", "tundra",
        "saffron", "ribbon", "cinder", "prairie", "mirror", "thistle", "glacier", "anchor", "pebble", "velvet", "cobalt", "lichen", "bramble", "zephyr", "amber", "kestrel",
    )

    fun build(profile: Profile, seed: Long): List<Planned> {
        val rnd = SplittableRandom(seed)
        val out = ArrayList<Planned>()
        var base = 0L
        for (ph in profile.phases) {
            var t = 0.0
            while (true) {
                val u = 1.0 - rnd.nextDouble() // (0, 1]
                t += -ln(u) / ph.rps * 1000.0
                val at = Math.round(t)
                if (at >= ph.durationMs) break
                val stream = rnd.nextInt(1000) < ph.streamPermille
                val pt = ph.promptTokens.first + rnd.nextInt(ph.promptTokens.last - ph.promptTokens.first + 1)
                val mt = ph.maxTokens.first + rnd.nextInt(ph.maxTokens.last - ph.maxTokens.first + 1)
                out += Planned(out.size, base + at, ph.name, ph.concurrency, stream, pt, mt, body(profile.model, stream, pt, mt, rnd))
            }
            base += ph.durationMs
        }
        return out
    }

    /** About four characters per token; the words are drawn from the seed, so the text is reproducible and carries nothing from the host. */
    private fun body(model: String, stream: Boolean, promptTokens: Int, maxTokens: Int, rnd: SplittableRandom): JsonObject {
        val sb = StringBuilder("Tell a short story about")
        while (sb.length < promptTokens * 4) sb.append(' ').append(WORDS[rnd.nextInt(WORDS.size)])
        return JsonObject(
            linkedMapOf(
                "model" to JsonPrimitive(model),
                "stream" to JsonPrimitive(stream),
                "max_tokens" to JsonPrimitive(maxTokens),
                "messages" to JsonArray(listOf(JsonObject(linkedMapOf("role" to JsonPrimitive("user"), "content" to JsonPrimitive(sb.toString()))))),
            ),
        )
    }

    /** A digest of everything that defines the schedule; two runs with the same profile and seed print the same value. */
    fun digest(s: List<Planned>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in s) md.update("${p.index}|${p.atMs}|${p.phase}|${p.stream}|${p.body}\n".toByteArray(Charsets.UTF_8))
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
