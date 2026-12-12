package xyz.mdhv.asom.ledger

import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room migrations of the ledger. v2 adds the 24 nullable S3 (A9) columns to `route_log`; every v1/S2 row keeps its values and
 * reads back with all 24 null, so an export of an old row is byte-identical to the v1 export (CD-17: new keys only when non-null).
 */
object LedgerMigrations {
    /** Column name to SQL type, in the order of the contract's S3 additions. Single source for the migration and its test. */
    val S3_COLUMNS: List<Pair<String, String>> = listOf(
        "requestId" to "TEXT", "attemptId" to "TEXT", "phase" to "TEXT", "attemptIndex" to "INTEGER", "reach" to "TEXT",
        "terminal" to "INTEGER", "servedClass" to "TEXT", "peerNode" to "TEXT", "peerAlias" to "TEXT", "peerPath" to "TEXT",
        "meshKind" to "TEXT", "bytesIn" to "INTEGER", "meshCode" to "TEXT", "destAddr" to "TEXT", "addrSource" to "TEXT",
        "routeReason" to "TEXT", "routeDetail" to "TEXT", "droppedFields" to "TEXT", "overheadBytes" to "INTEGER",
        "overheadBasis" to "TEXT", "sessionId" to "TEXT", "failover" to "TEXT", "adviceCode" to "TEXT", "adviceDetail" to "TEXT",
    )

    val MIGRATION_1_2: Migration = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            for ((name, type) in S3_COLUMNS) db.execSQL("ALTER TABLE route_log ADD COLUMN $name $type")
        }
    }
}
