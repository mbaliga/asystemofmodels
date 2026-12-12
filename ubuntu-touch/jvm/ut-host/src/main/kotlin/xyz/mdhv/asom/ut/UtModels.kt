package xyz.mdhv.asom.ut

import java.io.File
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.engine.EngineConfig

/**
 * Builds the production model services of the Ubuntu Touch node (S2). The engine is real iff the native library loads from
 * `-Dasom.engine.lib.dir=<click>/lib/<triplet>/asom-engine` (the plugin passes it after it checked every library against
 * `native-manifest.json`) and every file matches that manifest again here; in every other case it is NoopEngine and the UI
 * says "No local engine in this build". Models live in `<data dir>/models`, a private (0700) directory under the confined data dir.
 */
object UtModels {
    /** nCtx of every phone: [RamRule.classNCtx]. The fit and the engine guard use the same number. */
    val NCTX: Int = RamRule.classNCtx("phone")

    fun production(layout: UtLayout, allowCiOnly: Boolean = false): ModelsService {
        val modelsDir = layout.paths.dataDir.resolve("models")
        UtPaths.privateDir(modelsDir)
        val modelLayout = ModelLayout(modelsDir.toFile())
        val catalogue = StarterCatalogue.load()
        val wiring = EngineWiring.detect(
            layout = modelLayout,
            catalogue = { catalogue },
            memory = UtMemoryProbe(),
            config = EngineConfig(nThreads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4), nCtx = NCTX),
        )
        val dataDir: File = layout.paths.dataDir.toFile()
        return ModelsService(
            layout = modelLayout,
            catalogue = catalogue,
            profile = { UtDeviceProfile.detect(Meminfo.read(), System.getProperty("os.arch").orEmpty(), UtDeviceProfile.freeStorage(dataDir)) },
            engine = wiring,
            allowCiOnly = allowCiOnly,
        )
    }
}
