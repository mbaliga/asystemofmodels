package xyz.mdhv.asom.inference.conformance

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.inference.LocalEngine

enum class CheckStatus { PASS, FAIL, SKIPPED, ABSENT }

data class CheckResult(val id: String, val status: CheckStatus, val detail: String, val millis: Long)

/**
 * @param instruct run C6 (an instruction-tuned model that can answer "2+3").
 * @param overflowEngine a second engine instance with nCtx 128, loaded with the same model (C5).
 * @param overflowModelId model id on [overflowEngine]; defaults to the run's model id.
 * @param longPrompt a prompt of >= 1500 tokens, run against an nCtx 2048 engine (C4b).
 */
data class ConformanceOptions(
    val instruct: Boolean = false,
    val overflowEngine: LocalEngine? = null,
    val overflowModelId: String? = null,
    val longPrompt: String? = null,
    val cancelBudgetMs: Long = 1000,
    val stepTimeoutMs: Long = 120_000,
)

/**
 * Host-runnable engine conformance (S2). Plain Kotlin, no test framework, so the same suite runs from
 * JVM tests, a desktop smoke command and the one-click "Verified on this device" step.
 */
object EngineConformance {

    suspend fun run(engine: LocalEngine, modelId: String, options: ConformanceOptions = ConformanceOptions()): List<CheckResult> {
        if (!engine.hasLocalEngine) {
            return ALL_IDS.map { CheckResult(it, CheckStatus.ABSENT, "no local engine present", 0) }
        }
        val out = mutableListOf<CheckResult>()
        val installed = timed("C1") {
            if (engine.installedModels().any { it.id == modelId }) PASS("model '$modelId' installed")
            else FAIL("model '$modelId' is not installed; installed=${engine.installedModels().map { it.id }}")
        }
        out += installed
        if (installed.status != CheckStatus.PASS) {
            out += ALL_IDS.drop(1).map { CheckResult(it, CheckStatus.SKIPPED, "model not installed", 0) }
            return out
        }
        out += timed("C2") {
            val r = engine.chatCompletion(req(modelId, "Say hello.", maxTokens = 16, temperature = 0.0))
            val text = content(r)
            if (text.isNotEmpty()) PASS("16-token greedy reply: ${text.take(40).replace('\n', ' ')}") else FAIL("empty content")
        }
        out += timed("C3") {
            val a = content(engine.chatCompletion(req(modelId, "Count slowly.", 32, 0.0, seed = 42)))
            val b = content(engine.chatCompletion(req(modelId, "Count slowly.", 32, 0.0, seed = 42)))
            if (a.isEmpty()) FAIL("empty content")
            else if (a == b) PASS("two greedy runs byte-equal (${a.length} chars)") else FAIL("runs differ: '${a.take(40)}' vs '${b.take(40)}'")
        }
        out += cancelDuringGeneration(engine, modelId, options)
        out += cancelDuringPrefill(engine, modelId, options)
        out += overflow(modelId, options)
        out += if (options.instruct) {
            timed("C6") {
                val t = content(engine.chatCompletion(req(modelId, "What is 2+3? Reply with only the number.", 16, 0.0)))
                if ("5" in t) PASS("reply contains 5: '${t.take(40)}'") else FAIL("reply does not contain 5: '${t.take(60)}'")
            }
        } else {
            CheckResult("C6", CheckStatus.SKIPPED, "not an instruct model", 0)
        }
        out += timed("C7") { speed(engine, modelId) }
        return out
    }

    val ALL_IDS = listOf("C1", "C2", "C3", "C4a", "C4b", "C5", "C6", "C7")

    // ------------------------------------------------------------------ checks

    private suspend fun cancelDuringGeneration(engine: LocalEngine, modelId: String, o: ConformanceOptions) = timed("C4a") {
        var cancelMs = 0L
        coroutineScope {
            val firstChunk = CompletableDeferred<Unit>()
            val job = launch {
                engine.streamChatCompletion(req(modelId, "Write a long story.", maxTokens = 512, temperature = 0.0, stream = true))
                    .collect { firstChunk.complete(Unit) }
            }
            withTimeout(o.stepTimeoutMs) { firstChunk.await() }
            val t0 = System.nanoTime()
            job.cancelAndJoin()
            cancelMs = (System.nanoTime() - t0) / 1_000_000
        }
        if (cancelMs > o.cancelBudgetMs) return@timed FAIL("cancel took $cancelMs ms (budget ${o.cancelBudgetMs})")
        val next = content(engine.chatCompletion(req(modelId, "Say hi.", 8, 0.0)))
        if (next.isEmpty()) FAIL("next request after cancel returned empty content") else PASS("cancelled in $cancelMs ms; next request ok")
    }

    private suspend fun cancelDuringPrefill(engine: LocalEngine, modelId: String, o: ConformanceOptions): CheckResult {
        val prompt = o.longPrompt ?: return CheckResult("C4b", CheckStatus.SKIPPED, "no longPrompt supplied", 0)
        return timed("C4b") {
            var gotChunk = false
            var cancelMs = 0L
            coroutineScope {
                val job: Job = launch {
                    engine.streamChatCompletion(req(modelId, prompt, maxTokens = 64, temperature = 0.0, stream = true))
                        .collect { gotChunk = true }
                }
                delay(50)
                val t0 = System.nanoTime()
                job.cancelAndJoin()
                cancelMs = (System.nanoTime() - t0) / 1_000_000
            }
            val where = if (gotChunk) "abortHitPrefill=false (generation had started)" else "abortHitPrefill=true (no token yet)"
            if (cancelMs > o.cancelBudgetMs) FAIL("cancel 50 ms after submit took $cancelMs ms; $where")
            else PASS("cancelled in $cancelMs ms; $where")
        }
    }

    private suspend fun overflow(modelId: String, o: ConformanceOptions): CheckResult {
        val e = o.overflowEngine ?: return CheckResult("C5", CheckStatus.SKIPPED, "no overflowEngine (nCtx 128) supplied", 0)
        val id = o.overflowModelId ?: modelId
        return timed("C5") {
            val big = (1..400).joinToString(" ") { "word$it" }
            try {
                e.chatCompletion(req(id, big, maxTokens = null, temperature = 0.0))
                return@timed FAIL("a >= 200-token prompt on an nCtx 128 engine did not throw CONTEXT_OVERFLOW")
            } catch (ex: AsomException) {
                if (ex.code != AsomErrorCode.CONTEXT_OVERFLOW) return@timed FAIL("expected CONTEXT_OVERFLOW, got ${ex.code}")
            }
            try {
                e.chatCompletion(req(id, "Hi.", maxTokens = 100_000, temperature = 0.0))
                return@timed FAIL("prompt + max_tokens > n_ctx did not throw CONTEXT_OVERFLOW")
            } catch (ex: AsomException) {
                if (ex.code != AsomErrorCode.CONTEXT_OVERFLOW) return@timed FAIL("expected CONTEXT_OVERFLOW for max_tokens, got ${ex.code}")
            }
            val ok = e.chatCompletion(req(id, "Hi.", maxTokens = null, temperature = 0.0))
            val fr = ok["choices"]?.let { (it as JsonArray).firstOrNull()?.jsonObject?.get("finish_reason")?.jsonPrimitive?.contentOrNull }
            if (fr == "length" || fr == "stop") PASS("overflow typed; short prompt without max_tokens ended with finish_reason=$fr")
            else FAIL("short prompt without max_tokens: finish_reason=$fr")
        }
    }

    private suspend fun speed(engine: LocalEngine, modelId: String): Outcome {
        val t0 = System.nanoTime()
        var ttft = -1L
        var chunks = 0
        var usageTokens: Int? = null
        engine.streamChatCompletion(req(modelId, "Tell me about the sea.", 32, 0.0, stream = true, includeUsage = true)).collect { c ->
            if (ttft < 0) ttft = (System.nanoTime() - t0) / 1_000_000
            chunks++
            c["usage"]?.let { u -> (u as? JsonObject)?.get("completion_tokens")?.jsonPrimitive?.intOrNull?.let { usageTokens = it } }
        }
        val totalMs = (System.nanoTime() - t0) / 1_000_000
        if (chunks == 0) return FAIL("stream produced no chunks")
        val tokens = usageTokens ?: chunks
        val genMs = (totalMs - ttft).coerceAtLeast(1)
        val tps = tokens * 1000.0 / (if (tokens > 1) genMs else totalMs.coerceAtLeast(1))
        return PASS("ttftMs=$ttft tokPerSec=${"%.1f".format(tps)} tokens=$tokens")
    }

    // ----------------------------------------------------------------- helpers

    private class Outcome(val status: CheckStatus, val detail: String)

    private fun PASS(d: String) = Outcome(CheckStatus.PASS, d)
    private fun FAIL(d: String) = Outcome(CheckStatus.FAIL, d)

    private suspend fun timed(id: String, block: suspend () -> Outcome): CheckResult {
        val t0 = System.nanoTime()
        val o = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: AsomException) {
            FAIL("threw ${e.code}: ${e.message}")
        } catch (e: Throwable) {
            FAIL("threw ${e::class.simpleName}: ${e.message}")
        }
        return CheckResult(id, o.status, o.detail, (System.nanoTime() - t0) / 1_000_000)
    }

    private fun content(r: JsonObject): String =
        ((r["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)
            ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()

    private fun req(
        model: String,
        prompt: String,
        maxTokens: Int?,
        temperature: Double,
        seed: Int? = null,
        stream: Boolean = false,
        includeUsage: Boolean = false,
    ): JsonObject = buildJsonObject {
        put("model", model)
        put("messages", buildJsonArray {
            add(buildJsonObject { put("role", "user"); put("content", prompt) })
        })
        if (maxTokens != null) put("max_tokens", maxTokens)
        put("temperature", temperature)
        if (seed != null) put("seed", seed)
        if (stream) {
            put("stream", true)
            if (includeUsage) putJsonObject("stream_options") { put("include_usage", true) }
        }
    }
}
