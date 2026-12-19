package xyz.mdhv.asom.mesh.android

import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.ledger.LedgerDao
import xyz.mdhv.asom.ledger.LedgerWriter
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink

/**
 * The node's ledger on Room, FAIL-CLOSED (design 8.4, D5(b), FC-1..FC-5). The node only ever hands this sink mesh rows (intent, control, frame, dial, session,
 * pairing, manifest, revocation, peer attempt rows), and every one of them must be durable before the frame that depends on it: a Room failure is rethrown as
 * [LedgerWriteException], which stops that frame and tells the app's Status tab the ledger is incomplete. There is no `runCatching` here; the degrade path of the
 * cloud outcome rows lives in [LedgerWriter] and is never reached by a mesh row.
 */
class RoomMeshLedgerSink(dao: LedgerDao, onDegraded: () -> Unit = {}) : MeshLedgerSink {
    private val writer = LedgerWriter(dao, onDegraded)

    override fun append(r: RouteRecord) {
        try {
            val durable = writer.append(r)
            // a mesh row is always a fail-closed row (it carries a meshKind or is a peer row); a false here means a row that was classified degradable reached the node sink
            if (!durable) throw LedgerWriteException("the ledger did not take the row")
        } catch (e: LedgerWriteException) {
            throw e
        } catch (e: Exception) {
            throw LedgerWriteException("the ledger did not take the row", e)
        }
    }
}
