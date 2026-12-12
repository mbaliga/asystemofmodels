package xyz.mdhv.asom.ledger

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The §9 export payload. Metadata rows only — `route_log` has no body and no
 * key column, and the vault is a separate database (§1.4), so nothing here can
 * carry key material. Rendering is pure so the dashboard can show the exact
 * bytes to the user before anything is shared (§1.1).
 *
 * S3 (CD-17): the 24 additive keys are included ONLY when non-null, so a v1/S2 row
 * exports exactly as before and a mesh row carries its mesh fields.
 */
object LedgerExport {

    private val json = Json { prettyPrint = true }

    fun toJson(rows: List<RouteLogEntity>): String =
        json.encodeToString(JsonArray.serializer(), JsonArray(rows.map { it.toJsonObject() }))

    private fun RouteLogEntity.toJsonObject(): JsonObject {
        val m = LinkedHashMap<String, JsonElement>()
        m["ts"] = JsonPrimitive(ts)
        m["callerPkg"] = JsonPrimitive(callerPkg)
        m["requestedModel"] = JsonPrimitive(requestedModel)
        m["servedProvider"] = servedProvider.orJsonNull()
        m["servedModel"] = servedModel.orJsonNull()
        m["egress"] = JsonPrimitive(egress)
        m["bytesOut"] = JsonPrimitive(bytesOut)
        m["tokensIn"] = tokensIn.orJsonNull()
        m["tokensOut"] = tokensOut.orJsonNull()
        m["costEst"] = costEst.orJsonNull()
        m["costBasis"] = JsonPrimitive(costBasis)
        m["latencyMs"] = JsonPrimitive(latencyMs)
        m["status"] = JsonPrimitive(status)
        fun opt(k: String, v: JsonElement?) { if (v != null) m[k] = v }
        opt("requestId", requestId?.let(::JsonPrimitive))
        opt("attemptId", attemptId?.let(::JsonPrimitive))
        opt("phase", phase?.let(::JsonPrimitive))
        opt("attemptIndex", attemptIndex?.let(::JsonPrimitive))
        opt("reach", reach?.let(::JsonPrimitive))
        opt("terminal", terminal?.let(::JsonPrimitive))
        opt("servedClass", servedClass?.let(::JsonPrimitive))
        opt("peerNode", peerNode?.let(::JsonPrimitive))
        opt("peerAlias", peerAlias?.let(::JsonPrimitive))
        opt("peerPath", peerPath?.let(::JsonPrimitive))
        opt("meshKind", meshKind?.let(::JsonPrimitive))
        opt("bytesIn", bytesIn?.let(::JsonPrimitive))
        opt("meshCode", meshCode?.let(::JsonPrimitive))
        opt("destAddr", destAddr?.let(::JsonPrimitive))
        opt("addrSource", addrSource?.let(::JsonPrimitive))
        opt("routeReason", routeReason?.let(::JsonPrimitive))
        opt("routeDetail", routeDetail?.let(::JsonPrimitive))
        opt("droppedFields", droppedFields?.let { runCatching { Json.parseToJsonElement(it) }.getOrNull() })
        opt("overheadBytes", overheadBytes?.let(::JsonPrimitive))
        opt("overheadBasis", overheadBasis?.let(::JsonPrimitive))
        opt("sessionId", sessionId?.let(::JsonPrimitive))
        opt("failover", failover?.let(::JsonPrimitive))
        opt("adviceCode", adviceCode?.let(::JsonPrimitive))
        opt("adviceDetail", adviceDetail?.let(::JsonPrimitive))
        return JsonObject(m)
    }

    private fun String?.orJsonNull(): JsonElement = if (this == null) JsonNull else JsonPrimitive(this)

    private fun Number?.orJsonNull(): JsonElement = if (this == null) JsonNull else JsonPrimitive(this)
}
