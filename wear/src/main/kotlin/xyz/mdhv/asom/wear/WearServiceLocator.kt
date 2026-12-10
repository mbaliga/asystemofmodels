package xyz.mdhv.asom.wear

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.OneClickCatalogue
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.engine.EngineConfig
import xyz.mdhv.asom.engine.EngineUnavailable
import xyz.mdhv.asom.engine.LlamaLocalEngine
import xyz.mdhv.asom.engine.MemoryProbe
import xyz.mdhv.asom.engine.NativeLoader
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.NoopEngine
import xyz.mdhv.asom.ledger.LedgerDatabase
import xyz.mdhv.asom.ledger.toEntity
import xyz.mdhv.asom.storage.DownloadLedgerBridge
import xyz.mdhv.asom.storage.DownloadLedgerSink
import xyz.mdhv.asom.storage.ModelDownloadEntity
import xyz.mdhv.asom.storage.ModelDownloadManager
import xyz.mdhv.asom.wear.models.WearHost
import xyz.mdhv.asom.wear.models.WearPresentation

/**
 * App-scope wiring of the standalone watch app (no DI framework). The watch runs the engine IN PROCESS: there is no
 * server and no port. Downloads go through the same `:storage` worker and fail-closed per-hop ledger as the phone.
 */
object WearServiceLocator {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var appContext: Context

    /** True only on a debug build run with `asom.ci.allowCiOnly=true` (never in release). */
    @Volatile
    var allowCiOnly: Boolean = false
        private set

    fun configureCiOnly(argument: String?) {
        allowCiOnly = BuildConfig.DEBUG && argument == "true"
    }

    /** Test hook, debug builds only: the next ledger write fails, proving the downloader is fail-closed. */
    @Volatile
    var failDownloadLedgerForTests: Boolean = false

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** The compiled-in starter catalogue: the watch needs no cloud routing catalogue. */
    val catalogue: Catalogue by lazy { StarterCatalogue.load() }

    val ledgerDb: LedgerDatabase by lazy { LedgerDatabase.open(appContext) }

    private val manager: ModelDownloadManager by lazy { ModelDownloadManager(appContext) { catalogue } }

    /** Installed from Application.onCreate in EVERY process start: WorkManager can cold-start this process for a queued download. */
    fun installDownloadLedgerSink() {
        DownloadLedgerBridge.lookup = { id -> catalogue.model(id) }
        // Synchronous, and a failure is rethrown: the downloader then returns LedgerUnavailable with zero body bytes read.
        DownloadLedgerBridge.sink = DownloadLedgerSink { record ->
            if (BuildConfig.DEBUG && failDownloadLedgerForTests) throw IOException("injected ledger failure (test hook)")
            ledgerDb.dao().insert(record.toEntity())
        }
    }

    private val layout: ModelLayout by lazy { ModelLayout(File(appContext.filesDir, "models")) }

    private val memory = MemoryProbe {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }.availMem
    }

    /** nThreads 2 and nCtx 1024, which equals `RamRule.classNCtx("watch")`. */
    val engine: LocalEngine by lazy {
        NativeLoader.androidMode = true
        NativeLoader.backendDir = appContext.applicationInfo.nativeLibraryDir
        try {
            LlamaLocalEngine(layout, { catalogue }, memory, EngineConfig(nThreads = 2, nCtx = 1024))
        } catch (e: EngineUnavailable) {
            engineFailure = e.reason
            NoopEngine
        } catch (e: LinkageError) {
            engineFailure = e.message
            NoopEngine
        }
    }

    @Volatile
    var engineFailure: String? = null
        private set

    fun profile(): DeviceProfile {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val abi = Build.SUPPORTED_ABIS.firstOrNull()
        return DeviceProfile(
            deviceClass = "watch",
            os = "wearos",
            arch = when (abi) { "arm64-v8a" -> "aarch64"; "armeabi-v7a", "armeabi" -> "armv7"; else -> abi ?: "unknown" },
            totalRamBytes = mem.totalMem,
            freeStorageBytes = StatFs(appContext.filesDir.absolutePath).availableBytes,
            availableAppBytes = mem.availMem,
        )
    }

    /** S3: the watch as a mesh requester. Built lazily; nothing runs (no key, no node, no socket) until the owner turns "Use my devices" on. */
    val mesh: xyz.mdhv.asom.wear.mesh.WearMesh by lazy {
        xyz.mdhv.asom.wear.mesh.WearMesh(appContext, appContext.getSharedPreferences("asom-wear-mesh", Context.MODE_PRIVATE), { ledgerDb.dao() }, { engine }, { catalogue })
    }

    val host: WearHost by lazy { RealWearHost() }

    private class RealWearHost : WearHost {
        override val engine: LocalEngine get() = WearServiceLocator.engine
        override val engineStatus: String
            get() = if (engine.hasLocalEngine) "llama.cpp engine ready (in process)" else WearPresentation.NO_ENGINE
        override val profile: DeviceProfile get() = profile()
        override val mesh: xyz.mdhv.asom.wear.mesh.WearMesh get() = WearServiceLocator.mesh

        override fun items(): List<OneClickItem> {
            // The CI-only test models are not watch models; the emulator walk lists them under a phone-class fit,
            // labelled in docs/s2/ANDROID.md, and only in a debug build with asom.ci.allowCiOnly=true.
            val p = if (allowCiOnly) profile().copy(deviceClass = "phone") else profile()
            return OneClickCatalogue.list(catalogue, p, includeCiOnly = allowCiOnly)
        }

        override fun states(): Flow<List<ModelDownloadEntity>> = manager.observeAll()
        // Room and the file system refuse (or should not run on) the main thread: every action runs on the IO scope.
        override fun download(modelId: String, wifiOnly: Boolean) { ioScope.launch { manager.download(modelId, wifiOnly) } }
        override fun cancel(modelId: String) { ioScope.launch { manager.cancel(modelId) } }
        override fun evict(modelId: String) { ioScope.launch { manager.evict(modelId) } }
    }
}
