package xyz.mdhv.asom.meshrouter

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * The peer-body normaliser (T16, CD-BH2; S3 A8). A request body forwarded to a peer carries an allow-list of fields only: `model` (rewritten to the offered concrete id),
 * `messages`, `prompt`, `input`, `stream`, `stream_options`, `max_tokens`, `max_completion_tokens`, `temperature`, `top_p`, `stop`, `seed`. `user`, `metadata`,
 * `safety_identifier`, `prompt_cache_key`, `store`, and anything unknown are dropped, and so are `tools` and `response_format` (a peer declares no support for them in S3, so a
 * body that needs them has no peer candidate: [needsUnsupported]). The dropped field NAMES (never values) go on the request's terminal row (`droppedFields`).
 * Provider pass-through (the cloud tier) is unchanged: this runs on peer attempts only.
 */
object PeerBody {
    val ALLOWED: Set<String> = setOf("model", "messages", "prompt", "input", "stream", "stream_options", "max_tokens", "max_completion_tokens", "temperature", "top_p", "stop", "seed")

    /** Fields a peer engine must declare support for; S3 manifests declare none, so a body that uses them is not sent to peers. */
    val NEEDS_DECLARED_SUPPORT: Set<String> = setOf("tools", "response_format")

    class Result(val body: JsonObject, val dropped: List<String>)

    fun normalise(body: JsonObject, offeredModel: String): Result {
        val dropped = body.keys.filter { it !in ALLOWED }.sorted()
        val out = buildJsonObject {
            for ((k, v) in body) if (k in ALLOWED) put(k, if (k == "model") JsonPrimitive(offeredModel) else v as JsonElement)
        }
        return Result(out, dropped)
    }

    fun needsUnsupported(body: JsonObject): Boolean = body.keys.any { it in NEEDS_DECLARED_SUPPORT }
}
