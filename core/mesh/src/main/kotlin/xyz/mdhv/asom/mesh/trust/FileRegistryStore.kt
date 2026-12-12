package xyz.mdhv.asom.mesh.trust

import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JNull
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.manifest.json.JValue
import xyz.mdhv.asom.manifest.json.Jcs
import xyz.mdhv.asom.manifest.json.ParseResult
import xyz.mdhv.asom.manifest.json.StrictJson

/** Where a stored endpoint came from. `lastKnown` is an address that once worked; every source is judged by `DestinationEligibility` before a dial. */
enum class StoredEndpointSource(val wire: String) { QR("qr"), HELLO("hello"), USER("user"), LAST_KNOWN("lastKnown") }

/** Where a peer's known endpoints are kept (hints, never trust). [FileRegistryStore] implements it; a host without a file keeps them in [MemoryEndpointStore]. */
interface EndpointStore {
    fun endpoints(pin: Pin): List<StoredEndpoint>
    fun setEndpoints(pin: Pin, list: List<StoredEndpoint>): Boolean
}

class MemoryEndpointStore : EndpointStore {
    private val m = HashMap<String, List<StoredEndpoint>>()
    @Synchronized override fun endpoints(pin: Pin): List<StoredEndpoint> = m[pin.nodeId].orEmpty()
    @Synchronized override fun setEndpoints(pin: Pin, list: List<StoredEndpoint>): Boolean { m[pin.nodeId] = list; return true }
}

/** One endpoint of a peer: `{addr, port, via, source, lastOkAt}` (S3_PLAN section 0, "Endpoint form"). */
data class StoredEndpoint(val addr: String, val port: Int, val via: String, val source: StoredEndpointSource, val lastOkAt: Long?)

/**
 * A durable [PeerStore] in one JSON file: written atomically (temp file, then move) with mode 0600, never through a symlink, never over a
 * non-regular file. A file that cannot be read back makes every `read` answer [StoreRead.Unreadable], which the registry turns into
 * `revokeCorrupt` (D46): a corrupt row is never treated as absent. Endpoints are kept beside the rows (they are hints, not trust).
 */
class FileRegistryStore(private val file: Path) : PeerStore, EndpointStore {
    private val lock = Any()

    private class Doc(val rows: LinkedHashMap<String, StoredRow>, val endpoints: LinkedHashMap<String, List<StoredEndpoint>>)

    private fun load(): Doc? {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return Doc(LinkedHashMap(), LinkedHashMap())
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null
        return try {
            val root = (StrictJson.parse(Files.readAllBytes(file)) as? ParseResult.Ok)?.value as? JObject ?: return null
            val rows = LinkedHashMap<String, StoredRow>()
            for (r in (root["rows"] as? JArray ?: return null).items) rows.putIfAbsent(rowKey(r as? JObject ?: return null), decodeRow(r) ?: return null)
            val eps = LinkedHashMap<String, List<StoredEndpoint>>()
            (root["endpoints"] as? JObject)?.members?.forEach { (k, v) -> eps[k] = (v as? JArray ?: return null).items.map { decodeEndpoint(it as? JObject ?: return null) ?: return null } }
            Doc(rows, eps)
        } catch (_: Exception) {
            null
        }
    }

    private fun rowKey(o: JObject) = (o["pin"] as? JString)?.value ?: ""

    override fun read(pin: Pin): StoreRead = synchronized(lock) {
        val d = load() ?: return StoreRead.Unreadable
        d.rows[pin.nodeId]?.let { StoreRead.Present(it) } ?: StoreRead.Absent
    }

    override fun write(row: StoredRow): Boolean = synchronized(lock) {
        val d = load() ?: return false
        d.rows[row.pin.nodeId] = row
        save(d)
    }

    override fun delete(pin: Pin): Boolean = synchronized(lock) {
        val d = load() ?: return false
        d.rows.remove(pin.nodeId)
        d.endpoints.remove(pin.nodeId)
        save(d)
    }

    /** The stored endpoints of [pin] (empty when none or when the file is unreadable). */
    override fun endpoints(pin: Pin): List<StoredEndpoint> = synchronized(lock) { load()?.endpoints?.get(pin.nodeId).orEmpty() }

    override fun pins(): List<Pin> = synchronized(lock) { load()?.rows?.keys?.mapNotNull { Pin.fromNodeId(it) }.orEmpty() }

    override fun setEndpoints(pin: Pin, list: List<StoredEndpoint>): Boolean = synchronized(lock) {
        val d = load() ?: return false
        d.endpoints[pin.nodeId] = list
        save(d)
    }

    private fun save(d: Doc): Boolean {
        return try {
            if (Files.isSymbolicLink(file)) return false
            val rows = JArray(d.rows.values.map { encodeRow(it) })
            val eps = JObject(d.endpoints.map { (k, v) -> k to JArray(v.map { encodeEndpoint(it) }) })
            val bytes = Jcs.serialize(JObject(listOf("endpoints" to eps, "rows" to rows, "v" to JInt(1))))
            val parent = file.toAbsolutePath().parent
            Files.createDirectories(parent)
            val tmp = Files.createTempFile(parent, ".peers", ".tmp")
            try {
                try {
                    Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"))
                } catch (_: UnsupportedOperationException) {
                    // no POSIX permissions here: the owner-only ACL is the host's job and is reported as UNVERIFIED by the identity store
                }
                Files.write(tmp, bytes)
                try {
                    Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tmp)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    private fun encodeRow(r: StoredRow): JValue = JObject(
        listOf(
            "pin" to JString(r.pin.nodeId), "label" to JString(r.label), "platform" to JString(r.platform), "clazz" to JString(r.clazz),
            "status" to JInt(r.status.toLong()), "inboundScopes" to JString(r.inboundScopesJson), "routeEnabled" to JInt(r.routeEnabled.toLong()),
            "routeCeiling" to JString(r.routeCeiling),
            "pairTranscript" to (r.pairTranscript?.let { JString(Base64.getEncoder().encodeToString(it)) } ?: JNull),
            "confirmedByPeer" to JBool(r.confirmedByPeer), "statusReason" to JString(r.statusReason), "statusChangedAt" to JInt(r.statusChangedAt),
        ),
    )

    private fun decodeRow(o: JObject): StoredRow? {
        fun s(k: String) = (o[k] as? JString)?.value
        fun i(k: String) = (o[k] as? JInt)?.value
        val pin = Pin.fromNodeId(s("pin") ?: return null) ?: return null
        val transcript = when (val t = o["pairTranscript"]) {
            is JString -> Base64.getDecoder().decode(t.value)
            JNull, null -> null
            else -> return null
        }
        return StoredRow(
            pin, s("label") ?: return null, s("platform") ?: return null, s("clazz") ?: return null, (i("status") ?: return null).toInt(),
            s("inboundScopes") ?: return null, (i("routeEnabled") ?: return null).toInt(), s("routeCeiling") ?: return null, transcript,
            (o["confirmedByPeer"] as? JBool)?.value ?: return null, s("statusReason") ?: return null, i("statusChangedAt") ?: return null,
        )
    }

    private fun encodeEndpoint(e: StoredEndpoint): JValue = JObject(
        listOf(
            "addr" to JString(e.addr), "port" to JInt(e.port.toLong()), "via" to JString(e.via), "source" to JString(e.source.wire),
            "lastOkAt" to (e.lastOkAt?.let { JInt(it) } ?: JNull),
        ),
    )

    private fun decodeEndpoint(o: JObject): StoredEndpoint? {
        val src = StoredEndpointSource.entries.firstOrNull { it.wire == (o["source"] as? JString)?.value } ?: return null
        return StoredEndpoint(
            (o["addr"] as? JString)?.value ?: return null, ((o["port"] as? JInt)?.value ?: return null).toInt(), (o["via"] as? JString)?.value ?: return null,
            src, (o["lastOkAt"] as? JInt)?.value,
        )
    }
}
