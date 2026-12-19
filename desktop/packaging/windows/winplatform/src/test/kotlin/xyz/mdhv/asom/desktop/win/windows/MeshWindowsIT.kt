package xyz.mdhv.asom.desktop.win.windows

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.NodePaths
import xyz.mdhv.asom.desktop.vault.OsKeyVault
import xyz.mdhv.asom.desktop.win.exec.SystemProcessRunner
import xyz.mdhv.asom.desktop.win.fakes.Report
import xyz.mdhv.asom.desktop.win.jna.JdkInterfaceLister
import xyz.mdhv.asom.desktop.win.jna.JnaCng
import xyz.mdhv.asom.desktop.win.jna.JnaDpapi
import xyz.mdhv.asom.desktop.win.jna.RegistryNetworkList
import xyz.mdhv.asom.desktop.win.keys.DpapiDekStore
import xyz.mdhv.asom.desktop.win.keys.WinNikBackends
import xyz.mdhv.asom.desktop.win.keys.WinNikStore
import xyz.mdhv.asom.desktop.win.net.NlmResolver
import xyz.mdhv.asom.desktop.win.net.WinInterfaceProvider

/**
 * CI-ONLY (hosted Windows runner; SKIPPED elsewhere), S3 stage B. A hosted runner is virtualised: this is NOT device evidence. It shows that, on a real Windows,
 * (1) the user-scope CNG key becomes core's signer, signs, and the signature verifies; (2) the DPAPI vault round trips and holds no plaintext; (3) the interface reader
 * produces LUID-keyed interfaces with a kind and a fingerprint, and the NLM registry reader runs. It states the category it found and asserts nothing about its value.
 */
@EnabledOnOs(OS.WINDOWS)
class MeshWindowsIT {
    private fun paths(): NodePaths {
        val base = Files.createTempDirectory("asom-it-mesh-")
        return NodePaths(HostMode.USER, base, base, base.resolve("ledger"), base.resolve("node").also { Files.createDirectories(it) }, base.resolve("run"), base.resolve("run/ctl.sock"))
    }

    @Test
    fun `the user CNG key is core's signer`() {
        val cng = JnaCng()
        val store = WinNikStore(paths(), WinNikBackends(cng, JnaDpapi(), xyz.mdhv.asom.desktop.win.acl.JdkWinAcl(xyz.mdhv.asom.desktop.win.jna.JnaSidResolver())), { xyz.mdhv.asom.desktop.win.jna.JnaIdentity.currentUserSid() })
        try {
            // A hosted VM has no TPM: opening the Platform Crypto Provider answers NTE_DEVICE_NOT_READY (0x80090030), and the store refuses on purpose
            // (a provider that cannot be asked may hide a T2 identity; a T1 key beside it would be a second identity). Skip with the reason, like PcpIT.
            try {
                store.existing()
            } catch (e: Exception) {
                Report.line("IT MeshWindowsIT: signer SKIPPED: the key provider is not ready (${e.message}) (CI hosted VM without a TPM; the store fails closed; S-W1 stays NEEDS-DEVICE-VALIDATION)")
                org.junit.jupiter.api.Assumptions.assumeTrue(false, "SKIPPED: no TPM (${e.message})")
                return
            }
            assertEquals(null, store.nikSigner(createIfAbsent = false), "nothing exists before the first mesh enable")
            val s = assertNotNull(store.nikSigner(createIfAbsent = true))
            val der = s.signEs256Der("it".toByteArray())
            val ok = java.security.Signature.getInstance("SHA256withECDSA").run {
                initVerify(java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(s.spkiDer)))
                update("it".toByteArray())
                verify(der)
            }
            Report.line("IT MeshWindowsIT: signer tier=${s.keyStorage} pin=${s.pin.take(8)}... verify=$ok")
            assertTrue(ok)
        } finally {
            runCatching { store.existing()?.delete() }
        }
    }

    @Test
    fun `the DPAPI vault round trips and holds no plaintext`() {
        val dir = Files.createTempDirectory("asom-it-vault-")
        val v = OsKeyVault(dir.resolve("keys.vault"), DpapiDekStore(dir.resolve("keys.dek"), JnaDpapi()))
        v.create(CharArray(0))
        v.add("it-key", "sk-it-plain-0001".toCharArray())
        val again = OsKeyVault(dir.resolve("keys.vault"), DpapiDekStore(dir.resolve("keys.dek"), JnaDpapi()))
        assertEquals("sk-it-plain-0001", String(assertNotNull(again.get("it-key"))))
        for (f in listOf("keys.vault", "keys.dek")) assertFalse("sk-it-plain-0001" in String(Files.readAllBytes(dir.resolve(f)), Charsets.ISO_8859_1))
        Report.line("IT MeshWindowsIT: DPAPI vault round trip ok, no plaintext in keys.vault or keys.dek")
    }

    @Test
    fun `the interface reader and the NLM reader run on this machine`() {
        val root = System.getenv("SystemRoot") ?: "C:\\Windows"
        val p = WinInterfaceProvider(JdkInterfaceLister(), SystemProcessRunner(root), root)
        val list = p.list()
        for (i in list) Report.line("IT MeshWindowsIT: iface id=${i.id} name=${i.name} kind=${i.kind} fp=${i.fingerprint.take(12)}... gw=${p.factsOf(i.id)?.gatewayIp} mac=${p.factsOf(i.id)?.gatewayMac}")
        assertTrue(list.isNotEmpty(), "the runner has at least one interface with an address")
        assertTrue(list.all { it.id.startsWith("luid:") || it.id.startsWith("idx:") })
        val nlm = RegistryNetworkList()
        val profiles = runCatching { nlm.profiles() }
        Report.line("IT MeshWindowsIT: NLM profiles readable=${profiles.isSuccess} count=${profiles.getOrNull()?.size} categories=${profiles.getOrNull()?.map { it.category }}")
        for (i in list) Report.line("IT MeshWindowsIT: NLM category for ${i.name} = ${runCatching { NlmResolver.categoryOf(p.factsOf(i.id)?.gatewayMac, nlm) }.getOrNull()}")
    }
}
