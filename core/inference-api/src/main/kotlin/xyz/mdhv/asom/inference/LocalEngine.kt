package xyz.mdhv.asom.inference

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException

/** A model the engine can serve right now. */
@Serializable
data class LocalModel(val id: String, val bytes: Long, val loaded: Boolean)

/** What the engine is. [ABSENT] is the honest answer when no native library is present. */
@Serializable
data class EngineInfo(
    val name: String,
    val engineCommit: String,
    val backend: String,
    val present: Boolean,
) {
    companion object {
        val ABSENT = EngineInfo(name = "none", engineCommit = "", backend = "none", present = false)
    }
}

/**
 * The local generation engine seam. [NoopEngine] is used wherever no native library is present.
 *
 * ## Contract (S2; every implementation must pass [xyz.mdhv.asom.inference.conformance.EngineConformance])
 *
 *  - `rawRequest.model` is the LOCAL model id (as listed by [installedModels]).
 *  - [chatCompletion] returns an OpenAI `chat.completion` JSON object including `usage`.
 *  - [streamChatCompletion] emits `chat.completion.chunk` objects; when
 *    `stream_options.include_usage` is true, `usage` is present in the last chunk.
 *  - `max_tokens` absent means `n_ctx - promptTokens`; generation stops at n_ctx with
 *    `finish_reason: "length"`.
 *  - `CONTEXT_OVERFLOW` iff `promptTokens >= n_ctx`, or `max_tokens` is given and
 *    `promptTokens + max_tokens > n_ctx`. The check runs BEFORE decode; there is no silent truncation.
 *  - Cancelling the collector (or the calling coroutine) stops generation within 1 second, INCLUDING
 *    during prompt prefill: implementations must use llama.cpp's abort callback for that.
 *  - Throws [AsomException] with `MODEL_UNKNOWN` (not installed), `MODEL_OOM` (RAM guard) or
 *    `CONTEXT_OVERFLOW`. The RAM guard uses `xyz.mdhv.asom.catalogue.RamRule`.
 */
interface LocalEngine {
    val hasLocalEngine: Boolean

    /**
     * Runs a chat completion locally. Raw-JSON in/out to mirror the §5.9 pass-through posture.
     *
     * @throws AsomException LOCAL_ENGINE_ABSENT when [hasLocalEngine] is false.
     */
    suspend fun chatCompletion(rawRequest: JsonObject): JsonObject

    /** Models installed and servable now (loaded or loadable on demand). */
    fun installedModels(): List<LocalModel> = emptyList()

    /** Streaming variant of [chatCompletion]. The default flow throws LOCAL_ENGINE_ABSENT when collected. */
    fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flow {
        throw AsomException(AsomErrorCode.LOCAL_ENGINE_ABSENT, "no local engine present")
    }

    fun describe(): EngineInfo = EngineInfo.ABSENT
}

/** The engine that is honest about not existing. */
object NoopEngine : LocalEngine {
    override val hasLocalEngine: Boolean = false

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject =
        throw AsomException(
            AsomErrorCode.LOCAL_ENGINE_ABSENT,
            "asom v1 ships no local generation engine; local-only cannot be served (Phase 2)",
        )
}
