package xyz.mdhv.asom.manifest

import java.io.IOException
import xyz.mdhv.asom.manifest.bench.Audience
import xyz.mdhv.asom.manifest.bench.BenchDoc
import xyz.mdhv.asom.manifest.json.Base64Strict
import xyz.mdhv.asom.manifest.json.Jcs

/**
 * The node identity key (NIK) as a port (S3_PLAN section 5; design trust T0..T3). The private key never leaves the implementation:
 * a file store (T0), Keystore/StrongBox, Keychain/Secure Enclave or CNG sit behind this interface. [:core:mesh] re-exports it from
 * `xyz.mdhv.asom.mesh.identity`.
 *
 * - [pin] is the node id: base64url(SHA-256(SPKI)) without padding (the same value as `Spki.nodeId(spkiDer)`).
 * - [spkiDer] is the strict 91-byte uncompressed P-256 SubjectPublicKeyInfo.
 * - [keyStorage] is the honest label of where the key lives (the schema set: `strongbox`, `tee`, `secure-enclave`, `tpm`, `os-keystore`, `file`, `unknown`).
 * - [signEs256Der] signs [message] with ECDSA P-256 / SHA-256 and returns an ASN.1 DER signature (what Keystore, Keychain and CNG
 *   return). The wire carries raw `r||s`, low-S; the composer normalises (a DER signature is never accepted on the wire, M03-102).
 */
interface NikSigner {
    val pin: String
    val spkiDer: ByteArray
    val keyStorage: String
    fun signEs256Der(message: ByteArray): ByteArray
}

/** A bench document and the methodology that produced it. */
class BenchProduct(val methodologyId: String, val doc: BenchDoc)

/**
 * Where the signed manifest's `asom.bench/1` block comes from (S3_PLAN section 5). In S3 the only source is [S2VerifyBenchSource]; the S4
 * standard-plan source outranks it. A source that cannot derive a block returns null and says why in [absentReason].
 */
interface BenchSource {
    /** The `methodologyId` this source produces, or null when it can produce nothing. */
    val methodologyId: String?
    val absentReason: String?
    fun bench(): BenchProduct?
}

/**
 * The S3 source: an `asom.bench/1` block derived (M04) from the S2 engine verify run, with methodologyId `asom-s2-verify/1`.
 * [verifyRun] is the document the S2 verify run produced, or null when the run did not produce one that M04 can derive from; in that
 * case [bench] is null with a stated reason and the composer refuses to sign (the manifest schema requires a `bench` member).
 */
class S2VerifyBenchSource(private val verifyRun: BenchDoc?) : BenchSource {
    override val methodologyId: String? get() = if (usable()) METHODOLOGY_ID else null

    override val absentReason: String?
        get() = if (verifyRun == null) "no S2 verify run produced a bench document M04 can derive from" else null

    private fun usable() = verifyRun != null

    override fun bench(): BenchProduct? = if (usable()) BenchProduct(METHODOLOGY_ID, verifyRun!!) else null

    companion object {
        const val METHODOLOGY_ID = "asom-s2-verify/1"
    }
}

/** Where a requester-side prior came from (S3_PLAN section 5). Observations replace priors (M08). */
enum class PriorOrigin { DECLARED, ENGINE_VERIFY, BENCH }

/**
 * Requester-side class priors for a peer that has no observations yet (PROVISIONAL, D43). They are never signed, never sent and never
 * part of a manifest: a declared class is the requester's own estimate for a device class.
 */
class DeclaredClassPriors(private val byClass: Map<String, Long>) {
    /** milli-tokens per second for [deviceClass], with its origin; null when the class is unknown (the router then treats it as UNVERIFIED). */
    fun decodeMilliTps(deviceClass: String): Pair<Long, PriorOrigin>? = byClass[deviceClass]?.let { it to PriorOrigin.DECLARED }

    companion object {
        /** PROVISIONAL defaults per class, in milli-tok/s. Ratified under D43 (OD-S3-9). */
        val PROVISIONAL = DeclaredClassPriors(
            mapOf("phone" to 4_000L, "tablet" to 6_000L, "laptop" to 12_000L, "desktop" to 15_000L, "server" to 20_000L),
        )
    }
}

/**
 * Per-peer manifest approvals (Amendment 3 (iii)): a manifest body is served to a peer only with the `manifest` scope AND when the
 * digest of the exact body the owner approved for that peer equals the digest of the body about to be sent.
 */
class ManifestApprovals {
    private val approved = HashMap<String, String>()

    /** The digest the owner approved for [peerPin]: base64url SHA-256 of the JCS body. */
    @Synchronized fun approve(peerPin: String, bodyDigest: String) {
        approved[peerPin] = bodyDigest
    }

    @Synchronized fun revoke(peerPin: String) {
        approved.remove(peerPin)
    }

    @Synchronized fun approvedDigest(peerPin: String): String? = approved[peerPin]

    /** True only with the scope and a matching approved digest. A changed body needs a fresh approval. */
    @Synchronized fun mayServe(peerPin: String, hasManifestScope: Boolean, bodyDigest: String): Boolean =
        hasManifestScope && approved[peerPin] == bodyDigest

    companion object {
        fun digestOf(jcsBody: ByteArray): String =
            Base64Strict.encodeUrlNoPad(java.security.MessageDigest.getInstance("SHA-256").digest(jcsBody))
    }
}

/**
 * `ManifestComposer`: signs `asom.manifest/1` with the NIK through the [NikSigner] port. It composes the own-audience manifest
 * (one `MANIFEST_REQ` answer) and verifies its own output through the consumer path before anything is returned (nothing unverified is
 * ever sent). Priors and approvals are outside the manifest.
 */
class ManifestComposer(
    private val nik: NikSigner,
    private val confFloor: String,
    private val knownBadConf: Set<String> = emptySet(),
    private val productionKeys: Boolean = true,
) {
    /** Body digest of the exact body that would be sent for [inputs]; the owner's approval is over this value. */
    fun bodyDigest(inputs: ManifestInputs): String {
        val subject = ManifestBuilder.subjectJson(nik.pin, nik.keyStorage)
        val content = ManifestBuilder.bodyJson(Audience.OWN, null, subject, inputs, inputs.bench, inputs.device)
        return ManifestApprovals.digestOf(Jcs.serialize(content))
    }

    fun composeOwn(producer: Producer, device: Device, source: BenchSource, challenge: ByteArray, nowMs: Long, seqStore: SeqStore): Signed {
        val product = source.bench()
            ?: throw ManifestUnavailable(null, "no bench source: ${source.absentReason ?: "unspecified"}")
        val stamped = producer.copy(harness = producer.harness.copy(methodologyId = product.methodologyId))
        return composeOwn(ManifestInputs(stamped, device, product.doc), challenge, nowMs, seqStore)
    }

    fun composeOwn(inputs: ManifestInputs, challenge: ByteArray, nowMs: Long, seqStore: SeqStore): Signed {
        val key = NikBackedKey(nik)
        return try {
            ManifestSigner(confFloor, knownBadConf, productionKeys).signOwnWith(inputs, key, challenge, nowMs, seqStore)
        } catch (e: IOException) {
            throw ManifestUnavailable(null, "the NIK could not sign: ${e.message}")
        }
    }
}

/** The signing half of a key, by node id and SPKI: either an in-process [EcKeyPair] or a [NikSigner]. */
internal class NikBackedKey(val nik: NikSigner) {
    val nodeId: String get() = nik.pin
    val spki: ByteArray get() = nik.spkiDer
    val keyStorage: String get() = nik.keyStorage

    fun signRaw(message: ByteArray): ByteArray {
        val der = nik.signEs256Der(message)
        val raw = when (val r = SigCodec.derToRaw(der)) {
            is SigCodec.Result.Ok -> r.bytes
            is SigCodec.Result.Reject -> throw IOException("the NIK returned a malformed DER signature: ${r.why}")
        }
        return Es256.normaliseLowS(raw)
    }
}
