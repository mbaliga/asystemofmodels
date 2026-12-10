package xyz.mdhv.asom.desktop.identity

import xyz.mdhv.asom.desktop.KeyStorage
import xyz.mdhv.asom.manifest.NikSigner
import xyz.mdhv.asom.manifest.SigCodec
import xyz.mdhv.asom.manifest.Spki

/**
 * Adapts a platform key (the macOS Secure Enclave blob behind the helper, a Windows CNG key) to core's [NikSigner].
 *
 * The platform keys sign in the 64-byte r||s form (`NCryptSignHash`, CryptoKit); the manifest and the mesh want ASN.1 DER ([NikSigner.signEs256Der]).
 * The conversion is core's [SigCodec.rawToDer]; a signature that does not convert is a signing failure, never a malformed value handed on.
 * The adapter holds no private key material: [signRaw] is the only way to use the key. The pin is the SHA-256 of the SPKI, as core's file tier derives it.
 */
class RawNikSigner(
    override val spkiDer: ByteArray,
    private val tier: KeyStorage,
    private val signRaw: (ByteArray) -> ByteArray,
) : NikSigner {
    init {
        require(Spki.strict(spkiDer) != null) { "the node key is not an uncompressed P-256 SubjectPublicKeyInfo" }
    }

    override val keyStorage: String get() = tier.wire

    override val pin: String get() = Spki.nodeId(spkiDer)

    override fun signEs256Der(message: ByteArray): ByteArray {
        // low-S first: the platform APIs return whichever S the hardware chose, and both are valid ECDSA; one canonical form is what the wire carries
        val low = when (val n = SigCodec.normaliseRaw(signRaw(message))) {
            is SigCodec.Result.Ok -> n.bytes
            is SigCodec.Result.Reject -> throw IllegalStateException("the platform key returned a signature that is not r||s: ${n.why}")
        }
        return when (val r = SigCodec.rawToDer(low)) {
            is SigCodec.Result.Ok -> r.bytes
            is SigCodec.Result.Reject -> throw IllegalStateException("the platform key returned a signature that is not r||s: ${r.why}")
        }
    }
}
