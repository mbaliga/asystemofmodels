package xyz.mdhv.asom.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import xyz.mdhv.asom.desktop.HostFinder
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.HostRefusedException
import xyz.mdhv.asom.desktop.NodeConfig
import xyz.mdhv.asom.desktop.NodeRuntime
import xyz.mdhv.asom.desktop.cli.MeshCli
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.desktop.mesh.InferView
import xyz.mdhv.asom.desktop.mesh.KeysView
import xyz.mdhv.asom.desktop.mesh.ManifestView
import xyz.mdhv.asom.desktop.mesh.MeshFacade
import xyz.mdhv.asom.desktop.mesh.MeshHooks
import xyz.mdhv.asom.desktop.mesh.MeshPort
import xyz.mdhv.asom.desktop.mesh.MeshService
import xyz.mdhv.asom.desktop.mesh.MeshSnapshot
import xyz.mdhv.asom.desktop.mesh.PairShown
import xyz.mdhv.asom.desktop.mesh.QueueCountingEngine
import xyz.mdhv.asom.desktop.vault.FileKeyVault

/** A mesh the app opened, or the plain reason it could not. */
class MeshOpening(val port: MeshPort?, val unavailable: String?, val closer: AutoCloseable? = null)

/**
 * Hosts the mesh INSIDE this app (S3, D-S3-14): the same [MeshService] the daemon runs, with the owner's click as the confirmation of every trust-raising act. On Windows this is the
 * only way those acts exist at all; on Linux and macOS it is an alternative to `asom` in a terminal. The window and a running `asom-node` are two nodes of one identity directory:
 * run one of them. Nothing is opened until the mesh is enabled on the Devices screen.
 */
object MeshHosting {
    fun open(services: AppServices, mode: HostMode = HostMode.USER): MeshOpening {
        val platform = when (val l = HostFinder.find()) {
            is HostLookup.Found -> l.platform
            HostLookup.None -> return MeshOpening(null, "This build has no host module for ${System.getProperty("os.name")}: the mesh needs one (the packaged app has it). Nothing was started.")
            is HostLookup.Ambiguous -> return MeshOpening(null, "More than one host module is on the class path (${l.ids.joinToString()}); nothing was started.")
        }
        return try {
            val paths = platform.paths(mode)
            platform.prepare(paths)
            val config = NodeConfig()
            val rt = NodeRuntime(platform, mode, config, engine = services.wiring)
            val serving = QueueCountingEngine(services.wiring.engine)
            val vault = platform.keyVault(paths) ?: FileKeyVault(paths.dataDir.resolve("keys.vault"))
            val advisorFactory: (String) -> xyz.mdhv.asom.inference.LocalEngine? = { _ ->
                EngineWiring.detect(xyz.mdhv.asom.catalogue.download.ModelLayout(services.dirs.models.toFile())).engine.takeIf { it.hasLocalEngine }
            }
            val svc = MeshService(paths, platform, config, rt, serving, services.ledger, vault, MeshHooks(), advisorFactory)
            MeshOpening(MeshFacade(svc, nft = { MeshCli.readNft() }), null, AutoCloseable { svc.close(); rt.shutdown() })
        } catch (e: HostRefusedException) {
            MeshOpening(null, e.message ?: "the host refused to run the node")
        } catch (e: java.io.IOException) {
            MeshOpening(null, "the mesh could not start: ${e.message}")
        } catch (e: IllegalStateException) {
            MeshOpening(null, "the mesh could not start: ${e.message}")
        }
    }
}

/**
 * What the Devices and Keys screens (and the Status line) read and call. [port] is null when the mesh is not available here, and [unavailable] says why. All port calls run off the UI thread;
 * state is plain Compose state. A key typed in the Keys screen reaches the port as a CharArray that the port wipes.
 */
class MeshViewModel(
    private val opener: () -> MeshOpening,
    private val scope: CoroutineScope,
    /** True for a model whose data is synthetic (screenshots): the screens say so on the screen. */
    val demo: Boolean = false,
    /** Polling is the app's; tests turn it off and call [refresh] themselves. */
    val poll: Boolean = true,
) : AutoCloseable {
    private val opening = AtomicBoolean(false)
    private var opened: MeshOpening? = null

    var port: MeshPort? by mutableStateOf(null)
        private set
    var unavailable: String? by mutableStateOf(null)
        private set
    var ready: Boolean by mutableStateOf(false)
        private set
    var snap: MeshSnapshot? by mutableStateOf(null)
        private set
    var keys: KeysView? by mutableStateOf(null)
        private set
    var message: String by mutableStateOf("")
    var shown: PairShown? by mutableStateOf(null)
    var manifest: ManifestView? by mutableStateOf(null)
    var shownAtMs: Long by mutableStateOf(0L)

    /** Opens the mesh once. Cheap when the mesh is off: no socket is opened, no identity is created. */
    fun ensureOpen() {
        if (!opening.compareAndSet(false, true)) return
        val o = opener()
        opened = o
        port = o.port
        unavailable = o.unavailable
        ready = true
        refresh()
    }

    fun ensureOpenAsync() { scope.launch { ensureOpen() } }

    fun refresh() {
        val p = port ?: return
        snap = runCatching { p.snapshot() }.getOrNull() ?: snap
        keys = runCatching { p.keys() }.getOrNull() ?: keys
    }

    /** Runs [f] off the UI thread, shows its word, refreshes. */
    fun act(f: MeshPort.() -> String) {
        val p = port ?: return
        scope.launch {
            message = runCatching { p.f() }.getOrElse { it.message?.take(120) ?: it::class.simpleName.orEmpty() }.let { if (it == "ok") "" else it }
            refresh()
        }
    }

    /** Blocking variant for tests and for acts that must finish before the next frame is read. */
    fun actNow(f: MeshPort.() -> String) {
        val p = port ?: return
        message = runCatching { p.f() }.getOrElse { it.message?.take(120) ?: it::class.simpleName.orEmpty() }.let { if (it == "ok") "" else it }
        refresh()
    }

    fun pairShow() {
        val p = port ?: return
        scope.launch {
            try {
                shown = p.pairShow(); shownAtMs = System.currentTimeMillis(); message = ""
            } catch (e: Exception) {
                message = (e as? xyz.mdhv.asom.desktop.mesh.MeshRefused)?.code ?: (e.message?.take(120) ?: e::class.simpleName.orEmpty())
            }
            refresh()
        }
    }

    fun cancelPairing() {
        shown = null
        val p = port ?: return
        scope.launch { runCatching { p.cancelPairing() }; refresh() }
    }

    fun viewManifest() { val p = port ?: return; scope.launch { manifest = runCatching { p.manifestView() }.getOrNull() } }

    fun infer(model: String, prompt: String, maxTokens: Int, onText: (String) -> Unit): InferView? = port?.infer(model, prompt, maxTokens, onText)

    override fun close() { runCatching { opened?.closer?.close() } }

    companion object {
        /** A model over a port that is already built (tests, screenshots). */
        fun of(port: MeshPort?, scope: CoroutineScope, unavailable: String? = null, demo: Boolean = false, poll: Boolean = false): MeshViewModel =
            MeshViewModel({ MeshOpening(port, unavailable) }, scope, demo, poll).also { it.ensureOpen() }
    }
}
