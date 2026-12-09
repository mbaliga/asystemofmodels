package xyz.mdhv.asom.models

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.first
import xyz.mdhv.asom.inference.conformance.CheckResult

class VerifyRunsTest {
    @Test
    fun aRunOutlivesItsCallerAndASecondStartWhileRunningIsIgnored() = runBlocking {
        val runs = VerifyRuns(CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val result = emptyList<CheckResult>()
        runs.start("m") { calls++; gate.await(); result }
        runs.start("m") { calls++; result }
        assertTrue("m" in runs.running.value)
        gate.complete(Unit)
        withTimeout(5_000) { runs.results.first { "m" in it } }
        withTimeout(5_000) { runs.running.first { "m" !in it } }
        assertEquals(1, calls)
        assertEquals(result, runs.results.value["m"])
    }

    @Test
    fun aFailedRunClearsRunningAndKeepsNoResult() = runBlocking {
        val runs = VerifyRuns(CoroutineScope(SupervisorJob() + Dispatchers.Default))
        runs.start("m") { error("engine failed") }
        withTimeout(5_000) { runs.running.first { "m" !in it } }
        assertTrue("m" !in runs.results.value)
        assertEquals("engine failed", runs.errors.value["m"])
    }
}
