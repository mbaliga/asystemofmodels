package xyz.mdhv.asom.desktop.mesh

import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.desktop.FakePlatform
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.KeyStorage
import xyz.mdhv.asom.desktop.NikStore
import xyz.mdhv.asom.desktop.NodeConfig
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.desktop.NodeRuntime
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.vault.FileKeyVault
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.manifest.NikSigner
import xyz.mdhv.asom.mesh.identity.FileNikStore
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.session.EngineRun
import xyz.mdhv.asom.mesh.session.ModelOffer
import xyz.mdhv.asom.mesh.testkit.NodeKit
import xyz.mdhv.asom.mesh.testkit.ScriptedEngine
import xyz.mdhv.asom.mesh.testkit.StaticInterfaces

/** The one model both test machines know: the starter catalogue's `stories15m` and its real file hash. */
object MeshKit {
    const val MODEL = "stories15m"
    val SHA: String = xyz.mdhv.asom.catalogue.StarterCatalogue.pinnedSha256(MODEL)!!

    fun freePort(): Int = ServerSocket(0).use { it.localPort }

    fun CatalogueScripted(decodeTps: Double = 200.0, ttftMs: Long = 20, failAfterTokens: Int = -1) = xyz.mdhv.asom.desktop.testkit.TestEngines.CatalogueScripted(decodeTps, ttftMs, failAfterTokens)
    fun FakeLocal(queueMs: Long? = null) = xyz.mdhv.asom.desktop.testkit.TestEngines.FakeLocal(queueMs)
    class Machine(val name: String, val dir: Path, val svc: MeshService, val rt: NodeRuntime, val ledger: JsonlLedgerSink, val platform: FakePlatform) : AutoCloseable {
        val ledgerFile: Path get() = svc.paths.ledgerDir.resolve("ledger.jsonl")
        override fun close() { svc.close(); ledger.close() }
    }

    fun machine(name: String, lender: EnginePort?, local: LocalEngine = xyz.mdhv.asom.inference.NoopEngine, held: Boolean = lender != null, config: NodeConfig = fastConfig(), advisorFactory: ((String) -> LocalEngine?)? = null, dir: Path = Files.createTempDirectory("asom-mesh-$name-"), interfaces: xyz.mdhv.asom.mesh.net.InterfaceProvider = StaticInterfaces(listOf(NodeKit.loopbackIface())),
                vault: xyz.mdhv.asom.desktop.vault.DesktopKeyVault? = null, providerOverride: xyz.mdhv.asom.desktop.provider.ProviderOverride = xyz.mdhv.asom.desktop.provider.ProviderOverride.NONE,
                providerDrivers: ((xyz.mdhv.asom.catalogue.ProviderKind) -> xyz.mdhv.asom.server.driver.ProviderDriver)? = null,
                decorate: (xyz.mdhv.asom.mesh.transport.MeshConnection, String) -> xyz.mdhv.asom.mesh.transport.MeshConnection = { c, _ -> c }): Machine {
        val paths = NodePaths(HostMode.FOREGROUND, dir.resolve("state"), dir.resolve("data"), dir.resolve("state/ledger"), dir.resolve("data/identity"), dir.resolve("run"), dir.resolve("run/ctl.sock"))
        for (d in listOf(paths.stateDir, paths.dataDir, paths.ledgerDir, paths.identityDir, paths.runtimeDir)) Files.createDirectories(d)
        val platform = FakePlatform(nikFactory = { p ->
            object : NikStore {
                override val keyStorage = KeyStorage.FILE
                override fun nikSigner(createIfAbsent: Boolean, passphrase: CharArray?): NikSigner? {
                    val f = FileNikStore(p.identityDir.resolve("nik.p8"), p.ledgerDir)
                    return if (!f.exists() && !createIfAbsent) null else f.openOrCreate(passphrase)
                }
            }
        })
        val rt = NodeRuntime(platform, HostMode.FOREGROUND, config)
        val ledger = JsonlLedgerSink.open(paths.ledgerDir.resolve("ledger.jsonl"))
        val hooks = MeshHooks(
            interfaces = interfaces, lenderEngine = lender, heldShas = if (held) ({ listOf(SHA) }) else null, borrowLingerMs = 300,
            deviceName = name, advisorEngineFactory = advisorFactory, providerOverride = providerOverride, providerDrivers = providerDrivers, decorate = decorate,
        )
        val svc = MeshService(paths, platform, config, rt, QueueCountingEngine(local), ledger, vault ?: FileKeyVault(paths.dataDir.resolve("keys.vault")), hooks)
        return Machine(name, dir, svc, rt, ledger, platform)
    }

    /** Quiet machine, no dwell: serving conditions settle on the first governor tick. */
    fun fastConfig(): NodeConfig = NodeConfig(meshPort = freePort(), eligibleHoldMs = 0, sampleIntervalMs = 100)

    fun await(timeoutMs: Long = 10_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(25) }
        error("timed out waiting for $what")
    }
}
