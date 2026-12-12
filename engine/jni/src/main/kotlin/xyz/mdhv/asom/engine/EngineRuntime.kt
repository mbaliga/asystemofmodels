package xyz.mdhv.asom.engine

import java.io.File

data class ChatMessage(val role: String, val content: String)

data class ModelInfo(val nCtxTrain: Int, val nVocab: Int, val hasChatTemplate: Boolean, val sizeBytes: Long, val nCtx: Int)

data class GenParams(
    /** -1 = n_ctx - prompt tokens. */
    val maxTokens: Int,
    /** 0 = greedy. */
    val temperature: Float,
    val topP: Float,
    val seed: Int,
    val stop: List<String>,
)

enum class GenResult {
    /** End-of-generation token or a stop string. */
    OK,

    /** max_tokens or n_ctx reached. */
    LENGTH,
    CONTEXT_OVERFLOW,
    CANCELLED,
    ERROR,
    ;

    companion object {
        fun fromCode(code: Int): GenResult = when (code) {
            0 -> OK
            1 -> LENGTH
            2 -> CONTEXT_OVERFLOW
            3 -> CANCELLED
            else -> ERROR
        }
    }
}

data class GenStats(
    val promptTokens: Int,
    val genTokens: Int,
    val tPrefillMs: Double,
    val tGenMs: Double,
    val abortedInPrefill: Boolean,
)

data class NllResult(val meanNll: Double, val tokens: Int)

/** One loaded model. Single-threaded use except [cancel], which may be called from any thread while [generate] runs. */
interface ModelHandle : AutoCloseable {
    val info: ModelInfo

    /** The formatted prompt, or null when the template (embedded when [template] is null) cannot be used. */
    fun applyTemplate(template: String?, messages: List<ChatMessage>, addAssistant: Boolean): String?

    /** Blocking. [sink] receives UTF-8 bytes; it returns true to cancel. */
    fun generate(prompt: String, params: GenParams, sink: TokenSink): GenResult

    /** Interrupts [generate], including during prompt prefill. */
    fun cancel()

    fun stats(): GenStats

    /** Mean negative log-likelihood (nats per token) of [text], teacher-forced. */
    fun nll(text: String): NllResult
}

/** The seam between [LlamaLocalEngine] and the native library (a fake in the plain unit tests). */
interface EngineRuntime {
    /** @throws EngineLoadException when the model cannot be loaded; no handle exists afterwards. */
    fun load(weights: File, nCtx: Int, nThreads: Int, nGpuLayers: Int): ModelHandle

    /** `backends=CPU,...;features=AVX2=1,...;version=...` */
    fun backendInfo(): String

    /** `llama.cpp <tag> <commit>` */
    fun version(): String
}

/** The real runtime over [LlamaNative]. Construction loads the native library or throws [EngineUnavailable]. */
class LlamaRuntime(private val loader: () -> LoadedNative = { NativeLoader.ensureLoaded() }) : EngineRuntime {
    init {
        loader()
    }

    override fun load(weights: File, nCtx: Int, nThreads: Int, nGpuLayers: Int): ModelHandle {
        val h = LlamaNative.nativeLoad(weights.absolutePath.toByteArray(Charsets.UTF_8), nCtx, nThreads, nGpuLayers)
        return LlamaHandle(h)
    }

    override fun backendInfo(): String = LlamaNative.nativeBackendInfo()

    override fun version(): String = LlamaNative.nativeVersion()

    private class LlamaHandle(private var h: Long) : ModelHandle {
        override val info: ModelInfo = LlamaNative.nativeModelInfo(h).let {
            ModelInfo(it[0].toInt(), it[1].toInt(), it[2] != 0L, it[3], it[4].toInt())
        }

        override fun applyTemplate(template: String?, messages: List<ChatMessage>, addAssistant: Boolean): String? {
            val roles = Array(messages.size) { messages[it].role }
            val contents = Array(messages.size) { messages[it].content.toByteArray(Charsets.UTF_8) }
            return LlamaNative.nativeApplyTemplate(h, template, roles, contents, addAssistant)?.toString(Charsets.UTF_8)
        }

        override fun generate(prompt: String, params: GenParams, sink: TokenSink): GenResult {
            val stops = Array(params.stop.size) { params.stop[it].toByteArray(Charsets.UTF_8) }
            return GenResult.fromCode(
                LlamaNative.nativeGenerate(
                    h, prompt.toByteArray(Charsets.UTF_8), params.maxTokens, params.temperature, params.topP, params.seed, stops, sink,
                ),
            )
        }

        override fun cancel() {
            if (h != 0L) LlamaNative.nativeCancel(h)
        }

        override fun stats(): GenStats = LlamaNative.nativeStats(h).let {
            GenStats(it[0].toInt(), it[1].toInt(), it[2], it[3], it[4] != 0.0)
        }

        override fun nll(text: String): NllResult =
            LlamaNative.nativeNll(h, text.toByteArray(Charsets.UTF_8)).let { NllResult(it[0], it[1].toInt()) }

        override fun close() {
            val x = h
            h = 0
            if (x != 0L) LlamaNative.nativeUnload(x)
        }
    }
}
