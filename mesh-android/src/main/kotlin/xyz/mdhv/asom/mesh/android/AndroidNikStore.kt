package xyz.mdhv.asom.mesh.android

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.Certificate
import java.security.spec.ECGenParameterSpec
import xyz.mdhv.asom.manifest.NikSigner
import xyz.mdhv.asom.manifest.Spki

/**
 * The node identity key (NIK) in the Android Keystore (S3_PLAN 4.8, trust T0; MESH_CORE erratum 5: the platform creates the NIK at FIRST ENABLE, never earlier).
 *
 * A P-256 signing key, StrongBox when the device has one and the TEE otherwise; the key never leaves secure hardware, so a same-uid process can ask it to sign
 * but can never read it (that is the residual limit, stated in docs/s3/ANDROID.md). The generation carries an attestation challenge so that a later release can
 * prove the key's hardware backing; the certificate chain is kept by the Keystore and read with [attestationChain]. The NIK is NOT bound to user authentication
 * (the mesh must be able to sign while the user is not present); the TLS leaf holds the lock-bound key (T9, [AndroidLeafStore]).
 *
 * [keyStorage] is read back from the Keystore (`KeyInfo.securityLevel`), never assumed: `strongbox`, `tee`, or `os-keystore` when the OS reports software.
 */
class AndroidNikStore(
    private val alias: String = DEFAULT_ALIAS,
    private val keystoreType: String = "AndroidKeyStore",
    /** Wear OS asks for the TEE only (the watch is a requester and holds no StrongBox expectation); phones try StrongBox first. */
    private val tryStrongBox: Boolean = true,
    private val challenge: () -> ByteArray = { ByteArray(32).also { SecureRandom().nextBytes(it) } },
) {
    private fun keystore(): KeyStore = KeyStore.getInstance(keystoreType).apply { load(null) }

    /** True when the key already exists. Asking never creates it. */
    fun exists(): Boolean = keystore().containsAlias(alias)

    /** Loads the NIK, creating it when absent. The caller (the first "Use my devices" enable) is the only place that may pass `create = true`. */
    fun openOrCreate(): AndroidNik {
        val ks = keystore()
        if (!ks.containsAlias(alias)) generate()
        return open()
    }

    /** Loads the NIK; null when it does not exist (nothing is created). */
    fun openIfPresent(): AndroidNik? = if (exists()) open() else null

    /** Deletes the key. The node is then a stranger to every peer (all pairings become void); only the owner's "reset mesh identity" calls this. */
    fun delete() {
        val ks = keystore()
        if (ks.containsAlias(alias)) ks.deleteEntry(alias)
    }

    /** The attestation certificate chain DER (leaf first), or empty when the Keystore did not attest (non-hardware, or an emulator without it). */
    fun attestationChain(): List<ByteArray> =
        keystore().getCertificateChain(alias)?.map(Certificate::getEncoded).orEmpty()

    private fun generate() {
        val strongBox = tryStrongBox && Build.VERSION.SDK_INT >= 28
        if (strongBox) {
            try {
                generateWith(strongBox = true)
                return
            } catch (_: StrongBoxUnavailableException) {
                // no StrongBox on this device: the TEE is the next tier
            } catch (_: java.security.ProviderException) {
                // some devices report a missing StrongBox as a ProviderException
            }
        }
        generateWith(strongBox = false)
    }

    private fun generateWith(strongBox: Boolean) {
        val b = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setUserAuthenticationRequired(false)
            .setAttestationChallenge(challenge())
        if (strongBox && Build.VERSION.SDK_INT >= 28) b.setIsStrongBoxBacked(true)
        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, keystoreType)
        kpg.initialize(b.build())
        kpg.generateKeyPair()
    }

    private fun open(): AndroidNik {
        val ks = keystore()
        val key = ks.getKey(alias, null) as PrivateKey
        val pub = ks.getCertificate(alias).publicKey.encoded
        require(Spki.strict(pub) != null) { "the Keystore NIK is not a strict P-256 SPKI" }
        return AndroidNik(key, pub, tierOf(key))
    }

    companion object {
        const val DEFAULT_ALIAS = "asom.mesh.nik"

        /** `strongbox`, `tee`, or `os-keystore` (the OS reports software): the manifest schema's `keyStorage` set. */
        internal fun tierOf(key: PrivateKey): String = try {
            val info = KeyFactory.getInstance(key.algorithm, "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java)
            when {
                Build.VERSION.SDK_INT >= 31 -> when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> "strongbox"
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "tee"
                    else -> "os-keystore"
                }
                @Suppress("DEPRECATION") info.isInsideSecureHardware -> "tee"
                else -> "os-keystore"
            }
        } catch (_: Exception) {
            "os-keystore"
        }
    }
}

/** The Keystore-held NIK as the mesh's signing port: it only signs, and the private key is never exposed. */
class AndroidNik internal constructor(private val key: PrivateKey, override val spkiDer: ByteArray, override val keyStorage: String) : NikSigner {
    override val pin: String get() = Spki.nodeId(spkiDer)

    override fun signEs256Der(message: ByteArray): ByteArray {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(key)
        s.update(message)
        return s.sign()
    }
}
