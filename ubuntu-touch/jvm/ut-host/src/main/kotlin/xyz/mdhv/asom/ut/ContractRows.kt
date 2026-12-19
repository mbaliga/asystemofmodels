package xyz.mdhv.asom.ut

import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.Failover
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.manifest.json.JNull
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.manifest.json.JValue
import xyz.mdhv.asom.manifest.json.Jcs
import xyz.mdhv.asom.mesh.ledger.LabEgress
import xyz.mdhv.asom.mesh.ledger.LabRouteRecord
import xyz.mdhv.asom.mesh.ledger.MeshKind
import xyz.mdhv.asom.mesh.ledger.OverheadBasis
import xyz.mdhv.asom.mesh.ledger.PeerPath
import xyz.mdhv.asom.mesh.ledger.Phase
import xyz.mdhv.asom.mesh.ledger.toRouteRecord

/**
 * The on-disk form of the contract [RouteRecord] on Ubuntu Touch (S3, ERR-UT3-2).
 *
 * One JCS object per line. The 34 columns of the S2 file (the 13 v1 fields, the 20 mesh columns of design 8.4, `sessionId`) are ALWAYS present (null when
 * unset), exactly as the S2 row type wrote them, so a file written by S2 is read unchanged: this is a DUAL READER, not a migration, and no file is rewritten.
 * The three A6/AD-14 members of the contract row (`failover`, `adviceCode`, `adviceDetail`) are written ONLY when set and are optional on read; a requester
 * never sets the advice members (it has no advisor), so a row written here is byte-identical to an S2 row unless a peer failover happened.
 */
internal object ContractRows {
    /**
     * ERR-UT3-4: the router's terminal row of a peer serve carries `phase=OUTCOME`, `attemptId` and `attemptIndex` (L-L18: the terminal row names the attempt that served),
     * and the lab row rule R-terminal ("a terminal row has no phase") rejects it. The desktop sink does not apply that rule; neither does this ledger. Every other row rule
     * still applies and still fails closed.
     */
    private const val TERMINAL_NO_PHASE = "the terminal row is a request row, not an attempt row"

    private fun violationsOf(lab: LabRouteRecord): List<String> = lab.violations().filterNot { it == TERMINAL_NO_PHASE }

    private val EXTRA = listOf("failover", "adviceCode", "adviceDetail")

    /** Fail-closed: a row that breaks a row rule throws [IllegalArgumentException] and nothing is written. */
    fun toBytes(r: RouteRecord): ByteArray = Jcs.serialize(toRowObject(r, check = true))

    /** Strict in structure: every S2 column present, the optional extras typed, nothing else, every enum a known word. Throws [IllegalArgumentException]. */
    fun fromRow(o: JObject): RouteRecord {
        val base = JObject(o.members.filter { it.first !in EXTRA })
        // structural only, as the S2 reader was: a row that parses is a row; the row RULES are enforced on the way in (toBytes), where a refusal can still stop the egress
        val lab = LabRouteRecord.fromRow(base)
        fun extra(k: String): String? = when (val x = o[k]) {
            null, JNull -> null
            is JString -> x.value
            else -> throw IllegalArgumentException("$k is not a string")
        }
        val failover = extra("failover")?.let { w -> Failover.entries.firstOrNull { it.wire == w } ?: throw IllegalArgumentException("failover has an unknown value") }
        return lab.toRouteRecord().copy(failover = failover, adviceCode = extra("adviceCode"), adviceDetail = extra("adviceDetail"))
    }

    fun toLab(r: RouteRecord): LabRouteRecord {
        fun e(x: Egress): LabEgress = LabEgress.entries.first { it.wire == x.wire }
        return LabRouteRecord(
            ts = r.ts, callerPkg = r.callerPkg, requestedModel = r.requestedModel, servedProvider = r.servedProvider, servedModel = r.servedModel,
            egress = e(r.egress), bytesOut = r.bytesOut, tokensIn = r.tokensIn, tokensOut = r.tokensOut, costEst = r.costEst,
            costBasis = r.costBasis.wire, latencyMs = r.latencyMs, status = r.status, requestId = r.requestId, attemptId = r.attemptId,
            phase = r.phase?.let { Phase.valueOf(it.name) }, attemptIndex = r.attemptIndex, reach = r.reach?.let(::e), terminal = r.terminal,
            servedClass = r.servedClass?.let(::e), peerNode = r.peerNode, peerAlias = r.peerAlias, peerPath = r.peerPath?.let { PeerPath.valueOf(it.name) },
            meshKind = r.meshKind?.let { MeshKind.valueOf(it.name) }, bytesIn = r.bytesIn, meshCode = r.meshCode, destAddr = r.destAddr,
            addrSource = r.addrSource, routeReason = r.routeReason, routeDetail = r.routeDetail, droppedFields = r.droppedFields,
            overheadBytes = r.overheadBytes, overheadBasis = r.overheadBasis?.let { OverheadBasis.valueOf(it.name) }, sessionId = r.sessionId,
        )
    }

    /** The row as the file and the `rows` frame carry it: the S2 member set, plus the optional extras when set. */
    fun toRowObject(r: RouteRecord, check: Boolean = false): JObject {
        val lab = toLab(r)
        if (check) {
            val v = violationsOf(lab)
            require(v.isEmpty()) { "malformed row: ${v.joinToString("; ")}" }
        }
        val base = lab.toRow()
        val extras = ArrayList<Pair<String, JValue>>()
        r.failover?.let { extras += "failover" to JString(it.wire) }
        r.adviceCode?.let { extras += "adviceCode" to JString(it) }
        r.adviceDetail?.let { extras += "adviceDetail" to JString(it) }
        return if (extras.isEmpty()) base else JObject(base.members + extras)
    }
}
