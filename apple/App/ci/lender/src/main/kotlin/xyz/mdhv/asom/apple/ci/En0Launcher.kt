package xyz.mdhv.asom.apple.ci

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
import xyz.mdhv.asom.desktop.testkit.TestEngines
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.testkit.FrameTap
import xyz.mdhv.asom.mesh.testkit.StaticInterfaces

/**
 * TEST ONLY (s3-apple-app, apple-mesh-app.yml). The same node as `NodeTestLauncher` (the real `NodeMain` wiring behind the trust gate, the scripted lender engine or the node's own
 * native engine, the frame tap), with ONE difference: the only network is the runner's own LAN interface, passed as `--bind-ip <ipv4>` (and `--iface <name>`, default `en0`),
 * instead of the loopback interface. The iOS simulator's app is a separate process and runs the production address policy, so the lender must listen on, and announce, a
 * real private address. Nothing here changes the node or the testkit: `NodeTestLauncher` is loopback-only (`StaticInterfaces(listOf(NodeKit.loopbackIface()))`) and is not edited.
 *
 * It refuses to start unless `-Dasom.mesh.testLoopback=true` and the testkit sentinel class are both present (the node's own test gate), and it refuses an address that is not
 * a private IPv4 (RFC 1918): a public or loopback address is the BLOCKED(runner network) case, decided by the workflow, never papered over here.
 *
 * Arguments: the `NodeTestLauncher` ones (`--name --dir --config --lender --local-fake --local-busy --interactive --decode-tps --ttft-ms --fail-after --linger-ms`) plus
 * `--bind-ip`, `--iface`, `--host mac|auto`. `--host mac` injects the macOS host with the file key tier, exactly as `MacTestLauncher` does (a hosted VM has no usable Secure Enclave).
 */
object En0Launcher {
    @JvmStatic fun main(args: Array<String>) {
        exitProcess(launch(args))
    }

    private fun privateV4(ip: String): Boolean {
        val p = ip.split('.').map { it.toIntOrNull() ?: return false }
        if (p.size != 4 || p.any { it !in 0..255 }) return false
        return p[0] == 10 || (p[0] == 172 && p[1] in 16..31) || (p[0] == 192 && p[1] == 168)
    }

    /** A separate object, so that the macOS classes are loaded only when `--host mac` asks for them (the class verifier would otherwise load them on Linux too). */
    private object MacHost {
        fun lookup(): HostLookup {
            val platform = xyz.mdhv.asom.desktop.mac.MacPlatform(
                options = xyz.mdhv.asom.desktop.mac.MacOptions(teamId = null, keyTier = xyz.mdhv.asom.desktop.mac.keys.KeyTierRequest.FILE),
            )
            return HostLookup.Found(platform)
        }
    }

    fun launch(args: Array<String>): Int {
        if (System.getProperty(xyz.mdhv.asom.mesh.net.LoopbackPolicy.FLAG) != "true" || !xyz.mdhv.asom.mesh.net.LoopbackPolicy.allowed()) {
            System.err.println("REFUSED: En0Launcher is TEST-ONLY; it needs -D${xyz.mdhv.asom.mesh.net.LoopbackPolicy.FLAG}=true and the testkit on the class path")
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
        val ip = kv["bind-ip"] ?: error("--bind-ip is required (the runner's LAN IPv4 address)")
        if (!privateV4(ip)) {
            System.err.println("REFUSED: --bind-ip $ip is not a private IPv4 address (10/8, 172.16/12, 192.168/16): BLOCKED(runner network)")
            return 3
        }
        val ifaceName = kv["iface"] ?: "en0"
        val kind = if (kv["kind"] == "wifi") IfaceKind.WIFI else IfaceKind.ETHERNET
        val octets = ip.split('.')
        val subnet = "${octets[0]}.${octets[1]}.${octets[2]}.0/24"
        val iface = Iface(ifaceName, ifaceName, kind, listOf(ip), Fingerprint.noGateway(kind, subnet))

        val name = kv["name"] ?: "testnode"
        val dir = Path.of(kv["dir"] ?: error("--dir is required (a directory the node's user can write)"))
        Files.createDirectories(dir)
        val tap = FrameTap(dir.resolve("frames.jsonl"), name)
        val lender = if ("lender" in flags) TestEngines.CatalogueScripted(kv["decode-tps"]?.toDouble() ?: 200.0, kv["ttft-ms"]?.toLong() ?: 20, kv["fail-after"]?.toInt() ?: -1) else null
        val local = if ("local-fake" in flags || "local-busy" in flags) TestEngines.FakeLocal(if ("local-busy" in flags) 90_000 else null) else null
        val hooks = MeshHooks(
            interfaces = StaticInterfaces(listOf(iface)), decorate = { c, label -> tap.wrap(c, label) }, lenderEngine = lender,
            heldShas = if (lender != null) ({ listOf(TestEngines.SHA) }) else null, deviceName = name, localEngine = local, borrowLingerMs = kv["linger-ms"]?.toLong() ?: 1_500,
            console = if ("interactive" in flags) ({ xyz.mdhv.asom.desktop.testkit.NodeTestLauncher.StdioConsole() }) else null,
        )
        val nodeArgs = listOf("--foreground") + (if ("interactive" in flags) listOf("--interactive") else emptyList()) + (kv["config"]?.let { listOf("--config=$it") } ?: emptyList())
        val lookup = if (kv["host"] == "mac") MacHost.lookup() else HostFinder.find()
        return NodeMain.runWith(nodeArgs, NodeEnv.system(), lookup, hooks, ::blockUntilSignalled).also { if (it != ExitCodes.OK) System.err.println("node exited with $it") }
    }
}
