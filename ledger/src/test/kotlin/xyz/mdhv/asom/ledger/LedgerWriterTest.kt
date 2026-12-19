package xyz.mdhv.asom.ledger

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord

class LedgerWriterTest {
    private class Dao(var fail: Boolean) : LedgerDao {
        val rows = ArrayList<RouteLogEntity>()
        override fun insert(row: RouteLogEntity) { if (fail) throw IllegalStateException("disk full") else rows += row }
        override fun recent(limit: Int): Flow<List<RouteLogEntity>> = throw UnsupportedOperationException()
        override fun allForExport(): List<RouteLogEntity> = rows
        override fun count(): Flow<Long> = throw UnsupportedOperationException()
        override fun totalCost(): Flow<Double> = throw UnsupportedOperationException()
        override fun insertVerbose(row: VerboseLogEntity) = Unit
        override fun recentVerbose(limit: Int): Flow<List<VerboseLogEntity>> = throw UnsupportedOperationException()
        override fun purgeVerboseOlderThan(cutoffTs: Long): Int = 0
        override fun clearVerbose(): Int = 0
    }

    private fun rec(egress: Egress = Egress.CLOUD, phase: Phase? = null, kind: MeshKind? = null, reach: Egress? = null) =
        RouteRecord(ts = 1, callerPkg = "p", requestedModel = "m", egress = egress, costBasis = CostBasis.NONE, latencyMs = 1, status = if (phase == Phase.INTENT) 0 else 200, phase = phase, meshKind = kind, reach = reach)

    @Test
    fun `classification table`() {
        assertTrue(LedgerFailClosed.mustThrow(rec(phase = Phase.INTENT)))
        assertTrue(LedgerFailClosed.mustThrow(rec(kind = MeshKind.CONTROL)))
        assertTrue(LedgerFailClosed.mustThrow(rec(kind = MeshKind.DIAL, phase = Phase.OUTCOME)))
        assertTrue(LedgerFailClosed.mustThrow(rec(egress = Egress.PEER)))
        assertTrue(LedgerFailClosed.mustThrow(rec(reach = Egress.PEER)))
        assertFalse(LedgerFailClosed.mustThrow(rec()))
        assertFalse(LedgerFailClosed.mustThrow(rec(phase = Phase.OUTCOME)))
    }

    @Test
    fun `an intent, control or peer row that cannot be written THROWS and flags the ledger`() {
        var degraded = 0
        val w = LedgerWriter(Dao(fail = true)) { degraded++ }
        assertFailsWith<IllegalStateException> { w.append(rec(phase = Phase.INTENT)) }
        assertFailsWith<IllegalStateException> { w.append(rec(kind = MeshKind.CONTROL)) }
        assertFailsWith<IllegalStateException> { w.append(rec(egress = Egress.PEER)) }
        assertEquals(3, degraded)
    }

    @Test
    fun `a plain cloud outcome row degrades instead of throwing`() {
        var degraded = 0
        val dao = Dao(fail = true)
        val w = LedgerWriter(dao) { degraded++ }
        assertFalse(w.append(rec()))
        assertEquals(1, degraded)
        dao.fail = false
        assertTrue(w.append(rec()))
        assertEquals(1, dao.rows.size)
    }
}
