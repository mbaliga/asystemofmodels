package xyz.mdhv.asom.contract

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Replaces the desktop law's blanket PEER ban: the member set is pinned, so nothing else can grow. */
class EgressMemberSetTest {
    @Test
    fun `egress member set is exactly LOCAL CLOUD CATALOGUE DOWNLOAD PEER`() {
        assertEquals(
            setOf("LOCAL", "CLOUD", "CATALOGUE", "DOWNLOAD", "PEER"),
            Egress.entries.map { it.name }.toSet(),
        )
        assertEquals(5, Egress.entries.size)
        assertEquals("peer", Egress.PEER.wire)
    }
}

/** S3 contract additions: goldens (v1/S2 rows unchanged), echo headers, and the lab W00/W01/W01b vectors in place. */
class S3ContractTest {

    // The two Json configurations a RouteRecord is written with: the default, and the desktop ledger sink's
    // (desktop/node-core JsonlLedgerSink.kt:222: Json { encodeDefaults = true; explicitNulls = true }), copied here.
    // The UT sink writes LabRouteRecord, not RouteRecord, so no golden here claims to cover it.
    private val defaultJson = Json
    private val desktopSinkJson = Json { encodeDefaults = true; explicitNulls = true }

    private fun v1Cloud() = RouteRecord(
        ts = 1_720_000_000_000, callerPkg = "xyz.mdhv.asom.sample", requestedModel = "cheapest",
        servedProvider = "openrouter", servedModel = "llama-3.3-70b", egress = Egress.CLOUD,
        bytesOut = 123, tokensIn = 10, tokensOut = 20, costEst = 0.5, costBasis = CostBasis.USAGE,
        latencyMs = 42, status = 200,
    )

    private fun v1Error() = RouteRecord(
        ts = 1, callerPkg = "p", requestedModel = "local-only", egress = Egress.LOCAL, latencyMs = 3, status = 501,
    )

    @Test
    fun `v1 cloud record is byte-identical under the default Json`() {
        assertEquals(
            """{"ts":1720000000000,"callerPkg":"xyz.mdhv.asom.sample","requestedModel":"cheapest","servedProvider":"openrouter","servedModel":"llama-3.3-70b","egress":"CLOUD","bytesOut":123,"tokensIn":10,"tokensOut":20,"costEst":0.5,"costBasis":"USAGE","latencyMs":42,"status":200}""",
            defaultJson.encodeToString(RouteRecord.serializer(), v1Cloud()),
        )
    }

    @Test
    fun `v1 cloud record is byte-identical under the desktop sink Json (encodeDefaults + explicitNulls)`() {
        assertEquals(
            """{"ts":1720000000000,"callerPkg":"xyz.mdhv.asom.sample","requestedModel":"cheapest","servedProvider":"openrouter","servedModel":"llama-3.3-70b","egress":"CLOUD","bytesOut":123,"tokensIn":10,"tokensOut":20,"costEst":0.5,"costBasis":"USAGE","latencyMs":42,"status":200}""",
            desktopSinkJson.encodeToString(RouteRecord.serializer(), v1Cloud()),
        )
    }

    @Test
    fun `v1 error record keeps its explicit nulls under the desktop sink Json and gains no S3 key`() {
        val d = desktopSinkJson.encodeToString(RouteRecord.serializer(), v1Error())
        assertEquals(
            """{"ts":1,"callerPkg":"p","requestedModel":"local-only","servedProvider":null,"servedModel":null,"egress":"LOCAL","bytesOut":0,"tokensIn":null,"tokensOut":null,"costEst":null,"costBasis":"NONE","latencyMs":3,"status":501}""",
            d,
        )
        assertEquals(
            """{"ts":1,"callerPkg":"p","requestedModel":"local-only","egress":"LOCAL","latencyMs":3,"status":501}""",
            defaultJson.encodeToString(RouteRecord.serializer(), v1Error()),
        )
    }

    @Test
    fun `an S3 record round-trips and non-null S3 fields are encoded`() {
        val r = v1Cloud().copy(
            egress = Egress.PEER, reach = Egress.PEER, servedClass = Egress.LOCAL, phase = Phase.OUTCOME,
            meshKind = MeshKind.INFER_SENT, peerPath = PeerPath.LAN, overheadBasis = OverheadBasis.MEASURED,
            failover = Failover.PEER_LOST, droppedFields = listOf("tools"), attemptIndex = 1, terminal = true,
        )
        for (j in listOf(defaultJson, desktopSinkJson)) {
            val s = j.encodeToString(RouteRecord.serializer(), r)
            assertEquals(r.copy(), j.decodeFromString(RouteRecord.serializer(), s))
            assertTrue(s.contains("\"failover\":\"PEER_LOST\""))
            assertTrue(s.contains("\"droppedFields\":[\"tools\"]"))
        }
    }

    @Test
    fun `there are exactly 24 S3 fields and all default to null`() {
        val v1 = v1Cloud()
        val s3 = listOf(
            v1.requestId, v1.attemptId, v1.phase, v1.attemptIndex, v1.reach, v1.terminal, v1.servedClass,
            v1.peerNode, v1.peerAlias, v1.peerPath, v1.meshKind, v1.bytesIn, v1.meshCode, v1.destAddr, v1.addrSource,
            v1.routeReason, v1.routeDetail, v1.droppedFields, v1.overheadBytes, v1.overheadBasis,
            v1.sessionId, v1.failover, v1.adviceCode, v1.adviceDetail,
        )
        assertEquals(24, s3.size)
        assertTrue(s3.all { it == null })
        // ts..status are 13 fields, 13 + 24 = 37 in the primary constructor
        assertEquals(37, RouteRecord.serializer().descriptor.elementsCount)
    }

    @Test
    fun `echo headers - reach, peer served-by, failover`() {
        val base = v1Cloud().copy(servedProvider = null, servedModel = "llama-3.3-70b", egress = Egress.PEER)
        val h = base.copy(reach = Egress.PEER, servedClass = Egress.PEER, peerAlias = "ABCD2345").toEchoHeaders()
        assertEquals("peer:ABCD2345/llama-3.3-70b", h[AsomHeaders.SERVED_BY])
        assertEquals("peer", h[AsomHeaders.EGRESS])
        assertFalse(h.containsKey(AsomHeaders.FAILOVER))
        // W01b-reach: the peer received the body, then SELF served: header peer, row egress peer, servedClass local
        val reach = v1Cloud().copy(
            servedProvider = null, egress = Egress.PEER, reach = Egress.PEER, servedClass = Egress.LOCAL,
            failover = Failover.PEER_LOST,
        ).toEchoHeaders()
        assertEquals("peer", reach[AsomHeaders.EGRESS])
        assertEquals("local:llama-3.3-70b", reach[AsomHeaders.SERVED_BY])
        assertEquals("peer-lost", reach[AsomHeaders.FAILOVER])
        // reach never lowers: absent reach falls back to egress
        assertEquals("cloud", v1Cloud().toEchoHeaders()[AsomHeaders.EGRESS])
        assertEquals("X-Asom-Failover", AsomHeaders.FAILOVER)
    }

    @Test
    fun `S3 enums and codes`() {
        assertEquals(listOf("peer-unavailable", "peer-lost"), Failover.entries.map { it.wire })
        assertEquals(setOf("INTENT", "OUTCOME"), Phase.entries.map { it.name }.toSet())
        assertEquals(
            setOf(
                "INFER_SENT", "INFER_SERVED", "DIAL", "SESSION", "CONTROL", "INBOUND_REFUSED", "MANIFEST_SENT",
                "MANIFEST_RECEIVED", "PAIRING", "REVOCATION",
            ),
            MeshKind.entries.map { it.name }.toSet(),
        )
        assertFalse(MeshKind.entries.any { it.name.contains("LOCATE") })
        assertEquals(setOf("MEASURED", "ESTIMATED"), OverheadBasis.entries.map { it.name }.toSet())
        assertEquals(setOf("LAN", "OVERLAY"), PeerPath.entries.map { it.name }.toSet())
        assertEquals(503, AsomErrorCode.LEDGER_UNAVAILABLE.httpStatus)
        assertEquals("server_error", AsomErrorCode.LEDGER_UNAVAILABLE.openAiType)
        assertEquals("MESH_STREAM_INTERRUPTED", SseErrorCodes.MESH_STREAM_INTERRUPTED)
        assertTrue(AsomErrorCode.entries.none { it.name == "MESH_STREAM_INTERRUPTED" })
    }

    // ---- lab vectors read in place -----------------------------------------------------------------------

    private fun vectors(file: String): List<JsonObject> {
        val dir = File(System.getProperty("asom.conformanceDir") ?: error("asom.conformanceDir not set"))
        val doc = Json.parseToJsonElement(File(dir, file).readText()).jsonObject
        return doc["vectors"]!!.jsonArray.map { it.jsonObject }
    }

    private fun str(o: JsonObject, k: String) = o[k]!!.jsonPrimitive.content

    // The lab W00 vectors carry the S3 additions since the integration of s3-mesh-core (AD-8): the lab runner asserts the
    // exact sets, so the vectors are the current contract and this test checks the code against them as they stand,
    // and separately that S3 added exactly these three constants (A1, A6, A7).

    @Test
    fun `W00 normative vectors hold modulo exactly the S3 additions`() {
        var checked = 0
        for (v in vectors("wire/W00-constants.json").filter { str(it, "status") == "normative" }) {
            val input = v["input"]!!.jsonObject
            val expect = v["expect"]!!.jsonObject["ok"]!!
            when (str(input, "kind")) {
                "headers" -> {
                    val consts = AsomHeaders::class.java.declaredFields
                        .filter { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == String::class.java }
                        .associate { it.name to (it.also { f -> f.isAccessible = true }.get(null) as String) }
                    val fields = input["fields"]!!.jsonArray.map { it.jsonPrimitive.content }
                    assertEquals(expect.jsonArray.map { it.jsonPrimitive.content }, fields.map { consts[it] })
                    if (input["exhaustiveWith"]!!.jsonPrimitive.boolean) {
                        val union = fields + input["otherGroupFields"]!!.jsonArray.map { it.jsonPrimitive.content }
                        assertEquals(union.toSet(), consts.keys, v["id"].toString())
                        assertTrue("FAILOVER" in union, "S3 A6 header in ${v["id"]}")
                    }
                }
                "errorCodes" -> {
                    val names = AsomErrorCode.entries.map { it.name }
                    val expected = expect.jsonArray.map { str(it.jsonObject, "name") }
                    assertEquals(expected, names)
                    assertEquals("LEDGER_UNAVAILABLE", names.last(), "S3 A7 is the last code")
                    expect.jsonArray.forEachIndexed { i, e ->
                        assertEquals(e.jsonObject["http"]!!.jsonPrimitive.content.toInt(), AsomErrorCode.entries[i].httpStatus)
                        assertEquals(str(e.jsonObject, "type"), AsomErrorCode.entries[i].openAiType)
                    }
                }
                "egress" -> assertEquals(
                    expect.jsonArray.map { it.jsonPrimitive.content }, Egress.entries.map { it.wire },
                ).also { assertEquals("peer", Egress.entries.last().wire, "S3 A1 is the last egress value") }
                "costBasis" -> assertEquals(expect.jsonArray.map { it.jsonPrimitive.content }, CostBasis.entries.map { it.wire })
                "virtualModels" -> assertEquals(expect.jsonArray.map { it.jsonPrimitive.content }.toSet(), Policy.VIRTUAL_MODELS)
                "bind" -> {
                    assertEquals(str(expect.jsonObject, "host"), Asom.BIND_HOST)
                    assertEquals(str(expect.jsonObject, "port").toInt(), Asom.DEFAULT_PORT)
                }
                else -> error("unknown W00 kind")
            }
            checked++
        }
        assertEquals(7, checked)
    }

    @Test
    fun `W00 proposed 100 102 103 104 pass against the contract (101 is a server case, not run here)`() {
        val ok = vectors("wire/W00-constants.json").filter { str(it, "status") == "proposed" }
            .associate { str(it, "id") to str(it["expect"]!!.jsonObject, "ok") }
        assertEquals(setOf("W00-100", "W00-101", "W00-102", "W00-103", "W00-104"), ok.keys)
        // W00-100
        val h = RouteRecord(
            ts = 0, callerPkg = "c", requestedModel = "m", servedModel = "<model>", egress = Egress.PEER,
            servedClass = Egress.PEER, peerAlias = "<alias>", latencyMs = 0, status = 200,
        ).toEchoHeaders()
        assertEquals(ok["W00-100"], h[AsomHeaders.SERVED_BY])
        assertEquals(ok["W00-102"], SseErrorCodes.MESH_STREAM_INTERRUPTED)
        assertEquals(ok["W00-103"], Failover.PEER_UNAVAILABLE.wire)
        assertEquals(ok["W00-104"], Failover.PEER_LOST.wire)
    }

    @Test
    fun `W01 normative vectors pass`() {
        var n = 0
        for (v in vectors("wire/W01-echo-headers.json").filter { str(it, "status") == "normative" }) {
            val i = v["input"]!!.jsonObject
            val rec = RouteRecord(
                ts = 0, callerPkg = "c", requestedModel = "m",
                servedProvider = (i["servedProvider"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                servedModel = (i["servedModel"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
                egress = Egress.entries.first { it.wire == str(i, "egress") },
                costEst = (i["costEst"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.toDouble(),
                costBasis = CostBasis.entries.first { it.wire == str(i, "costBasis") },
                latencyMs = 0, status = i["status"]?.jsonPrimitive?.content?.toInt() ?: 200,
            )
            val expect = v["expect"]!!.jsonObject["ok"]!!.jsonObject
            assertEquals(expect.mapValues { it.value.jsonPrimitive.content }, rec.toEchoHeaders(), str(v, "id"))
            n++
        }
        assertEquals(14, n)
    }

    @Test
    fun `W01b-reach proposed case is expressible on the contract record`() {
        val v = vectors("wire/W01b-one-record.json").single { str(it, "id") == "W01b-reach" }
        val exp = v["expect"]!!.jsonObject["ok"]!!.jsonObject
        val rec = v1Cloud().copy(egress = Egress.PEER, reach = Egress.PEER, servedClass = Egress.LOCAL)
        assertEquals(str(exp["headers"]!!.jsonObject, "X-Asom-Egress"), rec.toEchoHeaders()[AsomHeaders.EGRESS])
        assertEquals(str(exp["terminalRow"]!!.jsonObject, "egress"), rec.egress.wire)
        assertEquals(str(exp["terminalRow"]!!.jsonObject, "servedClass"), rec.servedClass!!.wire)
        assertNull(rec.failover)
    }

    @Suppress("unused")
    private fun unusedArray(a: JsonArray) = a
}
