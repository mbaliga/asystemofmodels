package xyz.mdhv.asom.meshrouter

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import xyz.mdhv.asom.contract.Policy
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.contract.PeerPath

/** The app's mesh permissions as the owner set them (per app): mesh on, cloud ban, device-only, metered, never-cloud-when-devices-can-answer. */
fun interface AppMeshPolicy {
    fun policyFor(pkg: String): AppPolicy
}

/** One caller request as the pipeline sees it. No prompt text is ever copied into a row or a trace; [body] goes only to the executor of the chosen attempt. */
class MeshRequest(
    val callerPkg: String,
    val requestedModel: String,
    val op: String,
    val stream: Boolean,
    val body: ByteArray,
    val promptTokens: Int,
    val promptBytes: Long = body.size.toLong(),
    val maxTokens: Int? = null,
    val policyHeader: Policy? = null,
    val fallback: List<String> = emptyList(),
    val noTrain: Boolean = false,
    val batch: Boolean = false,
    val embeddingIdentity: String? = null,
    /** False when the body uses a field no peer engine declares support for (`tools`, `response_format`; [PeerBody.needsUnsupported]): the plan's peer attempts are skipped. */
    val peerEligible: Boolean = true,
)

/** The other end as the ledger names it: [nodeTag] (ledger only), [alias] (the per-app alias of `X-Asom-Served-By`) and the path of the socket. */
data class PeerInfo(val nodeTag: String, val alias: String, val path: PeerPath = PeerPath.LAN)

/** A cooperative cancel for one attempt: the pipeline sets it (client gone, kick, deadline) and the executor stops the attempt. */
class CancelSignal {
    private val flag = AtomicBoolean(false)
    @Volatile private var callback: (() -> Unit)? = null

    val isCancelled: Boolean get() = flag.get()

    fun cancel() {
        if (flag.compareAndSet(false, true)) callback?.invoke()
    }

    /** The executor registers how to stop its work (for a peer: `CANCEL`). Runs at once if the signal is already set. */
    fun onCancel(cb: () -> Unit) {
        callback = cb
        if (flag.get()) cb()
    }
}

/** What an executor reports while an attempt runs, so that the pipeline can apply the kick rules (S3_PLAN 4.4). */
class AttemptProgress {
    private val firstByteAt = AtomicLong(-1)
    private val tokens = AtomicLong(0)
    private val decodeStartedAt = AtomicLong(-1)

    fun firstByte(atMs: Long) { firstByteAt.compareAndSet(-1, atMs); decodeStartedAt.compareAndSet(-1, atMs) }
    fun tokens(total: Long) { tokens.set(total) }
    val firstByteAtMs: Long? get() = firstByteAt.get().takeIf { it >= 0 }
    val decodeStartMs: Long? get() = decodeStartedAt.get().takeIf { it >= 0 }
    val tokensSoFar: Long get() = tokens.get()
}

class AttemptCtx(
    val requestId: String,
    val attemptId: String,
    val index: Int,
    val planned: PlannedAttempt,
    val request: MeshRequest,
    val cancel: CancelSignal = CancelSignal(),
    val progress: AttemptProgress = AttemptProgress(),
    /** Every chunk the executor produces goes here; the first one commits the response headers (stream) before it reaches the client. */
    val out: ChunkSink,
    val deadlineAtMs: Long,
) {
    /**
     * What a cloud executor knew when the attempt was cancelled after it started (client hang-up, failed write): its v1 attempt row with status 499 and whatever usage,
     * cost and output size it had seen. The pipeline owes the attempt outcome row and the one terminal row for that egress and builds them from this (section 1.3).
     */
    @Volatile var partialRow: RouteRecord? = null
}

fun interface ChunkSink {
    fun chunk(bytes: ByteArray)
}

/** How an attempt ended, as typed data. Rows of a PEER attempt are written by the session itself; the pipeline writes the cloud intent and the terminal row. */
sealed interface ExecResult {
    /**
     * Served. [record] is the v1/S2 record of this serve (what the S2 server would have written), built by the executor; with the mesh off the pipeline writes it unchanged.
     * [body] is the whole response for a non-stream request. [peer] and [headModel] are set for a peer serve.
     */
    class Served(
        val record: RouteRecord,
        val body: String? = null,
        val peer: PeerInfo? = null,
        val headModel: String? = null,
        val tokensOut: Long? = null,
        val decodeMs: Long? = null,
        val bytesIn: Long? = null,
        /** The request-body field names the peer-body normaliser dropped (T16); they go on the terminal row. */
        val droppedFields: List<String>? = null,
    ) : ExecResult

    /**
     * Not served. [contentLeft]: the request content reached the other node or the provider. [outcomeObserved] is false when the outcome was never seen (a lost session):
     * the reservation then becomes residue instead of being released. [row] is the v1 attempt row (cloud only; a peer's rows are the session's).
     */
    class Failed(
        val status: String,
        val httpStatus: Int,
        val contentLeft: Boolean,
        val outcomeObserved: Boolean = true,
        val row: RouteRecord? = null,
        val peer: PeerInfo? = null,
        val breaker: Boolean = true,
    ) : ExecResult

    /** A non-retryable provider error, relayed to the caller verbatim (v1: bytes left the device, the row says cloud). */
    class Relayed(val record: RouteRecord, val httpStatus: Int, val body: String) : ExecResult

    /** FC-1: this attempt's intent row could not be made durable; nothing was sent. */
    data object LedgerUnavailable : ExecResult
}

interface LocalExecutor {
    suspend fun execute(ctx: AttemptCtx): ExecResult
}

interface PeerExecutor {
    /** The ledger name and the per-app alias of [nodeId] for [callerPkg], known before the attempt (it fills the commit-time echo headers). Null when the node is unknown. */
    fun describe(nodeId: String, callerPkg: String): PeerInfo?

    suspend fun execute(ctx: AttemptCtx): ExecResult

    /**
     * The offer-only probe of a half-open peer (RP-2, S3_PLAN 4.4): an `INFER_OFFER` that is cancelled when it is accepted, before any body leaves. True when the peer
     * accepted. The default says no, so an executor that cannot probe never re-admits a kicked peer.
     */
    suspend fun probe(ctx: AttemptCtx): Boolean = false
}

interface CloudExecutor {
    suspend fun execute(ctx: AttemptCtx): ExecResult
}

/** The caller's connection. [commit] is called once, before the first body byte of a stream; [interrupted] writes the in-band `MESH_STREAM_INTERRUPTED` event (no `[DONE]`, no new status). */
interface ClientChannel {
    fun commit(headers: Map<String, String>)

    fun chunk(bytes: ByteArray)

    fun interrupted()

    companion object {
        /** A channel for a non-stream request (nothing is written until the result is returned). */
        val NONE = object : ClientChannel {
            override fun commit(headers: Map<String, String>) {}
            override fun chunk(bytes: ByteArray) {}
            override fun interrupted() {}
        }
    }
}

/** The frozen base of the mesh views, built by the node at request time; the pipeline adds its own reservations, queue, tie key and advice ([SnapshotBuilder]). */
fun interface SnapshotSource {
    fun base(): MeshSnapshot
}

fun interface IdSource {
    fun next(): String

    companion object {
        /** 16 CSPRNG bytes, base64url without padding (22 characters; design 8.4). */
        val RANDOM = IdSource {
            val b = ByteArray(16)
            java.security.SecureRandom().nextBytes(b)
            java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b)
        }
    }
}

/** The per-app alias of `X-Asom-Served-By: peer:<alias>/<model>` (S3 A3): `base32(trunc80(HMAC-SHA256(localAliasKey, appPairingId || pin)))`, lower case, 16 characters. */
object PeerAlias {
    fun of(localAliasKey: ByteArray, appPairingId: String, pin: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(localAliasKey, "HmacSHA256"))
        mac.update(appPairingId.toByteArray(Charsets.UTF_8))
        mac.update(pin.toByteArray(Charsets.UTF_8))
        val h = mac.doFinal().copyOf(10)
        val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
        val sb = StringBuilder()
        var buf = 0
        var bits = 0
        for (b in h) {
            buf = (buf shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) { sb.append(alphabet[(buf shr (bits - 5)) and 31]); bits -= 5 }
        }
        return sb.toString()
    }
}
