package xyz.mdhv.asom.engine.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import xyz.mdhv.asom.engine.NativeLoader
import xyz.mdhv.asom.inference.conformance.CheckResult
import xyz.mdhv.asom.inference.conformance.CheckStatus
import xyz.mdhv.asom.inference.conformance.ConformanceOptions
import xyz.mdhv.asom.inference.conformance.EngineConformance

/** EngineConformance (s2-foundation) against the real LlamaLocalEngine. E4: VIRTUALIZED - NOT DEVICE EVIDENCE. */
class EngineConformanceNativeTest {

    private fun report(model: String, results: List<CheckResult>) {
        println("---- EngineConformance $model (E4, VIRTUALIZED - NOT DEVICE EVIDENCE) ----")
        println("backend: " + NativeLoader.ensureLoaded().backendInfo)
        results.forEach { println("  %-4s %-8s %6d ms  %s".format(it.id, it.status, it.millis, it.detail)) }
    }

    private fun expect(results: List<CheckResult>, pass: Set<String>, skipped: Set<String>) {
        val byId = results.associateBy { it.id }
        pass.forEach { assertEquals(CheckStatus.PASS, byId.getValue(it).status, "$it: ${byId.getValue(it).detail}") }
        skipped.forEach { assertEquals(CheckStatus.SKIPPED, byId.getValue(it).status, "$it: ${byId.getValue(it).detail}") }
        assertEquals(EngineConformance.ALL_IDS.toSet(), byId.keys)
    }

    @Test
    fun `stories260k passes C1 C2 C3 C4a C5 C7`() = runBlocking {
        Support.requireModel("stories260k")
        val engine = Support.engine(2048)
        val overflow = Support.engine(128)
        val results = EngineConformance.run(engine, "stories260k", ConformanceOptions(overflowEngine = overflow))
        report("stories260k", results)
        expect(results, pass = setOf("C1", "C2", "C3", "C4a", "C5", "C7"), skipped = setOf("C4b", "C6"))
        engine.close()
        overflow.close()
    }

    @Test
    fun `stories15m passes C2 and C4b with a prompt of at least 1500 tokens`() = runBlocking {
        Support.requireModel("stories15m")
        val engine = Support.engine(2048)
        val long = Support.longPrompt(1700)
        // Prove the long prompt really is >= 1500 tokens (and fits nCtx 2048) before using it for C4b.
        val probe = engine.chatCompletion(buildJsonObject {
            put("model", "stories15m")
            put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", long) }) })
            put("max_tokens", 1)
            put("temperature", 0.0)
        })
        val promptTokens = probe["usage"]!!.jsonObject["prompt_tokens"]!!.jsonPrimitive.content.toInt()
        println("C4b prompt: $promptTokens tokens (nCtx 2048)")
        assertTrue(promptTokens in 1500..2047, "long prompt is $promptTokens tokens")

        val results = EngineConformance.run(engine, "stories15m", ConformanceOptions(longPrompt = long))
        report("stories15m", results)
        expect(results, pass = setOf("C1", "C2", "C3", "C4a", "C4b", "C7"), skipped = setOf("C5", "C6"))
        // Whether the cancel landed INSIDE llama_decode is proven by PrefillCancelTest (native stats abortedInPrefill).
        engine.close()
    }

    @Test
    fun `SmolLM2 360M instruct passes C6 when asom ci instruct is true`() = runBlocking {
        if (!Support.instruct()) {
            println("C6 skipped: -Pasom.ci.instruct=true not given")
            return@runBlocking
        }
        Support.requireModel("smollm2-360m-instruct-q8")
        val engine = Support.engine(2048)
        val results = EngineConformance.run(engine, "smollm2-360m-instruct-q8", ConformanceOptions(instruct = true))
        report("smollm2-360m-instruct-q8", results)
        val byId = results.associateBy { it.id }
        listOf("C1", "C2", "C3", "C4a", "C6", "C7").forEach { assertEquals(CheckStatus.PASS, byId.getValue(it).status, "$it: ${byId.getValue(it).detail}") }
        engine.close()
    }
}
