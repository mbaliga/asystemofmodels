package xyz.mdhv.asom.mesh.android

import androidx.room.Room
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import org.junit.After
import org.junit.Before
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
import xyz.mdhv.asom.ledger.LedgerDao
import xyz.mdhv.asom.ledger.RouteLogEntity
import xyz.mdhv.asom.ledger.VerboseLogEntity
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.StatusCodes
import xyz.mdhv.asom.mesh.trust.StoreRead
import xyz.mdhv.asom.mesh.trust.StoredEndpoint
import xyz.mdhv.asom.mesh.trust.StoredEndpointSource
import xyz.mdhv.asom.mesh.trust.StoredRow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomAndQrTest {
    private lateinit var db: MeshRegistryDb
    private lateinit var store: RoomRegistryStore
    private val pin = Pin.ofHash(ByteArray(32) { (it + 1).toByte() })

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), MeshRegistryDb::class.java).allowMainThreadQueries().build()
        store = RoomRegistryStore(db)
    }

    @After fun close() { db.close() }

    private fun row(status: Int = StatusCodes.PAIRED) =
        StoredRow(pin, "Pixel", "android", "own", status, "[\"state\"]", 1, "D1", byteArrayOf(1, 2, 3), true, "paired", 1000L)

    @Test fun `registry rows and endpoints round-trip, and deleting a peer deletes its endpoints`() {
        assertIs<StoreRead.Absent>(store.read(pin))
        assertTrue(store.write(row()))
        val got = (store.read(pin) as StoreRead.Present).row
        assertEquals("Pixel", got.label)
        assertEquals(StatusCodes.PAIRED, got.status)
        assertTrue(got.pairTranscript!!.contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(listOf(pin), store.pins())
        assertTrue(store.write(row(StatusCodes.REVOKED)))
        assertEquals(StatusCodes.REVOKED, (store.read(pin) as StoreRead.Present).row.status)

        val eps = listOf(StoredEndpoint("192.168.1.9", 11436, "lan", StoredEndpointSource.QR, null), StoredEndpoint("10.0.2.2", 11436, "lan", StoredEndpointSource.USER, 5L))
        assertTrue(store.setEndpoints(pin, eps))
        assertEquals(eps, store.endpoints(pin))
        assertTrue(store.setEndpoints(pin, eps.take(1)))
        assertEquals(1, store.endpoints(pin).size)
        assertTrue(store.delete(pin))
        assertIs<StoreRead.Absent>(store.read(pin))
        assertTrue(store.endpoints(pin).isEmpty())
    }

    @Test fun `a store that cannot be read says Unreadable, never Absent, and a write that fails says false`() {
        assertTrue(store.write(row()))
        val real = db.dao()
        val broken = object : RegistryDao by real {
            override fun peer(pin: String): PeerEntity? = throw IllegalStateException("database is locked")
            override fun put(row: PeerEntity) = throw IllegalStateException("disk full")
            override fun deleteAll(pin: String) = throw IllegalStateException("disk full")
        }
        val bad = RoomRegistryStore(broken)
        assertIs<StoreRead.Unreadable>(bad.read(pin))
        assertFalse(bad.write(row()))
        assertFalse(bad.delete(pin))
        // and a row whose stored pin is not a valid node id is Unreadable, never Absent or Present (law L5: corrupt denies)
        val corrupt = object : RegistryDao by real {
            override fun peer(pin: String): PeerEntity? = real.peer(pin)?.copy(pin = "not-a-node-id")
        }
        assertIs<StoreRead.Unreadable>(RoomRegistryStore(corrupt).read(pin))
    }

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

    private fun meshRow(kind: MeshKind, phase: Phase? = null) = RouteRecord(
        ts = 1, callerPkg = "peer:abcd", requestedModel = "m", egress = Egress.LOCAL, costBasis = CostBasis.NONE, latencyMs = 0, status = if (phase == Phase.INTENT) 0 else 200,
        meshKind = kind, phase = phase, requestId = "r", sessionId = "s",
    )

    @Test fun `the node's ledger sink is fail-closed for every mesh row kind`() {
        val dao = Dao(fail = true)
        var degraded = 0
        val sink = RoomMeshLedgerSink(dao) { degraded++ }
        for (k in MeshKind.entries) assertFailsWith<LedgerWriteException>("$k") { sink.append(meshRow(k)) }
        assertFailsWith<LedgerWriteException> { sink.append(meshRow(MeshKind.INFER_SENT, Phase.INTENT)) }
        assertEquals(MeshKind.entries.size + 1, degraded, "the Status tab is told every time")
        assertTrue(dao.rows.isEmpty())
        dao.fail = false
        sink.append(meshRow(MeshKind.DIAL, Phase.INTENT))
        assertEquals(1, dao.rows.size)
    }

    @Test fun `a QR code encodes to a grid that decodes back to the exact text`() {
        val text = "asom-pair/1?d=" + "A".repeat(64) + "&e=10.0.2.2:11436&n=" + "B".repeat(43)
        val grid = QrCodes.encode(text)
        val scale = 6
        val quiet = 4
        val side = (grid.size + 2 * quiet) * scale
        val y = ByteArray(side * side) { 255.toByte() }
        for (r in grid.indices) for (c in grid[r].indices) if (grid[r][c]) {
            for (dy in 0 until scale) for (dx in 0 until scale) y[((r + quiet) * scale + dy) * side + (c + quiet) * scale + dx] = 0
        }
        assertEquals(text, QrCodes.decode(y, side, side))
        assertNull(QrCodes.decode(ByteArray(64 * 64) { 128.toByte() }, 64, 64))
        assertNotNull(grid.firstOrNull())
    }

    @Test fun `the platform TLS stack offers TLS 1_3`() {
        val rep = AndroidTlsContextFactory.selfCheck()
        assertTrue(rep.tls13Supported, "provider ${rep.provider}")
    }
}
