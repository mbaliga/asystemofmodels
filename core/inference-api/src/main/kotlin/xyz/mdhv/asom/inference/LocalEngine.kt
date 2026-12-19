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
 * What the engine is doing right now, for the mesh router's SELF queue term (S3, additive; ratification pending OD-5).
 *
 * [queued] requests wait behind the running one, [running] says a request is decoding, [loadedModelId] is the one model resident (an engine that keeps
 * the LRU of one model reports it; null when none or unknown) and [estQueueMs] is the engine's own estimate of the wait for a new request (null when it
 * has none: the router then derives one from [queued]).
 */
data class EngineOccupancy(
    val queued: Int,
    val running: Boolean,
    val loadedModelId: String?,
    val estQueueMs: Long?,
) {
    companion object {
        val IDLE = EngineOccupancy(0, false, null, null)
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

    /**
     * S3 (additive): the engine's occupancy. The default (0, false, null, null) keeps [NoopEngine] and every existing implementation compiling unchanged.
     * `LlamaLocalEngine` (engine/jni, not owned by s3-mesh-router) should override it from its single FIFO queue and its LRU of one model; until it does a
     * consumer wraps it in a queue-counting decorator.
     */
    fun occupancy(): EngineOccupancy = EngineOccupancy.IDLE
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
