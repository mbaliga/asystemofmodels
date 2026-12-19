package xyz.mdhv.asom.inference

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException

/**
 * A deterministic, contract-following LocalEngine for tests: one "token" per whitespace-separated word,
 * replies "5" to the arithmetic question, honours the n_ctx / max_tokens / CONTEXT_OVERFLOW rules and
 * stops promptly when cancelled. [uncancellable] makes decode ignore cancellation (a non-conforming engine).
 */
class ScriptedEngine(
    val nCtx: Int = 2048,
    val modelId: String = "fake",
    val uncancellable: Boolean = false,
    val tokenDelayMs: Long = 5,
    val prefillDelayPerTokenMs: Long = 0,
) : LocalEngine {
    override val hasLocalEngine = true
    override fun installedModels() = listOf(LocalModel(modelId, 1000, true))
    override fun describe() = EngineInfo("scripted", "test", "cpu", true)

    private fun promptTokens(req: JsonObject): Int =
        (req["messages"] as JsonArray).sumOf { it.jsonObject["content"]!!.jsonPrimitive.content.split(Regex("\\s+")).size }

    private fun reply(req: JsonObject): List<String> {
        val text = (req["messages"] as JsonArray).last().jsonObject["content"]!!.jsonPrimitive.content
        return if ("2+3" in text) listOf("5") else (1..400).map { "tok$it" }
    }

    /** Throws before decode when the request cannot fit. Returns the generation budget. */
    private fun budget(req: JsonObject): Pair<Int, Int> {
        if (req["model"]?.jsonPrimitive?.contentOrNull != modelId) throw AsomException(AsomErrorCode.MODEL_UNKNOWN, "model not installed locally")
        val p = promptTokens(req)
        val max = req["max_tokens"]?.jsonPrimitive?.intOrNull
        if (p >= nCtx || (max != null && p + max > nCtx)) throw AsomException(AsomErrorCode.CONTEXT_OVERFLOW, "prompt $p, n_ctx $nCtx")
        return p to (max ?: (nCtx - p))
    }

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject {
        val (p, max) = budget(rawRequest)
        val full = reply(rawRequest)
        val out = full.take(max)
        val finish = if (out.size < full.size) "length" else "stop"
        return buildJsonObject {
            put("object", "chat.completion")
            put("model", modelId)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("message", buildJsonObject { put("role", "assistant"); put("content", out.joinToString(" ")) })
                    put("finish_reason", finish)
                })
            })
            put("usage", usage(p, out.size))
        }
    }

    override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flow {
        val (p, max) = budget(rawRequest)
        if (prefillDelayPerTokenMs > 0) delay(p * prefillDelayPerTokenMs)
        val full = reply(rawRequest)
        val out = full.take(max)
        val includeUsage = rawRequest["stream_options"]?.jsonObject?.get("include_usage")?.jsonPrimitive?.contentOrNull == "true"
        out.forEachIndexed { i, t ->
            if (uncancellable) Thread.sleep(tokenDelayMs) else delay(tokenDelayMs)
            val last = i == out.size - 1
            emit(buildJsonObject {
                put("object", "chat.completion.chunk")
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", buildJsonObject { put("content", "$t ") })
                        put("finish_reason", if (last) JsonPrimitive(if (out.size < full.size) "length" else "stop") else kotlinx.serialization.json.JsonNull)
                    })
                })
                if (last && includeUsage) put("usage", usage(p, out.size))
            })
        }
    }

    private fun usage(p: Int, c: Int) = buildJsonObject {
        put("prompt_tokens", p); put("completion_tokens", c); put("total_tokens", p + c)
    }
}
