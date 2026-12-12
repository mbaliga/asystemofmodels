package xyz.mdhv.asom.contract

/**
 * Typed error codes of the public contract (brief §5.6). Serialized into the
 * OpenAI error envelope's `code` field. FROZEN — no additions without owner
 * sign-off.
 */
enum class AsomErrorCode(val httpStatus: Int, val openAiType: String) {
    /** Caller has never paired (no bearer token / unknown token). */
    NOT_PAIRED(401, "authentication_error"),

    /** Caller's pairing token was revoked from the Hotspot tab. */
    TOKEN_REVOKED(401, "authentication_error"),

    /** No stored user key for any provider that could serve the request. */
    NO_PROVIDER_KEY(503, "server_error"),

    /** The requested concrete model id is not in the catalogue. */
    MODEL_UNKNOWN(404, "invalid_request_error"),

    /** Every candidate provider is in circuit-breaker cooldown. */
    ALL_PROVIDERS_COOLING(503, "server_error"),

    /** v1 ships no local engine; `local-only` always fails with this (brief §2). */
    LOCAL_ENGINE_ABSENT(501, "server_error"),

    /** Driver cannot translate a body field (e.g. `tools` on the Anthropic driver, §5.9). */
    UNSUPPORTED_BY_DRIVER(501, "invalid_request_error"),

    /**
     * S2 (roadmap v2): the local request cannot fit the engine context. Raised before decode
     * when promptTokens >= n_ctx, or max_tokens is given and promptTokens + max_tokens > n_ctx.
     */
    CONTEXT_OVERFLOW(400, "invalid_request_error"),

    /** S2 (roadmap v2): the local engine's RAM guard refused to load/run the model. */
    MODEL_OOM(503, "server_error"),

    /**
     * S3 A7 (D5): returned only when a peer attempt's intent ledger row cannot be made durable and no local
     * candidate remains. Mesh paths only.
     */
    LEDGER_UNAVAILABLE(503, "server_error"),
}

/**
 * SSE in-band error values (S3 A5). NOT an [AsomErrorCode]: no HTTP status, and no `[DONE]` follows the event.
 */
object SseErrorCodes {
    const val MESH_STREAM_INTERRUPTED = "MESH_STREAM_INTERRUPTED"
}

/** Exception carrying a typed contract error through server/router layers. */
class AsomException(
    val code: AsomErrorCode,
    override val message: String,
) : Exception(message)
