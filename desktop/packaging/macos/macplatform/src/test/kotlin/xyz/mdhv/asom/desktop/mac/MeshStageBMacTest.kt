package xyz.mdhv.asom.desktop.mac

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.desktop.mac.exec.ProcessRunner
import xyz.mdhv.asom.desktop.mac.exec.RunResult
import xyz.mdhv.asom.desktop.mac.fakes.FakeHelper
import xyz.mdhv.asom.desktop.mac.helper.HelperClient
import xyz.mdhv.asom.desktop.mac.keys.KeyTierRequest
import xyz.mdhv.asom.desktop.mac.keys.MacNikStore
import xyz.mdhv.asom.desktop.mac.net.HardwarePort
import xyz.mdhv.asom.desktop.mac.net.InterfaceLister
import xyz.mdhv.asom.desktop.mac.net.InterfaceSnapshot
import xyz.mdhv.asom.desktop.mac.net.MacInterfaceProvider
import xyz.mdhv.asom.desktop.mac.net.MacNetText
import xyz.mdhv.asom.manifest.Spki
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.IfaceKind

/** S3 stage B on macOS: the NIK as core's signer and the interface reader. Every sample is SYNTHETIC (written from the documented layouts, not captured on a Mac). */
class MeshStageBMacTest {
    private val me: Int? = runCatching { Files.getAttribute(Path.of(System.getProperty("user.home")), "unix:uid") as Int }.getOrNull()

    private fun paths(): NodePaths {
        val root = Files.createTempDirectory("asom-mac-b-")
        val dir = root.resolve("node")
        MacPaths.createPrivateDir(dir)
        return NodePaths(HostMode.USER, root, root, root.resolve("ledger"), dir, root.resolve("run"), root.resolve("run/ctl.sock"))
    }

    @Test
    fun `nikSigner creates nothing unless asked, then signs DER through the helper that verifies`() {
        val h = FakeHelper()
        val store = MacNikStore(paths(), HelperClient(h), null) { me }
        assertNull(store.nikSigner(createIfAbsent = false))
        assertTrue(h.calls.none { it.startsWith("se.create") }, "no key was made by a non-creating read: ${h.calls}")
        val s = assertNotNull(store.nikSigner(createIfAbsent = true))
        assertEquals("secure-enclave", s.keyStorage)
        assertEquals(Spki.nodeId(s.spkiDer), s.pin)
        val der = s.signEs256Der("body".toByteArray())
        val ok = Signature.getInstance("SHA256withECDSA").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(s.spkiDer)))
            update("body".toByteArray())
            verify(der)
        }
        assertTrue(ok)
        assertEquals(s.pin, assertNotNull(store.nikSigner(createIfAbsent = false)).pin, "the same identity on reopen")
    }

    @Test
    fun `the file tier is used only on an explicit request`() {
        val h = FakeHelper()
        val store = MacNikStore(paths(), HelperClient(h), null, KeyTierRequest.FILE) { me }
        val s = assertNotNull(store.nikSigner(createIfAbsent = true))
        assertEquals("file", s.keyStorage)
        assertTrue(h.calls.none { it.startsWith("se.") }, "the Enclave was not touched: ${h.calls}")
    }

    @Test
    fun `route and arp text parse by shape`() {
        val route = """
           route to: default
        destination: default
               mask: default
            gateway: 192.168.1.1
          interface: en0
              flags: <UP,GATEWAY,DONE,STATIC,PRCLONING,GLOBAL>
        """.trimIndent()
        assertEquals("192.168.1.1" to "en0", MacNetText.defaultRoute(route))
        assertNull(MacNetText.defaultRoute("route: writing to routing socket: not in table"))
        assertEquals("a:b:c:d:e:f".let { "0a:0b:0c:0d:0e:0f" }, MacNetText.arpMac("? (192.168.1.1) at a:b:c:d:e:f on en0 ifscope [ethernet]"))
        assertEquals("aa:bb:cc:dd:ee:ff", MacNetText.arpMac("? (192.168.1.1) at aa:bb:cc:dd:ee:ff on en0 ifscope [ethernet]"))
        assertNull(MacNetText.arpMac("192.168.1.1 (192.168.1.1) -- no entry"))
        assertNull(MacNetText.arpMac("? (192.168.1.1) at (incomplete) on en0 ifscope [ethernet]"))
    }

    private class Scripted(val byKey: MutableMap<String, String>) : ProcessRunner {
        val calls = ArrayList<String>()
        override fun run(executable: String, args: List<String>, timeoutMs: Long): RunResult {
            val key = (executable.substringAfterLast('/') + " " + args.joinToString(" "))
            calls += key
            val t = byKey[key] ?: return RunResult(1, ByteArray(0))
            return RunResult(0, t.toByteArray())
        }
    }

    private fun snap(name: String, port: HardwarePort, ip: String, subnet: String? = null) =
        InterfaceSnapshot(name, true, listOf(InetAddress.getByName(ip)), port, listOfNotNull(subnet))

    @Test
    fun `the provider classifies by hardware port, fingerprints the router and its MAC, and refuses a tether`() {
        val lister = InterfaceLister {
            listOf(
                snap("en0", HardwarePort.WIFI, "192.168.1.23", "192.168.1.0/24"),
                snap("en5", HardwarePort.OTHER, "172.20.10.2", "172.20.10.0/28"),
                snap("en6", HardwarePort.ETHERNET, "10.1.1.5", "10.1.1.0/24"),
                snap("lo0", HardwarePort.UNKNOWN, "127.0.0.1"),
                snap("awdl0", HardwarePort.UNKNOWN, "169.254.1.1"),
                snap("utun3", HardwarePort.UNKNOWN, "100.101.102.103"),
                InterfaceSnapshot("en9", false, listOf(InetAddress.getByName("192.168.9.9")), HardwarePort.WIFI),
            )
        }
        val runner = Scripted(
            mutableMapOf(
                "route -n get -ifscope en0 default" to "    gateway: 192.168.1.1\n  interface: en0\n",
                "arp -n 192.168.1.1" to "? (192.168.1.1) at aa:bb:cc:dd:ee:ff on en0 ifscope [ethernet]\n",
            ),
        )
        var now = 0L
        val p = MacInterfaceProvider(lister, runner, { now })
        val list = p.list()
        assertEquals(listOf("bsd:en0", "bsd:en5", "bsd:en6", "bsd:utun3"), list.map { it.id })
        assertEquals(IfaceKind.WIFI, list[0].kind)
        assertEquals(Fingerprint.withGateway(IfaceKind.WIFI, "192.168.1.1", "aa:bb:cc:dd:ee:ff"), list[0].fingerprint)
        assertEquals(IfaceKind.OTHER, list[1].kind, "an `enN` that is not Wi-Fi or Ethernet (a tether) is OTHER and never confirmable")
        assertTrue(runner.calls.none { "en5" in it }, "no router is looked up for an interface that cannot be confirmed")
        assertEquals(Fingerprint.noGateway(IfaceKind.ETHERNET, "10.1.1.0/24"), list[2].fingerprint, "no default route: the subnet form")
        assertEquals(IfaceKind.OVERLAY, list[3].kind)
        assertEquals("aa:bb:cc:dd:ee:ff", p.factsOf("bsd:en0")?.gatewayMac)
        // cached inside the TTL, re-read after it
        val n = runner.calls.size
        p.list(); assertEquals(n, runner.calls.size)
        now += 5_000; p.list(); assertTrue(runner.calls.size > n)
    }

    @Test
    fun `a new router MAC behind the same address is a network change, the same network with a new address is not`() {
        fun fp(mac: String?) = Fingerprint.withGateway(IfaceKind.WIFI, "192.168.1.1", mac)
        var arp = "? (192.168.1.1) at aa:bb:cc:dd:ee:ff on en0 ifscope [ethernet]"
        var ip = "192.168.1.23"
        val lister = InterfaceLister { listOf(snap("en0", HardwarePort.WIFI, ip, "192.168.1.0/24")) }
        val runner = object : ProcessRunner {
            override fun run(executable: String, args: List<String>, timeoutMs: Long): RunResult =
                RunResult(0, (if (executable.endsWith("route")) "gateway: 192.168.1.1\ninterface: en0\n" else arp).toByteArray())
        }
        var now = 0L
        val p = MacInterfaceProvider(lister, runner, { now }, ttlMs = 0)
        val before = p.list().single().fingerprint
        ip = "192.168.1.77" // DHCP gave this device another address on the same network
        now++
        assertTrue(Fingerprint.matches(before, p.list().single().fingerprint), "W09: an address change on the same network rebinds without reconfirming")
        arp = "? (192.168.1.1) at 11:22:33:44:55:66 on en0 ifscope [ethernet]" // another router
        now++
        assertFalse(Fingerprint.matches(before, p.list().single().fingerprint), "a different router MAC closes the listener until the owner reconfirms")
        assertEquals(fp("11:22:33:44:55:66"), p.list().single().fingerprint)
    }
}
