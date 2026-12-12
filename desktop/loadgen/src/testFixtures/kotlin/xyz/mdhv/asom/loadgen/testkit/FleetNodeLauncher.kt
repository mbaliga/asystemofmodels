package xyz.mdhv.asom.loadgen.testkit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.HostFinder
import xyz.mdhv.asom.desktop.NodeEnv
import xyz.mdhv.asom.desktop.NodeMain
import xyz.mdhv.asom.desktop.blockUntilSignalled
import xyz.mdhv.asom.desktop.mesh.MeshHooks
import xyz.mdhv.asom.desktop.testkit.TestEngines
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.testkit.FrameTap

/**
 * TEST ONLY (labelled; S3_PLAN 7.1): the real `asom-node` wiring started from the INSTALLED jars with this kit appended to the class path by the CI command line
 * (tools/mesh/fleet_run.py). The package launchers have no such hook, and `check-no-testkit.py` proves the packages hold none of this.
 *
 * Compared with a package it changes exactly two things:
 *  - every peer connection is wrapped by the frame tap, which writes each decrypted frame to `<dir>/frames.jsonl` (the key-leak and "refused frame" checks read it);
 *  - with `--scripted-lender` the node's lending engine is the scripted one (`--decode-tps`, `--ttft-ms`): the labelled testkit slow lender, node E.
 * It keeps the REAL interfaces (the container's eth0, so the confirmation, the fingerprint and the eligibility rules run as shipped), the real engine (llama.cpp through the
 * native library when `asom.engine.lib.dir` is set), the real ledger, vault, control socket and tty handoff.
 *
 * NOT here, and stated: a provider override for node A. `MeshBorrow` does not wire cloud members in the desktop node (docs/s3/DESKTOP.md), and `MeshHooks` has no provider
 * seam, so a mock OpenAI-compatible provider cannot be put behind A without editing :node-core. That is BLOCKED(node-defect) and the fleet job reports it as such.
 *
 * It refuses to start unless `ASOM_TESTKIT=1`, `-Dasom.mesh.testLoopback=true` and the testkit sentinel class are all present.
 */
object FleetNodeLauncher {
    @JvmStatic fun main(args: Array<String>) {
        exitProcess(launch(args))
    }

    fun launch(args: Array<String>): Int {
        if (System.getenv("ASOM_TESTKIT") != "1" || System.getProperty(LoopbackPolicy.FLAG) != "true" || !LoopbackPolicy.allowed()) {
            System.err.println("REFUSED: FleetNodeLauncher is TEST-ONLY; it needs ASOM_TESTKIT=1, -D${LoopbackPolicy.FLAG}=true and the testkit on the class path")
            return 2
        }
        val kv = HashMap<String, String>()
        val flags = HashSet<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            require(a.startsWith("--")) { "unexpected argument $a" }
            val k = a.removePrefix("--")
            if (k in setOf("scripted-lender")) flags += k else kv[k] = args.getOrElse(++i) { error("--$k needs a value") }
            i++
        }
        val name = kv["name"] ?: "fleetnode"
        val dir = Path.of(kv["dir"] ?: error("--dir is required (a directory the node's user can write)"))
        Files.createDirectories(dir)
        val tap = FrameTap(dir.resolve("frames.jsonl"), name)
        val lender = if ("scripted-lender" in flags) TestEngines.CatalogueScripted(kv["decode-tps"]?.toDouble() ?: 200.0, kv["ttft-ms"]?.toLong() ?: 20, kv["fail-after"]?.toInt() ?: -1) else null
        val hooks = MeshHooks(
            interfaces = null, decorate = { c, label -> tap.wrap(c, label) }, lenderEngine = lender,
            heldShas = if (lender != null) ({ listOf(TestEngines.SHA) }) else null, deviceName = name, borrowLingerMs = kv["linger-ms"]?.toLong() ?: 3_000,
        )
        val nodeArgs = listOf("--foreground") + (kv["config"]?.let { listOf("--config=$it") } ?: emptyList())
        return NodeMain.runWith(nodeArgs, NodeEnv.system(), HostFinder.find(), hooks, ::blockUntilSignalled).also { if (it != ExitCodes.OK) System.err.println("node exited with $it") }
    }
}
