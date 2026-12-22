package xyz.mdhv.asom.mesh.android

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import xyz.mdhv.asom.manifest.Es256
import xyz.mdhv.asom.manifest.NikSigner
import xyz.mdhv.asom.manifest.SigCodec
import xyz.mdhv.asom.mesh.identity.IssuedLeaf
import xyz.mdhv.asom.mesh.identity.LeafStore
import xyz.mdhv.asom.mesh.tls.MeshIdentity
import xyz.mdhv.asom.mesh.trust.CertTemplates

/**
 * The TLS leaf in the Android Keystore (S3_PLAN 4.8, trust T9). The leaf private key is generated INSIDE the Keystore and never leaves it; the NIK signs the
 * node and leaf certificates over the Keystore public key (`LeafIssuer`'s templates, so the chain is byte-for-byte what the verifier expects).
 *
 * T9: unless the owner turned on "serve while locked", the key is created with `setUnlockedDeviceRequired(true)`, so a TLS handshake needs the device unlocked
 * (a locked phone cannot be made to authenticate by a process that is merely running). Two aliases exist, one per mode; changing the mode makes the other one
 * current and the previous key is deleted, so a leaf generated under "unlocked only" can never be used while locked after the owner relaxes it, and vice versa.
 *
 * `load()` creates the leaf when none is valid (more than a day left): `LeafIssuer.current()` calls it first, so the Keystore key is the one in use and the
 * in-process software key of the default path is never generated. `save()` is therefore never needed and does nothing.
 */
class AndroidLeafStore(
    context: Context,
    private val nik: NikSigner,
    private val serveWhileLocked: () -> Boolean,
    private val clockSec: () -> Long = { System.currentTimeMillis() / 1000 },
    private val keystoreType: String = "AndroidKeyStore",
) : LeafStore {
    private val prefs = context.applicationContext.getSharedPreferences("asom-mesh-leaf", Context.MODE_PRIVATE)
    private val rnd = SecureRandom()

    private fun alias(whileLocked: Boolean) = if (whileLocked) ALIAS_OPEN else ALIAS_LOCKED

    @Synchronized override fun load(): IssuedLeaf? {
        val whileLocked = serveWhileLocked()
        val a = alias(whileLocked)
        val now = clockSec()
        val ks = KeyStore.getInstance(keystoreType).apply { load(null) }
        // a leaf of the other mode must not survive a change of the setting
        val other = alias(!whileLocked)
        if (ks.containsAlias(other)) ks.deleteEntry(other)
        val stored = readStored(a)
        if (stored != null && ks.containsAlias(a) && stored.notAfter - now > 86_400L) {
            val key = ks.getKey(a, null) as? PrivateKey
            if (key != null) return IssuedLeaf(MeshIdentity(stored.nodeCert, stored.leafCert, key), stored.notAfter)
        }
        return issue(ks, a, whileLocked, now)
    }

    /** Never called with a new leaf: [load] always returns one. Present because the port requires it. */
    override fun save(leaf: IssuedLeaf) = Unit

    /** True when the current leaf key demands an unlocked device. For the Status screen. */
    fun requiresUnlockedDevice(): Boolean = !serveWhileLocked()

    private fun issue(ks: KeyStore, alias: String, whileLocked: Boolean, now: Long): IssuedLeaf {
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        val b = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
        if (!whileLocked && Build.VERSION.SDK_INT >= 28) b.setUnlockedDeviceRequired(true)
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, keystoreType)
        kpg.initialize(b.build())
        val kp = kpg.generateKeyPair()
        val nodeCert = signedCert(CertTemplates.nodeTbs(nik.spkiDer, serial(), now))
        val leafCert = signedCert(CertTemplates.leafTbs(nik.spkiDer, kp.public.encoded, serial(), now))
        val notAfter = now + CertTemplates.LEAF_LIFETIME_SEC
        prefs.edit()
            .putString("nodeCert.$alias", Base64.encodeToString(nodeCert, Base64.NO_WRAP))
            .putString("leafCert.$alias", Base64.encodeToString(leafCert, Base64.NO_WRAP))
            .putLong("notAfter.$alias", notAfter)
            .apply()
        val key = ks.getKey(alias, null) as PrivateKey
        return IssuedLeaf(MeshIdentity(nodeCert, leafCert, key), notAfter)
    }

    private class Stored(val nodeCert: ByteArray, val leafCert: ByteArray, val notAfter: Long)

    private fun readStored(alias: String): Stored? {
        val n = prefs.getString("nodeCert.$alias", null) ?: return null
        val l = prefs.getString("leafCert.$alias", null) ?: return null
        val t = prefs.getLong("notAfter.$alias", 0L)
        return try {
            Stored(Base64.decode(n, Base64.NO_WRAP), Base64.decode(l, Base64.NO_WRAP), t)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun serial(): ByteArray = ByteArray(16).also { rnd.nextBytes(it); it[0] = (it[0].toInt() and 0x7F).toByte() }

    private fun signedCert(tbs: ByteArray): ByteArray {
        val raw = when (val r = SigCodec.derToRaw(nik.signEs256Der(tbs))) {
            is SigCodec.Result.Ok -> Es256.normaliseLowS(r.bytes)
            is SigCodec.Result.Reject -> throw IOException("the NIK returned a malformed DER signature: ${r.why}")
        }
        return CertTemplates.assemble(tbs, raw)
    }

    companion object {
        const val ALIAS_LOCKED = "asom.mesh.leaf.unlocked-only"
        const val ALIAS_OPEN = "asom.mesh.leaf.while-locked"
    }
}
