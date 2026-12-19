package xyz.mdhv.asom.meshrouter

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.inference.EngineOccupancy
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink

/** A serving engine that counts every call and holds ONE loaded model (the LRU-of-one of `LlamaLocalEngine`). If anything touched it, [calls] or [loaded] would show it. */
private class ServingEngine : LocalEngine {
    override val hasLocalEngine = true
    val calls = AtomicInteger()
    @Volatile var loaded: String? = "served-model"

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject {
        calls.incrementAndGet()
        loaded = rawRequest["model"]?.jsonPrimitive?.content
        return rawRequest
    }

    override fun occupancy() = EngineOccupancy(0, false, loaded, null)
}

private class AdvisorOnlyEngine(val reply: String, val hang: Boolean = false) : LocalEngine {
    override val hasLocalEngine = true
    val requests = java.util.concurrent.CopyOnWriteArrayList<JsonObject>()

    override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject {
        requests += rawRequest
        if (hang) awaitCancellation()
        return buildJsonObject {
            put("choices", buildJsonArray { add(buildJsonObject { put("message", buildJsonObject { put("role", "assistant"); put("content", reply) }) }) })
        }
    }
}

class AdvisorTest {
    private val rows = java.util.concurrent.CopyOnWriteArrayList<RouteRecord>()
    private val sink = MeshLedgerSink { rows += it }

    private fun input() = AdvisorInput(
        "adv",
        listOf(
            AdvisorCandidate('A', 0, Bands.ms(4_200), Bands.ms(0), Bands.ratio(900)),
            AdvisorCandidate('B', 1, Bands.ms(4_900), Bands.ms(1_200), Bands.ratio(null)),
        ),
    )

    @Test fun `the advisor runs on its own engine instance and the serving engine is never touched`() = runBlocking {
        val serving = ServingEngine()
        val before = serving.occupancy()
        val advisorEngine = AdvisorOnlyEngine("PREFER B")
        val eng = AdvisorEngine.dedicated(serving, { true }) { advisorEngine }
        val adv = LocalModelAdvisor(eng, "adv-model", sink)
        val r = adv.advise(input())
        assertEquals(AdvisorReply.Text("PREFER B"), r)
        assertEquals(0, serving.calls.get(), "the advisor never queues on the serving engine")
        assertEquals(before, serving.occupancy(), "the served model was never evicted or reloaded for advice")
        assertEquals("served-model", serving.occupancy().loadedModelId)
        assertEquals(1, advisorEngine.requests.size)
        // the run is a local run: egress local, callerPkg asom:advisor, no content in the row
        val row = rows.single()
        assertEquals(Egress.LOCAL, row.egress)
        assertEquals("asom:advisor", row.callerPkg)
        assertEquals(0, row.bytesOut)
        assertNull(row.requestId)
    }

    @Test fun `an advisor engine that is the serving engine is refused, and so is one past the RAM guard`() {
        val serving = ServingEngine()
        assertNull(AdvisorEngine.dedicated(serving, { true }) { serving }.engine(), "the same instance is never a dedicated one")
        val built = AtomicInteger()
        assertNull(AdvisorEngine.dedicated(serving, { false }) { built.incrementAndGet(); AdvisorOnlyEngine("x") }.engine())
        assertEquals(0, built.get(), "the factory is not even called past the RAM guard")
        assertNotNull(AdvisorEngine.dedicated(serving, { true }) { AdvisorOnlyEngine("x") }.engine())
        assertNull(AdvisorEngine.NONE.engine())
    }

    @Test fun `an advisor with no engine answers unavailable without a ledger row`() = runBlocking {
        val r = LocalModelAdvisor(AdvisorEngine.NONE, "m", sink).advise(input())
        assertEquals(AdvisorReply.Unavailable, r)
        assertTrue(rows.isEmpty())
    }

    @Test fun `the request is temperature 0, max_tokens 24, and the prompt holds letters and bands only`() = runBlocking {
        val e = AdvisorOnlyEngine("PREFER A")
        LocalModelAdvisor(AdvisorEngine.dedicated(ServingEngine(), { true }) { e }, "adv-model", sink).advise(input())
        val req = e.requests.single()
        assertEquals("0", req["temperature"]!!.jsonPrimitive.content)
        assertEquals("24", req["max_tokens"]!!.jsonPrimitive.content)
        assertEquals("adv-model", req["model"]!!.jsonPrimitive.content)
        val prompt = req["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content
        assertTrue(prompt.contains("A reach=0 finish=<=5s queue=<=0.5s seen=9/10"), prompt)
        assertTrue(prompt.contains("B reach=1 finish=<=5s queue=<=2s seen=?"), prompt)
        // no node id, alias, app, package, prompt text or key can be in the template: every line is a letter and banded numbers
        val body = prompt.lines().filter { Regex("^[A-H] reach=").containsMatchIn(it) }
        assertEquals(2, body.size)
        assertTrue(body.all { Regex("^[A-H] reach=[012] finish=(<=[0-9.]+s|>600s|\\?) queue=(<=[0-9.]+s|>600s|\\?) seen=([0-9]+/10|\\?)$").matches(it) }, body.toString())
        assertEquals(LocalModelAdvisor.template(input()), prompt, "a fixed template")
    }

    @Test fun `a hung advisor times out`() = runBlocking {
        val e = AdvisorOnlyEngine("x", hang = true)
        val r = LocalModelAdvisor(AdvisorEngine.dedicated(ServingEngine(), { true }) { e }, "m", sink, timeoutMs = 50).advise(input())
        assertEquals(AdvisorReply.Timeout, r)
        assertEquals(408, rows.single().status)
    }

    @Test fun `the reply grammar accepts exactly the strict form`() {
        for (ok in listOf("PREFER A", "PREFER A,B,C,D,E,F,G,H", "PREFER B KICK A", "PREFER B KICK NONE", "PREFER A,B KICK C,D,A,B")) assertTrue(AdviceBounds.REPLY.matches(ok), ok)
        for (bad in listOf("", "prefer A", "PREFER", "PREFER I", "PREFER A,", "PREFER A,B,C,D,E,F,G,H,A", "PREFER A KICK", "PREFER A KICK A,B,C,D,E", "PREFER A KICK none", " PREFER A", "PREFER A ", "PREFER A\nKICK NONE", "PREFER  A")) assertFalse(AdviceBounds.REPLY.matches(bad), "'$bad'")
    }

    @Test fun `bands round up and never reveal an exact number`() {
        assertEquals("<=0.5s", Bands.ms(0)); assertEquals("<=0.5s", Bands.ms(500)); assertEquals("<=1s", Bands.ms(501)); assertEquals("<=60s", Bands.ms(59_999)); assertEquals(">600s", Bands.ms(600_001))
        assertEquals("?", Bands.ratio(null)); assertEquals("0/10", Bands.ratio(99)); assertEquals("9/10", Bands.ratio(999)); assertEquals("10/10", Bands.ratio(5_000))
    }

    @Test fun `the trigger fires on a close top two or a low observed ratio, at most once per 30 s`() {
        val cfg = MeshConfig()
        fun att(id: String, total: Long) = PlannedAttempt(Tier.PEER, id, W.file(), null, Estimate.ZERO.copy(totalMs = total), ScoreBreakdown(total, 0, 0, 0, 0, 0), true, false, "r", Freshness.FRESH, ClaimState.CORROBORATED)
        val near = MeshPlan(listOf(att("a", 4_000), att("b", 4_900)), emptyList(), CapDelta())
        val far = MeshPlan(listOf(att("a", 4_000), att("b", 9_000)), emptyList(), CapDelta())
        assertTrue(AdviceTrigger.shouldAsk(near, 100_000, null, emptyMap(), cfg))
        assertFalse(AdviceTrigger.shouldAsk(far, 100_000, null, emptyMap(), cfg))
        assertTrue(AdviceTrigger.shouldAsk(far, 100_000, null, mapOf("a" to 599L), cfg), "observed/claimed below 60%")
        assertFalse(AdviceTrigger.shouldAsk(far, 100_000, null, mapOf("a" to 600L), cfg))
        assertFalse(AdviceTrigger.shouldAsk(near, 100_000, 80_000, emptyMap(), cfg), "once per 30 s")
        assertTrue(AdviceTrigger.shouldAsk(near, 110_000, 80_000, emptyMap(), cfg))
        assertFalse(AdviceTrigger.shouldAsk(MeshPlan(listOf(att("a", 4_000)), emptyList(), CapDelta()), 100_000, null, emptyMap(), cfg), "one sovereign candidate has nothing to rank")
    }
}

private typealias Freshness = xyz.mdhv.asom.mesh.policy.Freshness
