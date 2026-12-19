package xyz.mdhv.asom.manifest.bench

import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JValue
import xyz.mdhv.asom.manifest.json.ParseResult
import xyz.mdhv.asom.manifest.json.StrictJson

/** Path edits over immutable [JValue] trees (member name = String, array index = Int). */
object BJ {
    fun set(v: JValue, path: List<Any>, value: JValue): JValue {
        if (path.isEmpty()) return value
        val head = path[0]
        val rest = path.drop(1)
        return if (head is String) {
            val o = v as JObject
            val existing = o.members.any { it.first == head }
            JObject(if (existing) o.members.map { (k, x) -> if (k == head) k to set(x, rest, value) else k to x } else o.members + (head to set(JObject(emptyList()), rest, value)))
        } else {
            JArray((v as JArray).items.mapIndexed { i, x -> if (i == head) set(x, rest, value) else x })
        }
    }

    fun remove(v: JValue, path: List<Any>): JValue {
        val head = path[0]
        if (path.size == 1) return JObject((v as JObject).members.filter { it.first != head })
        val rest = path.drop(1)
        return if (head is String) JObject((v as JObject).members.map { (k, x) -> if (k == head) k to remove(x, rest) else k to x })
        else JArray((v as JArray).items.mapIndexed { i, x -> if (i == head) remove(x, rest) else x })
    }

    fun parse(text: String): JValue = when (val r = StrictJson.parse(text.toByteArray(Charsets.UTF_8))) {
        is ParseResult.Ok -> r.value
        is ParseResult.Reject -> error("parse: $r")
    }
}
