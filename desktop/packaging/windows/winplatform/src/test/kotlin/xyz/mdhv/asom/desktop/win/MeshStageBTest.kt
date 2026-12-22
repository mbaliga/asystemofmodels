package xyz.mdhv.asom.desktop.win

import java.nio.file.Files
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.MeshListenerCheck
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.desktop.mesh.MeshFirewall
import xyz.mdhv.asom.desktop.mesh.WinIfaceType
import xyz.mdhv.asom.desktop.vault.OsKeyVault
import xyz.mdhv.asom.desktop.vault.VaultException
import xyz.mdhv.asom.desktop.win.api.InterfaceKind
import xyz.mdhv.asom.desktop.win.api.InterfaceSnapshot
import xyz.mdhv.asom.desktop.win.api.ProcessRunner
import xyz.mdhv.asom.desktop.win.api.RunResult
import xyz.mdhv.asom.desktop.win.fakes.FakeAcl
import xyz.mdhv.asom.desktop.win.fakes.FakeCng
import xyz.mdhv.asom.desktop.win.fakes.FakeDpapi
import xyz.mdhv.asom.desktop.win.fakes.FakeInterfaces
import xyz.mdhv.asom.desktop.win.fakes.OWNER_SID
import xyz.mdhv.asom.desktop.win.fakes.addr
import xyz.mdhv.asom.desktop.win.keys.DpapiDekStore
import xyz.mdhv.asom.desktop.win.keys.KeyTierRequest
import xyz.mdhv.asom.desktop.win.keys.WinNikBackends
import xyz.mdhv.asom.desktop.win.keys.WinNikStore
import xyz.mdhv.asom.desktop.win.net.ArpTable
import xyz.mdhv.asom.desktop.win.net.NetshFacts
import xyz.mdhv.asom.desktop.win.net.NetworkListPort
import xyz.mdhv.asom.desktop.win.net.NlmCategory
import xyz.mdhv.asom.desktop.win.net.NlmProfile
import xyz.mdhv.asom.desktop.win.net.NlmResolver
import xyz.mdhv.asom.desktop.win.net.NlmSignature
import xyz.mdhv.asom.desktop.win.net.RoutePrint
import xyz.mdhv.asom.desktop.win.net.WinInterfaceProvider
import xyz.mdhv.asom.desktop.win.net.WinMeshGate
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.manifest.Spki

/** S3 stage B on Windows: the NIK as core's signer, the DPAPI vault, the interface reader and the listener gate. Every sample is SYNTHETIC (written from the documented layouts). */
class MeshStageBTest {
    private fun paths(): NodePaths {
        val base = Files.createTempDirectory("asom-win-b")
        return NodePaths(HostMode.USER, base, base, base.resolve("ledger"), base.resolve("node").also { Files.createDirectories(it) }, base.resolve("run"), base.resolve("run/ctl.sock"))
    }

    // ---------------------------------------------------------------------------------------------------------------- the NIK as core's signer

    @Test
    fun `nikSigner creates nothing unless asked, then signs DER that verifies against the SPKI`() {
        val cng = FakeCng()
        val store = WinNikStore(paths(), WinNikBackends(cng, FakeDpapi(), FakeAcl()), { OWNER_SID })
        assertNull(store.nikSigner(createIfAbsent = false))
        assertTrue(cng.created.isEmpty(), "construction and a non-creating read made no key")
        val s = assertNotNull(store.nikSigner(createIfAbsent = true))
        assertEquals(1, cng.created.size)
        assertTrue(s.keyStorage == "tpm" || s.keyStorage == "os-keystore")
        assertEquals(Spki.nodeId(s.spkiDer), s.pin)
        val msg = "manifest body".toByteArray()
        val der = s.signEs256Der(msg)
        val ok = Signature.getInstance("SHA256withECDSA").run {
            initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(s.spkiDer)))
            update(msg)
            verify(der)
        }
        assertTrue(ok, "the DER signature verifies with the JCA over the exported public key")
        // a second open is the same identity, and creates nothing
        val again = assertNotNull(store.nikSigner(createIfAbsent = false))
        assertEquals(s.pin, again.pin)
        assertEquals(1, cng.created.size)
    }

    @Test
    fun `the file tier is DPAPI wrapped and only on an explicit request`() {
        val cng = FakeCng()
        val dp = FakeDpapi()
        val p = paths()
        val plan = xyz.mdhv.asom.desktop.win.acl.AclPlan.userState(OWNER_SID)
        val acl = FakeAcl(OWNER_SID)
        acl.replace(p.identityDir, plan.required)
        acl.store[p.identityDir.resolve(xyz.mdhv.asom.desktop.win.keys.FileNik.FILE_NAME)] = xyz.mdhv.asom.desktop.win.acl.AclSnapshot(OWNER_SID, plan.required)
        val store = WinNikStore(p, WinNikBackends(cng, dp, acl), { OWNER_SID }, tierRequest = KeyTierRequest.FILE)
        val s = assertNotNull(store.nikSigner(createIfAbsent = true))
        assertEquals("file", s.keyStorage)
        assertTrue(cng.created.isEmpty(), "no CNG key was made for the file tier")
        assertTrue(dp.protectCalls > 0)
    }

    // ---------------------------------------------------------------------------------------------------------------- the DPAPI vault

    @Test
    fun `the DPAPI vault round trips, keeps no plaintext on disk and is useless without the unwrap`() {
        val dir = Files.createTempDirectory("asom-win-vault")
        val dp = FakeDpapi()
        val v = OsKeyVault(dir.resolve("keys.vault"), DpapiDekStore(dir.resolve("keys.dek"), dp))
        assertFalse(v.needsPassphrase)
        assertFalse(v.exists())
        v.create(CharArray(0))
        v.add("openai", "sk-test-0123456789".toCharArray())
        assertEquals(listOf("openai"), v.names())
        for (f in listOf("keys.vault", "keys.dek")) {
            val bytes = String(Files.readAllBytes(dir.resolve(f)), Charsets.ISO_8859_1)
            assertFalse("sk-test-0123456789" in bytes, "$f holds no plaintext key")
            assertFalse("openai" in bytes, "$f holds no key name")
        }
        // a new process opens it without a passphrase
        val v2 = OsKeyVault(dir.resolve("keys.vault"), DpapiDekStore(dir.resolve("keys.dek"), FakeDpapi()))
        assertEquals("sk-test-0123456789", String(assertNotNull(v2.get("openai"))))
        // positive control done above; a DPAPI that cannot unwrap (another user) leaves the vault closed, not empty
        val other = object : xyz.mdhv.asom.desktop.win.api.DpapiPort {
            override fun protect(plain: ByteArray) = plain
            override fun unprotect(wrapped: ByteArray): ByteArray = throw IllegalStateException("not this user")
        }
        val v3 = OsKeyVault(dir.resolve("keys.vault"), DpapiDekStore(dir.resolve("keys.dek"), other))
        assertFailsWith<VaultException> { v3.names() }
        assertTrue(v2.remove("openai"))
        assertEquals(emptyList(), v2.names())
    }

    @Test
    fun `a data key without a vault file is never overwritten`() {
        val dir = Files.createTempDirectory("asom-win-vault2")
        val store = DpapiDekStore(dir.resolve("keys.dek"), FakeDpapi())
        store.store(ByteArray(32) { 7 })
        assertFailsWith<VaultException> { OsKeyVault(dir.resolve("keys.vault"), store).create(CharArray(0)) }
    }

    // ---------------------------------------------------------------------------------------------------------------- the interface reader

    private val route = """
        ===========================================================================
        IPv4 Route Table
        ===========================================================================
        Active Routes:
        Network Destination        Netmask          Gateway       Interface  Metric
                  0.0.0.0          0.0.0.0      192.168.1.1    192.168.1.23     25
                  0.0.0.0          0.0.0.0      10.0.0.1       10.0.0.7         50
                127.0.0.0        255.0.0.0         On-link         127.0.0.1    331
              192.168.1.0    255.255.255.0         On-link      192.168.1.23    281
        ===========================================================================
    """.trimIndent()

    private val arp = """

        Interface: 192.168.1.23 --- 0xb
          Internet Address      Physical Address      Type
          192.168.1.1           AA-BB-CC-DD-EE-FF     dynamic
          192.168.1.255         ff-ff-ff-ff-ff-ff     static
          224.0.0.22            01-00-5e-00-00-16     static

        Interface: 10.0.0.7 --- 0x12
          Internet Address      Physical Address      Type
          10.0.0.9              00-11-22-33-44-55     dynamic
    """.trimIndent()

    @Test
    fun `route print and arp parse by shape, in any language`() {
        val rows = RoutePrint.parse(route)
        assertEquals(4, rows.size)
        assertEquals("192.168.1.1", RoutePrint.gatewayFor(rows, "192.168.1.23"))
        assertEquals("10.0.0.1", RoutePrint.gatewayFor(rows, "10.0.0.7"))
        assertNull(RoutePrint.gatewayFor(rows, "127.0.0.1"), "an on-link row is not a gateway")
        // a localised on-link word does not make a gateway
        assertNull(RoutePrint.gatewayFor(RoutePrint.parse("  0.0.0.0   0.0.0.0   Auf Verbindung   192.168.5.2   10"), "192.168.5.2"))
        val t = ArpTable.parse(arp)
        assertEquals("aa:bb:cc:dd:ee:ff", t["192.168.1.23"]?.get("192.168.1.1"))
        assertFalse("192.168.1.255" in t["192.168.1.23"]!!, "broadcast is not a neighbour")
        assertFalse("224.0.0.22" in t["192.168.1.23"]!!, "multicast is not a neighbour")
    }

    private class Scripted(val route: String, val arp: String, var fail: Boolean = false) : ProcessRunner {
        var calls = 0
        override fun run(executable: String, args: List<String>, timeoutMs: Long): RunResult {
            calls++
            if (fail) return RunResult(1, ByteArray(0))
            val text = if (executable.endsWith("route.exe")) route else if (executable.endsWith("arp.exe")) arp else error("unexpected tool $executable")
            return RunResult(0, text.toByteArray(Charsets.ISO_8859_1))
        }
    }

    private fun nic(alias: String, kind: InterfaceKind, luid: Long, ip: String, subnet: String, up: Boolean = true) =
        InterfaceSnapshot(alias, luid.toInt(), up, listOf(addr(ip)), kind, luid, "{guid-$luid}", listOf(subnet))

    @Test
    fun `the provider identifies by LUID, classifies by IfType and fingerprints the gateway and its MAC`() {
        val lister = FakeInterfaces(listOf(
            nic("Ethernet", InterfaceKind.ETHERNET, 0x6001, "192.168.1.23", "192.168.1.0/24"),
            nic("Cellular", InterfaceKind.CELLULAR, 0x6002, "10.0.0.7", "10.0.0.0/24"),
            nic("Wi-Fi", InterfaceKind.WIFI, 0x6003, "172.16.4.9", "172.16.4.0/24"),
            nic("Down", InterfaceKind.ETHERNET, 0x6004, "192.168.9.9", "192.168.9.0/24", up = false),
            InterfaceSnapshot("Loopback", 1, true, listOf(addr("127.0.0.1")), InterfaceKind.OTHER, 0x1),
        ))
        val runner = Scripted(route, arp)
        val p = WinInterfaceProvider(lister, runner, "C:\\Windows")
        val list = p.list()
        assertEquals(listOf("luid:0000000000006001", "luid:0000000000006002", "luid:0000000000006003"), list.map { it.id })
        val eth = list[0]
        assertEquals(IfaceKind.ETHERNET, eth.kind)
        assertEquals(Fingerprint.withGateway(IfaceKind.ETHERNET, "192.168.1.1", "aa:bb:cc:dd:ee:ff"), eth.fingerprint)
        assertEquals(IfaceKind.CELLULAR, list[1].kind, "a cellular adapter is classified so the mesh can refuse to confirm it")
        assertEquals(Fingerprint.noGateway(IfaceKind.WIFI, "172.16.4.0/24"), list[2].fingerprint, "no default route: the subnet form")
        assertEquals("aa:bb:cc:dd:ee:ff", p.factsOf(eth.id)?.gatewayMac)
        // cached: a second read within the TTL runs no tool
        val before = runner.calls
        p.list()
        assertEquals(before, runner.calls)
    }

    @Test
    fun `an address change on the same network keeps the fingerprint, a new gateway or MAC does not`() {
        fun fp(gw: String, mac: String?) = Fingerprint.withGateway(IfaceKind.WIFI, gw, mac)
        assertTrue(Fingerprint.matches(fp("192.168.1.1", "aa:bb:cc:dd:ee:ff"), fp("192.168.1.1", "aa:bb:cc:dd:ee:ff")))
        assertTrue(Fingerprint.matches(fp("192.168.1.1", null), fp("192.168.1.1", "aa:bb:cc:dd:ee:ff")), "the ARP entry appearing is a refinement")
        assertFalse(Fingerprint.matches(fp("192.168.1.1", "aa:bb:cc:dd:ee:ff"), fp("192.168.1.1", "11:22:33:44:55:66")), "another router behind the same address")
        assertFalse(Fingerprint.matches(fp("192.168.1.1", "aa:bb:cc:dd:ee:ff"), fp("10.0.0.1", "aa:bb:cc:dd:ee:ff")))
    }

    // ---------------------------------------------------------------------------------------------------------------- the listener gate

    private fun rule(name: String, profiles: String = "Private", remote: String = "LocalSubnet", types: String = "LAN", port: String = "11436", action: String = "Allow", enabled: String = "Yes", program: String? = null) = buildString {
        appendLine("Rule Name:                            $name")
        appendLine("----------------------------------------------------------------------")
        appendLine("Enabled:                              $enabled")
        appendLine("Direction:                            In")
        appendLine("Profiles:                             $profiles")
        appendLine("Grouping:                             ")
        appendLine("LocalIP:                              Any")
        appendLine("RemoteIP:                             $remote")
        appendLine("Protocol:                             TCP")
        appendLine("LocalPort:                            $port")
        appendLine("RemotePort:                           Any")
        appendLine("Edge traversal:                       No")
        program?.let { appendLine("Program:                              $it") }
        appendLine("InterfaceTypes:                       $types")
        appendLine("Action:                               $action")
        appendLine()
    }

    private class NetshRunner(var text: String, var exit: Int = 0) : ProcessRunner {
        override fun run(executable: String, args: List<String>, timeoutMs: Long) = RunResult(exit, text.toByteArray(Charsets.ISO_8859_1))
    }

    private class Nlm(val cat: NlmCategory, val mac: String? = "aa:bb:cc:dd:ee:ff") : NetworkListPort {
        override fun profiles() = listOf(NlmProfile("{P1}", "Home", cat))
        override fun signatures() = listOf(NlmSignature("{P1}", mac))
    }

    private val eth = Iface("luid:0000000000006001", "Ethernet", IfaceKind.ETHERNET, listOf("192.168.1.23"), "fp")
    private val facts = { _: String -> xyz.mdhv.asom.desktop.win.net.WinNetFacts("192.168.1.1", "aa:bb:cc:dd:ee:ff", InterfaceKind.ETHERNET, "Ethernet") }

    private fun gate(netsh: NetshRunner, nlm: NetworkListPort = Nlm(NlmCategory.PRIVATE)) = WinMeshGate(netsh, "C:\\Windows", nlm, facts, "C:\\Program Files\\asom\\asom.exe")

    @Test
    fun `the printed rule text is exact`() {
        assertEquals(
            "netsh advfirewall firewall add rule name=\"asom mesh 11436\" dir=in action=allow protocol=TCP localport=11436 remoteip=localsubnet profile=private interfacetype=lan",
            MeshFirewall.printed(11436, WinIfaceType.LAN),
        )
    }

    @Test
    fun `the listener stays closed without the printed rule, with a rule lacking profile private, and opens with the exact one on a Private network`() {
        assertEquals("RULE_MISSING", (gate(NetshRunner(rule("other rule", port = "80"))).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code)
        assertEquals("RULE_MISSING", (gate(NetshRunner(rule("asom mesh 11436", profiles = "Private,Public"))).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code, "profile must be exactly private")
        assertEquals("RULE_MISSING", (gate(NetshRunner(rule("asom mesh 11436", remote = "Any"))).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code, "remoteip must be localsubnet")
        assertEquals("RULE_MISSING", (gate(NetshRunner(rule("asom mesh 11436", types = "Wireless"))).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code, "the interface type must match the confirmed adapter")
        assertEquals("RULE_MISSING", (gate(NetshRunner(rule("asom mesh 11436", enabled = "No"))).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code)
        assertEquals(MeshListenerCheck.Open, gate(NetshRunner(rule("asom mesh 11436"))).check(11436, listOf(eth)))
    }

    @Test
    fun `a Public or unknown network category keeps the listener closed even with the rule`() {
        val n = NetshRunner(rule("asom mesh 11436"))
        assertEquals("NETWORK_NOT_PRIVATE", (gate(n, Nlm(NlmCategory.PUBLIC)).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code)
        assertEquals("NETWORK_NOT_PRIVATE", (gate(n, Nlm(NlmCategory.DOMAIN)).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code)
        assertEquals("NETWORK_NOT_PRIVATE", (gate(n, Nlm(NlmCategory.PRIVATE, mac = "00:00:00:00:00:00")).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code, "no profile can be placed: unknown, closed")
        val throwing = object : NetworkListPort {
            override fun profiles(): List<NlmProfile> = throw IllegalStateException("registry unreadable")
            override fun signatures(): List<NlmSignature> = emptyList()
        }
        assertEquals("NETWORK_NOT_PRIVATE", (gate(n, throwing).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code)
    }

    @Test
    fun `an inbound block rule for this program beats the allow rule, and an unreadable firewall is closed`() {
        val withBlock = rule("asom mesh 11436") + rule("asom.exe", action = "Block", port = "Any", profiles = "Public", program = "C:\\Program Files\\asom\\asom.exe")
        assertEquals("BLOCK_RULE", (gate(NetshRunner(withBlock)).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code)
        assertEquals(MeshListenerCheck.Open, gate(NetshRunner(rule("asom mesh 11436") + rule("other.exe", action = "Block", port = "Any", program = "C:\\x\\other.exe"))).check(11436, listOf(eth)))
        assertEquals("FIREWALL_UNREADABLE", (gate(NetshRunner("", exit = 1)).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code)
        assertEquals("FIREWALL_UNREADABLE", (gate(NetshRunner("Regeln\n  nichts")).check(11436, listOf(eth)) as MeshListenerCheck.Closed).code, "a non-English listing is not recognised: closed, not open")
        assertEquals("NO_CONFIRMED_NETWORK", (gate(NetshRunner(rule("asom mesh 11436"))).check(11436, emptyList()) as MeshListenerCheck.Closed).code)
        val wifiNeedsWireless = Iface("luid:2", "Wi-Fi", IfaceKind.WIFI, listOf("192.168.1.24"), "fp")
        assertEquals("RULE_MISSING", (gate(NetshRunner(rule("asom mesh 11436"))).check(11436, listOf(wifiNeedsWireless)) as MeshListenerCheck.Closed).code, "a Wi-Fi interface needs the wireless rule")
        val cellular = Iface("luid:3", "Cellular", IfaceKind.CELLULAR, listOf("10.0.0.7"), "fp")
        assertEquals("INTERFACE_TYPE", (gate(NetshRunner(rule("asom mesh 11436"))).check(11436, listOf(cellular)) as MeshListenerCheck.Closed).code)
    }

    @Test
    fun `netsh facts keep every key of every rule`() {
        val r = NetshFacts.parse(rule("a") + rule("b", port = "1"))
        assertEquals(listOf("a", "b"), r.map { it.name })
        assertEquals("localsubnet", r[0].fields["remoteip"]?.lowercase())
        assertEquals("lan", r[0].fields["interfacetypes"]?.lowercase())
    }

    @Test
    fun `NLM needs a single agreeing profile`() {
        val two = object : NetworkListPort {
            override fun profiles() = listOf(NlmProfile("{A}", "x", NlmCategory.PRIVATE), NlmProfile("{B}", "y", NlmCategory.PUBLIC))
            override fun signatures() = listOf(NlmSignature("{A}", "aa:aa:aa:aa:aa:aa"), NlmSignature("{B}", "aa:aa:aa:aa:aa:aa"))
        }
        assertEquals(NlmCategory.UNKNOWN, NlmResolver.categoryOf("aa:aa:aa:aa:aa:aa", two), "two profiles for one gateway MAC disagree: unknown")
        assertEquals(NlmCategory.UNKNOWN, NlmResolver.categoryOf(null, two))
    }
}
