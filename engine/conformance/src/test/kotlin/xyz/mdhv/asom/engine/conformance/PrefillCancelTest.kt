package xyz.mdhv.asom.engine.conformance

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The abort callback (llama_set_abort_callback) is what interrupts llama_decode during a long prompt prefill.
 * EngineConformance C4b proves "cancel within 1 s"; this test proves the cancel really landed INSIDE the prefill:
 * cancelled a few ms after submit, the native stats say abortedInPrefill=true and no token was generated.
 */
class PrefillCancelTest {
    @Test
    fun `a cancel a few ms after submit interrupts the prefill and frees the queue`() = runBlocking {
        Support.requireModel("stories15m")
        val engine = Support.engine(2048)
        val long = Support.longPrompt(1900)
        val req = buildJsonObject {
            put("model", "stories15m")
            put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", long) }) })
            put("max_tokens", 64)
            put("temperature", 0.0)
            put("stream", true)
        }
        var hits = 0
        val log = mutableListOf<String>()
        for (delayMs in listOf(2L, 5L, 10L, 20L, 40L)) {
            var gotChunk = false
            val job = launch(Dispatchers.Default) { engine.streamChatCompletion(req).collect { gotChunk = true } }
            delay(delayMs)
            val t0 = System.nanoTime()
            job.cancelAndJoin()
            val cancelMs = (System.nanoTime() - t0) / 1_000_000
            val st = engine.withHandle("stories15m") { it.stats() }
            log += "cancel@${delayMs}ms -> joined in ${cancelMs} ms, abortedInPrefill=${st.abortedInPrefill}, genTokens=${st.genTokens}, gotChunk=$gotChunk"
            assertTrue(cancelMs < 1000, "cancel took $cancelMs ms")
            if (st.abortedInPrefill) {
                hits++
                assertEquals(0, st.genTokens, "a prefill abort generated tokens")
                assertTrue(!gotChunk)
            }
            // The queue is free: a short request completes straight away.
            withTimeout(5000) {
                engine.chatCompletion(buildJsonObject {
                    put("model", "stories15m")
                    put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", "Once upon a time") }) })
                    put("max_tokens", 4); put("temperature", 0.0)
                })
            }
        }
        println("---- prefill cancel (E4, VIRTUALIZED - NOT DEVICE EVIDENCE) ----")
        log.forEach { println("  $it") }
        println("  aborted inside prefill in $hits of 5 attempts")
        assertTrue(hits >= 1, "no attempt was cancelled inside the prefill: the abort callback is not interrupting llama_decode")
        engine.close()
    }
}
