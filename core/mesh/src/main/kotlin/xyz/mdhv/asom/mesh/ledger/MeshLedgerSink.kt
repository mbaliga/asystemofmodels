package xyz.mdhv.asom.mesh.ledger

import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord

/**
 * The platform ledger the mesh writes to: `:ledger` on Android, `JsonlLedgerSink` on desktops, SwiftData on Apple, and a file on Ubuntu Touch.
 *
 * [append] is SYNCHRONOUS and THROWS [LedgerWriteException] when the row did not become durable. A sink that swallows its failure and returns
 * normally violates invariant 3 ("every network event writes a ledger row"): the mesh would then send frames that have no row, which the
 * fail-closed discipline (FC-1..FC-5, design 8.4, D5(b)) forbids. After a throw the node sends nothing further that depends on the row.
 */
fun interface MeshLedgerSink {
    @Throws(LedgerWriteException::class)
    fun append(r: RouteRecord)
}

/** The lab discipline writes [LabRouteRecord]; this adapts it onto the contract's [RouteRecord] sink, so API echo headers and ledger rows come from one record type. */
class ContractRowSink(private val sink: MeshLedgerSink) : RowSink {
    override fun append(row: LabRouteRecord) {
        val r = try {
            row.toRouteRecord()
        } catch (e: IllegalArgumentException) {
            throw LedgerWriteException("the row has no contract form: ${e.message}", e)
        }
        sink.append(r)
    }
}

private fun LabEgress.toContract(): Egress =
    Egress.entries.firstOrNull { it.wire == wire } ?: throw IllegalArgumentException("egress '$wire' is not a contract class")

/** The lab row as the contract row. Every field maps by name; the cost basis and egress go through their wire strings. */
fun LabRouteRecord.toRouteRecord(): RouteRecord = RouteRecord(
    ts = ts, callerPkg = callerPkg, requestedModel = requestedModel, servedProvider = servedProvider, servedModel = servedModel,
    egress = egress.toContract(), bytesOut = bytesOut, tokensIn = tokensIn, tokensOut = tokensOut, costEst = costEst,
    costBasis = CostBasis.entries.first { it.wire == costBasis }, latencyMs = latencyMs, status = status,
    requestId = requestId, attemptId = attemptId, phase = phase?.let { p -> xyz.mdhv.asom.contract.Phase.valueOf(p.name) }, attemptIndex = attemptIndex,
    reach = reach?.toContract(), terminal = terminal, servedClass = servedClass?.toContract(), peerNode = peerNode, peerAlias = peerAlias,
    peerPath = peerPath?.let { xyz.mdhv.asom.contract.PeerPath.valueOf(it.name) },
    meshKind = meshKind?.let { xyz.mdhv.asom.contract.MeshKind.valueOf(it.name) }, bytesIn = bytesIn, meshCode = meshCode, destAddr = destAddr,
    addrSource = addrSource, routeReason = routeReason, routeDetail = routeDetail, droppedFields = droppedFields, overheadBytes = overheadBytes,
    overheadBasis = overheadBasis?.let { xyz.mdhv.asom.contract.OverheadBasis.valueOf(it.name) }, sessionId = sessionId,
)
