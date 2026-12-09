package xyz.mdhv.asom.routing

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.mdhv.asom.catalogue.CatalogueParser
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.contract.Policy

/** S2 local routing laws (roadmap v2; docs/CLIENT_API.md "S2 additive changes" item 8). */
class RouterLocalTest {
    private val catalogue = CatalogueParser.parse(File("../../fixtures/catalogue.v1.json").readText())
    private var keyed: Set<String> = setOf("openrouter", "groq")
    private var installed: Set<String> = emptySet()
    private var default: String? = null
    private var engine = true

    private fun router(withDefault: Boolean = true) = Router(
        catalogue = { catalogue },
        keys = { it in keyed },
        latency = LatencyTracker(),
        cooldowns = CooldownRegistry(),
        hasLocalEngine = engine,
        localModels = { installed },
        localDefault = if (withDefault) ({ default }) else ({ installed.firstOrNull() }),
    )

    private fun plan(model: String, policy: Policy? = null) = router().plan(RouteQuery(model, policyHeader = policy))

    @Test
    fun `no engine local-only stays LOCAL_ENGINE_ABSENT even if models are listed`() {
        engine = false; installed = setOf("qwen3-0.6b")
        for (q in listOf("local-only", "qwen3-0.6b")) {
            val ex = assertFailsWith<AsomException> { plan(q, Policy.LOCAL_ONLY) }
            assertEquals(AsomErrorCode.LOCAL_ENGINE_ABSENT, ex.code)
        }
    }

    @Test
    fun `no engine ignores installed ids for ordinary routing`() {
        engine = false; installed = setOf("qwen3-0.6b")
        val ex = assertFailsWith<AsomException> { plan("qwen3-0.6b") }
        assertEquals(AsomErrorCode.MODEL_UNKNOWN, ex.code)
    }

    @Test
    fun `engine present nothing installed is MODEL_UNKNOWN not installed locally`() {
        val ex = assertFailsWith<AsomException> { plan("local-only") }
        assertEquals(AsomErrorCode.MODEL_UNKNOWN, ex.code)
        assertEquals("model not installed locally", ex.message)
    }

    @Test
    fun `engine present concrete id not installed is MODEL_UNKNOWN`() {
        installed = setOf("qwen3-0.6b")
        val ex = assertFailsWith<AsomException> { plan("qwen3-4b", Policy.LOCAL_ONLY) }
        assertEquals(AsomErrorCode.MODEL_UNKNOWN, ex.code)
    }

    @Test
    fun `virtual local-only picks the default model`() {
        installed = setOf("a", "b"); default = "b"
        val p = plan("local-only")
        assertEquals(listOf("b"), p.map { it.modelId })
        assertTrue(p.single().isLocal)
        assertEquals(Candidate.LOCAL_PROVIDER_ID, p.single().provider.id)
    }

    @Test
    fun `virtual local-only with a default that is not installed is MODEL_UNKNOWN`() {
        installed = setOf("a"); default = "zzz"
        assertFailsWith<AsomException> { plan("local-only") }
        default = null
        assertFailsWith<AsomException> { plan("local-only") }
    }

    @Test
    fun `default fallback is the first installed`() {
        installed = linkedSetOf("first", "second")
        assertEquals("first", router(withDefault = false).plan(RouteQuery("local-only")).single().modelId)
    }

    @Test
    fun `concrete installed id with local-only is local`() {
        installed = setOf("qwen3-0.6b", "x")
        assertEquals("qwen3-0.6b", plan("qwen3-0.6b", Policy.LOCAL_ONLY).single().modelId)
    }

    @Test
    fun `installed id listed by no keyed provider is local under any policy`() {
        installed = setOf("qwen3-0.6b")
        for (pol in listOf(null, Policy.CHEAPEST, Policy.FASTEST, Policy.AUTO, Policy.BEST_REASONING)) {
            val p = plan("qwen3-0.6b", pol)
            assertTrue(p.single().isLocal, "policy $pol")
        }
    }

    @Test
    fun `installed id listed by a keyed provider follows normal policy, local-only forces local`() {
        installed = setOf("llama-3.3-70b")
        val cloud = plan("llama-3.3-70b", Policy.CHEAPEST)
        assertTrue(cloud.none { it.isLocal })
        assertTrue(cloud.isNotEmpty())
        assertTrue(plan("llama-3.3-70b", Policy.LOCAL_ONLY).single().isLocal)
    }

    @Test
    fun `installed id listed only by an UNKEYED provider is local`() {
        installed = setOf("llama-3.3-70b"); keyed = emptySet()
        assertTrue(plan("llama-3.3-70b").single().isLocal)
    }

    @Test
    fun `virtual cloud policies are unchanged by the engine`() {
        installed = setOf("qwen3-0.6b")
        val p = plan("cheapest")
        assertFalse(p.any { it.isLocal })
    }

    @Test
    fun `a local candidate has no pricing`() {
        installed = setOf("m")
        assertEquals(null, plan("m").single().pricing)
    }
}
