package xyz.mdhv.asom.catalogue

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import xyz.mdhv.asom.server.driver.DriverOutcome
import xyz.mdhv.asom.server.driver.ProviderDriver

/**
 * The bundled catalogue (`assets/catalogue.app.json`) names a model once, whoever serves it (`gpt-oss-120b`). Each provider
 * has its own spelling (`openai/gpt-oss-120b`), and that is what must go on the wire. A model whose spelling is the
 * catalogue id itself is not listed here.
 */
object UpstreamModelIds {
    private val ids: Map<Pair<String, String>, String> = mapOf(
        ("openrouter" to "gpt-oss-120b") to "openai/gpt-oss-120b",
        ("openrouter" to "llama-3.3-70b") to "meta-llama/llama-3.3-70b-instruct",
        ("openrouter" to "deepseek-v3.2") to "deepseek/deepseek-v3.2",
        ("groq" to "gpt-oss-120b") to "openai/gpt-oss-120b",
        ("groq" to "gpt-oss-20b") to "openai/gpt-oss-20b",
    )

    fun of(providerId: String, modelId: String): String = ids[providerId to modelId] ?: modelId

    internal val mapped: Set<Pair<String, String>> get() = ids.keys
}

/**
 * Sends each request under the provider's own model id. Only the `model` field changes: the rest of the body passes through
 * untouched (brief §5.9), and the ledger row and echo headers keep the catalogue id.
 */
class UpstreamIdDriver(private val inner: ProviderDriver) : ProviderDriver {

    override suspend fun chat(provider: ProviderEntry, apiKey: String, body: JsonObject, stream: Boolean): DriverOutcome =
        inner.chat(provider, apiKey, upstream(provider, body), stream)

    override suspend fun embeddings(provider: ProviderEntry, apiKey: String, body: JsonObject): DriverOutcome =
        inner.embeddings(provider, apiKey, upstream(provider, body))

    private fun upstream(provider: ProviderEntry, body: JsonObject): JsonObject {
        val asked = (body["model"] as? JsonPrimitive)?.contentOrNull ?: return body
        val sent = UpstreamModelIds.of(provider.id, asked)
        return if (sent == asked) body else JsonObject(body + ("model" to JsonPrimitive(sent)))
    }
}
