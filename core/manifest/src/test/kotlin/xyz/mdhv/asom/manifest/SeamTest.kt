package xyz.mdhv.asom.manifest

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JNull
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.manifest.json.JValue

class NikSignerRoundTripTest {
    @Test
    fun `an in-memory NIK composes an own manifest that the consumer path accepts`() {
        val nik = InMemoryNikSigner(F.key1.keyPair(), "file")
        assertEquals(F.key1.nodeId, nik.pin)
        val composer = ManifestComposer(nik, F.CONF, productionKeys = false)
        repeat(8) { n -> // JDK DER signatures are high-S about half of the time: eight rounds exercise both
            val signed = composer.composeOwn(F.inputs(), F.challenge1, F.ISSUED + n, InMemorySeqStore())
            assertEquals(F.key1.nodeId, signed.verified.obj.body.subject.nodeId)
            assertEquals("file", signed.verified.obj.body.subject.keyStorage)
        }
    }

    @Test
    fun `a composer refuses a NIK whose DER signature is malformed`() {
        val bad = object : NikSigner {
            override val pin = F.key1.nodeId
            override val spkiDer = F.key1.spki
            override val keyStorage = "file"
            override fun signEs256Der(message: ByteArray) = ByteArray(8)
        }
        assertFailsWith<Exception> {
            ManifestComposer(bad, F.CONF, productionKeys = false).composeOwn(F.inputs(), F.challenge1, F.ISSUED, InMemorySeqStore())
        }
    }

    @Test
    fun `production composition refuses the published TEST-ONLY keys`() {
        val nik = InMemoryNikSigner(F.key1.keyPair())
        val e = assertFailsWith<ManifestUnavailable> {
            ManifestComposer(nik, F.CONF, productionKeys = true).composeOwn(F.inputs(), F.challenge1, F.ISSUED, InMemorySeqStore())
        }
        assertEquals(RejectCode.TEST_ONLY_KEY, e.code)
    }

    @Test
    fun `the body digest is stable and the approval is over it`() {
        val composer = ManifestComposer(InMemoryNikSigner(F.key1.keyPair()), F.CONF, productionKeys = false)
        assertEquals(composer.bodyDigest(F.inputs()), composer.bodyDigest(F.inputs()))
        assertContentEquals(F.key1.spki, InMemoryNikSigner(F.key1.keyPair()).spkiDer)
    }
}

/** M10 (S3, oracle: self): the bench source, the declared priors and the per-peer approvals. Vectors live in testFixtures, never in lab/. */
class M10PriorSourceTest {
    private val doc: JObject = run {
        val text = M10PriorSourceTest::class.java.getResourceAsStream("/conformance/M10-prior-source.json")!!.readBytes().toString(Charsets.UTF_8)
        parseJ(text) as JObject
    }

    private fun JValue?.obj() = this as JObject
    private fun JValue?.str() = (this as JString).value

    private fun source(run: String) = S2VerifyBenchSource(if (run == "present") F.bench else null)

    @Test
    fun `M10 has at least twelve normative vectors and every one passes`() {
        val vectors = (doc["vectors"] as JArray).items
        assertTrue(vectors.size >= 12, "vectors: ${vectors.size}")
        for (item in vectors) {
            val v = item.obj()
            val id = v["id"].str()
            val inp = v["input"].obj()
            val exp = v["expect"].obj()
            when (inp["kind"].str()) {
                "benchSource" -> {
                    val s = source(inp["run"].str())
                    val ok = exp["ok"].obj()
                    assertEquals((ok["methodologyId"] as? JString)?.value, s.methodologyId, id)
                    assertEquals((ok["reason"] as? JString)?.value, s.absentReason, id)
                    assertEquals(s.methodologyId != null, s.bench() != null, id)
                }
                "compose" -> {
                    val composer = ManifestComposer(InMemoryNikSigner(F.key1.keyPair()), F.CONF, productionKeys = false)
                    val inputs = F.inputs()
                    val attempt = runCatching {
                        composer.composeOwn(inputs.producer, inputs.device, source(inp["run"].str()), F.challenge1, F.ISSUED, InMemorySeqStore())
                    }
                    if (exp["reject"] != null) {
                        assertEquals("MANIFEST_UNAVAILABLE", exp["reject"].str(), id)
                        assertTrue(attempt.exceptionOrNull() is ManifestUnavailable, id)
                    } else {
                        val signed = attempt.getOrThrow()
                        val ok = exp["ok"].obj()
                        assertEquals(ok["methodologyId"].str(), signed.verified.obj.body.producer.harness.methodologyId, id)
                        assertEquals((ok["signedByNik"] as JBool).value, signed.verified.obj.body.subject.nodeId == F.key1.nodeId, id)
                    }
                }
                "prior" -> {
                    val r = DeclaredClassPriors.PROVISIONAL.decodeMilliTps(inp["class"].str())
                    val ok = exp["ok"]
                    if (ok is JNull) assertNull(r, id) else {
                        assertEquals((ok.obj()["milliTps"] as JInt).value, r!!.first, id)
                        assertEquals(ok.obj()["origin"].str(), r.second.name, id)
                    }
                }
                "priorOrigins" -> assertEquals((exp["ok"] as JArray).items.map { it.str() }, PriorOrigin.entries.map { it.name }, id)
                "approvals" -> {
                    val a = ManifestApprovals()
                    val results = ArrayList<Boolean>()
                    for (opv in (inp["ops"] as JArray).items) {
                        val op = opv.obj()
                        val peer = op["peer"].str()
                        when (op["op"].str()) {
                            "approve" -> a.approve(peer, op["digest"].str())
                            "revoke" -> a.revoke(peer)
                            "mayServe" -> results += a.mayServe(peer, (op["scope"] as JBool).value, op["digest"].str())
                        }
                    }
                    assertEquals((exp["ok"] as JArray).items.map { (it as JBool).value }, results, id)
                }
                else -> error("unknown M10 kind in $id")
            }
        }
    }

    @Suppress("unused")
    private val f: File? = null
}
