package xyz.mdhv.asom.server

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import xyz.mdhv.asom.catalogue.CatalogueParser
import xyz.mdhv.asom.catalogue.ProviderKind
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.contract.AsomHeaders
import xyz.mdhv.asom.contract.CostBasis
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.inference.EngineInfo
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.server.auth.InMemoryTokenRegistry
import xyz.mdhv.asom.server.driver.FakeDriver
import xyz.mdhv.asom.server.keys.InMemoryKeyProvider
import xyz.mdhv.asom.server.ledger.InMemoryLedger

/** Deterministic engine: emits `tokens` chunks, then a usage tail when asked. */
class FakeLocalEngine(
    var models: List<LocalModel> = listOf(LocalModel("qwen3-0.6b", 1000, loaded = true)),
    var tokens: Int = 5,
    var tokenDelayMs: Long = 5,
) : LocalEngine {
    override val hasLocalEngine = true
    val lastRequest = java.util.concurrent.atomic.AtomicReference<JsonObject>()
    val streamCancelled = AtomicBoolean(false)
    val cancelledAtMs = AtomicLong(0)
    val streaming = AtomicBoolean(false)

    @Volatile var failWith: AsomException? = null

    override fun installedModels() = models
    override fun describe() = EngineInfo("fake-local", "test", "cpu", true)

    private fun check(req: JsonObject) {
        lastRequest.set(req)
        failWith?.let { throw it }
        val m = req["model"]!!.jsonPrimitive.content
        if (models.none { it.id == m }) throw AsomException(AsomErrorCode.MODEL_UNKNOWN, "model not installed locally")
    }

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject {
        check(rawRequest)
        return buildJsonObject {
            put("id", "chatcmpl-local")
            put("object", "chat.completion")
            put("model", rawRequest["model"]!!)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("message", buildJsonObject { put("role", "assistant"); put("content", "hello from local") })
                    put("finish_reason", "stop")
                })
            })
            put("usage", buildJsonObject { put("prompt_tokens", 7); put("completion_tokens", 4); put("total_tokens", 11) })
        }
    }

    override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flow {
        check(rawRequest)
        streaming.set(true)
        try {
            for (i in 1..tokens) {
                delay(tokenDelayMs)
                emit(buildJsonObject {
                    put("object", "chat.completion.chunk")
                    put("model", rawRequest["model"]!!)
                    put("choices", buildJsonArray {
                        add(buildJsonObject {
                            put("index", 0)
                            put("delta", buildJsonObject { put("content", "t$i ") })
                            put("finish_reason", JsonNull)
                        })
                    })
                })
            }
            val wantsUsage = rawRequest["stream_options"]?.jsonObject?.get("include_usage")?.jsonPrimitive?.contentOrNull == "true"
            emit(buildJsonObject {
                put("object", "chat.completion.chunk")
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0); put("delta", buildJsonObject { }); put("finish_reason", "stop")
                    })
                })
                if (wantsUsage) put("usage", buildJsonObject { put("prompt_tokens", 7); put("completion_tokens", tokens); put("total_tokens", 7 + tokens) })
            })
        } catch (e: kotlinx.coroutines.CancellationException) {
            streamCancelled.set(true)
            cancelledAtMs.set(System.currentTimeMillis())
            throw e
        } finally {
            streaming.set(false)
        }
    }
}

class LocalServeTest {
    private val catalogue = CatalogueParser.parse(File("../fixtures/catalogue.v1.json").readText())
    private val tokens = InMemoryTokenRegistry().apply { issue("tok", "test.caller") }
    private val keys = InMemoryKeyProvider(mapOf("openrouter" to "sk-x", "groq" to "sk-y"))
    private val fake = FakeDriver()
    private val ledger = InMemoryLedger()
    private val engine = FakeLocalEngine()
    private val http = HttpClient.newHttpClient()
    private val json = Json

    private fun withServer(block: (port: Int) -> Unit) {
        val server = AsomServer(
            AsomServerConfig(
                port = 0, catalogue = { catalogue }, tokens = tokens, keys = keys,
                drivers = { _: ProviderKind -> fake }, ledger = ledger, engine = engine,
            ),
        )
        server.start(wait = false)
        try {
            block(runBlocking { server.resolvedPort() })
        } finally {
            server.stop()
        }
    }

    private fun post(port: Int, path: String, body: String, headers: Map<String, String> = emptyMap()): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .header("Authorization", "Bearer tok").header("Content-Type", "application/json")
        headers.forEach { (k, v) -> b.header(k, v) }
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun get(port: Int, path: String): HttpResponse<String> =
        http.send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Authorization", "Bearer tok").GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun chat(model: String, stream: Boolean = false) =
        """{"model":"$model","stream":$stream,"messages":[{"role":"user","content":"hi there"}]}"""

    private fun lastRow(before: Int, expected: Int = 1): RouteRecord {
        val deadline = System.currentTimeMillis() + 5_000
        while (ledger.all().size - before < expected && System.currentTimeMillis() < deadline) Thread.sleep(10)
        return ledger.all().drop(before).last()
    }

    private fun echo(h: java.net.http.HttpHeaders): Map<String, String> =
        listOf(AsomHeaders.SERVED_BY, AsomHeaders.EGRESS, AsomHeaders.COST_EST, AsomHeaders.COST_BASIS)
            .mapNotNull { n -> h.firstValue(n).orElse(null)?.let { n to it } }.toMap()

    private fun errorCode(r: HttpResponse<String>) =
        json.parseToJsonElement(r.body()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content

    @Test
    fun `local chat headers equal the ledger row and the row is egress local`() = withServer { port ->
        val before = ledger.all().size
        val r = post(port, "/v1/chat/completions", chat("qwen3-0.6b"))
        assertEquals(200, r.statusCode())
        val row = lastRow(before)
        assertEquals(Egress.LOCAL, row.egress)
        assertEquals("local", row.servedProvider)
        assertEquals("qwen3-0.6b", row.servedModel)
        assertEquals(0, row.bytesOut)
        assertEquals(CostBasis.NONE, row.costBasis)
        assertEquals(7L, row.tokensIn)
        assertEquals(4L, row.tokensOut)
        assertEquals(200, row.status)
        assertEquals("local:qwen3-0.6b", r.headers().firstValue(AsomHeaders.SERVED_BY).get())
        assertEquals("local", r.headers().firstValue(AsomHeaders.EGRESS).get())
        // Invariant 9: the API headers and the ledger row are the same record.
        assertEquals(row.toEchoHeaders(), echo(r.headers()))
        assertEquals("qwen3-0.6b", engine.lastRequest.get()["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `virtual local-only resolves to the single loaded model`() = withServer { port ->
        engine.models = listOf(LocalModel("a", 1, false), LocalModel("qwen3-0.6b", 1, true))
        val r = post(port, "/v1/chat/completions", chat("local-only"))
        assertEquals(200, r.statusCode())
        assertEquals("local:qwen3-0.6b", r.headers().firstValue(AsomHeaders.SERVED_BY).get())
        assertEquals("qwen3-0.6b", engine.lastRequest.get()["model"]!!.jsonPrimitive.content, "the engine sees the concrete id")
        engine.models = listOf(LocalModel("qwen3-0.6b", 1000, true))
    }

    @Test
    fun `streaming is SSE in the cloud chunk shape with usage in the last chunk and DONE`() = withServer { port ->
        val before = ledger.all().size
        val r = post(port, "/v1/chat/completions", chat("qwen3-0.6b", stream = true))
        assertEquals(200, r.statusCode())
        assertTrue(r.headers().firstValue("Content-Type").get().startsWith("text/event-stream"))
        assertEquals("local:qwen3-0.6b", r.headers().firstValue(AsomHeaders.SERVED_BY).get())
        val events = r.body().split("\n\n").filter { it.isNotBlank() }
        assertEquals("data: [DONE]", events.last().trim())
        val chunks = events.dropLast(1).map { json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
        assertEquals(6, chunks.size)
        assertTrue(chunks.all { it["object"]!!.jsonPrimitive.content == "chat.completion.chunk" })
        assertNotNull(chunks.last()["usage"], "include_usage was injected by the server")
        val row = lastRow(before)
        assertEquals(Egress.LOCAL, row.egress)
        assertEquals(7L, row.tokensIn)
        assertEquals(5L, row.tokensOut)
        assertEquals(200, row.status)
        assertEquals(row.toEchoHeaders(), echo(r.headers()))
    }

    @Test
    fun `client disconnect cancels the engine within one second`() = withServer { port ->
        engine.tokens = 10_000
        engine.tokenDelayMs = 10
        val before = ledger.all().size
        val req = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/chat/completions"))
            .header("Authorization", "Bearer tok").header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(chat("qwen3-0.6b", stream = true))).build()
        val resp = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofInputStream())
        val ins = resp.body()
        val buf = ByteArray(64)
        assertTrue(ins.read(buf) > 0)
        val closedAt = System.currentTimeMillis()
        ins.close()
        val deadline = closedAt + 1000
        while (!engine.streamCancelled.get() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertTrue(engine.streamCancelled.get(), "engine collector was not cancelled within 1 s")
        assertTrue(engine.cancelledAtMs.get() - closedAt <= 1000)
        val row = lastRow(before)
        assertEquals(499, row.status)
        assertEquals(Egress.LOCAL, row.egress)
        engine.tokens = 5
        engine.tokenDelayMs = 5
    }

    @Test
    fun `CONTEXT_OVERFLOW is a 400 envelope and a local ledger row`() = withServer { port ->
        engine.failWith = AsomException(AsomErrorCode.CONTEXT_OVERFLOW, "prompt 3000 >= n_ctx 2048")
        try {
            for (stream in listOf(false, true)) {
                val before = ledger.all().size
                val r = post(port, "/v1/chat/completions", chat("qwen3-0.6b", stream))
                assertEquals(400, r.statusCode(), "stream=$stream")
                assertEquals("CONTEXT_OVERFLOW", errorCode(r))
                assertEquals("invalid_request_error", json.parseToJsonElement(r.body()).jsonObject["error"]!!.jsonObject["type"]!!.jsonPrimitive.content)
                val row = lastRow(before)
                assertEquals(400, row.status)
                assertEquals(Egress.LOCAL, row.egress)
                assertEquals(row.toEchoHeaders(), echo(r.headers()))
            }
        } finally {
            engine.failWith = null
        }
    }

    @Test
    fun `MODEL_OOM is a 503 server_error envelope`() = withServer { port ->
        engine.failWith = AsomException(AsomErrorCode.MODEL_OOM, "needs more RAM than this device allows")
        try {
            for (stream in listOf(false, true)) {
                val r = post(port, "/v1/chat/completions", chat("qwen3-0.6b", stream))
                assertEquals(503, r.statusCode())
                assertEquals("MODEL_OOM", errorCode(r))
                assertEquals("server_error", json.parseToJsonElement(r.body()).jsonObject["error"]!!.jsonObject["type"]!!.jsonPrimitive.content)
            }
        } finally {
            engine.failWith = null
        }
    }

    @Test
    fun `local-only for a model that is not installed is 404 MODEL_UNKNOWN`() = withServer { port ->
        val r = post(port, "/v1/chat/completions", chat("qwen3-4b"), mapOf(AsomHeaders.POLICY to "local-only"))
        assertEquals(404, r.statusCode())
        assertEquals("MODEL_UNKNOWN", errorCode(r))
        assertTrue(r.body().contains("model not installed locally"))
        assertEquals("local", r.headers().firstValue(AsomHeaders.EGRESS).get())
    }

    @Test
    fun `engine present but nothing installed is MODEL_UNKNOWN for local-only`() = withServer { port ->
        engine.models = emptyList()
        try {
            val r = post(port, "/v1/chat/completions", chat("local-only"))
            assertEquals(404, r.statusCode())
            assertEquals("MODEL_UNKNOWN", errorCode(r))
        } finally {
            engine.models = listOf(LocalModel("qwen3-0.6b", 1000, true))
        }
    }

    @Test
    fun `v1 models lists local-only ids once and the provider entry wins on a clash`() = withServer { port ->
        engine.models = listOf(LocalModel("qwen3-0.6b", 1, true), LocalModel("llama-3.3-70b", 1, false), LocalModel("qwen3-0.6b", 1, false))
        try {
            val data = json.parseToJsonElement(get(port, "/v1/models").body()).jsonObject["data"]!!.jsonArray
            val owners = data.groupBy({ it.jsonObject["id"]!!.jsonPrimitive.content }, { it.jsonObject["owned_by"]!!.jsonPrimitive.content })
            assertEquals(listOf("asom-local"), owners["qwen3-0.6b"])
            assertEquals(1, owners["llama-3.3-70b"]!!.size)
            assertFalse(owners["llama-3.3-70b"]!!.single().contains("asom-local"))
            assertTrue(owners.containsKey("cheapest"))
        } finally {
            engine.models = listOf(LocalModel("qwen3-0.6b", 1000, true))
        }
    }

    @Test
    fun `health and capabilities report the engine`() = withServer { port ->
        val h = json.parseToJsonElement(get(port, "/admin/health").body()).jsonObject
        assertEquals("true", h["hasLocalEngine"]!!.jsonPrimitive.content)
        val c = json.parseToJsonElement(get(port, "/admin/catalogue").body()).jsonObject
        assertEquals("true", c["capabilities"]!!.jsonObject["hasLocalEngine"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a provider-listed installed id is cloud by default and local with the local-only policy`() = withServer { port ->
        engine.models = listOf(LocalModel("llama-3.3-70b", 1, true))
        try {
            val cloud = post(port, "/v1/chat/completions", chat("llama-3.3-70b"))
            assertEquals("cloud", cloud.headers().firstValue(AsomHeaders.EGRESS).get())
            val local = post(port, "/v1/chat/completions", chat("llama-3.3-70b"), mapOf(AsomHeaders.POLICY to "local-only"))
            assertEquals("local:llama-3.3-70b", local.headers().firstValue(AsomHeaders.SERVED_BY).get())
        } finally {
            engine.models = listOf(LocalModel("qwen3-0.6b", 1000, true))
        }
    }

    @Test
    fun `legacy completions shim works on a local model`() = withServer { port ->
        val r = post(port, "/v1/completions", """{"model":"qwen3-0.6b","prompt":"hi"}""")
        assertEquals(200, r.statusCode())
        assertEquals("text_completion", json.parseToJsonElement(r.body()).jsonObject["object"]!!.jsonPrimitive.content)
    }

    @Test
    fun `local embeddings are not served in S2`() = withServer { port ->
        val r = post(port, "/v1/embeddings", """{"model":"qwen3-0.6b","input":"hi"}""")
        assertEquals(501, r.statusCode())
        assertEquals("UNSUPPORTED_BY_DRIVER", errorCode(r))
    }
}
