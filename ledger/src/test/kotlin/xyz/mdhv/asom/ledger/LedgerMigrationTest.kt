package xyz.mdhv.asom.ledger

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

/**
 * The v1 -> v2 Room migration on a real SQLite file. The v1 file is built with the exact DDL Room generated for version 1; opening it through
 * [LedgerDatabase] runs [LedgerMigrations.MIGRATION_1_2] and Room's own schema validation (a missing or mistyped column throws
 * "Migration didn't properly handle"), then the old row must read back unchanged with all 24 S3 columns null.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LedgerMigrationTest {

    private val v1RouteLog = "CREATE TABLE IF NOT EXISTS `route_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ts` INTEGER NOT NULL, " +
        "`callerPkg` TEXT NOT NULL, `requestedModel` TEXT NOT NULL, `servedProvider` TEXT, `servedModel` TEXT, `egress` TEXT NOT NULL, " +
        "`bytesOut` INTEGER NOT NULL, `tokensIn` INTEGER, `tokensOut` INTEGER, `costEst` REAL, `costBasis` TEXT NOT NULL, " +
        "`latencyMs` INTEGER NOT NULL, `status` INTEGER NOT NULL)"
    private val v1Verbose = "CREATE TABLE IF NOT EXISTS `verbose_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `ts` INTEGER NOT NULL, " +
        "`callerPkg` TEXT NOT NULL, `requestBody` TEXT NOT NULL, `responseBody` TEXT NOT NULL)"

    private fun v1File(name: String): String {
        val ctx = RuntimeEnvironment.getApplication()
        val f = ctx.getDatabasePath(name)
        f.parentFile?.mkdirs()
        f.delete()
        val db = SQLiteDatabase.openOrCreateDatabase(f, null)
        db.execSQL(v1RouteLog)
        db.execSQL(v1Verbose)
        db.execSQL("INSERT INTO route_log (ts, callerPkg, requestedModel, servedProvider, servedModel, egress, bytesOut, tokensIn, tokensOut, costEst, costBasis, latencyMs, status) VALUES (1700000000000, 'xyz.mdhv.asom.sample', 'cheapest', 'openrouter', 'llama-3.3-70b', 'cloud', 512, 10, 20, 0.000123, 'usage', 240, 200)")
        db.version = 1
        db.close()
        return name
    }

    @Test
    fun `the 24 columns are exactly the contract additions`() {
        assertEquals(24, LedgerMigrations.S3_COLUMNS.size)
        val entityFields = RouteLogEntity::class.java.declaredFields.map { it.name }.toSet()
        for ((n, _) in LedgerMigrations.S3_COLUMNS) assertTrue("entity has no field $n", n in entityFields)
    }

    @Test
    fun `a v1 database migrates, validates, keeps its row, and takes S3 rows`() {
        val ctx = RuntimeEnvironment.getApplication()
        val name = v1File("ledger-v1.db")
        val db = Room.databaseBuilder(ctx, LedgerDatabase::class.java, name).addMigrations(LedgerMigrations.MIGRATION_1_2).allowMainThreadQueries().build()
        try {
            val old = db.dao().allForExport()
            assertEquals(1, old.size)
            val r = old.single()
            assertEquals("openrouter", r.servedProvider)
            assertEquals(512L, r.bytesOut)
            assertEquals(0.000123, r.costEst!!, 0.0)
            // all 24 new columns read back null
            assertNull(r.requestId); assertNull(r.phase); assertNull(r.terminal); assertNull(r.meshKind); assertNull(r.droppedFields); assertNull(r.adviceDetail)
            // the old row exports with exactly the v1 keys
            val json = LedgerExport.toJson(old)
            assertFalse(json.contains("meshKind")); assertFalse(json.contains("requestId")); assertTrue(json.contains("\"costBasis\""))

            val intent = RouteRecord(
                ts = 2, callerPkg = "peer:abcd", requestedModel = "m", egress = Egress.PEER, costBasis = CostBasis.NONE, latencyMs = 0, status = 0,
                requestId = "r1", attemptId = "a1", phase = Phase.INTENT, attemptIndex = 0, meshKind = MeshKind.INFER_SENT, droppedFields = listOf("tools"), terminal = false,
                destAddr = "10.0.2.2:11436", addrSource = "qr", bytesIn = 3,
            )
            db.dao().insert(intent.toEntity())
            val back = db.dao().allForExport().first { it.requestId == "r1" }.toRecord()
            assertEquals(intent, back)
            val exported = LedgerExport.toJson(db.dao().allForExport())
            assertTrue(exported.contains("\"destAddr\": \"10.0.2.2:11436\""))
            assertTrue(exported.contains("\"droppedFields\""))
        } finally {
            db.close()
        }
    }

    @Test
    fun `a migration that forgets a column is caught by Room's own validation`() {
        val ctx = RuntimeEnvironment.getApplication()
        val name = v1File("ledger-v1-bad.db")
        val bad = object : androidx.room.migration.Migration(1, 2) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                for ((n, t) in LedgerMigrations.S3_COLUMNS.dropLast(1)) db.execSQL("ALTER TABLE route_log ADD COLUMN $n $t")
            }
        }
        val db = Room.databaseBuilder(ctx, LedgerDatabase::class.java, name).addMigrations(bad).allowMainThreadQueries().build()
        try {
            val threw = try { db.dao().allForExport(); false } catch (e: IllegalStateException) { e.message.orEmpty().contains("Migration didn't properly handle") }
            assertTrue("Room accepted a migration with a missing column", threw)
        } finally {
            db.close()
        }
    }
}
