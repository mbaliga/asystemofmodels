package xyz.mdhv.asom.desktop.engine

import java.io.File
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.engine.EngineConfig
import xyz.mdhv.asom.engine.EngineRuntime
import xyz.mdhv.asom.engine.EngineUnavailable
import xyz.mdhv.asom.engine.LlamaLocalEngine
import xyz.mdhv.asom.engine.LlamaRuntime
import xyz.mdhv.asom.engine.LoadedNative
import xyz.mdhv.asom.engine.MemoryProbe
import xyz.mdhv.asom.engine.NativeLoader
import xyz.mdhv.asom.inference.EngineInfo
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.NoopEngine

/**
 * The node's engine. S2: a real [LlamaLocalEngine] exists if and only if the native library loaded ([detect]); in every
 * other case the engine is [NoopEngine], which is honest about not existing (`local-only` answers 501 LOCAL_ENGINE_ABSENT,
 * the UI says "No local engine in this build"). Nothing here opens a socket: S2 serves in-process only (OD-S2-1).
 *
 * The plain constructor never loads anything, so tests and `NodeRuntime`'s default stay cheap and bare-JDK safe.
 */
class EngineWiring(
    val engine: LocalEngine = NoopEngine,
    /** Why there is no real engine (the loader's reason), or null when there is one. */
    val unavailableReason: String? = null,
) {
    val info: EngineInfo get() = engine.describe()

    /** `none` for NoopEngine, else the backend list reported by the native library, for example `CPU` or `CPU+Metal`. */
    val backend: String get() = if (engine.hasLocalEngine) info.backend else "none"

    /** One line for the self-test and the UI: `llama.cpp <commit> <backend>` or the NoopEngine sentence. */
    fun describeLine(): String =
        if (engine.hasLocalEngine) "llama.cpp ${info.engineCommit} ${info.backend}"
        else "NoopEngine (hasLocalEngine=false; local-only answers 501 LOCAL_ENGINE_ABSENT)"

    /** Unloads the loaded model, if any (before its files are evicted: a mapped file cannot be deleted on Windows). No-op for NoopEngine. */
    suspend fun unload() {
        (engine as? LlamaLocalEngine)?.close()
    }

    companion object {
        /** The context length of every desktop class (RamRule.classNCtx); the fit and the engine guard use the same number. */
        val DESKTOP_NCTX: Int = RamRule.classNCtx("desktop")

        /** `<node data dir>/models`. */
        fun modelsRoot(dataDir: java.nio.file.Path): File = dataDir.resolve("models").toFile()

        /**
         * A real engine iff [loader] returns (the native library loaded and passed its manifest check), else NoopEngine.
         * [runtimeFactory] is a test seam; production uses [LlamaRuntime], which loads through the same [loader].
         */
        fun detect(
            layout: ModelLayout,
            catalogue: () -> Catalogue = { StarterCatalogue.load() },
            memory: MemoryProbe = DesktopMemoryProbe,
            config: EngineConfig = EngineConfig(nCtx = DESKTOP_NCTX),
            loader: () -> LoadedNative = { NativeLoader.ensureLoaded() },
            runtimeFactory: (() -> LoadedNative) -> EngineRuntime = { LlamaRuntime(it) },
        ): EngineWiring {
            val runtime = try {
                runtimeFactory(loader)
            } catch (e: EngineUnavailable) {
                return EngineWiring(NoopEngine, e.reason)
            } catch (e: LinkageError) {
                return EngineWiring(NoopEngine, "native library did not link: ${e.message}")
            }
            return EngineWiring(LlamaLocalEngine(layout, catalogue, memory, config, runtime))
        }
    }
}
