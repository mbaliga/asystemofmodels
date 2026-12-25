package xyz.mdhv.asom

import android.content.Context
import android.util.Log
import java.security.SecureRandom
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.CatalogueMerge
import xyz.mdhv.asom.catalogue.CatalogueParser
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.UpstreamIdDriver
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.device.AndroidDevice
import xyz.mdhv.asom.engine.EngineConfig
import xyz.mdhv.asom.engine.EngineHost
import xyz.mdhv.asom.engine.EngineSelection
import xyz.mdhv.asom.engine.LlamaLocalEngine
import java.io.File
import java.io.IOException
import xyz.mdhv.asom.catalogue.ProviderKind
import xyz.mdhv.asom.contract.Asom
import xyz.mdhv.asom.ledger.LedgerDatabase
import xyz.mdhv.asom.ledger.LedgerWriter
import xyz.mdhv.asom.mesh.MeshController
import xyz.mdhv.asom.mesh.OccupancyEngine
import xyz.mdhv.asom.ledger.VerboseLogEntity
import xyz.mdhv.asom.ledger.VerbosePurgeWorker
import xyz.mdhv.asom.ledger.toEntity
import xyz.mdhv.asom.storage.DownloadLedgerBridge
import xyz.mdhv.asom.storage.DownloadLedgerSink
import xyz.mdhv.asom.storage.ModelDownloadManager
import xyz.mdhv.asom.pairing.PairingDatabase
import xyz.mdhv.asom.pairing.PairingRegistry
import xyz.mdhv.asom.pairing.PairingRegistryHolder
import xyz.mdhv.asom.pairing.TokenCheck
import xyz.mdhv.asom.server.auth.AuthResult
import xyz.mdhv.asom.server.auth.TokenValidator
import xyz.mdhv.asom.routing.CooldownRegistry
import xyz.mdhv.asom.routing.LatencyTracker
import xyz.mdhv.asom.server.AsomServerConfig
import xyz.mdhv.asom.server.auth.InMemoryTokenRegistry
import xyz.mdhv.asom.server.driver.AnthropicDriver
import xyz.mdhv.asom.server.driver.OpenAICompatDriver
import xyz.mdhv.asom.server.driver.ProviderDriver
import xyz.mdhv.asom.server.keys.KeyProvider
import xyz.mdhv.asom.server.ledger.BodyRecord
import xyz.mdhv.asom.server.ledger.BodySink
import xyz.mdhv.asom.server.ledger.LedgerSink
import xyz.mdhv.asom.vault.DataKeyVault
import xyz.mdhv.asom.vault.KeystoreWrappingCipher
import xyz.mdhv.asom.vault.RoomVaultStore

/**
 * App-scope wiring. Deliberately plain (no DI framework — §1.8 keeps the
 * dependency graph tiny). Everything the service and dashboard share.
 */
object ServiceLocator {

    private lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * SupervisorJob stops sibling cancellation but NOT the uncaught-exception
     * path: without a handler, one failed Room/Keystore write on this scope
     * reaches Android's default handler and kills the daemon process. The
     * throwable's message is deliberately not logged (§1.4 keeps key material
     * out of every sink).
     */
    val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, t -> Log.w(TAG, "background task failed: ${t.javaClass.name}") },
    )

    /** Load-and-verify runs, outliving the Models list rows that start them (Dispatchers.Default: CPU-bound). */
    val verifyRuns by lazy { xyz.mdhv.asom.models.VerifyRuns(CoroutineScope(SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)) }

    /** Set when a ledger row could not be written — surfaced in the Status tab. */
    val ledgerDegraded = MutableStateFlow(false)

    /**
     * §9 verbose mode, live. Persisted in [Settings] and mirrored here so the
     * capture gate, the Status tab and the foreground-service notification
     * cannot disagree about whether bodies are being recorded. Default OFF.
     */
    val verboseMode: MutableStateFlow<Boolean> by lazy {
        MutableStateFlow(Settings(appContext).verboseModeEnabled)
    }

    /**
     * The one write path for the §9 opt-in. Turning it OFF deliberately leaves
     * the purge job scheduled: rows already captured still owe their 24h TTL.
     */
    fun setVerboseMode(enabled: Boolean) {
        Settings(appContext).verboseModeEnabled = enabled
        verboseMode.value = enabled
        if (enabled) VerbosePurgeWorker.schedule(appContext)
    }

    /**
     * The cloud providers and models this version of the app knows, bundled as an asset. asom fetches no catalogue: there is
     * no address to fetch one from yet (CATALOGUE_URL, OD-17), so the list changes with an app update and Status says so.
     * `fixtures/catalogue.v1.json` is test data (it lists made-up providers) and is not shipped.
     */
    private val bundledCatalogue: Catalogue by lazy {
        CatalogueParser.parse(
            appContext.assets.open("catalogue.app.json").use { it.readBytes() }.decodeToString(),
        )
    }

    /** S2: the bundled cloud list plus the compiled-in starter catalogue (an id clash is an error, never an override). */
    val catalogue: Catalogue by lazy { CatalogueMerge.withStarter(bundledCatalogue, StarterCatalogue.load()) }

    /** This device as the catalogue sees it (class, os, arch, RAM, free storage, per-app RAM). Read fresh: storage and RAM move. */
    fun deviceProfile(): DeviceProfile = AndroidDevice.profile(appContext)

    /** Where verified weights live: `filesDir/models/{modelId}/weights.gguf` (the same layout `:storage` uses). */
    val modelLayout: ModelLayout by lazy { ModelLayout(File(appContext.filesDir, "models")) }

    /**
     * The engine this build runs. With the native library (opt-in `-Pasom.engine.native=true`) it is a
     * [LlamaLocalEngine]; otherwise, or on any load failure, [xyz.mdhv.asom.inference.NoopEngine] and the UI says
     * [EngineHost.NO_ENGINE_STATUS]. The loader is told where the ggml CPU variants live BEFORE the first load.
     */
    val engineSelection: EngineSelection by lazy {
        EngineHost.configureLoader(appContext.applicationInfo.nativeLibraryDir)
        EngineHost.select {
            LlamaLocalEngine(
                layout = modelLayout,
                catalogue = { catalogue },
                memory = AndroidDevice.memoryProbe(appContext),
                config = EngineConfig(nCtx = 2048),
            )
        }
    }

    /**
     * Test hook (debug builds only; inert in release): when set, the next ledger DB write for a download hop fails, to
     * prove the downloader is fail-closed (LedgerUnavailable, no body byte read, no file).
     */
    @Volatile
    var failDownloadLedgerForTests: Boolean = false

    val vault: DataKeyVault by lazy {
        DataKeyVault(KeystoreWrappingCipher(), RoomVaultStore(appContext))
    }

    val ledgerDb: LedgerDatabase by lazy { LedgerDatabase.open(appContext) }

    /** The engine every consumer shares (the local daemon, the lender, the router's SELF queue term), with the queue-counting decorator. */
    val occupancyEngine: xyz.mdhv.asom.inference.LocalEngine by lazy { OccupancyEngine(engineSelection.engine) }

    /** S3: the phone's mesh. Nothing in it runs until the owner turns "Use my devices" on (every default is off). */
    val mesh: MeshController by lazy {
        MeshController(appContext, Settings(appContext), { ledgerDb.dao() }, { occupancyEngine }, { catalogue }, { ledgerDegraded.value = true })
    }

    /**
     * The one write path for server ledger rows (S3 D5(b)): intent, control, frame and every peer row THROW when Room refuses them, so the frame or attempt that
     * depended on the row is not made; only a plain cloud OUTCOME row degrades (flagged in the Status tab). See [xyz.mdhv.asom.ledger.LedgerFailClosed].
     */
    private val ledgerWriter: LedgerWriter by lazy { LedgerWriter(ledgerDb.dao()) { ledgerDegraded.value = true } }

    val modelDownloadManager: ModelDownloadManager by lazy {
        ModelDownloadManager(appContext) { catalogue }
    }

    /** True only on a debug build run with the instrumentation argument `asom.ci.allowCiOnly=true` (never in release). */
    @Volatile
    var allowCiOnlyModels: Boolean = false
        private set

    /** Called by the instrumented test with the value of `asom.ci.allowCiOnly`; a release build can never turn this on. */
    fun configureCiOnly(argument: String?) {
        allowCiOnlyModels = CiGate.allowCiOnly(BuildConfig.DEBUG, argument)
    }

    /**
     * §1.3: WorkManager cold-starts this process to run a queued download with
     * no UI composed, so the sink is installed from Application.onCreate —
     * never as a side effect of touching [modelDownloadManager] lazily. The
     * write is synchronous because the worker calls it from its own background
     * thread and must not return success while the row is still owed.
     */
    fun installDownloadLedgerSink() {
        DownloadLedgerBridge.lookup = { id -> catalogue.model(id) }
        // One row per HTTP hop, written synchronously BEFORE the downloader reads a body byte. Mark the ledger degraded
        // for the Status tab and RETHROW: a swallowed failure would let bytes move unrecorded (invariant 3). The
        // downloader turns the throw into LedgerUnavailable with zero body bytes read.
        DownloadLedgerBridge.sink = DownloadLedgerSink { record ->
            try {
                if (BuildConfig.DEBUG && failDownloadLedgerForTests) throw IOException("injected ledger failure (test hook)")
                ledgerDb.dao().insert(record.toEntity())
            } catch (t: Throwable) {
                ledgerDegraded.value = true
                throw t
            }
        }
    }

    val cooldowns = CooldownRegistry()

    private val latencyStore: SharedPrefsLatencyStore by lazy {
        SharedPrefsLatencyStore(appContext, scope)
    }

    /** §7 `fastest` is a persisted EWMA — a cold tracker silently routes as `cheapest`. */
    val latency: LatencyTracker by lazy {
        LatencyTracker(store = latencyStore).also { it.preload(latencyStore.load()) }
    }

    /**
     * The app's own caller token, generated once: the Try screen reaches the
     * daemon with it like any paired app does with its own. A debug build also
     * shows it on Status for manual testing; a release build never shows it.
     */
    val devToken: String by lazy {
        val prefs = appContext.getSharedPreferences("asom", Context.MODE_PRIVATE)
        prefs.getString("dev_token", null) ?: buildString {
            val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
            bytes.forEach { append("%02x".format(it)) }
        }.also { prefs.edit().putString("dev_token", it).apply() }
    }

    val tokenRegistry: InMemoryTokenRegistry by lazy {
        InMemoryTokenRegistry().apply { issue(devToken, "device-owner") }
    }

    val pairingDb: PairingDatabase by lazy { PairingDatabase.open(appContext) }

    val pairingRegistry: PairingRegistry by lazy { PairingRegistryHolder.get(appContext) }

    /**
     * Auth for the HTTP layer (§5.7): pairing store first (constant-time
     * hash check, revocation per request), device-owner dev token second.
     */
    private val tokenValidator: TokenValidator by lazy {
        TokenValidator { raw ->
            when (val check = pairingRegistry.check(raw)) {
                is TokenCheck.Valid -> AuthResult.Valid(check.callerPkg)
                TokenCheck.Revoked -> AuthResult.Revoked
                TokenCheck.Unknown -> tokenRegistry.validate(raw)
            }
        }
    }

    private val openAiCompatDriver by lazy { UpstreamIdDriver(OpenAICompatDriver()) }
    private val anthropicDriver by lazy { UpstreamIdDriver(AnthropicDriver()) }

    /**
     * §9 verbose rows. Local storage only: `verbose_log` is not part of the
     * export payload (§1.1) and the server hands this seam bodies only — never
     * headers, so no BYOK key and no bearer token can reach it (§1.4).
     * A failed capture is swallowed: verbose mode is a debugging aid, and it
     * must never be able to fail a request or falsify [ledgerDegraded], which
     * means "the EGRESS ledger is incomplete".
     */
    private val verboseBodySink = object : BodySink {
        override fun isCapturing(): Boolean = verboseMode.value

        override suspend fun capture(record: BodyRecord) {
            withContext(Dispatchers.IO) {
                runCatching {
                    ledgerDb.dao().insertVerbose(
                        VerboseLogEntity(
                            ts = record.ts,
                            callerPkg = record.callerPkg,
                            requestBody = record.requestBody,
                            responseBody = record.responseBody,
                        ),
                    )
                }
            }
        }
    }

    fun serverConfig(activity: xyz.mdhv.asom.server.ActivityListener = xyz.mdhv.asom.server.ActivityListener { _, _ -> }): AsomServerConfig =
        AsomServerConfig(
            port = Asom.DEFAULT_PORT,
            catalogue = { catalogue },
            tokens = tokenValidator,
            keys = KeyProvider { vault.getKey(it) },
            drivers = { kind: ProviderKind ->
                when (kind) {
                    ProviderKind.OPENAI_COMPAT -> openAiCompatDriver
                    ProviderKind.ANTHROPIC -> anthropicDriver
                }
            },
            // §1.3: the row is owed for egress that already happened, so it is
            // committed inline — the server does not finish the response until
            // this returns. Handing it to a background scope would lose the row
            // to a process kill in exactly that window.
            ledger = LedgerSink { record ->
                // LedgerWriter rethrows for intent/control/frame/peer rows and degrades only a plain cloud outcome row.
                withContext(Dispatchers.IO) { ledgerWriter.append(record) }
            },
            engine = occupancyEngine,
            meshRuntime = mesh.runtime,
            bodies = verboseBodySink,
            cooldowns = cooldowns,
            latency = latency,
            activity = activity,
        )

    private const val TAG = "asom"
}
