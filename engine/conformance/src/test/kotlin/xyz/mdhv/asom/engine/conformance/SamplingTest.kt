package xyz.mdhv.asom.engine.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import xyz.mdhv.asom.inference.LocalEngine

/** Sampling and stop-string behaviour of the native layer on stories15m (E4, VIRTUALIZED - NOT DEVICE EVIDENCE). */
class SamplingTest {
    private fun req(build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
        buildJsonObject {
            put("model", "stories15m")
            put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "Once upon a time there was a little") }) })
            build()
        }

    private fun text(r: JsonObject) = ((r["choices"] as JsonArray)[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content)
    private fun finish(r: JsonObject) = ((r["choices"] as JsonArray)[0].jsonObject["finish_reason"]!!.jsonPrimitive.content)

    private suspend fun gen(e: LocalEngine, build: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = e.chatCompletion(req(build))

    @Test
    fun `default sampling, seeded sampling and stop strings`() = runBlocking {
        Support.requireModel("stories15m")
        val engine = Support.engine(2048)

        // Defaults (temperature 0.8, top_p 1, random seed) produce text.
        val d = gen(engine) { put("max_tokens", 24) }
        println("default sampling: ${text(d).replace('\n', ' ')}")
        assertTrue(text(d).isNotBlank())

        // The same seed at a non-zero temperature (with top_p) gives the same text.
        val a = gen(engine) { put("max_tokens", 32); put("temperature", 0.9); put("top_p", 0.9); put("seed", 1234) }
        val b = gen(engine) { put("max_tokens", 32); put("temperature", 0.9); put("top_p", 0.9); put("seed", 1234) }
        val c = gen(engine) { put("max_tokens", 32); put("temperature", 0.9); put("top_p", 0.9); put("seed", 99) }
        println("seed 1234: ${text(a).replace('\n', ' ')}")
        println("seed 99:   ${text(c).replace('\n', ' ')}")
        assertEquals(text(a), text(b), "same seed, same text")
        assertNotEquals(text(a), text(c), "different seeds should differ for a 32-token sample")

        // A stop string cuts the output at its first occurrence, is not emitted, and the reply finishes with "stop".
        val full = gen(engine) { put("max_tokens", 48); put("temperature", 0.0) }
        val fullText = text(full)
        assertEquals("length", finish(full))
        val words = fullText.split(' ').filter { it.length >= 3 }
        val stopWord = words[3]
        val cut = gen(engine) { put("max_tokens", 48); put("temperature", 0.0); put("stop", buildJsonArray { add(JsonPrimitive(stopWord)) }) }
        println("stop='$stopWord': ${text(cut).replace('\n', ' ')}")
        assertEquals(fullText.substring(0, fullText.indexOf(stopWord)), text(cut), "text before the first occurrence, stop string withheld")
        assertEquals("stop", finish(cut))
        engine.close()
    }
}
