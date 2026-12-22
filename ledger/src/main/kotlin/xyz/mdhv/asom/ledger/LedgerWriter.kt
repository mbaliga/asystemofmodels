package xyz.mdhv.asom.ledger

import xyz.mdhv.asom.contract.RouteRecord

/**
 * The one write path of the ledger for everything that may leave the device. [LedgerFailClosed.mustThrow] rows (intent, control, frame and every peer row)
 * propagate the database failure to the caller, which then sends nothing that depended on the row (FC-1..FC-5); a plain cloud OUTCOME row takes the
 * degrade path (the failure is swallowed here and flagged through [onDegraded], which the Status tab shows). In both cases [onDegraded] is told, so the
 * dashboard never claims a complete ledger after a failed write.
 */
class LedgerWriter(private val dao: LedgerDao, private val onDegraded: () -> Unit = {}) {
    /** Throws for fail-closed rows; returns false (after flagging) for a degraded cloud outcome row; true when the row is durable. */
    fun append(record: RouteRecord): Boolean {
        return try {
            dao.insert(record.toEntity())
            true
        } catch (t: Throwable) {
            onDegraded()
            if (LedgerFailClosed.mustThrow(record)) throw t
            false
        }
    }
}
