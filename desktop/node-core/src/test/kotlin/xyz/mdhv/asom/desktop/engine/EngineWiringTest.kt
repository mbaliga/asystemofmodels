package xyz.mdhv.asom.desktop.engine

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.contract.AsomErrorCode
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.engine.EngineLoadException
import xyz.mdhv.asom.engine.EngineRuntime
import xyz.mdhv.asom.engine.EngineUnavailable
import xyz.mdhv.asom.engine.LoadedNative
import xyz.mdhv.asom.engine.ModelHandle

/** A runtime that reports a backend and version and loads nothing (no native library is needed). */
class FakeRuntime : EngineRuntime {
    override fun load(weights: File, nCtx: Int, nThreads: Int, nGpuLayers: Int): ModelHandle = throw EngineLoadException("fake runtime loads nothing")
    override fun backendInfo(): String = "backends=CPU,Metal;features=NEON=1;version=fake"
    override fun version(): String = "llama.cpp b12650 0123abc"
}

class EngineWiringTest {
    private val layout = ModelLayout(File(System.getProperty("java.io.tmpdir"), "asom-wiring-test-models"))

    @Test
    fun `the default wiring is NoopEngine and local-only answers LOCAL_ENGINE_ABSENT`() {
        val w = EngineWiring()
        assertFalse(w.engine.hasLocalEngine)
        assertEquals("none", w.backend)
        assertTrue(w.describeLine().startsWith("NoopEngine"))
        val e = assertFailsWith<AsomException> { runBlocking { w.engine.chatCompletion(JsonObject(emptyMap())) } }
        assertEquals(AsomErrorCode.LOCAL_ENGINE_ABSENT, e.code)
    }

    @Test
    fun `detect without a loadable native library wires NoopEngine and keeps the reason`() {
        val w = EngineWiring.detect(layout, loader = { throw EngineUnavailable("no native engine for linux-x86_64 in this build") })
        assertFalse(w.engine.hasLocalEngine)
        assertEquals("none", w.backend)
        assertEquals("no native engine for linux-x86_64 in this build", w.unavailableReason)
        assertTrue(w.describeLine().startsWith("NoopEngine"))
    }

    @Test
    fun `detect with a loaded native library wires a real engine that reports its commit and backend`() {
        val w = EngineWiring.detect(
            layout,
            loader = { LoadedNative(null, null, "backends=CPU") },
            runtimeFactory = { loader -> loader(); FakeRuntime() },
        )
        assertTrue(w.engine.hasLocalEngine)
        assertEquals(null, w.unavailableReason)
        assertEquals("CPU+Metal", w.backend)
        assertEquals("llama.cpp 0123abc CPU+Metal", w.describeLine())
        assertEquals("0123abc", w.info.engineCommit)
    }

    @Test
    fun `the loader is consulted exactly once by detect and its reason never escapes`() {
        var calls = 0
        EngineWiring.detect(layout, loader = { calls++; throw EngineUnavailable("x") })
        assertEquals(1, calls)
    }

    @Test
    fun `the engine context is the RamRule class context of a desktop (2048)`() {
        assertEquals(2048, EngineWiring.DESKTOP_NCTX)
        assertEquals(RamRule.classNCtx("desktop"), EngineWiring.DESKTOP_NCTX)
    }
}
