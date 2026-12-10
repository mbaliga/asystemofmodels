package xyz.mdhv.asom.desktop.testkit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.HostFinder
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
        if (System.getProperty(LoopbackPolicy.FLAG) != "true" || !LoopbackPolicy.allowed()) {
            System.err.println("REFUSED: NodeTestLauncher is TEST-ONLY; it needs -D${LoopbackPolicy.FLAG}=true and the testkit on the class path")
            exitProcess(2)
        }
        val kv = HashMap<String, String>()
        val flags = HashSet<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            require(a.startsWith("--")) { "unexpected argument $a" }
            val k = a.removePrefix("--")
            if (k in setOf("lender", "local-fake", "local-busy")) flags += k else kv[k] = args.getOrElse(++i) { error("--$k needs a value") }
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
        )
        val nodeArgs = listOf("--foreground") + (kv["config"]?.let { listOf("--config=$it") } ?: emptyList())
        exitProcess(NodeMain.runWith(nodeArgs, NodeEnv.system(), HostFinder.find(), hooks, ::blockUntilSignalled).also { if (it != ExitCodes.OK) System.err.println("node exited with $it") })
    }
}
