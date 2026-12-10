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

    /** A lender engine that "generates" `max_tokens` tokens, and offers [MODEL] with the catalogue's real hash. */
    class CatalogueScripted(decodeTps: Double = 200.0, ttftMs: Long = 20, failAfterTokens: Int = -1) : EnginePort {
        private val inner = ScriptedEngine(setOf(MODEL), decodeTps, ttftMs, failAfterTokens)
        override fun offered(model: String): ModelOffer? = inner.offered(model)?.let { ModelOffer(it.servedModel, SHA) }
        override fun open(request: EngineRequest): EngineRun = inner.open(request)
    }

    /** A requester's own engine, used when no peer can serve (the failover target). */
    class FakeLocal(private val queueMs: Long? = null) : LocalEngine {
        override fun occupancy() = xyz.mdhv.asom.inference.EngineOccupancy(if (queueMs == null) 0 else 3, false, MODEL, queueMs)
        override val hasLocalEngine = true
        override fun installedModels() = listOf(LocalModel(MODEL, 1_000_000, true))
        override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject = buildJsonObject { put("id", "local"); put("model", MODEL) }
        override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flow {
            for (i in 0 until 3) { delay(5); emit(buildJsonObject { put("id", "local-$i"); put("delta", JsonPrimitive("loc$i ")) }) }
        }
    }

    class Machine(val name: String, val dir: Path, val svc: MeshService, val rt: NodeRuntime, val ledger: JsonlLedgerSink) : AutoCloseable {
        val ledgerFile: Path get() = svc.paths.ledgerDir.resolve("ledger.jsonl")
        override fun close() { svc.close(); ledger.close() }
    }

    fun machine(name: String, lender: EnginePort?, local: LocalEngine = xyz.mdhv.asom.inference.NoopEngine, held: Boolean = lender != null, config: NodeConfig = fastConfig()): Machine {
        val dir = Files.createTempDirectory("asom-mesh-$name-")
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
            interfaces = StaticInterfaces(listOf(NodeKit.loopbackIface())), lenderEngine = lender, heldShas = if (held) ({ listOf(SHA) }) else null, borrowLingerMs = 300,
            deviceName = name,
        )
        val svc = MeshService(paths, platform, config, rt, QueueCountingEngine(local), ledger, FileKeyVault(paths.dataDir.resolve("keys.vault")), hooks)
        return Machine(name, dir, svc, rt, ledger)
    }

    /** Quiet machine, no dwell: serving conditions settle on the first governor tick. */
    fun fastConfig(): NodeConfig = NodeConfig(meshPort = freePort(), eligibleHoldMs = 0, sampleIntervalMs = 100)

    fun await(timeoutMs: Long = 10_000, what: String, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(25) }
        error("timed out waiting for $what")
    }
}
