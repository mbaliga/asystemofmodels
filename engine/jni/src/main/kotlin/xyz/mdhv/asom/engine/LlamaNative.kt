package xyz.mdhv.asom.engine

/** Receives generated UTF-8 bytes (whole sequences). Return true to cancel the generation. */
fun interface TokenSink {
    fun onBytes(bytes: ByteArray): Boolean
}

/**
 * The JNI surface (engine/jni/asom_jni.c). Static native methods only; throws [EngineLoadException] or
 * [EngineNativeException] and nothing else. Text crosses as UTF-8 byte arrays.
 * Do not call before [NativeLoader.ensureLoaded] succeeded.
 */
object LlamaNative {
    @JvmStatic external fun nativeLoadBackends(dir: String?): Int
    @JvmStatic external fun nativeBackendInfo(): String
    @JvmStatic external fun nativeVersion(): String
    @JvmStatic external fun nativeLoad(path: ByteArray, nCtx: Int, nThreads: Int, nGpuLayers: Int): Long
    @JvmStatic external fun nativeUnload(handle: Long)

    /** [nCtxTrain, nVocab, hasChatTemplate, sizeBytes, nCtx] */
    @JvmStatic external fun nativeModelInfo(handle: Long): LongArray

    /** The formatted prompt as UTF-8, or null when no usable template exists. [template] null = the GGUF-embedded one. */
    @JvmStatic external fun nativeApplyTemplate(
        handle: Long,
        template: String?,
        roles: Array<String>,
        contents: Array<ByteArray>,
        addAssistant: Boolean,
    ): ByteArray?

    @JvmStatic external fun nativeTokenize(handle: Long, text: ByteArray, addSpecial: Boolean, parseSpecial: Boolean): IntArray

    /** Returns an ASOM_* result code (0 OK, 1 LENGTH, 2 CONTEXT_OVERFLOW, 3 CANCELLED, 4 ERROR). Blocking. */
    @JvmStatic external fun nativeGenerate(
        handle: Long,
        prompt: ByteArray,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        seed: Int,
        stops: Array<ByteArray>,
        sink: TokenSink,
    ): Int

    @JvmStatic external fun nativeCancel(handle: Long)

    /** [promptTokens, genTokens, tPrefillMs, tGenMs, abortedInPrefill] */
    @JvmStatic external fun nativeStats(handle: Long): DoubleArray

    /** [meanNllNats, tokens] */
    @JvmStatic external fun nativeNll(handle: Long, text: ByteArray): DoubleArray
}
