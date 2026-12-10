package xyz.mdhv.asom.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.DownloadLedger
import xyz.mdhv.asom.catalogue.download.HttpUrlConnectionTransport
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.catalogue.download.Transport
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.models.DesktopDeviceProfile
import xyz.mdhv.asom.desktop.models.JsonlDownloadLedger

/**
 * Where the app keeps its files. Override with `-Dasom.data.dir=<dir>` (tests, CI) or the ASOM_DATA_DIR environment variable;
 * default: Linux `$XDG_DATA_HOME` or `~/.local/share`, macOS `~/Library/Application Support`, Windows `%LOCALAPPDATA%`, then `asom-ui`.
 * Models live in `<root>/models` (ModelLayout), the node's JSONL ledger in `<root>/ledger/ledger.jsonl`.
 */
class AppDirs(val root: Path) {
    val models: Path get() = root.resolve("models")
    val ledgerFile: Path get() = root.resolve("ledger").resolve("ledger.jsonl")

    companion object {
        fun resolve(props: (String) -> String? = System::getProperty, env: (String) -> String? = System::getenv): AppDirs {
            (props("asom.data.dir") ?: env("ASOM_DATA_DIR"))?.takeIf { it.isNotBlank() }?.let { return AppDirs(Path.of(it)) }
            val home = props("user.home") ?: "."
            val os = props("os.name").orEmpty().lowercase()
            val base = when {
                os.startsWith("mac") -> "$home/Library/Application Support"
                os.startsWith("windows") -> env("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "$home/AppData/Local"
                else -> env("XDG_DATA_HOME")?.takeIf { it.isNotBlank() } ?: "$home/.local/share"
            }
            return AppDirs(Path.of(base, "asom-ui"))
        }
    }
}

/**
 * Everything the screens use, built once. Nothing here listens (S2 serves in-process, OD-S2-1); the only egress is a model
 * download the owner consented to, each hop written to the ledger before its body is read.
 */
class AppServices(
    val dirs: AppDirs,
    val catalogue: Catalogue,
    val profile: DeviceProfile,
    val wiring: EngineWiring,
    val ledger: JsonlLedgerSink,
    val transport: Transport = HttpUrlConnectionTransport(),
    /** The downloader's ledger. Tests inject a failing one to prove fail-closed. */
    val downloadLedger: DownloadLedger = JsonlDownloadLedger(ledger),
    /** CI-only models (stories15m) are offered only with `-Dasom.ci.allowCiOnly=true`. */
    val allowCiOnly: Boolean = System.getProperty("asom.ci.allowCiOnly") == "true",
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    /** The mesh model the Devices, Keys and Status screens read. Default: the mesh hosted in this app, opened on demand (S3, D-S3-14). Tests and screenshots inject one over a fake port. */
    meshFactory: ((AppServices) -> MeshViewModel)? = null,
) : AutoCloseable {
    /** Bumped after every ledger write the app makes, so the Ledger screen recomposes. */
    var ledgerTick: Int by mutableIntStateOf(0)

    val layout: ModelLayout = ModelLayout(dirs.models.toFile())
    val meshModel: MeshViewModel = meshFactory?.invoke(this) ?: MeshViewModel({ MeshHosting.open(this) }, scope)
    val models: ModelsController = ModelsController(this)
    val tryRunner: TryRunner = TryRunner(this)

    override fun close() {
        meshModel.close()
        scope.cancel()
        ledger.close()
    }

    companion object {
        /** The real services for [dirs]: starter catalogue, this host's profile, the engine iff the native library loads. */
        fun create(
            dirs: AppDirs,
            transport: Transport = HttpUrlConnectionTransport(),
            downloadLedger: ((JsonlLedgerSink) -> DownloadLedger)? = null,
            wiring: ((ModelLayout) -> EngineWiring)? = null,
            allowCiOnly: Boolean = System.getProperty("asom.ci.allowCiOnly") == "true",
            meshFactory: ((AppServices) -> MeshViewModel)? = null,
        ): AppServices {
            Files.createDirectories(dirs.root)
            val layout = ModelLayout(dirs.models.toFile())
            val sink = JsonlLedgerSink.open(dirs.ledgerFile)
            return AppServices(
                dirs = dirs,
                catalogue = StarterCatalogue.load(),
                profile = DesktopDeviceProfile.detect(dirs.root),
                wiring = wiring?.invoke(layout) ?: EngineWiring.detect(layout),
                ledger = sink,
                transport = transport,
                downloadLedger = downloadLedger?.invoke(sink) ?: JsonlDownloadLedger(sink),
                allowCiOnly = allowCiOnly,
                meshFactory = meshFactory,
            )
        }

        /** Throw-away services in a fresh temp dir (rendering and tests). */
        fun temporary(wiring: ((ModelLayout) -> EngineWiring)? = null, meshFactory: ((AppServices) -> MeshViewModel)? = null): AppServices =
            create(AppDirs(Files.createTempDirectory("asom-ui-")), wiring = wiring, meshFactory = meshFactory)
    }
}
