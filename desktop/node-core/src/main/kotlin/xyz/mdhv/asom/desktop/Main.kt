package xyz.mdhv.asom.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.desktop.control.TrustGate
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.mesh.MeshControlHandler
import xyz.mdhv.asom.desktop.mesh.MeshHooks
import xyz.mdhv.asom.desktop.mesh.MeshService
import xyz.mdhv.asom.desktop.mesh.QueueCountingEngine
import xyz.mdhv.asom.desktop.vault.FileKeyVault

/**
 * `asom-node`. Modes: `--mode=system|user|foreground|selftest` (aliases `--foreground`, `--self-test`); no default, so a
 * mode is always chosen on purpose. It refuses to run as root, finds its host through `ServiceLoader<DesktopPlatform>`,
 * and prints nothing secret: it never reads a token or a key, and its own output is a fixed banner plus status text.
 * It serves the owner control socket (S3) and owns the [MeshService]. Lending stays OFF until the owner turns it on, the
 * mesh listener opens only on a confirmed network and only while lending, pairing or borrowing, and the loopback API of
 * the app (127.0.0.1:11435) is not started here.
 */
object NodeMain {
    const val LEDGER_FILE = "ledger.jsonl"
    private const val USAGE = "usage: asom-node --mode=system|user|foreground|selftest [--config=<file>]"

    fun run(args: List<String>, env: NodeEnv, lookup: HostLookup, awaitShutdown: (NodeRuntime) -> Unit): Int =
        runWith(args, env, lookup, MeshHooks(), awaitShutdown)

    /** [run] with the mesh seams a test launcher replaces (loopback interfaces, a scripted lender engine, a frame tap); production passes none. */
    fun runWith(
        args: List<String>,
        env: NodeEnv,
        lookup: HostLookup,
        hooks: MeshHooks,
        awaitShutdown: (NodeRuntime) -> Unit,
    ): Int {
        var modeName: String? = null
        var configPath: String? = null
        for (a in args) {
            when {
                a.startsWith("--mode=") -> modeName = a.removePrefix("--mode=")
                a == "--foreground" -> modeName = "foreground"
                a == "--self-test" -> modeName = "selftest"
                a.startsWith("--config=") -> configPath = a.removePrefix("--config=")
                a == "--version" -> { env.out.println(NodeVersion.BANNER); return ExitCodes.OK }
                a == "--help" -> { env.out.println(USAGE); return ExitCodes.OK }
                else -> { env.err.println("asom-node: unknown argument: $a"); env.err.println(USAGE); return ExitCodes.USAGE }
            }
        }
        val selftest = modeName == "selftest"
        val mode = if (selftest) HostMode.FOREGROUND else modeName?.let { HostMode.parse(it) }
        if (mode == null) {
            env.err.println(if (modeName == null) "asom-node: no mode given" else "asom-node: unknown mode: $modeName")
            env.err.println(USAGE)
            return ExitCodes.USAGE
        }

        RootGuard.refusal(env)?.let {
            env.err.println("asom-node: $it")
            return ExitCodes.REFUSED
        }
        HostFinder.failure(lookup, env)?.let { return it }
        val platform = (lookup as HostLookup.Found).platform

        val config = try {
            configPath?.let { NodeConfig.parse(Files.readString(Path.of(it), Charsets.UTF_8)) } ?: NodeConfig()
        } catch (e: NodeConfigException) {
            env.err.println("asom-node: bad config: ${e.message}")
            return ExitCodes.USAGE
        } catch (e: java.io.IOException) {
            env.err.println("asom-node: cannot read config: ${e.message}")
            return ExitCodes.USAGE
        }

        if (selftest) return SelfTest(platform, env).run()

        val rt: NodeRuntime
        var controlLine: String
        try {
            val paths = platform.paths(mode)
            platform.prepare(paths)
            // S2: the real engine iff the native library loads (in-process only; no listener), else NoopEngine.
            val wiring = EngineWiring.detect(ModelLayout(EngineWiring.modelsRoot(paths.dataDir)))
            rt = NodeRuntime(platform, mode, config, engine = wiring)
            val socket = platform.controlSocket(paths)
            if (socket is PartiallyImplemented && socket.notYetImplemented.any { it.feature.startsWith("control-socket") }) {
                // a host without a control socket yet (Windows, macOS in this stage) has no CLI transport and no mesh runtime: nothing is created
                controlLine = "control-socket=NOT_YET_IMPLEMENTED(DL2)"
            } else {
                val ledger = JsonlLedgerSink.open(paths.ledgerDir.resolve(LEDGER_FILE))
                rt.closers += ledger
                val serving = QueueCountingEngine(hooks.localEngine ?: wiring.engine)
                val vault = platform.keyVault(paths) ?: FileKeyVault(paths.dataDir.resolve("keys.vault"))
                // the advisor (S3_PLAN 4.5) runs on a SECOND engine instance, never the serving one; without a native runtime the second instance is a NoopEngine and the advisor stays unavailable
                val advisorFactory: (String) -> xyz.mdhv.asom.inference.LocalEngine? = { _ -> EngineWiring.detect(ModelLayout(EngineWiring.modelsRoot(paths.dataDir))).engine.takeIf { it.hasLocalEngine } }
                val svc = MeshService(paths, platform, config, rt, serving, ledger, vault, hooks, advisorFactory)
                rt.closers += svc
                val handler = TrustGate(platform.socketKind, MeshControlHandler(svc, paths.ledgerDir.resolve(LEDGER_FILE)) { Thread({ Runtime.getRuntime().exit(0) }, "asom-shutdown").start() })
                controlLine = try {
                    rt.closers += socket.start(handler)
                    "control-socket=${paths.controlSocket}"
                } catch (e: NotYetImplementedException) {
                    "control-socket=NOT_YET_IMPLEMENTED(${e.track})"
                }
            }
        } catch (e: HostRefusedException) {
            env.err.println("asom-node: ${e.message}")
            return ExitCodes.REFUSED
        } catch (e: java.io.IOException) {
            env.err.println("asom-node: cannot start: ${e.message}")
            return ExitCodes.ERROR
        } catch (e: IllegalStateException) {
            env.err.println("asom-node: cannot start: ${e.message}")
            return ExitCodes.ERROR
        }
        env.err.println(NodeVersion.BANNER)
        env.err.println("mode=${mode.cliName} host=${mode.label} fsm=${rt.fsm.state} listeners=none $controlLine")
        awaitShutdown(rt)
        return ExitCodes.OK
    }
}

/**
 * Blocks until the JVM is asked to stop (SIGTERM, Ctrl-C). The shutdown hook drains: a user disable, then OFF. The latch
 * is never released on purpose: the JVM exits when the hook returns, and calling exit from inside shutdown would hang.
 */
fun blockUntilSignalled(rt: NodeRuntime) {
    Runtime.getRuntime().addShutdownHook(Thread({ rt.shutdown() }, "asom-drain"))
    CountDownLatch(1).await()
}

fun main(args: Array<String>) {
    exitProcess(NodeMain.run(args.toList(), NodeEnv.system(), HostFinder.find(), ::blockUntilSignalled))
}
