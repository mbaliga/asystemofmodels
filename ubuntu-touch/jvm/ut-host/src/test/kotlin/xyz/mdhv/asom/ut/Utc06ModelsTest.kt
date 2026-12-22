package xyz.mdhv.asom.ut

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.ModelFile
import xyz.mdhv.asom.catalogue.OneClick
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.catalogue.download.Transport
import xyz.mdhv.asom.catalogue.download.TransportResponse
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.inference.EngineInfo
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.manifest.json.JValue
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException

/**
 * UTC06: the one-click model frames of `asom-ut-ctl/1` (S2, s2-ubuntu-touch), run through a REAL [NodeSession], the REAL [ModelsService]
 * and the product [xyz.mdhv.asom.catalogue.download.ModelDownloader] and [FileLedger]. Only the HTTP transport (scripted bytes and
 * a counter of calls and body bytes) and the llama.cpp engine (a deterministic fake that honours coroutine cancellation) are test doubles.
 * The vectors say: consent before any network call; one ledger row per hop BEFORE its body; a ledger that cannot be written aborts
 * the transfer; cancel and freeze stop work cleanly with an outcome row; the new frames are a closed set.
 */
class Utc06ModelsTest {
    // ------------------------------------------------------------------ the world a vector runs in

    private val payload = ByteArray(200) { (it * 7 + 3).toByte() }

    private fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun entry(id: String, bytes: Long, sha: String, order: Int, ciOnly: Boolean = false): ModelEntry {
        val rev = "0123456789abcdef0123456789abcdef01234567"
        val kv = 1000L
        return ModelEntry(
            id = id, family = "test", kind = "chat",
            files = listOf(
                ModelFile(
                    url = "https://huggingface.co/o/r/resolve/$rev/$id.gguf", sha256 = sha, bytes = bytes, quant = "Q4", revision = rev,
                    format = "gguf", kvBytesPerToken = kv, hosts = listOf("huggingface.co", "*.hf.co"), shaSource = "hashed",
                ),
            ),
            licence = if (ciOnly) null else "Apache-2.0", publisher = "model-author", deviceClasses = listOf("phone"),
            oneClick = OneClick(emptyList(), order), chatTemplate = "gguf-embedded",
            minRamBytes = RamRule.roundUpToMiB(RamRule.need(bytes, kv, 2048)), ciOnly = ciOnly,
        )
    }

    private val shaOf = sha(payload)
    private val shaB = sha(payload.copyOf().also { it[0] = (it[0] + 1).toByte() })
    private val hugeBytes = 8L shl 30
    private val hugeSha = "b".repeat(64)
    private val ciSha = "c".repeat(64)
    private val catalogue = Catalogue(
        version = 1, updatedAt = "2026-12-09", providers = emptyList(),
        models = listOf(
            entry("t-small", payload.size.toLong(), shaOf, 10),
            entry("t-small-b", payload.size.toLong(), shaB, 11),
            entry("t-huge", hugeBytes, hugeSha, 12),
            entry("t-ci", 1234, ciSha, 900, ciOnly = true),
        ),
    )
    private val profile = DeviceProfile("phone", "ubuntu-touch", "aarch64", 6L shl 30, 100L shl 30, 5L shl 30)

    private fun placeholders(): Map<String, JValue> = mapOf(
        "\$BYTES" to JInt(payload.size.toLong()), "\$SHA" to JString(shaOf), "\$SHA_B" to JString(shaB),
        "\$HUGE_BYTES" to JInt(hugeBytes), "\$HUGE_SHA" to JString(hugeSha), "\$CI_BYTES" to JInt(1234), "\$CI_SHA" to JString(ciSha),
    )

    private fun resolve(v: JValue): JValue = when (v) {
        is JString -> placeholders()[v.value] ?: v
        is JArray -> JArray(v.items.map { resolve(it) })
        is JObject -> JObject(v.members.map { (k, x) -> k to resolve(x) })
        else -> v
    }

    /** HTTP: huggingface.co answers 302 to cdn.hf.co, which serves the bytes (200, or 206 for a Range request). */
    private class ScriptedTransport(private val served: ByteArray, private val gateAfterBytes: Int, private val rowsNow: () -> Int) : Transport {
        val calls = AtomicInteger()
        val bodyBytes = AtomicLong()
        val ranges = AtomicInteger()
        val rowsAtFirstBody = AtomicInteger(-1)
        val gate = CountDownLatch(1)

        override fun get(url: URL, headers: Map<String, String>): TransportResponse {
            calls.incrementAndGet()
            if (url.host == "huggingface.co") return Resp(302, mapOf("Location" to "https://cdn.hf.co/blob/x"), ByteArray(0), 0)
            val range = headers["Range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull()
            if (range != null && range > 0) {
                ranges.incrementAndGet()
                return Resp(206, mapOf("Content-Range" to "bytes $range-${served.size - 1}/${served.size}", "Content-Length" to "${served.size - range}"), served, range)
            }
            return Resp(200, mapOf("Content-Length" to "${served.size}"), served, 0)
        }

        private inner class Resp(override val status: Int, val headers: Map<String, String>, val data: ByteArray, val from: Int) : TransportResponse {
            override fun header(name: String): String? = headers[name]
            override fun body(): InputStream = object : InputStream() {
                var pos = from
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    rowsAtFirstBody.compareAndSet(-1, rowsNow())
                    if (pos >= data.size) return -1
                    if (gateAfterBytes in 1..(pos - from) && gate.count > 0) gate.await(10, TimeUnit.SECONDS)
                    val n = minOf(16, len, data.size - pos)
                    System.arraycopy(data, pos, b, off, n)
                    pos += n
                    bodyBytes.addAndGet(n.toLong())
                    return n
                }
            }

            override fun close() {}
        }
    }

    /** A deterministic llama.cpp stand-in that honours coroutine cancellation. A "hi" request streams 10 tokens (gated after [gateTokens]); any other 200. */
    private class FakeEngine(private val layout: ModelLayout, private val gateTokens: Int, private val gate: CompletableDeferred<Unit>) : LocalEngine {
        override val hasLocalEngine = true
        override fun describe() = EngineInfo("llama.cpp", "fake", "CPU", true)
        override fun installedModels(): List<LocalModel> =
            listOf("t-small", "t-small-b").filter { layout.verified(it).isFile }.map { LocalModel(it, layout.weights(it).length(), false) }

        private fun chunk(content: String?, finish: String?, usage: Boolean): JsonObject = buildJsonObject {
            put("id", "x")
            put("object", "chat.completion.chunk")
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    putJsonObject("delta") { if (content != null) put("content", content) }
                    if (finish != null) put("finish_reason", finish)
                })
            })
            if (usage) putJsonObject("usage") { put("prompt_tokens", 3); put("completion_tokens", 10); put("total_tokens", 13) }
        }

        override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject = buildJsonObject {
            put("object", "chat.completion")
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    putJsonObject("message") { put("role", "assistant"); put("content", "hello there") }
                    put("finish_reason", "stop")
                })
            })
            putJsonObject("usage") { put("prompt_tokens", 3); put("completion_tokens", 2); put("total_tokens", 5) }
        }

        override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flow {
            val short = rawRequest.toString().contains("\"content\":\"hi\"")
            val n = if (short) 10 else 200
            for (i in 0 until n) {
                emit(chunk("t$i ", null, false))
                if (short && gateTokens > 0 && i + 1 == gateTokens) gate.await()
                if (!short) delay(2)
            }
            emit(chunk(null, "stop", true))
        }
    }

    private class FailingLedger(private val real: FileLedger, private val failAt: Int) : LedgerPort {
        private val appends = AtomicInteger()
        override fun rows(since: Long, limit: Int) = real.rows(since, limit)
        override fun close() = real.close()
        override fun append(row: RouteRecord) {
            if (failAt > 0 && appends.incrementAndGet() >= failAt) throw LedgerWriteException("injected: the ledger cannot be written")
            real.append(row)
        }
    }

    private fun frameType(f: NodeFrame): String = Regex("\"t\":\"([^\"]+)\"").find(String(FrameCodec.encode(f), Charsets.UTF_8))!!.groupValues[1]

    private fun summary(f: NodeFrame): String? = when (f) {
        is NodeFrame.DownloadDone -> "download.done:${f.result}"
        is NodeFrame.Error -> "error:${f.code.name}"
        is NodeFrame.GenerateEnd -> "generate.end"
        is NodeFrame.EngineVerified -> "engine.verified:${f.ok}"
        is NodeFrame.Catalogue -> "catalogue"
        is NodeFrame.EngineStatusReport -> "engine.status:${(f.status["present"] as JBool).value}"
        else -> null
    }

    private fun send(out: PipedOutputStream, v: JValue) {
        out.write((FrameCodec.encodeValue(v) + "\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    // ------------------------------------------------------------------ one session vector

    private fun runSession(v: UtcVector, laws: Laws) {
        val input = v.input
        val tmp = Files.createTempDirectory("asom-utc06-")
        try {
            val root = tmp.resolve("models").toFile()
            val layout = ModelLayout(root)
            val ledgerFile = tmp.resolve("ledger").resolve("ledger.jsonl")
            val real = assertNotNull(FileLedger.open(ledgerFile))
            val ledger: LedgerPort = FailingLedger(real, (input["failLedgerAt"] as? JInt)?.value?.toInt() ?: 0)
            val gateBytes = (input["gateBytes"] as? JInt)?.value?.toInt() ?: 0
            val gateTokens = (input["gateTokens"] as? JInt)?.value?.toInt() ?: 0
            val served = if ((input["serve"] as? JString)?.value == "tampered") payload.copyOf().also { it[5] = (it[5] + 1).toByte() } else payload
            val transport = ScriptedTransport(served, gateBytes) { LedgerFile.scan(ledgerFile, 0, 1000).size }
            val tokenGate = CompletableDeferred<Unit>()
            val wiring = if (input.str("engine") == "fake") EngineWiring(FakeEngine(layout, gateTokens, tokenGate)) else EngineWiring()
            for (id in input["preinstall"]?.let { (it as JArray).items.map { x -> x.asStr() } }.orEmpty()) {
                layout.dir(id).mkdirs()
                layout.weights(id).writeBytes(payload)
                layout.verified(id).writeText("{}")
            }
            if (input.boolOr("tamper", false)) layout.weights("t-small").writeBytes(payload.copyOf().also { it[1] = (it[1] + 1).toByte() })
            val cat = if (input.boolOr("ciModel", false)) catalogue else catalogue.copy(models = catalogue.models.filter { !it.ciOnly })
            val service = ModelsService(layout, cat, { profile }, wiring, transport, freeSpace = { Long.MAX_VALUE / 2 }, progressStepBytes = 1)

            val frames = LinkedBlockingQueue<NodeFrame>()
            val pin = PipedOutputStream()
            val pout = PipedInputStream(pin, 1 shl 20)
            val err = ByteArrayOutputStream()
            val session = NodeSession(LineReader(pout), { frames.add(it) }, NodeLifecycle(FakeClock()), Diag(err), { ledger }, { JObject(emptyList()) }, models = service)
            var rc = -1
            val thread = Thread { rc = session.run() }.also { it.start() }
            val received = ArrayList<NodeFrame>()
            fun drain() {
                while (true) received += frames.poll() ?: break
            }

            // Frames are counted per type as they arrive, and an await is satisfied by the n-th occurrence overall. A frame that arrives while an
            // earlier step is waiting for another type (e.g. the cancel's own download.done landing before the sync() `rows` reply, when the cancel is
            // handled before the gated body read is reached) is therefore not lost to the later await for it.
            val arrived = HashMap<String, Int>()
            val awaited = HashMap<String, Int>()

            fun await(type: String, n: Int) {
                val target = (awaited[type] ?: 0) + n
                awaited[type] = target
                val end = System.nanoTime() + 20_000_000_000L
                while ((arrived[type] ?: 0) < target) {
                    val left = (end - System.nanoTime()) / 1_000_000
                    assertTrue(left > 0, "${v.id}: timed out waiting for $n x $type; received ${received.map { frameType(it) }}")
                    val f = frames.poll(left, TimeUnit.MILLISECONDS) ?: continue
                    received += f
                    frameType(f).let { arrived[it] = (arrived[it] ?: 0) + 1 }
                }
            }

            send(pin, parseJ("""{"t":"hello","v":1}"""))
            if (input.boolOr("active", true)) send(pin, parseJ("""{"t":"lifecycle","state":"active"}"""))
            // NodeSession handles frames in order on one thread: once the `rows` reply to a ledger query is back, every frame
            // sent before it (cancel, lifecycle freeze) has been handled, so releasing a gate afterwards cannot race it.
            fun sync() {
                send(pin, parseJ("""{"t":"ledger","since":0,"limit":1}"""))
                await("rows", 1)
            }
            for (raw in input.arr("steps")) {
                val step = resolve(raw).asObj()
                when {
                    step["send"] != null -> send(pin, step["send"]!!)
                    step["await"] != null -> await(step.str("await"), (step["n"] as? JInt)?.value?.toInt() ?: 1)
                    step["gate"] != null -> {
                        sync()
                        if (step.str("gate") == "bytes") transport.gate.countDown() else tokenGate.complete(Unit)
                    }
                    else -> error("${v.id}: unknown step $step")
                }
            }
            transport.gate.countDown()
            send(pin, parseJ("""{"t":"shutdown"}"""))
            pin.close()
            thread.join(30_000)
            assertEquals(0, rc, "${v.id}: the session must end cleanly (stderr ${err.toString(Charsets.UTF_8)})")
            drain()

            // ---- what happened
            val expect = v.expectOk!!.asObj()
            assertEquals(expect.arr("seen").map { it.asStr() }, received.mapNotNull { summary(it) }, "${v.id}: ${v.description}: frames seen")
            assertEquals(expect.int("networkCalls"), transport.calls.get().toLong(), "${v.id}: network calls")
            val body = when (val b = expect["bodyBytesRead"]) {
                is JString -> b.value
                else -> null
            }
            when (body) {
                null -> assertEquals(expect.int("bodyBytesRead"), transport.bodyBytes.get(), "${v.id}: body bytes read")
                "payload", "resumed" -> assertEquals(payload.size.toLong(), transport.bodyBytes.get(), "${v.id}: the whole payload was read exactly once")
                "partial" -> assertTrue(transport.bodyBytes.get() in 1 until payload.size, "${v.id}: a partial body was read (${transport.bodyBytes.get()})")
                else -> error("bad bodyBytesRead $body")
            }
            val rows = LedgerFile.scan(ledgerFile, 0, 1000)
            assertEquals(expect.arr("ledger").map { it.asStr() }, rows.map { "${it.str("egress")}:${it.int("status")}" }, "${v.id}: ledger rows")
            if (expect["ledgerBeforeBody"] != null) {
                assertEquals(transport.calls.get(), transport.rowsAtFirstBody.get(), "${v.id}: every hop's row was durable before the first body read")
                laws.bump("ledger-before-body")
            }
            expect["tokens"]?.let { assertEquals((it as JInt).value, received.count { f -> f is NodeFrame.GenerateToken }.toLong(), "${v.id}: tokens streamed") }
            expect["installed"]?.let { want ->
                val got = listOf("t-small", "t-small-b").filter { layout.verified(it).isFile && layout.weights(it).isFile }
                assertEquals((want as JArray).items.map { it.asStr() }, got, "${v.id}: installed models")
            }
            expect["provenance"]?.let { want ->
                val end = received.filterIsInstance<NodeFrame.GenerateEnd>().single()
                assertEquals(want.asStr(), end.record.str("provenance"))
                assertEquals("local", end.record.str("egress"))
                laws.bump("local-provenance")
            }
            if (expect["partKept"] != null) {
                assertTrue(layout.part("t-small").length() in 1 until payload.size, "${v.id}: the partial file is kept"); laws.bump("part-kept")
            }
            if (expect["partGone"] != null) assertTrue(!layout.part("t-small").exists() && !layout.weights("t-small").exists(), "${v.id}: a refused file is deleted")
            expect["rangeRequests"]?.let { assertEquals((it as JInt).value.toInt(), transport.ranges.get(), "${v.id}: Range requests"); laws.bump("resume-range") }
            if (expect["verifiedJsonGone"] != null) assertTrue(!layout.verified("t-small").exists(), "${v.id}: a tampered model stops being served")
            expect["checksPass"]?.let { want ->
                val v1 = received.filterIsInstance<NodeFrame.EngineVerified>().single()
                for (c in (want as JArray).items.map { it.asStr() }) {
                    assertTrue(v1.checks.any { it.str("id") == c && it.str("status") == "PASS" }, "${v.id}: $c must pass")
                }
            }
            expect["catalogueOmits"]?.let { omit ->
                val cat1 = received.filterIsInstance<NodeFrame.Catalogue>().single()
                for (id in (omit as JArray).items.map { it.asStr() }) assertTrue(cat1.models.none { it.str("id") == id }, "${v.id}: $id must not be offered")
                laws.bump("ci-only-gate")
            }

            // ---- which laws this vector exercised
            val seen = received.mapNotNull { summary(it) }
            if (seen.any { it.startsWith("download.done:") && !it.endsWith(":ok") && !it.endsWith("ledger_unavailable") && !it.endsWith("busy") } && transport.calls.get() == 0) laws.bump("consent-no-network")
            if (seen.any { it == "download.done:ledger_unavailable" } && transport.bodyBytes.get() == 0L) laws.bump("ledger-fail-aborts-before-body")
            if (seen.contains("error:LEDGER_UNAVAILABLE")) laws.bump("ledger-fail-stops-node")
            if (seen.contains("download.done:cancelled")) laws.bump("cancel-download")
            if (seen.contains("error:INTERRUPTED_BY_SUSPEND") && rows.any { it.int("status") == 499L }) laws.bump("freeze-or-shutdown-writes-row")
            if (rows.any { it.str("egress") == "local" && it.int("status") == 499L } && seen.isEmpty()) laws.bump("cancel-generation")
            if (seen.contains("generate.end")) laws.bump("generate-row")
            if (seen.contains("download.done:ok") && transport.calls.get() >= 2) laws.bump("download-ok")
            if (seen.contains("download.done:busy")) laws.bump("single-download")
            if (seen.contains("download.done:hash_mismatch")) laws.bump("tamper-refused")
            if (seen.any { it.startsWith("engine.verified") }) laws.bump("verify")
            if (seen.any { it.startsWith("error:") && it != "error:LEDGER_UNAVAILABLE" && it != "error:INTERRUPTED_BY_SUSPEND" } || seen.contains("download.done:interrupted")) laws.bump("refusals")
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }

    // ------------------------------------------------------------------ one decode vector

    private fun runDecode(v: UtcVector, laws: Laws) {
        val line = FrameCodec.encodeValue(v.input.obj("frame")).toByteArray(Charsets.UTF_8)
        val got = FrameCodec.decodeUi(line)
        if (v.expectReject != null) {
            assertTrue(got is Decoded.Bad, "${v.id}: ${v.description}: must be refused")
            assertEquals(v.expectReject, (got as Decoded.Bad).reason.name, "${v.id}: ${v.description}")
            laws.bump("closed-set-reject")
        } else {
            assertTrue(got is Decoded.Ok<*>, "${v.id}: ${v.description}: must decode, got $got")
            val frame = (got as Decoded.Ok<UiFrame>).frame
            assertEquals(v.expectOk!!.asObj().str("decoded"), v.input.obj("frame").str("t"))
            assertEquals(String(line, Charsets.UTF_8), String(FrameCodec.encodeUi(frame), Charsets.UTF_8), "${v.id}: the frame round-trips byte for byte")
            laws.bump("closed-set-roundtrip")
        }
    }

    @Test
    fun vectors() {
        val vectors = UtcVectors.load("UTC06-models.json", "UTC06")
        val laws = Laws("UTC06")
        for (v in vectors) {
            when (v.input.str("scenario")) {
                "session" -> runSession(v, laws)
                "decode-ui" -> runDecode(v, laws)
                else -> error("${v.id}: unknown scenario")
            }
        }
        laws.requireAll(
            setOf(
                "consent-no-network", "ledger-before-body", "ledger-fail-aborts-before-body", "ledger-fail-stops-node", "cancel-download",
                "cancel-generation", "freeze-or-shutdown-writes-row", "generate-row", "download-ok", "single-download", "tamper-refused",
                "verify", "refusals", "resume-range", "part-kept", "local-provenance", "ci-only-gate", "closed-set-reject", "closed-set-roundtrip",
            ),
            minimumVectors = 38, vectors = vectors.size,
        )
    }

    /** UTC06-015 repeated: its cancel can be handled before or after the gated body read, and both orders must pass (LOOP_N raises the count). */
    @Test
    fun resumeVectorIsOrderIndependent() {
        val n = (System.getenv("LOOP_N") ?: "25").toInt()
        val v = UtcVectors.load("UTC06-models.json", "UTC06").first { it.id == "UTC06-015" }
        var fail = 0
        for (i in 1..n) try { runSession(v, Laws("UTC06")) } catch (e: AssertionError) { fail++; println("UTC06-015 loop failure $i ${e.message?.take(200)}") }
        println("LOOPRESULT fail=$fail of $n")
        assertEquals(0, fail)
    }

    @Test
    fun theNodeNeverTouchesTheNetworkForTheReadOnlyFrames() {
        // A transport that fails the test when called: catalogue.list and engine.status are answered from the compiled-in catalogue and the disk.
        val tmp = Files.createTempDirectory("asom-utc06-ro-")
        try {
            val layout = ModelLayout(tmp.resolve("models").toFile())
            val boom = object : Transport {
                override fun get(url: URL, headers: Map<String, String>): TransportResponse = error("the network was touched")
            }
            val service = ModelsService(layout, catalogue, { profile }, EngineWiring(), boom)
            val frames = ArrayList<NodeFrame>()
            val input = listOf("""{"t":"hello","v":1}""", """{"t":"lifecycle","state":"active"}""", """{"t":"catalogue.list"}""", """{"t":"engine.status"}""", """{"t":"shutdown"}""")
            val bytes = (input.joinToString("\n") + "\n").toByteArray()
            NodeSession(
                LineReader(ByteArrayInputStream(bytes)), { synchronized(frames) { frames += it } }, NodeLifecycle(FakeClock()), Diag(ByteArrayOutputStream()),
                { object : LedgerPort { override fun rows(since: Long, limit: Int) = emptyList<JObject>(); override fun close() {} } },
                { JObject(emptyList()) }, models = service,
            ).run()
            assertEquals(listOf("catalogue", "engine.status:false"), frames.mapNotNull { summary(it) })
        } finally {
            tmp.toFile().deleteRecursively()
        }
    }
}
