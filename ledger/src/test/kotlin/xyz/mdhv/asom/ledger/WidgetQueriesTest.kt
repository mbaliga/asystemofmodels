package xyz.mdhv.asom.ledger

import androidx.room.Room
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.MeshKind
import xyz.mdhv.asom.contract.Phase
import xyz.mdhv.asom.contract.RouteRecord

/** The two read-only queries of the home-screen widgets, against real SQLite. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WidgetQueriesTest {
    private val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LedgerDatabase::class.java).allowMainThreadQueries().build()
    private val dao = db.dao()
    private val reads = db.widgetDao()

    @After fun close() = db.close()

    private fun row(ts: Long, egress: Egress, edit: RouteRecord.() -> RouteRecord = { this }) {
        dao.insert(
            RouteRecord(
                ts = ts, callerPkg = "a", requestedModel = "m$ts", egress = egress, costBasis = CostBasis.NONE, latencyMs = 1, status = 200,
            ).edit().toEntity(),
        )
    }

    @Test
    fun `since returns the rows from a moment on, newest first`() {
        for (ts in listOf(5L, 20L, 10L)) row(ts, Egress.CLOUD)
        assertEquals(listOf(20L, 10L), reads.since(10L).map { it.ts })
    }

    @Test
    fun `recentRoutes returns one row per request`() {
        row(1, Egress.CLOUD)
        row(2, Egress.LOCAL)
        row(3, Egress.DOWNLOAD)
        row(4, Egress.CATALOGUE)
        // one request through a paired device: intent, attempt, a session frame, then its terminal row
        row(5, Egress.PEER) { copy(phase = Phase.INTENT, meshKind = MeshKind.INFER_SENT) }
        row(6, Egress.PEER) { copy(phase = Phase.OUTCOME, meshKind = MeshKind.INFER_SENT) }
        row(7, Egress.PEER) { copy(meshKind = MeshKind.SESSION) }
        row(8, Egress.PEER) { copy(phase = Phase.OUTCOME, terminal = true, reach = Egress.PEER) }
        row(9, Egress.CLOUD) { copy(phase = Phase.INTENT) }
        row(10, Egress.CLOUD) { copy(phase = Phase.OUTCOME, terminal = false) }
        assertEquals(listOf(8L, 2L, 1L), reads.recentRoutes(5).map { it.ts })
        assertEquals(listOf(8L), reads.recentRoutes(1).map { it.ts })
    }
}
