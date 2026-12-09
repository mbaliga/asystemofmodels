package xyz.mdhv.asom.engine.conformance

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import xyz.mdhv.asom.catalogue.ProviderKind
import xyz.mdhv.asom.contract.AsomHeaders
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.engine.LlamaLocalEngine
import xyz.mdhv.asom.server.AsomServer
import xyz.mdhv.asom.server.AsomServerConfig
import xyz.mdhv.asom.server.auth.InMemoryTokenRegistry
import xyz.mdhv.asom.server.keys.InMemoryKeyProvider
import xyz.mdhv.asom.server.ledger.InMemoryLedger

/**
 * The REAL xyz.mdhv.asom.server.AsomServer with the REAL LlamaLocalEngine, on 127.0.0.1, driven over HTTP.
 * No cloud: the driver factory throws, so any attempt to leave the machine fails the test.
 * Evidence: E4, VIRTUALIZED - NOT DEVICE EVIDENCE.
 */
class ServerHarness(port: Int) : AutoCloseable {
    val token = "test-token-" + System.nanoTime()
    val ledger = InMemoryLedger()
    val engine: LlamaLocalEngine = Support.engine(2048)
    val http: HttpClient = HttpClient.newHttpClient()
    private val server: AsomServer
    val boundPort: Int

    init {
        val tokens = InMemoryTokenRegistry().apply { issue(token, "engine.conformance") }
        server = AsomServer(
            AsomServerConfig(
                port = port,
                catalogue = { Support.catalogue },
                tokens = tokens,
                keys = InMemoryKeyProvider(emptyMap()),
                drivers = { kind: ProviderKind -> throw IllegalStateException("no cloud driver may be used by the local engine E2E ($kind)") },
                ledger = ledger,
                engine = engine,
            ),
        )
        server.start(wait = false)
        boundPort = runBlocking { server.resolvedPort() }
    }

    fun url(path: String) = URI("http://127.0.0.1:$boundPort$path")

    fun post(path: String, body: String, auth: Boolean = true): HttpResponse<String> {
        val b = HttpRequest.newBuilder(url(path)).header("Content-Type", "application/json")
        if (auth) b.header("Authorization", "Bearer $token")
        return http.send(b.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString())
    }

    fun get(path: String): HttpResponse<String> =
        http.send(HttpRequest.newBuilder(url(path)).header("Authorization", "Bearer $token").GET().build(), HttpResponse.BodyHandlers.ofString())

    fun echo(h: java.net.http.HttpHeaders): Map<String, String> =
        listOf(AsomHeaders.SERVED_BY, AsomHeaders.EGRESS, AsomHeaders.COST_EST, AsomHeaders.COST_BASIS)
            .mapNotNull { n -> h.firstValue(n).orElse(null)?.let { n to it } }.toMap()

    /** The ledger row for the request that just finished (rows are appended before the response completes). */
    fun lastRow(before: Int): RouteRecord {
        val deadline = System.currentTimeMillis() + 5_000
        while (ledger.all().size <= before && System.currentTimeMillis() < deadline) Thread.sleep(10)
        return ledger.all().drop(before).last()
    }

    override fun close() {
        server.stop()
        runBlocking { engine.close() }
    }
}

fun chatBody(model: String, text: String, stream: Boolean, maxTokens: Int = 24): String =
    """{"model":"$model","stream":$stream,"max_tokens":$maxTokens,"temperature":0,"messages":[{"role":"user","content":${Json.encodeToString(kotlinx.serialization.serializer<String>(), text)}}]}"""

/** Runs the whole E2E story against [h]; shared by the port-0 test and the opt-in 11435 test. */
fun runServerStory(h: ServerHarness) {
    println("server bound on 127.0.0.1:${h.boundPort}")

    // /v1/models lists the installed local models once each, owned_by asom-local.
    val models = Json.parseToJsonElement(h.get("/v1/models").body()).jsonObject["data"]!!.jsonArray.map { it.jsonObject }
    val ids = models.map { it["id"]!!.jsonPrimitive.content }
    println("/v1/models: " + models.joinToString { "${it["id"]!!.jsonPrimitive.content} (${it["owned_by"]!!.jsonPrimitive.content})" })
    kotlin.test.assertEquals(1, ids.count { it == "stories15m" }, "stories15m listed exactly once: $ids")
    kotlin.test.assertEquals("asom-local", models.single { it["id"]!!.jsonPrimitive.content == "stories15m" }["owned_by"]!!.jsonPrimitive.content)

    // Non-streaming.
    val before = h.ledger.all().size
    val r = h.post("/v1/chat/completions", chatBody("stories15m", "Once upon a time there was a little", stream = false))
    kotlin.test.assertEquals(200, r.statusCode(), r.body())
    val resp = Json.parseToJsonElement(r.body()).jsonObject
    val content = resp["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
    val usage = resp["usage"]!!.jsonObject
    println("non-stream text: ${content.replace('\n', ' ')}")
    println("non-stream usage: $usage")
    kotlin.test.assertTrue(content.isNotBlank(), "empty content")
    kotlin.test.assertEquals("local", r.headers().firstValue(AsomHeaders.EGRESS).get())
    kotlin.test.assertEquals("local:stories15m", r.headers().firstValue(AsomHeaders.SERVED_BY).get())
    val row = h.lastRow(before)
    println("ledger row: $row")
    println("echo headers: ${h.echo(r.headers())}")
    kotlin.test.assertEquals(Egress.LOCAL, row.egress)
    kotlin.test.assertEquals(0, row.bytesOut)
    kotlin.test.assertEquals(200, row.status)
    kotlin.test.assertEquals(row.toEchoHeaders(), h.echo(r.headers()), "API headers and the ledger row are the same record (invariant 9)")

    // Streaming.
    val before2 = h.ledger.all().size
    val s = h.post("/v1/chat/completions", chatBody("stories15m", "Once upon a time there was a little", stream = true))
    kotlin.test.assertEquals(200, s.statusCode(), s.body())
    kotlin.test.assertEquals("local", s.headers().firstValue(AsomHeaders.EGRESS).get())
    kotlin.test.assertEquals("local:stories15m", s.headers().firstValue(AsomHeaders.SERVED_BY).get())
    val events = s.body().split("\n\n").filter { it.startsWith("data: ") }.map { it.removePrefix("data: ") }
    kotlin.test.assertEquals("[DONE]", events.last())
    val chunks = events.dropLast(1).map { Json.parseToJsonElement(it).jsonObject }
    val streamed = chunks.joinToString("") { c ->
        c["choices"]!!.jsonArray.firstOrNull()?.jsonObject?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.content.orEmpty()
    }
    println("stream: ${chunks.size} chunks, text: ${streamed.replace('\n', ' ')}")
    kotlin.test.assertTrue(streamed.isNotBlank(), "empty streamed content")
    kotlin.test.assertTrue(chunks.last().containsKey("usage"), "last chunk carries usage")
    val row2 = h.lastRow(before2)
    println("stream ledger row: $row2")
    kotlin.test.assertEquals(Egress.LOCAL, row2.egress)
    kotlin.test.assertEquals(200, row2.status)
    kotlin.test.assertEquals(row2.toEchoHeaders(), h.echo(s.headers()))

    // No Authorization header: NOT_PAIRED, and nothing is generated.
    val engineRowsBefore = h.ledger.all().size
    val unauth = h.post("/v1/chat/completions", chatBody("stories15m", "hi", stream = false), auth = false)
    kotlin.test.assertEquals(401, unauth.statusCode())
    kotlin.test.assertEquals("NOT_PAIRED", Json.parseToJsonElement(unauth.body()).jsonObject["error"]!!.jsonObject["code"]!!.jsonPrimitive.content)
    println("no Authorization: HTTP ${unauth.statusCode()} ${unauth.body().take(120)}")
    kotlin.test.assertTrue(h.ledger.all().size == engineRowsBefore || h.ledger.all().drop(engineRowsBefore).none { it.egress != Egress.LOCAL })

    // Typed engine error through HTTP: a model that is not installed.
    val unknown = h.post("/v1/chat/completions", chatBody("not-installed-xyz", "hi", stream = false))
    println("unknown model: HTTP ${unknown.statusCode()}")
    kotlin.test.assertTrue(unknown.statusCode() in 400..599)
}
