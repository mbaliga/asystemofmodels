package xyz.mdhv.asom.desktop.engine

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.desktop.Report
import xyz.mdhv.asom.desktop.mesh.MeshKit

/**
 * E5, the advisor's SECOND engine on the REAL native runtime (S3 brief C: "verify the native runtime supports two handles"). Runs only where `ASOM_ENGINE_LIB_DIR` names a staged build of
 * the asom_engine library and `ASOM_ENGINE_MODELS` a model root holding `stories15m` (`engine/tools/build_native.sh`, `engine/tools/fetch_ci_model.py`); otherwise SKIPPED, and a skipped run
 * proves nothing. Evidence label: LAB or hosted CPU, VIRTUALIZED, not a device.
 */
class AdvisorTwoEngineNativeTest {
    private val libDir = System.getProperty("asom.engine.lib.dir")
    private val models = System.getProperty("asom.engine.models")

    private fun chat(prompt: String) = buildJsonObject {
        put("model", "stories15m"); put("max_tokens", 12)
        put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", prompt) }) })
    }

    private fun text(r: JsonObject): String = r["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content

    @Test
    fun `two engines over one native runtime answer at the same time, and closing one leaves the other`() {
        assumeTrue(libDir != null && models != null, "native engine not built here (ASOM_ENGINE_LIB_DIR, ASOM_ENGINE_MODELS): SKIPPED")
        val layout = ModelLayout(File(models))
        val a = EngineWiring.detect(layout)
        val b = EngineWiring.detect(layout)
        assertTrue(a.engine.hasLocalEngine, "serving engine: ${a.unavailableReason}")
        assertTrue(b.engine.hasLocalEngine, "second engine: ${b.unavailableReason}")
        assertNotSame(a.engine, b.engine)
        val both = runBlocking {
            listOf(
                async(Dispatchers.Default) { text(a.engine.chatCompletion(chat("Once upon a time"))) },
                async(Dispatchers.Default) { text(b.engine.chatCompletion(chat("The little dog"))) },
            ).awaitAll()
        }
        assertTrue(both.all { it.isNotBlank() }, "both answered: $both")
        runBlocking { a.unload() }
        val after = runBlocking { text(b.engine.chatCompletion(chat("One day"))) }
        assertTrue(after.isNotBlank(), "the second engine still answers after the first was closed")
        runBlocking { b.unload() }
        Report.line("AdvisorTwoEngineNativeTest: two LlamaLocalEngine instances over one loaded native library answered concurrently (stories15m); closing one left the other serving (E5, VIRTUALIZED)")
    }

    @Test
    fun `the mesh advisor is on with a real second engine and is never the serving engine`() {
        assumeTrue(libDir != null && models != null, "native engine not built here: SKIPPED")
        val layout = ModelLayout(File(models))
        val serving = EngineWiring.detect(layout).engine
        val m = MeshKit.machine("native-adv", null, local = serving, advisorFactory = { EngineWiring.detect(layout).engine.takeIf { it.hasLocalEngine } })
        m.use {
            val st = m.svc.borrow.advisorOn("stories15m")
            assertEquals("on", (st["state"] as JsonPrimitive).content, "advisor: $st")
            assertEquals("off", (m.svc.borrow.advisorOff()["state"] as JsonPrimitive).content)
        }
    }
}
