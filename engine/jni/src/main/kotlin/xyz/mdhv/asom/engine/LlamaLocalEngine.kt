package xyz.mdhv.asom.engine

import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.inference.EngineInfo
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel

/** Free RAM the engine may use right now. Android: ActivityManager.MemoryInfo.availMem; desktop: the OS report. */
fun interface MemoryProbe {
    fun availableBytes(): Long
}

data class EngineConfig(
    val nThreads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
    val nCtx: Int = RamRule.CATALOGUE_NCTX,
    val nGpuLayers: Int = 0,
)

/**
 * The llama.cpp [LocalEngine] for every JVM host (Android, Wear, desktop, Ubuntu Touch).
 *
 *  - [installedModels]: catalogue models whose `verified.json` exists and whose `weights.gguf` size matches.
 *  - Single-flight FIFO generation queue; an LRU of ONE loaded model.
 *  - RAM guard before every load: `RamRule.need(bytes, kvBytesPerToken, nCtx) > memory.availableBytes()` -> MODEL_OOM.
 *  - Cancelling the caller calls `asom_cancel` (an abort callback also interrupts prompt prefill) and the queue is free
 *    as soon as the native call has returned.
 *  - OD-14 crash contract: a native load failure is a typed exception and leaves no handle behind.
 */
class LlamaLocalEngine(
    private val layout: ModelLayout,
    private val catalogue: () -> Catalogue,
    private val memory: MemoryProbe,
    private val config: EngineConfig = EngineConfig(),
    private val runtime: EngineRuntime = LlamaRuntime(),
) : LocalEngine {

    override val hasLocalEngine: Boolean = true

    private val queue = Mutex() // kotlinx Mutex is fair: FIFO
    @Volatile
    private var current: Loaded? = null

    private class Loaded(val id: String, val handle: ModelHandle)

    // ------------------------------------------------------------------ LocalEngine

    override fun installedModels(): List<LocalModel> {
        val loadedId = current?.id
        return catalogue().models.mapNotNull { m ->
            val bytes = m.files.firstOrNull()?.bytes ?: return@mapNotNull null
            if (isInstalled(m, bytes)) LocalModel(m.id, bytes, loaded = m.id == loadedId) else null
        }
    }

    override fun describe(): EngineInfo {
        val backends = Regex("backends=([^;]*)").find(runtime.backendInfo())?.groupValues?.get(1)
            ?.split(',')?.filter { it.isNotBlank() }.orEmpty()
        val commit = runtime.version().trim().split(' ').lastOrNull().orEmpty()
        return EngineInfo(name = "llama.cpp", engineCommit = commit, backend = backends.joinToString("+").ifEmpty { "CPU" }, present = true)
    }

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject {
        val req = ChatRequest.parse(rawRequest)
        val text = StringBuilder()
        var finish = "stop"
        var usage = Usage(0, 0)
        runGeneration(req) { piece -> text.append(piece); false }.let { outcome ->
            finish = outcome.finishReason
            usage = outcome.usage
        }
        return buildJsonObject {
            put("id", "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").take(24))
            put("object", "chat.completion")
            put("created", System.currentTimeMillis() / 1000)
            put("model", req.model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    putJsonObject("message") { put("role", "assistant"); put("content", text.toString()) }
                    put("finish_reason", finish)
                })
            })
            put("usage", usage.toJson())
        }
    }

    override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = channelFlow {
        val req = ChatRequest.parse(rawRequest)
        val id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").take(24)
        val created = System.currentTimeMillis() / 1000
        var first = true
        fun chunk(delta: JsonObject, finish: String?, usage: Usage?): JsonObject = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", req.model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", delta)
                    put("finish_reason", finish?.let { JsonPrimitive(it) } ?: JsonNull)
                })
            })
            if (usage != null) put("usage", usage.toJson())
        }
        // Errors (CONTEXT_OVERFLOW, MODEL_UNKNOWN, MODEL_OOM) happen before the first emission, so a caller that commits
        // headers on the first chunk never has to report an error after the fact.
        val outcome = runGeneration(req) { piece ->
            val delta = buildJsonObject {
                if (first) put("role", "assistant")
                put("content", piece)
            }
            first = false
            trySendBlocking(chunk(delta, null, null)).isFailure
        }
        val delta = buildJsonObject { if (first) { put("role", "assistant"); put("content", "") } }
        send(chunk(delta, outcome.finishReason, if (req.includeUsage) outcome.usage else null))
    }

    // ------------------------------------------------------------------ generation

    private class Outcome(val finishReason: String, val usage: Usage)

    private data class Usage(val promptTokens: Int, val completionTokens: Int) {
        fun toJson(): JsonObject = buildJsonObject {
            put("prompt_tokens", promptTokens)
            put("completion_tokens", completionTokens)
            put("total_tokens", promptTokens + completionTokens)
        }
    }

    /** Runs one request through the FIFO queue. [onPiece] returns true to cancel. Throws typed [AsomException]s. */
    private suspend fun runGeneration(req: ChatRequest, onPiece: (String) -> Boolean): Outcome {
        val entry = catalogue().model(req.model)
        val bytes = entry?.files?.firstOrNull()?.bytes
        if (entry == null || bytes == null || !isInstalled(entry, bytes)) {
            throw AsomException(AsomErrorCode.MODEL_UNKNOWN, "model not installed locally")
        }
        return queue.withLock {
            val loaded = ensureLoaded(entry, bytes)
            val handle = loaded.handle
            val prompt = ChatTemplates.render(handle, entry.chatTemplate, req.messages).text
            val params = GenParams(req.maxTokens, req.temperature, req.topP, req.seed, req.stop)
            var cancelRequested = false
            val code = blockingNative(handle) {
                handle.generate(prompt, params) { bytesOut ->
                    if (cancelRequested) return@generate true
                    val cancel = onPiece(String(bytesOut, Charsets.UTF_8))
                    if (cancel) cancelRequested = true
                    cancel
                }
            }
            val stats = handle.stats()
            when (code) {
                GenResult.OK -> Outcome("stop", Usage(stats.promptTokens, stats.genTokens))
                GenResult.LENGTH -> Outcome("length", Usage(stats.promptTokens, stats.genTokens))
                GenResult.CONTEXT_OVERFLOW -> throw AsomException(
                    AsomErrorCode.CONTEXT_OVERFLOW,
                    "prompt of ${stats.promptTokens} tokens does not fit the context of ${config.nCtx} tokens" +
                        (if (req.maxTokens >= 0) " with max_tokens ${req.maxTokens}" else ""),
                )
                GenResult.CANCELLED -> throw CancellationException("generation cancelled")
                GenResult.ERROR -> throw EngineNativeException("generation failed in the native engine")
            }
        }
    }

    /**
     * Runs a blocking native call off the caller's thread. If the caller is cancelled, asom_cancel is sent (repeatedly,
     * until the native call has returned, so a cancel that races the start of the call is not lost) and the queue lock
     * is held until the call really stopped.
     */
    private suspend fun <T> blockingNative(handle: ModelHandle, block: () -> T): T = coroutineScope {
        val work = async(Dispatchers.IO) { block() }
        try {
            work.await()
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                while (!work.isCompleted) {
                    handle.cancel()
                    delay(5)
                }
            }
            throw e
        }
    }

    // ------------------------------------------------------------------ model lifecycle

    private fun isInstalled(m: ModelEntry, bytes: Long): Boolean {
        val weights = layout.weights(m.id)
        return layout.verified(m.id).isFile && weights.isFile && weights.length() == bytes
    }

    /** LRU of one: evict the current model when another is requested, then guard RAM, then load. */
    private suspend fun ensureLoaded(entry: ModelEntry, bytes: Long): Loaded {
        current?.takeIf { it.id == entry.id }?.let { return it }
        withContext(Dispatchers.IO) { current?.handle?.close() }
        current = null
        val kv = entry.files.firstOrNull()?.kvBytesPerToken ?: 0L
        val need = RamRule.need(bytes, kv, config.nCtx)
        val available = memory.availableBytes()
        if (need > available) {
            throw AsomException(AsomErrorCode.MODEL_OOM, "model '${entry.id}' needs about $need bytes of RAM, $available available")
        }
        val handle = try {
            withContext(Dispatchers.IO) {
                runtime.load(layout.weights(entry.id), config.nCtx, config.nThreads, config.nGpuLayers)
            }
        } catch (e: EngineLoadException) {
            throw AsomException(AsomErrorCode.MODEL_OOM, "model '${entry.id}' could not be loaded: ${e.message}")
        }
        return Loaded(entry.id, handle).also { current = it }
    }

    /** Unloads the model (waits for a running generation to finish). */
    suspend fun close() {
        queue.withLock {
            withContext(Dispatchers.IO) { current?.handle?.close() }
            current = null
        }
    }

    /** Test and conformance access to the loaded handle (NLL, stats). Null when no model is loaded. */
    suspend fun <T> withHandle(modelId: String, block: (ModelHandle) -> T): T {
        val entry = catalogue().model(modelId)
        val bytes = entry?.files?.firstOrNull()?.bytes
        if (entry == null || bytes == null || !isInstalled(entry, bytes)) throw AsomException(AsomErrorCode.MODEL_UNKNOWN, "model not installed locally")
        return queue.withLock { withContext(Dispatchers.IO) { block(ensureLoaded(entry, bytes).handle) } }
    }
}

/** The OpenAI chat request fields the engine understands. */
internal data class ChatRequest(
    val model: String,
    val messages: List<ChatMessage>,
    /** -1 when the request has no max_tokens: n_ctx - prompt tokens. */
    val maxTokens: Int,
    val temperature: Float,
    val topP: Float,
    val seed: Int,
    val stop: List<String>,
    val includeUsage: Boolean,
) {
    companion object {
        /** OpenAI's own default is 1.0; small local models are steadier at 0.8 (the llama.cpp default). */
        const val DEFAULT_TEMPERATURE = 0.8f

        fun parse(raw: JsonObject): ChatRequest {
            val model = raw["model"]?.jsonPrimitive?.contentOrNull
                ?: throw AsomException(AsomErrorCode.MODEL_UNKNOWN, "request body has no 'model' field")
            val messages = (raw["messages"] as? JsonArray)?.map { m ->
                val o = m.jsonObject
                ChatMessage(o["role"]?.jsonPrimitive?.contentOrNull ?: "user", contentText(o["content"]))
            }.orEmpty()
            val maxTokens = (raw["max_tokens"] ?: raw["max_completion_tokens"])?.let { it as? JsonPrimitive }?.intOrNull
            val stop = when (val s = raw["stop"]) {
                is JsonPrimitive -> listOfNotNull(s.contentOrNull)
                is JsonArray -> s.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                else -> emptyList()
            }.filter { it.isNotEmpty() }.take(4)
            return ChatRequest(
                model = model,
                messages = messages,
                maxTokens = if (maxTokens == null || maxTokens < 0) -1 else maxTokens,
                temperature = (raw["temperature"] as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: DEFAULT_TEMPERATURE,
                topP = (raw["top_p"] as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: 1f,
                seed = (raw["seed"] as? JsonPrimitive)?.intOrNull ?: System.nanoTime().toInt(),
                stop = stop,
                includeUsage = (raw["stream_options"] as? JsonObject)?.get("include_usage")?.jsonPrimitive?.booleanOrNull == true,
            )
        }

        private fun contentText(c: JsonElement?): String = when (c) {
            null, JsonNull -> ""
            is JsonPrimitive -> c.contentOrNull.orEmpty()
            is JsonArray -> c.joinToString("") { part ->
                val o = part as? JsonObject
                if (o?.get("type")?.jsonPrimitive?.contentOrNull == "text") o["text"]?.jsonPrimitive?.contentOrNull.orEmpty() else ""
            }
            else -> ""
        }
    }
}
