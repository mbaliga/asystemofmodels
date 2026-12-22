package xyz.mdhv.asom.inference

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.inference.conformance.CheckStatus
import xyz.mdhv.asom.inference.conformance.ConformanceOptions
import xyz.mdhv.asom.inference.conformance.EngineConformance

class EngineConformanceTest {

    private val long = (1..1600).joinToString(" ") { "w$it" }

    @Test
    fun `every check is ABSENT against NoopEngine`() = runBlocking {
        val r = EngineConformance.run(NoopEngine, "anything", ConformanceOptions(instruct = true, longPrompt = long))
        assertEquals(EngineConformance.ALL_IDS, r.map { it.id })
        assertTrue(r.all { it.status == CheckStatus.ABSENT }, r.toString())
    }

    @Test
    fun `a conforming engine passes every check`() = runBlocking {
        val r = EngineConformance.run(
            ScriptedEngine(prefillDelayPerTokenMs = 1), "fake",
            ConformanceOptions(instruct = true, overflowEngine = ScriptedEngine(nCtx = 128), longPrompt = long),
        )
        assertEquals(emptyList(), r.filter { it.status != CheckStatus.PASS }, r.toString())
        assertTrue(r.single { it.id == "C4b" }.detail.contains("abortHitPrefill=true"))
        assertTrue(r.single { it.id == "C7" }.detail.contains("tokPerSec="))
    }

    @Test
    fun `optional checks are SKIPPED without their inputs`() = runBlocking {
        val r = EngineConformance.run(ScriptedEngine(), "fake")
        assertEquals(CheckStatus.SKIPPED, r.single { it.id == "C4b" }.status)
        assertEquals(CheckStatus.SKIPPED, r.single { it.id == "C5" }.status)
        assertEquals(CheckStatus.SKIPPED, r.single { it.id == "C6" }.status)
        assertEquals(CheckStatus.PASS, r.single { it.id == "C2" }.status)
    }

    @Test
    fun `a missing model fails C1 and skips the rest`() = runBlocking {
        val r = EngineConformance.run(ScriptedEngine(), "nope")
        assertEquals(CheckStatus.FAIL, r.first().status)
        assertTrue(r.drop(1).all { it.status == CheckStatus.SKIPPED })
    }

    @Test
    fun `an engine that ignores cancellation fails C4a`() = runBlocking(kotlinx.coroutines.Dispatchers.Default) {
        val r = EngineConformance.run(
            ScriptedEngine(uncancellable = true, tokenDelayMs = 400), "fake",
            ConformanceOptions(cancelBudgetMs = 300),
        )
        assertEquals(CheckStatus.FAIL, r.single { it.id == "C4a" }.status, r.toString())
    }

    @Test
    fun `an engine that does not detect overflow fails C5`() = runBlocking {
        val r = EngineConformance.run(ScriptedEngine(), "fake", ConformanceOptions(overflowEngine = ScriptedEngine(nCtx = 100_000)))
        assertEquals(CheckStatus.FAIL, r.single { it.id == "C5" }.status)
    }

    @Test
    fun `NoopEngine defaults for the new surface`() = runBlocking {
        assertEquals(emptyList(), NoopEngine.installedModels())
        assertEquals(EngineInfo.ABSENT, NoopEngine.describe())
        assertEquals(false, EngineInfo.ABSENT.present)
        val ex = assertFailsWith<AsomException> { NoopEngine.streamChatCompletion(buildJsonObject { }).toList() }
        assertEquals(AsomErrorCode.LOCAL_ENGINE_ABSENT, ex.code)
    }
}
