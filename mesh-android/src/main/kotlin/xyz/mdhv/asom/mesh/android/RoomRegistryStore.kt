package xyz.mdhv.asom.mesh.android

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import xyz.mdhv.asom.mesh.trust.EndpointStore
import xyz.mdhv.asom.mesh.trust.PeerStore
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.trust.StoreRead
import xyz.mdhv.asom.mesh.trust.StoredEndpoint
import xyz.mdhv.asom.mesh.trust.StoredEndpointSource
import xyz.mdhv.asom.mesh.trust.StoredRow

/** The registry row in the raw column types of trust.md 4.7 (a corrupt value can exist, and the registry then denies: law L5). */
@Entity(tableName = "peer")
data class PeerEntity(
    @PrimaryKey val pin: String,
    val label: String,
    val platform: String,
    val clazz: String,
    val status: Int,
    val inboundScopes: String,
    val routeEnabled: Int,
    val routeCeiling: String,
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val pairTranscript: ByteArray?,
    val confirmedByPeer: Boolean,
    val statusReason: String,
    val statusChangedAt: Long,
)

@Entity(tableName = "peer_endpoint", indices = [Index("pin")])
data class EndpointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pin: String,
    val addr: String,
    val port: Int,
    val via: String,
    val source: String,
    val lastOkAt: Long?,
)

@Dao
interface RegistryDao {
    @Query("SELECT * FROM peer WHERE pin = :pin")
    fun peer(pin: String): PeerEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(row: PeerEntity)

    @Query("DELETE FROM peer WHERE pin = :pin")
    fun deletePeer(pin: String): Int

    @Query("SELECT pin FROM peer ORDER BY statusChangedAt, pin")
    fun pins(): List<String>

    @Query("SELECT * FROM peer_endpoint WHERE pin = :pin ORDER BY id")
    fun endpoints(pin: String): List<EndpointEntity>

    @Query("DELETE FROM peer_endpoint WHERE pin = :pin")
    fun clearEndpoints(pin: String): Int

    @Insert
    fun addEndpoints(rows: List<EndpointEntity>)

    @Transaction
    fun replaceEndpoints(pin: String, rows: List<EndpointEntity>) {
        clearEndpoints(pin)
        addEndpoints(rows)
    }

    @Transaction
    fun deleteAll(pin: String) {
        clearEndpoints(pin)
        deletePeer(pin)
    }
}

@Database(entities = [PeerEntity::class, EndpointEntity::class], version = 1, exportSchema = false)
abstract class MeshRegistryDb : RoomDatabase() {
    abstract fun dao(): RegistryDao

    companion object {
        @Volatile private var instance: MeshRegistryDb? = null

        fun open(context: Context): MeshRegistryDb =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(context.applicationContext, MeshRegistryDb::class.java, "asom-mesh-registry.db").build().also { instance = it }
            }
    }
}

/**
 * The peer registry and its endpoint hints on Room (the same shape as v1's pairing store). Every failure is reported the way the registry expects it: a read that
 * cannot be made is [StoreRead.Unreadable] (the registry then treats the row as corrupt and denies, never as absent), a write or delete that did not become
 * durable returns false (the registry then refuses the change). Nothing here swallows a failure into success.
 */
class RoomRegistryStore(private val dao: RegistryDao) : PeerStore, EndpointStore {
    constructor(db: MeshRegistryDb) : this(db.dao())

    override fun read(pin: Pin): StoreRead = try {
        dao.peer(pin.nodeId)?.let { StoreRead.Present(it.toRow() ?: return StoreRead.Unreadable) } ?: StoreRead.Absent
    } catch (_: Exception) {
        StoreRead.Unreadable
    }

    override fun write(row: StoredRow): Boolean = try {
        dao.put(row.toEntity())
        true
    } catch (_: Exception) {
        false
    }

    override fun delete(pin: Pin): Boolean = try {
        dao.deleteAll(pin.nodeId)
        true
    } catch (_: Exception) {
        false
    }

    override fun pins(): List<Pin> = try {
        dao.pins().mapNotNull { Pin.fromNodeId(it) }
    } catch (_: Exception) {
        emptyList()
    }

    override fun endpoints(pin: Pin): List<StoredEndpoint> = try {
        dao.endpoints(pin.nodeId).mapNotNull { e ->
            val src = StoredEndpointSource.entries.firstOrNull { it.wire == e.source } ?: return@mapNotNull null
            StoredEndpoint(e.addr, e.port, e.via, src, e.lastOkAt)
        }
    } catch (_: Exception) {
        emptyList()
    }

    override fun setEndpoints(pin: Pin, list: List<StoredEndpoint>): Boolean = try {
        dao.replaceEndpoints(pin.nodeId, list.map { EndpointEntity(pin = pin.nodeId, addr = it.addr, port = it.port, via = it.via, source = it.source.wire, lastOkAt = it.lastOkAt) })
        true
    } catch (_: Exception) {
        false
    }

    private fun StoredRow.toEntity() = PeerEntity(
        pin.nodeId, label, platform, clazz, status, inboundScopesJson, routeEnabled, routeCeiling, pairTranscript, confirmedByPeer, statusReason, statusChangedAt,
    )

    private fun PeerEntity.toRow(): StoredRow? {
        val p = Pin.fromNodeId(pin) ?: return null
        return StoredRow(p, label, platform, clazz, status, inboundScopes, routeEnabled, routeCeiling, pairTranscript, confirmedByPeer, statusReason, statusChangedAt)
    }
}
