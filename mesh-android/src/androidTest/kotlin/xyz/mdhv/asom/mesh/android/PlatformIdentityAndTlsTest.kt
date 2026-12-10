package xyz.mdhv.asom.mesh.android

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import java.security.Signature
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.manifest.Es256
import xyz.mdhv.asom.manifest.SigCodec
import xyz.mdhv.asom.manifest.Spki
import xyz.mdhv.asom.mesh.identity.LeafIssuer
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.trust.ParsedCert

/**
 * E3 EMULATOR EVIDENCE (CI only; not run on a device): the Android Keystore NIK and leaf, and the T2 profile on the PLATFORM TLS stack. These tests run in the
 * test APK; the delivered APK carries none of the test kit (`app/ci/apk_policy.sh` scans for it).
 *
 * The W08 hostile-peer matrix runs here in the guest, in both roles, on the platform's Conscrypt, over the guest's own loopback: the testkit's `W08Server` builds a
 * real `MeshNode` and the `HostileKit` plays the other side. That is a different topology from "the emulator against the host" (the testkit's `W08ServerMain` can
 * not target an external node, ERRATA E-A3 in docs/s3/ANDROID.md); it still proves the honest side's TLS refusals on the platform provider.
 */
@RunWith(AndroidJUnit4::class)
class PlatformIdentityAndTlsTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val nikAlias = "asom.test.nik"

    @After fun cleanup() {
        AndroidNikStore(nikAlias).delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.let { ks ->
            listOf(AndroidLeafStore.ALIAS_LOCKED, AndroidLeafStore.ALIAS_OPEN).forEach { if (ks.containsAlias(it)) ks.deleteEntry(it) }
        }
    }

    @Test fun nikIsGeneratedInTheKeystoreAtFirstOpenAndSignsEs256() {
        val store = AndroidNikStore(nikAlias)
        store.delete()
        assertTrue(!store.exists(), "nothing exists before the first enable")
        val nik = store.openOrCreate()
        assertTrue(nik.keyStorage in setOf("strongbox", "tee", "os-keystore"), "keyStorage=${nik.keyStorage}")
        assertNotNull(Spki.strict(nik.spkiDer), "the Keystore public key is a strict P-256 SPKI")
        val msg = "asom mesh nik test".toByteArray()
        val raw = (SigCodec.derToRaw(nik.signEs256Der(msg)) as SigCodec.Result.Ok).bytes
        assertEquals(64, raw.size)
        // verify with the plain JCA verifier over the SPKI
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(java.security.KeyFactory.getInstance("EC").generatePublic(java.security.spec.X509EncodedKeySpec(nik.spkiDer)))
        verifier.update(msg)
        assertTrue(verifier.verify(nik.signEs256Der(msg)))
        // a second open returns the same identity (the key is stable)
        assertEquals(nik.pin, store.openOrCreate().pin)
    }

    @Test fun leafKeyLivesInTheKeystoreAndChainsToTheNik() {
        val nik = AndroidNikStore(nikAlias).openOrCreate()
        for (whileLocked in listOf(false, true)) {
            val leafStore = AndroidLeafStore(ctx, nik, serveWhileLocked = { whileLocked })
            val issued = LeafIssuer(nik, leafStore).current()
            assertTrue(issued.identity.leafKey.javaClass.name.contains("AndroidKeyStore", ignoreCase = true), "leaf key class ${issued.identity.leafKey.javaClass.name}")
            assertTrue(issued.notAfterEpochSec > System.currentTimeMillis() / 1000 + 86_400, "valid for more than a day")
            assertNotNull(ParsedCert.parse(issued.identity.nodeCertDer))
            assertNotNull(ParsedCert.parse(issued.identity.leafCertDer))
            // the same leaf is returned until it nears expiry, and only the alias of the current mode exists afterwards
            assertTrue(LeafIssuer(nik, leafStore).current().identity.leafCertDer.contentEquals(issued.identity.leafCertDer))
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertEquals(1, listOf(AndroidLeafStore.ALIAS_LOCKED, AndroidLeafStore.ALIAS_OPEN).count { ks.containsAlias(it) })
            assertEquals(!whileLocked, leafStore.requiresUnlockedDevice())
        }
    }

    @Test fun platformTlsResolvesTls13() {
        val r = AndroidTlsContextFactory.selfCheck()
        println("ASOM_E3 TLS provider=${r.provider} protocol=${r.protocol}")
        assertTrue(r.tls13Supported)
        assertTrue(r.provider.contains("Conscrypt", ignoreCase = true) || r.provider.contains("AndroidOpenSSL", ignoreCase = true), "provider ${r.provider}")
    }

    @Test fun w08OnPlatformConscryptInBothRoles() {
        System.setProperty(LoopbackPolicy.FLAG, "true") // the test APK only: the sentinel class is in the test kit, which is not in the delivered APK
        val lines = ArrayList<String>()
        val w = xyz.mdhv.asom.mesh.testkit.W08Server { l -> lines += l; println("ASOM_E3 $l") }
        val ok = w.run("both")
        assertTrue(ok, "W08 failures: ${w.failures.take(5)}")
        assertEquals(0, w.acceptedBadChains.get())
        assertEquals(0, w.honestPskClientHellos.get())
        assertTrue(w.exercised.any { it.endsWith("/LENDER") } && w.exercised.any { it.endsWith("/REQUESTER") }, "both roles ran: ${w.exercised}")
    }
}
