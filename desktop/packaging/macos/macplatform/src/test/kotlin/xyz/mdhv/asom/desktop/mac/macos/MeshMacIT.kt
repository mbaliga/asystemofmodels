package xyz.mdhv.asom.desktop.mac.macos

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.desktop.mac.MacPaths
import xyz.mdhv.asom.desktop.mac.Report
import xyz.mdhv.asom.desktop.mac.exec.SystemProcessRunner
import xyz.mdhv.asom.desktop.mac.keys.KeyTierRequest
import xyz.mdhv.asom.desktop.mac.keys.MacNikStore
import xyz.mdhv.asom.desktop.mac.net.JdkInterfaceLister
import xyz.mdhv.asom.desktop.mac.net.MacInterfaceProvider
import xyz.mdhv.asom.desktop.mac.net.PortClassifyingLister

/**
 * CI-ONLY (hosted macOS runner; SKIPPED elsewhere), S3 stage B. A hosted runner is virtualised: this is NOT device evidence. On a real macOS it shows the interface
 * reader runs the three read-only tools, classifies by hardware port and produces a fingerprint, and that the file-tier node key is core's signer. The Secure Enclave
 * signer is covered by SecureEnclaveIT (it needs the built helper).
 */
@EnabledOnOs(OS.MAC)
class MeshMacIT {
    @Test
    fun `the interface reader runs the read-only tools on this Mac`() {
        val runner = SystemProcessRunner()
        val lister = PortClassifyingLister(JdkInterfaceLister) { runCatching { runner.run(SystemProcessRunner.NETWORKSETUP, listOf("-listallhardwareports"), 5_000).takeIf { it.exitCode == 0 }?.text }.getOrNull() }
        val p = MacInterfaceProvider(lister, runner)
        val list = p.list()
        for (i in list) Report.line("IT MeshMacIT: iface id=${i.id} kind=${i.kind} fp=${i.fingerprint.take(12)}... gw=${p.factsOf(i.id)?.gatewayIp} mac=${p.factsOf(i.id)?.gatewayMac} port=${p.factsOf(i.id)?.port}")
        assertTrue(list.isNotEmpty(), "the runner has at least one interface with an address that the mesh may offer")
        assertTrue(list.all { it.id.startsWith("bsd:") })
    }

    @Test
    fun `the file-tier node key is core's signer`() {
        val root = Files.createTempDirectory("asom-it-mesh-")
        val dir = root.resolve("node")
        MacPaths.createPrivateDir(dir)
        val paths = NodePaths(HostMode.USER, root, root, root.resolve("ledger"), dir, root.resolve("run"), root.resolve("run/ctl.sock"))
        val uid = runCatching { Files.getAttribute(root, "unix:uid") as Int }.getOrNull()
        val client = xyz.mdhv.asom.desktop.mac.helper.HelperClient(object : xyz.mdhv.asom.desktop.mac.helper.HelperTransport {
            override fun call(request: xyz.mdhv.asom.desktop.mac.helper.Request): xyz.mdhv.asom.desktop.mac.helper.Reply = throw xyz.mdhv.asom.desktop.mac.helper.HelperLostException("not used by the file tier")
            override fun subscribe(listener: (xyz.mdhv.asom.desktop.mac.helper.Event) -> Unit) = AutoCloseable {}
            override val alive: Boolean = false
        })
        val s = assertNotNull(MacNikStore(paths, client, null, KeyTierRequest.FILE) { uid }.nikSigner(createIfAbsent = true))
        Report.line("IT MeshMacIT: file-tier signer tier=${s.keyStorage} pin=${s.pin.take(8)}...")
        assertTrue(s.signEs256Der("it".toByteArray()).isNotEmpty())
    }
}
