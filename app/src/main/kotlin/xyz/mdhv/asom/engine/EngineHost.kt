package xyz.mdhv.asom.engine

import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.NoopEngine

/**
 * Which engine this build runs, and why. The native engine is opt-in at build time: without `-Pasom.engine.native=true`
 * there is no `libasom_engine.so`, [NativeLoader] fails and the app runs [NoopEngine] with the status
 * [NO_ENGINE_STATUS], exactly as the S1 build did.
 */
data class EngineSelection(val engine: LocalEngine, val status: String, val reason: String?) {
    val native: Boolean get() = engine.hasLocalEngine
}

object EngineHost {
    const val NO_ENGINE_STATUS = "No local engine in this build"

    /**
     * Builds the engine with [factory]; any load failure (typed [EngineUnavailable], a missing native symbol or library,
     * a linkage error) selects [NoopEngine] instead of failing the app.
     */
    fun select(factory: () -> LocalEngine): EngineSelection = try {
        val engine = factory()
        EngineSelection(engine, "llama.cpp engine ready", null)
    } catch (e: EngineUnavailable) {
        EngineSelection(NoopEngine, NO_ENGINE_STATUS, e.reason)
    } catch (e: LinkageError) {
        EngineSelection(NoopEngine, NO_ENGINE_STATUS, e.message ?: e.javaClass.simpleName)
    }

    /** Android mode and the backend directory MUST be set before the first load (the ggml CPU variants are found there). */
    fun configureLoader(nativeLibraryDir: String) {
        NativeLoader.androidMode = true
        NativeLoader.backendDir = nativeLibraryDir
    }
}
