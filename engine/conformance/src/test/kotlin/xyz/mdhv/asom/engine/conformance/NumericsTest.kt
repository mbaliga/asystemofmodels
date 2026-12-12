package xyz.mdhv.asom.engine.conformance

import java.io.File
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * SELF-ORACLED numerics (ARCHITECTURE 5.1): the mean negative log-likelihood of engine/conformance/nll.txt under a tiny
 * model must be finite and below ln(n_vocab), the loss of a uniform guess. No other implementation is the oracle, so this
 * proves "the logits are sane", not agreement with any reference.
 *
 * nll.txt is the opening of Chapter 1 of "Moby Dick" (Herman Melville, public domain), Project Gutenberg #2701,
 * header removed; see nll.SOURCE.txt next to it.
 */
class NumericsTest {
    @Test
    fun `NLL of the pinned public-domain text is finite and below ln vocab`() = runBlocking {
        val text = File(System.getProperty("asom.conformance.dir") ?: "engine/conformance", "nll.txt").readText(Charsets.UTF_8)
        assertTrue(text.toByteArray(Charsets.UTF_8).size in 1500..3000, "nll.txt should be about 2 KB")
        for (model in listOf("stories260k", "stories15m")) {
            Support.requireModel(model)
            val engine = Support.engine(2048)
            val (nll, tokens, nVocab) = engine.withHandle(model) { h ->
                val r = h.nll(text)
                Triple(r.meanNll, r.tokens, h.info.nVocab)
            }
            val bound = ln(nVocab.toDouble())
            println("NLL $model (self-oracled, E4 VIRTUALIZED - NOT DEVICE EVIDENCE): ${"%.4f".format(nll)} nats/token over $tokens tokens; ln(n_vocab=$nVocab) = ${"%.4f".format(bound)}")
            assertTrue(nll.isFinite(), "$model: NLL is not finite: $nll")
            assertTrue(tokens > 100, "$model: only $tokens tokens scored")
            assertTrue(nll > 0.0 && nll < bound, "$model: NLL $nll is not in (0, ln(n_vocab)=$bound)")
            engine.close()
        }
    }
}
