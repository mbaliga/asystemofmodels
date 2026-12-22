package xyz.mdhv.asom.desktop.testkit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.HostFinder
import xyz.mdhv.asom.desktop.HostLookup
import xyz.mdhv.asom.desktop.NodeEnv
import xyz.mdhv.asom.desktop.NodeMain
import xyz.mdhv.asom.desktop.blockUntilSignalled
import xyz.mdhv.asom.desktop.mesh.MeshHooks
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.testkit.FrameTap
import xyz.mdhv.asom.mesh.testkit.NodeKit
import xyz.mdhv.asom.mesh.testkit.StaticInterfaces

/**
 * TEST ONLY (D-S3-6, ASOM_TESTKIT): the real `asom-node` wiring (`NodeMain`: state directories, ledger, MeshService, control server behind the trust gate, the same CLI
 * transport) with four test seams: the loopback interface as the only network, a scripted lender engine, optionally a fake local engine, and a tap that records every
 * decrypted peer frame to `<dir>/frames.jsonl`. It refuses to start unless `-Dasom.mesh.testLoopback=true` and the testkit sentinel class are both present. It ships only
 * in `asom-node-testkit-UNSIGNED-not-for-release.zip`, never in a package.
 */
object NodeTestLauncher {
    @JvmStatic fun main(args: Array<String>) {
        exitProcess(launch(args, HostFinder.find()))
    }

    /**
     * TEST ONLY: a console over stdin and stdout, so a test driver on any operating system (Windows has no pty and no socket for trust-raising verbs) can run the owner
     * verbs in the node's own process (`--interactive`, D-S3-14). A prompt is written without a newline and the answer is the next stdin line; a secret is read the same way
     * (the driver never echoes it). The production console is [xyz.mdhv.asom.desktop.mesh.SystemInteractiveConsole], which refuses a pipe.
     */
    class StdioConsole : xyz.mdhv.asom.desktop.mesh.InteractiveConsole {
        private val inp = java.io.BufferedReader(java.io.InputStreamReader(System.`in`, Charsets.UTF_8))
        override val out: java.io.PrintStream = java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8")
        override fun readLine(prompt: String): String? { out.print(prompt); out.flush(); return inp.readLine() }
        override fun readSecret(prompt: String): CharArray? = readLine(prompt)?.toCharArray()
    }

    /** The launcher body; [lookup] is the host (a platform test launcher passes its own, for example a macOS host with the file key tier). Returns the exit code. */
    fun launch(args: Array<String>, lookup: xyz.mdhv.asom.desktop.HostLookup): Int {
        if (System.getProperty(LoopbackPolicy.FLAG) != "true" || !LoopbackPolicy.allowed()) {
            System.err.println("REFUSED: NodeTestLauncher is TEST-ONLY; it needs -D${LoopbackPolicy.FLAG}=true and the testkit on the class path")
            return 2
        }
        val kv = HashMap<String, String>()
        val flags = HashSet<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            require(a.startsWith("--")) { "unexpected argument $a" }
            val k = a.removePrefix("--")
            if (k in setOf("lender", "local-fake", "local-busy", "interactive")) flags += k else kv[k] = args.getOrElse(++i) { error("--$k needs a value") }
            i++
        }
        val name = kv["name"] ?: "testnode"
        val dir = Path.of(kv["dir"] ?: error("--dir is required (a directory the node's user can write)"))
        Files.createDirectories(dir)
        val tap = FrameTap(dir.resolve("frames.jsonl"), name)
        val lender = if ("lender" in flags) TestEngines.CatalogueScripted(kv["decode-tps"]?.toDouble() ?: 200.0, kv["ttft-ms"]?.toLong() ?: 20, kv["fail-after"]?.toInt() ?: -1) else null
        val local = if ("local-fake" in flags || "local-busy" in flags) TestEngines.FakeLocal(if ("local-busy" in flags) 90_000 else null) else null
        val hooks = MeshHooks(
            interfaces = StaticInterfaces(listOf(NodeKit.loopbackIface())), decorate = { c, label -> tap.wrap(c, label) }, lenderEngine = lender,
            heldShas = if (lender != null) ({ listOf(TestEngines.SHA) }) else null, deviceName = name, localEngine = local, borrowLingerMs = kv["linger-ms"]?.toLong() ?: 1_500,
            console = if ("interactive" in flags) ({ StdioConsole() }) else null,
        )
        val nodeArgs = listOf("--foreground") + (if ("interactive" in flags) listOf("--interactive") else emptyList()) + (kv["config"]?.let { listOf("--config=$it") } ?: emptyList())
        return NodeMain.runWith(nodeArgs, NodeEnv.system(), lookup, hooks, ::blockUntilSignalled).also { if (it != ExitCodes.OK) System.err.println("node exited with $it") }
    }
}
