package xyz.mdhv.asom.loadgen

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/** Small readers over [JsonObject] that treat JSON null and a missing key alike. */
fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.longOrNull
fun JsonObject.bool(k: String): Boolean? = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull

fun jstr(s: String?): JsonElement = if (s == null) JsonNull else JsonPrimitive(s)
fun jnum(n: Long): JsonElement = JsonPrimitive(n)
fun jobj(vararg kv: Pair<String, JsonElement>): JsonObject = JsonObject(linkedMapOf(*kv))
fun jobjOf(m: Map<String, JsonElement>): JsonObject = JsonObject(LinkedHashMap(m))
fun jarr(items: Iterable<JsonElement>): JsonArray = JsonArray(items.toList())

/**
 * One ledger row as the node exported it (one JSON object per line, in append order). Enum values are the contract's enum names (`INFER_SENT`, `INTENT`, `PEER`).
 * Rows never hold content or keys (design 8.4 P5); this class only reads the fields the laws and the report need.
 */
class Row(val index: Int, val o: JsonObject) {
    val kind: String? get() = o.str("meshKind")
    val phase: String? get() = o.str("phase")
    val code: String? get() = o.str("meshCode")
    val sessionId: String? get() = o.str("sessionId")
    val attemptId: String? get() = o.str("attemptId")
    val requestId: String? get() = o.str("requestId")
    val peerNode: String? get() = o.str("peerNode")
    val egress: String? get() = o.str("egress")
    val ts: Long get() = o.long("ts") ?: 0
    val status: Long get() = o.long("status") ?: 0
    val bytesOut: Long get() = o.long("bytesOut") ?: 0
    val bytesIn: Long get() = o.long("bytesIn") ?: 0
    val terminal: Boolean get() = o.bool("terminal") == true
    val servedClass: String? get() = o.str("servedClass")
    val servedProvider: String? get() = o.str("servedProvider")
    val servedModel: String? get() = o.str("servedModel")
    val attemptIndex: Long? get() = o.long("attemptIndex")
    val destAddr: String? get() = o.str("destAddr")
    val adviceCode: String? get() = o.str("adviceCode")
    val routeDetail: String? get() = o.str("routeDetail")
}

/** One node's export: its name, its mesh tag when known, its ledger rows and its trace lines. */
class NodeData(val name: String, val tag: String?, val rows: List<Row>, val traceLines: List<String> = emptyList()) {
    companion object {
        fun parseRows(lines: List<String>): List<Row> {
            val out = ArrayList<Row>()
            for (l in lines) {
                if (l.isBlank()) continue
                val e = Json.parseToJsonElement(l)
                out += Row(out.size, e as? JsonObject ?: throw IllegalArgumentException("a ledger line is not an object"))
            }
            return out
        }

        /**
         * `<dir>/ledger.jsonl` (required), `<dir>/trace.jsonl` (optional) and `<dir>/identity.json` (`{"name":..,"tag":..}`, optional). The directory name is the node's
         * name unless identity.json says otherwise. Reads files as written by `asom-loadgen run`, `asom ledger export` and `asom mesh trace export`.
         */
        fun load(dir: Path): NodeData {
            val ledger = dir.resolve("ledger.jsonl")
            require(Files.isRegularFile(ledger)) { "no ledger.jsonl in $dir" }
            val ident = dir.resolve("identity.json").takeIf { Files.isRegularFile(it) }?.let { Json.parseToJsonElement(Files.readString(it)) as? JsonObject }
            val trace = dir.resolve("trace.jsonl").takeIf { Files.isRegularFile(it) }?.let { Files.readAllLines(it, Charsets.UTF_8).filter { l -> l.isNotBlank() } } ?: emptyList()
            return NodeData(ident?.str("name") ?: dir.fileName.toString(), ident?.str("tag"), parseRows(Files.readAllLines(ledger, Charsets.UTF_8)), trace)
        }
    }
}
