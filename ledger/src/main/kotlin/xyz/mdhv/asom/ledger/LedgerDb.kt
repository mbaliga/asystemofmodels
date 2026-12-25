package xyz.mdhv.asom.ledger

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

/** Room row mirroring [xyz.mdhv.asom.contract.RouteRecord] (brief §9). */
@Entity(tableName = "route_log")
data class RouteLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ts: Long,
    val callerPkg: String,
    val requestedModel: String,
    val servedProvider: String?,
    val servedModel: String?,
    val egress: String,
    val bytesOut: Long,
    val tokensIn: Long?,
    val tokensOut: Long?,
    val costEst: Double?,
    val costBasis: String,
    val latencyMs: Long,
    val status: Int,
    // ---- S3 A9: the 24 additive columns (all nullable; a v1/S2 row has them all null). Added by MIGRATION_1_2.
    val requestId: String? = null,
    val attemptId: String? = null,
    val phase: String? = null,
    val attemptIndex: Int? = null,
    val reach: String? = null,
    val terminal: Boolean? = null,
    val servedClass: String? = null,
    val peerNode: String? = null,
    val peerAlias: String? = null,
    val peerPath: String? = null,
    val meshKind: String? = null,
    val bytesIn: Long? = null,
    val meshCode: String? = null,
    val destAddr: String? = null,
    val addrSource: String? = null,
    val routeReason: String? = null,
    val routeDetail: String? = null,
    /** JSON array text of the dropped request-body field names. */
    val droppedFields: String? = null,
    val overheadBytes: Long? = null,
    val overheadBasis: String? = null,
    val sessionId: String? = null,
    val failover: String? = null,
    val adviceCode: String? = null,
    val adviceDetail: String? = null,
)

/**
 * Opt-in verbose mode rows (§9): request/response bodies, 24h TTL purge,
 * persistent notification while active. NEVER on by default.
 */
@Entity(tableName = "verbose_log")
data class VerboseLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ts: Long,
    val callerPkg: String,
    val requestBody: String,
    val responseBody: String,
)

@Dao
interface LedgerDao {
    @Insert
    fun insert(row: RouteLogEntity)

    @Query("SELECT * FROM route_log ORDER BY ts DESC LIMIT :limit")
    fun recent(limit: Int): Flow<List<RouteLogEntity>>

    @Query("SELECT * FROM route_log ORDER BY ts")
    fun allForExport(): List<RouteLogEntity>

    @Query("SELECT COUNT(*) FROM route_log")
    fun count(): Flow<Long>

    @Query("SELECT COALESCE(SUM(costEst), 0.0) FROM route_log WHERE costEst IS NOT NULL")
    fun totalCost(): Flow<Double>

    @Insert
    fun insertVerbose(row: VerboseLogEntity)

    @Query("SELECT * FROM verbose_log ORDER BY ts DESC LIMIT :limit")
    fun recentVerbose(limit: Int): Flow<List<VerboseLogEntity>>

    /** 24h TTL purge (§9). Returns rows deleted. */
    @Query("DELETE FROM verbose_log WHERE ts < :cutoffTs")
    fun purgeVerboseOlderThan(cutoffTs: Long): Int

    @Query("DELETE FROM verbose_log")
    fun clearVerbose(): Int
}

/** The home-screen widgets' reads (docs/widgets.md). Apart from [LedgerDao], so that nothing which writes the ledger has to know them. */
@Dao
interface WidgetLedgerDao {
    /** Every row since [fromTs] (local midnight), newest first. Read-only. */
    @Query("SELECT * FROM route_log WHERE ts >= :fromTs ORDER BY ts DESC")
    fun since(fromTs: Long): List<RouteLogEntity>

    /**
     * The newest request rows. `cloud`, `local` and `peer`
     * are the `Egress.wire` values of a routed request; catalogue and download
     * rows are not routes, nor are the intent, attempt and session rows a request
     * through a paired device adds beside its one terminal row. Read-only.
     */
    @Query(
        "SELECT * FROM route_log WHERE egress IN ('cloud', 'local', 'peer') AND meshKind IS NULL " +
            "AND (phase IS NULL OR phase != 'INTENT') AND (terminal IS NULL OR terminal = 1) ORDER BY ts DESC LIMIT :limit",
    )
    fun recentRoutes(limit: Int): List<RouteLogEntity>
}

@Database(
    entities = [RouteLogEntity::class, VerboseLogEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class LedgerDatabase : RoomDatabase() {
    abstract fun dao(): LedgerDao
    abstract fun widgetDao(): WidgetLedgerDao

    companion object {
        // Cached like PairingDatabase/StorageDatabase: VerbosePurgeWorker runs
        // in this same process, so a per-call builder would open a second
        // connection (and invalidation tracker) over the same file each hour.
        @Volatile
        private var instance: LedgerDatabase? = null

        fun open(context: Context): LedgerDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    LedgerDatabase::class.java,
                    "asom-ledger.db",
                ).addMigrations(LedgerMigrations.MIGRATION_1_2).build().also { instance = it }
            }
    }
}
