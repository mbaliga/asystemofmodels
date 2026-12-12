package xyz.mdhv.asom.ledger

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.Failover
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.contract.OverheadBasis
import xyz.mdhv.asom.contract.PeerPath
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord

private fun egressOf(wire: String): Egress = Egress.entries.first { it.wire == wire }

private fun encodeDropped(l: List<String>?): String? = l?.let { Json.encodeToString(JsonArray.serializer(), JsonArray(it.map(::JsonPrimitive))) }

private fun decodeDropped(s: String?): List<String>? =
    s?.let { runCatching { Json.parseToJsonElement(it).jsonArray.map { e -> e.jsonPrimitive.content } }.getOrNull() }

/** Pure mapping between the contract's [RouteRecord] and the Room row (§1.9). The 24 S3 fields map by name; enums go by name, `reach`/`servedClass` by wire. */
fun RouteRecord.toEntity(): RouteLogEntity = RouteLogEntity(
    ts = ts,
    callerPkg = callerPkg,
    requestedModel = requestedModel,
    servedProvider = servedProvider,
    servedModel = servedModel,
    egress = egress.wire,
    bytesOut = bytesOut,
    tokensIn = tokensIn,
    tokensOut = tokensOut,
    costEst = costEst,
    costBasis = costBasis.wire,
    latencyMs = latencyMs,
    status = status,
    requestId = requestId,
    attemptId = attemptId,
    phase = phase?.name,
    attemptIndex = attemptIndex,
    reach = reach?.wire,
    terminal = terminal,
    servedClass = servedClass?.wire,
    peerNode = peerNode,
    peerAlias = peerAlias,
    peerPath = peerPath?.name,
    meshKind = meshKind?.name,
    bytesIn = bytesIn,
    meshCode = meshCode,
    destAddr = destAddr,
    addrSource = addrSource,
    routeReason = routeReason,
    routeDetail = routeDetail,
    droppedFields = encodeDropped(droppedFields),
    overheadBytes = overheadBytes,
    overheadBasis = overheadBasis?.name,
    sessionId = sessionId,
    failover = failover?.wire,
    adviceCode = adviceCode,
    adviceDetail = adviceDetail,
)

fun RouteLogEntity.toRecord(): RouteRecord = RouteRecord(
    ts = ts,
    callerPkg = callerPkg,
    requestedModel = requestedModel,
    servedProvider = servedProvider,
    servedModel = servedModel,
    egress = egressOf(egress),
    bytesOut = bytesOut,
    tokensIn = tokensIn,
    tokensOut = tokensOut,
    costEst = costEst,
    costBasis = CostBasis.entries.first { it.wire == costBasis },
    latencyMs = latencyMs,
    status = status,
    requestId = requestId,
    attemptId = attemptId,
    phase = phase?.let { Phase.valueOf(it) },
    attemptIndex = attemptIndex,
    reach = reach?.let(::egressOf),
    terminal = terminal,
    servedClass = servedClass?.let(::egressOf),
    peerNode = peerNode,
    peerAlias = peerAlias,
    peerPath = peerPath?.let { PeerPath.valueOf(it) },
    meshKind = meshKind?.let { MeshKind.valueOf(it) },
    bytesIn = bytesIn,
    meshCode = meshCode,
    destAddr = destAddr,
    addrSource = addrSource,
    routeReason = routeReason,
    routeDetail = routeDetail,
    droppedFields = decodeDropped(droppedFields),
    overheadBytes = overheadBytes,
    overheadBasis = overheadBasis?.let { OverheadBasis.valueOf(it) },
    sessionId = sessionId,
    failover = failover?.let { f -> Failover.entries.first { it.wire == f } },
    adviceCode = adviceCode,
    adviceDetail = adviceDetail,
)

/**
 * Fail-closed classification (design 8.4, D5(b), invariant 3). A row that a later frame or attempt depends on MUST be durable before that happens, so its
 * write THROWS when the database refuses it: every intent row (`phase == INTENT`), every mesh row (control, frame, dial, session, pairing, manifest,
 * revocation: `meshKind != null`) and every row of a peer attempt. Only a plain cloud OUTCOME row (the provider already answered; the row is owed but
 * nothing further waits on it) may take the degrade path, which flags the ledger incomplete in the Status tab.
 */
object LedgerFailClosed {
    fun mustThrow(r: RouteRecord): Boolean =
        r.phase == Phase.INTENT || r.meshKind != null || r.egress == Egress.PEER || r.reach == Egress.PEER || r.servedClass == Egress.PEER
}
