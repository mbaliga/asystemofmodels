package xyz.mdhv.asom.contract

import java.math.BigDecimal
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/**
 * Egress classes (brief §1.3, §9). The member set is pinned by `EgressMemberSetTest`: exactly
 * {LOCAL, CLOUD, CATALOGUE, DOWNLOAD, PEER}.
 *
 * [PEER] is added under owner directive 2026-12-08 (S3), Amendment 3 / D23(a); ratification is pending OD-5.
 * It means the request content went to a PAIRED mesh peer at an eligible address inside a local caller's
 * request. Nothing else may be added without owner sign-off.
 */
enum class Egress(val wire: String) {
    LOCAL("local"),
    CLOUD("cloud"),
    CATALOGUE("catalogue"),
    DOWNLOAD("download"),
    PEER("peer"),
}

/** Mesh row phase (S3 A9, CD-14): an intent row is written before the frame is sent, an outcome row after. */
@Serializable
enum class Phase { INTENT, OUTCOME }

/** Mesh ledger row kinds (ASOM_MESH_DESIGN 8.4). There is no LOCATE: mDNS locate is not built in S3 (OD-S3-3). */
@Serializable
enum class MeshKind {
    INFER_SENT, INFER_SERVED, DIAL, SESSION, CONTROL, INBOUND_REFUSED, MANIFEST_SENT, MANIFEST_RECEIVED, PAIRING,
    REVOCATION,
}

/** Whether [RouteRecord.overheadBytes] was measured on the wire or estimated. */
@Serializable
enum class OverheadBasis { MEASURED, ESTIMATED }

/** Network path of a peer attempt. */
@Serializable
enum class PeerPath { LAN, OVERLAY }

/** `X-Asom-Failover` values (S3 A6). Only these two exist. */
@Serializable
enum class Failover(val wire: String) {
    PEER_UNAVAILABLE("peer-unavailable"),
    PEER_LOST("peer-lost"),
}

/** Basis for a cost estimate (§5.4). Never estimate without a basis. */
enum class CostBasis(val wire: String) {
    USAGE("usage"),
    HEURISTIC("heuristic"),

    /** No cost derivable — the cost headers are omitted entirely. */
    NONE("none"),
}

/**
 * THE single source of truth for what a request did (invariant §1.9):
 * the per-response echo headers AND the ledger row are both built from this
 * struct, so the API answer and the dashboard can never disagree.
 *
 * Field set mirrors the `route_log` ledger table (brief §9).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RouteRecord(
    /** Epoch millis at request completion. */
    val ts: Long,
    /** Verified caller package ("desktop" for the JVM dev server). */
    val callerPkg: String,
    /** The raw `model` field of the request (concrete id or virtual policy). */
    val requestedModel: String,
    /** Provider that actually served, null if nothing served (error path). */
    val servedProvider: String? = null,
    /** Concrete model that actually served, null if nothing served. */
    val servedModel: String? = null,
    val egress: Egress,
    /** Request body bytes that left the device (0 for local/error paths). */
    val bytesOut: Long = 0,
    val tokensIn: Long? = null,
    val tokensOut: Long? = null,
    /** USD estimate — only meaningful when [costBasis] != NONE. */
    val costEst: Double? = null,
    val costBasis: CostBasis = CostBasis.NONE,
    val latencyMs: Long,
    /** HTTP status returned to the caller. */
    val status: Int,
    // ---- S3 additions (A9). Every field defaults to null and is NEVER encoded when null, so v1/S2 rows
    // ---- serialize byte-identically under every configured Json (including encodeDefaults + explicitNulls).
    /** CD-14: one id per caller request. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val requestId: String? = null,
    /** CD-14: one id per attempt. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val attemptId: String? = null,
    /** CD-14/CD-16: status 0 means [Phase.INTENT]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val phase: Phase? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val attemptIndex: Int? = null,
    /** CD-1m: the furthest class that received this request's content; echoed as `X-Asom-Egress`. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val reach: Egress? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val terminal: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val servedClass: Egress? = null,
    // CD-15
    @EncodeDefault(EncodeDefault.Mode.NEVER) val peerNode: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val peerAlias: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val peerPath: PeerPath? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val meshKind: MeshKind? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bytesIn: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val meshCode: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val destAddr: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val addrSource: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val routeReason: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val routeDetail: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val droppedFields: List<String>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val overheadBytes: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val overheadBasis: OverheadBasis? = null,
    /** D34(a). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val sessionId: String? = null,
    /** AD-14 / A6. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val failover: Failover? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val adviceCode: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val adviceDetail: String? = null,
) {
    /**
     * Builds the §5.4 echo headers. Laws:
     *  - `X-Asom-Served-By: <provider>/<model>` only when both are known.
     *  - `X-Asom-Egress` is always present; it is `(reach ?: egress).wire` (S3 A2: reach, the furthest class).
     *  - S3: Served-By is `peer:<peerAlias>/<servedModel>` when [servedClass] is PEER; `X-Asom-Failover` when set.
     *  - Cost headers appear ONLY when an estimate exists AND has a basis.
     */
    fun toEchoHeaders(): Map<String, String> = buildMap {
        if (servedClass == Egress.PEER && peerAlias != null && servedModel != null) {
            put(AsomHeaders.SERVED_BY, "peer:$peerAlias/$servedModel")
        } else if ((servedClass ?: egress) == Egress.LOCAL && servedModel != null) {
            // S2: local serves echo `local:<modelId>` (additive; the header name is unchanged).
            put(AsomHeaders.SERVED_BY, "local:$servedModel")
        } else if (servedProvider != null && servedModel != null) {
            put(AsomHeaders.SERVED_BY, "$servedProvider/$servedModel")
        }
        put(AsomHeaders.EGRESS, (reach ?: egress).wire)
        if (failover != null) put(AsomHeaders.FAILOVER, failover.wire)
        if (costEst != null && costBasis != CostBasis.NONE) {
            put(AsomHeaders.COST_EST, formatUsd(costEst))
            put(AsomHeaders.COST_BASIS, costBasis.wire)
        }
    }

    companion object {
        /**
         * Locale-safe plain-decimal USD rendering: no scientific notation,
         * rounded to 8 decimal places (sub-hundredth-of-a-cent is noise).
         */
        fun formatUsd(value: Double): String =
            BigDecimal.valueOf(value)
                .setScale(8, java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString()
    }
}
