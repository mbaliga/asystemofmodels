package xyz.mdhv.asom.catalogue

import java.io.File
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.server.driver.DriverOutcome
import xyz.mdhv.asom.server.driver.ProviderDriver

/** The catalogue the app ships, as the phone reads it. Whether a provider still serves an id is a live question no JVM test answers. */
class BundledCatalogueTest {

    private val bundled by lazy { CatalogueParser.parse(File("src/main/assets/catalogue.app.json").readText()) }

    @Test
    fun `it holds only real providers over https`() {
        assertEquals(listOf("openrouter", "groq", "anthropic"), bundled.providers.map { it.id })
        for (p in bundled.providers) {
            val uri = URI(p.baseUrl)
            assertEquals("https", uri.scheme, p.id)
            assertTrue(!uri.host.endsWith(".example") && !uri.host.endsWith(".test"), "${p.id} is a placeholder host: ${uri.host}")
            assertTrue(p.programmaticAllowed, p.id)
        }
    }

    @Test
    fun `it merges with the starter catalogue and describes and prices every model a provider lists`() {
        val merged = CatalogueMerge.withStarter(bundled, StarterCatalogue.load())
        for (p in bundled.providers) for (m in p.models) {
            assertNotNull(merged.model(m), "${p.id} lists $m, which has no model entry")
            assertNotNull(p.pricing[m], "${p.id} has no price for $m")
        }
        val served = bundled.providers.flatMap { it.models }.toSet()
        assertEquals(served, bundled.models.map { it.id }.toSet(), "a model nobody serves cannot be routed")
    }

    @Test
    fun `every upstream spelling belongs to a pair in the catalogue, and OpenRouter and Groq ids are all spelled out`() {
        val pairs = bundled.providers.flatMap { p -> p.models.map { p.id to it } }.toSet()
        assertTrue(pairs.containsAll(UpstreamModelIds.mapped), "stale mappings: ${UpstreamModelIds.mapped - pairs}")
        for ((provider, model) in pairs) {
            val sent = UpstreamModelIds.of(provider, model)
            if (provider == "anthropic") assertEquals(model, sent) else assertTrue('/' in sent, "$provider needs vendor/model, got $sent")
        }
    }

    @Test
    fun `the driver changes the model field and nothing else`() = runBlocking {
        var seen: JsonObject? = null
        val inner = object : ProviderDriver {
            override suspend fun chat(provider: ProviderEntry, apiKey: String, body: JsonObject, stream: Boolean): DriverOutcome {
                seen = body
                return DriverOutcome.Error(500, "", retryable = true)
            }

            override suspend fun embeddings(provider: ProviderEntry, apiKey: String, body: JsonObject): DriverOutcome =
                chat(provider, apiKey, body, stream = false)
        }
        val driver = UpstreamIdDriver(inner)
        val body = buildJsonObject { put("temperature", 0.2); put("model", "llama-3.3-70b"); put("custom", "kept") }

        driver.chat(bundled.provider("openrouter")!!, "k", body, stream = true)
        assertEquals(JsonPrimitive("meta-llama/llama-3.3-70b-instruct"), seen!!["model"])
        assertEquals(body - "model", seen!! - "model")

        driver.embeddings(bundled.provider("openrouter")!!, "k", body)
        assertEquals(JsonPrimitive("meta-llama/llama-3.3-70b-instruct"), seen!!["model"])

        val claude = buildJsonObject { put("model", "claude-haiku-5-5") }
        driver.chat(bundled.provider("anthropic")!!, "k", claude, stream = false)
        assertSame(claude, seen, "an id the provider spells the same way passes through untouched")
        Unit
    }
}
