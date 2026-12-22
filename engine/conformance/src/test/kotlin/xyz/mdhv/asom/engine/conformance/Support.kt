package xyz.mdhv.asom.engine.conformance

import java.io.File
import java.lang.management.ManagementFactory
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.engine.EngineConfig
import xyz.mdhv.asom.engine.LlamaLocalEngine
import xyz.mdhv.asom.engine.LlamaRuntime
import xyz.mdhv.asom.engine.MemoryProbe
import xyz.mdhv.asom.engine.NativeLoader

/**
 * Shared setup for the native tests. Inputs arrive as system properties set by the `engineTest` Gradle task:
 *  - asom.engine.lib.dir   the staged native directory (also read by NativeLoader itself)
 *  - asom.ci.models.dir    a ModelLayout root holding <id>/weights.gguf + verified.json (engine/tools/fetch_ci_model.py)
 *  - asom.ci.instruct      "true" to run C6 on smollm2-360m-instruct-q8
 *  - asom.e2e.port         opt-in: bind this real port in Port11435E2ETest
 *
 * Evidence label for everything here: E4, "VIRTUALIZED - NOT DEVICE EVIDENCE" (a CI runner CPU, not a device).
 */
object Support {
    val catalogue: Catalogue by lazy { StarterCatalogue.load() }

    fun modelsRoot(): File {
        val p = System.getProperty("asom.ci.models.dir")
            ?: error("asom.ci.models.dir is not set: run engine/tools/fetch_ci_model.py and pass -Pasom.ci.models.dir=<dir>")
        return File(p)
    }

    fun layout() = ModelLayout(modelsRoot())

    fun requireModel(id: String) {
        val l = layout()
        check(l.verified(id).isFile && l.weights(id).isFile) { "model $id is not in ${modelsRoot()} (fetch_ci_model.py --id $id)" }
    }

    fun instruct(): Boolean = System.getProperty("asom.ci.instruct") == "true"

    /** Free RAM as the OS reports it (Linux MemAvailable); the consuming apps own the real probes. */
    val memory = MemoryProbe {
        val meminfo = File("/proc/meminfo")
        val available = if (meminfo.isFile) {
            meminfo.readLines().firstOrNull { it.startsWith("MemAvailable:") }
                ?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.times(1024)
        } else null
        available ?: (ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean)
            ?.let { maxOf(it.freeMemorySize, it.totalMemorySize / 2) }
            ?: Long.MAX_VALUE
    }

    fun threads(): Int = System.getProperty("asom.engine.threads")?.toIntOrNull()
        ?: Runtime.getRuntime().availableProcessors().coerceIn(1, 8)

    /** A real engine over the native library. Throws EngineUnavailable (a test failure) when it cannot load. */
    fun engine(nCtx: Int = 2048): LlamaLocalEngine {
        NativeLoader.ensureLoaded()
        return LlamaLocalEngine(layout(), { catalogue }, memory, EngineConfig(nThreads = threads(), nCtx = nCtx, nGpuLayers = 0), LlamaRuntime())
    }

    /** About [words] words of plain text: roughly one token per word for the TinyStories vocabularies. */
    fun longPrompt(words: Int): String = buildString {
        val base = listOf("the", "little", "cat", "sat", "on", "a", "warm", "mat", "and", "looked", "at", "the", "big", "red", "ball")
        repeat(words) { append(base[it % base.size]).append(' ') }
    }.trim()
}
