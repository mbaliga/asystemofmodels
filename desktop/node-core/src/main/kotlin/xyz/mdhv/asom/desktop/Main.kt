package xyz.mdhv.asom.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.desktop.control.TrustGate
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.mesh.InteractiveConsole
import xyz.mdhv.asom.desktop.mesh.InteractiveHost
import xyz.mdhv.asom.desktop.mesh.MeshControlHandler
import xyz.mdhv.asom.desktop.mesh.MeshHooks
import xyz.mdhv.asom.desktop.mesh.MeshService
import xyz.mdhv.asom.desktop.mesh.QueueCountingEngine
import xyz.mdhv.asom.desktop.mesh.SystemInteractiveConsole
import xyz.mdhv.asom.desktop.provider.ProviderOverride
import xyz.mdhv.asom.desktop.provider.ProviderOverrideRefused
import xyz.mdhv.asom.desktop.provider.ProviderTable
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
    private const val USAGE = "usage: asom-node --mode=system|user|foreground|selftest [--interactive] [--config=<file>]"

    fun run(args: List<String>, env: NodeEnv, lookup: HostLookup, awaitShutdown: (NodeRuntime) -> Unit): Int =
        runWith(args, env, lookup, MeshHooks(), awaitShutdown)

    /** [run] with the mesh seams a test launcher replaces (loopback interfaces, a scripted lender engine, a frame tap); production passes none. */
    fun runWith(
        args: List<String>,
        env: NodeEnv,
        lookup: HostLookup,
        hooks0: MeshHooks,
        awaitShutdown: (NodeRuntime) -> Unit,
    ): Int {
        // TEST ONLY: a provider base-URL override (ASOM_TEST_PROVIDER_URLS) is honoured only where the test kit is present, and then only for a literal loopback or fleet-internal
        // address. Anywhere else the variable makes the node REFUSE to start (a cloud endpoint is never silently redirected).
        var hooks = hooks0
        env.vars[ProviderOverride.ENV]?.takeIf { it.isNotBlank() }?.let { spec ->
            val kit = env.vars["ASOM_TESTKIT"] == "1" && xyz.mdhv.asom.mesh.net.LoopbackPolicy.allowed()
            try {
                hooks = hooks0.withProviderOverride(ProviderOverride.parse(spec, kit, ProviderTable.load().map { it.id }.toSet()))
            } catch (e: ProviderOverrideRefused) {
                env.err.println("asom-node: ${ProviderOverride.ENV} refused: ${e.message}")
                return ExitCodes.REFUSED
            }
        }
        var modeName: String? = null
        var configPath: String? = null
        var interactive = false
        for (a in args) {
            when {
                a == "--interactive" -> interactive = true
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

        // D-S3-14: `--interactive` serves the owner verbs from this process's OWN terminal. It needs a real console (a pipe or a service has none) and is the way to
        // pair, lend and add keys on a host whose control socket refuses trust-raising verbs (Windows) or is not built yet (macOS).
        var console: InteractiveConsole? = null
        if (interactive) {
            console = (hooks.console ?: SystemInteractiveConsole::open)()
            if (console == null) {
                env.err.println("asom-node: --interactive needs a real console (stdin and stdout are not a terminal); run it from a terminal, or use the desktop app")
                return ExitCodes.REFUSED
            }
        }

        val rt: NodeRuntime
        var controlLine: String
        var interactiveHandler: MeshControlHandler? = null
        try {
            val paths = platform.paths(mode)
            platform.prepare(paths)
            // S2: the real engine iff the native library loads (in-process only; no listener), else NoopEngine.
            val wiring = EngineWiring.detect(ModelLayout(EngineWiring.modelsRoot(paths.dataDir)))
            rt = NodeRuntime(platform, mode, config, engine = wiring)
            val socket = platform.controlSocket(paths)
            val socketBuilt = !(socket is PartiallyImplemented && socket.notYetImplemented.any { it.feature.startsWith("control-socket") })
            if (!socketBuilt && console == null) {
                // a host without a control socket yet (Windows, macOS in this stage) has no CLI transport: with no console either, no mesh runtime is created
                controlLine = "control-socket=NOT_YET_IMPLEMENTED(DL2)"
            } else {
                val ledger = JsonlLedgerSink.open(paths.ledgerDir.resolve(LEDGER_FILE)).also { it.onSlow = { line -> env.err.println(line) } }
                rt.closers += ledger
                val serving = QueueCountingEngine(hooks.localEngine ?: wiring.engine)
                val vault = platform.keyVault(paths) ?: FileKeyVault(paths.dataDir.resolve("keys.vault"))
                // the advisor (S3_PLAN 4.5) runs on a SECOND engine instance, never the serving one; without a native runtime the second instance is a NoopEngine and the advisor stays unavailable
                val advisorFactory: (String) -> xyz.mdhv.asom.inference.LocalEngine? = { _ -> EngineWiring.detect(ModelLayout(EngineWiring.modelsRoot(paths.dataDir))).engine.takeIf { it.hasLocalEngine } }
                val svc = MeshService(paths, platform, config, rt, serving, ledger, vault, hooks, advisorFactory)
                rt.closers += svc
                val handler = TrustGate(platform.socketKind, MeshControlHandler(svc, paths.ledgerDir.resolve(LEDGER_FILE)) { Thread({ Runtime.getRuntime().exit(0) }, "asom-shutdown").start() })
                controlLine = if (!socketBuilt) {
                    "control-socket=NOT_YET_IMPLEMENTED(DL2) console=interactive"
                } else try {
                    rt.closers += socket.start(handler)
                    "control-socket=${paths.controlSocket}" + if (console != null) " console=interactive" else ""
                } catch (e: NotYetImplementedException) {
                    "control-socket=NOT_YET_IMPLEMENTED(${e.track})" + if (console != null) " console=interactive" else ""
                }
                if (console != null) interactiveHandler = MeshControlHandler(svc, paths.ledgerDir.resolve(LEDGER_FILE)) { Thread({ Runtime.getRuntime().exit(0) }, "asom-shutdown").start() }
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
        if (!hooks.providerOverride.isEmpty) env.err.println(hooks.providerOverride.banner())
        env.err.println("mode=${mode.cliName} host=${mode.label} fsm=${rt.fsm.state} listeners=none $controlLine")
        val ih = interactiveHandler
        if (console != null && ih != null) {
            Runtime.getRuntime().addShutdownHook(Thread({ rt.shutdown() }, "asom-drain"))
            val code = InteractiveHost.run(ih, console, env)
            rt.shutdown()
            return code
        }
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
