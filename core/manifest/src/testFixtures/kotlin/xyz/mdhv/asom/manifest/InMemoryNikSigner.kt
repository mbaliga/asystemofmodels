package xyz.mdhv.asom.manifest

import java.security.Signature

/** An in-memory [NikSigner] over a fresh or given P-256 key, for tests. It returns DER signatures like Keystore, Keychain and CNG do. */
class InMemoryNikSigner(private val key: EcKeyPair = Es256.generate(), override val keyStorage: String = "file") : NikSigner {
    override val pin: String get() = key.nodeId
    override val spkiDer: ByteArray get() = key.spki.copyOf()

    /** Signs once, with the JDK's DER output, which may be high-S: the composer must normalise it. */
    override fun signEs256Der(message: ByteArray): ByteArray {
        val s = Signature.getInstance("SHA256withECDSA")
        s.initSign(key.private)
        s.update(message)
        return s.sign()
    }
}
