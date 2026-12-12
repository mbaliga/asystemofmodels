package xyz.mdhv.asom.mesh

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.Settings
import xyz.mdhv.asom.catalogue.CatalogueParser
import xyz.mdhv.asom.inference.EngineInfo
import xyz.mdhv.asom.inference.LocalEngine
import xyz.mdhv.asom.inference.LocalModel
import xyz.mdhv.asom.mesh.session.EngineEvent
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.wire.InferOp
import xyz.mdhv.asom.mesh.wire.Terminal
import xyz.mdhv.asom.ui.DevicesScreen
import xyz.mdhv.asom.ui.LendScreen
import xyz.mdhv.asom.ui.theme.asomTypography

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class MeshAppTest {
    @get:Rule
    val rule = createComposeRule()

    private val ctx get() = RuntimeEnvironment.getApplication()

    @Test
    fun `every mesh setting defaults to off, and so does every app`() {
        val s = Settings(ctx)
        assertFalse(s.meshEnabled); assertFalse(s.lending); assertFalse(s.lendWhileCharging); assertFalse(s.serveWhileLocked); assertFalse(s.ackT9)
        assertFalse(s.overlaySelected); assertFalse(s.advisorOn)
        assertFalse(s.appUsesMesh("com.example.any")); assertFalse(s.appNeverCloud("com.example.any"))
        s.setAppUsesMesh("com.example.a", true)
        assertTrue(s.appUsesMesh("com.example.a")); assertFalse(s.appUsesMesh("com.example.b"))
        s.setAppUsesMesh("com.example.a", false)
        assertFalse(s.appUsesMesh("com.example.a"))
    }

    @Test
    fun `an app's mesh policy needs the global switch AND the app's own toggle`() {
        val s = Settings(ctx)
        // a controller on THIS test's application (ServiceLocator.mesh is a process singleton and would keep an earlier test's preferences)
        val mesh = MeshController(ctx, s, { throw UnsupportedOperationException() }, { FakeEngine(emptyList()) }, { catalogue }, {})
        assertFalse(mesh.appPolicy("com.example.a").meshAllowed)
        s.setAppUsesMesh("com.example.a", true)
        assertFalse("the global switch is still off", mesh.appPolicy("com.example.a").meshAllowed)
        s.meshEnabled = true
        assertTrue(mesh.appPolicy("com.example.a").meshAllowed)
        assertFalse(mesh.appPolicy("com.example.other").meshAllowed)
        assertFalse(mesh.appPolicy("com.example.a").cloudBanned)
        s.setAppNeverCloud("com.example.a", true)
        assertTrue(mesh.appPolicy("com.example.a").cloudBanned)
        s.meshEnabled = false
    }

    @Test
    fun `the server's mesh runtime is off until the mesh is on, so a mesh-off phone takes the S2 path`() {
        ServiceLocator.init(ctx)
        Settings(ctx).meshEnabled = false
        val rt = ServiceLocator.mesh.runtime
        assertFalse(rt.meshOn())
        assertFalse(rt.activeFor("com.example.a"))
        assertNull("no node exists before the first enable", ServiceLocator.mesh.node)
        assertFalse("the advisor is unavailable on a phone with one engine handle", ServiceLocator.mesh.advisorAvailable)
    }

    private fun content(f: @androidx.compose.runtime.Composable () -> Unit) = rule.setContent {
        val c = androidx.compose.ui.platform.LocalContext.current
        androidx.compose.runtime.remember(c) { ServiceLocator.init(c); true }
        MaterialTheme(typography = asomTypography(null)) { f() }
    }

    @Test
    fun `the Devices screen with the switch off shows Amendment 3 and offers nothing else`() {
        content { DevicesScreen() }
        rule.onNodeWithTag("mesh_state").assertTextContains("OFF", substring = true)
        rule.onNodeWithTag("amendment3_copy").assertIsDisplayed().assertTextContains("without you asking", substring = true)
        rule.onNodeWithTag("show_code").assertDoesNotExist()
        rule.onNodeWithTag("scan_code").assertDoesNotExist()
        rule.onNodeWithTag("paste_text").assertDoesNotExist()
        rule.onNodeWithTag("mesh_burst").assertDoesNotExist()
        // turning it on asks first: the consent dialog carries the same text and nothing is created until it is accepted
        rule.onNodeWithTag("mesh_switch").performClick()
        rule.onNodeWithTag("mesh_consent_yes").assertExists()
        assertFalse(Settings(ctx).meshEnabled)
    }

    @Test
    fun `lend gating on screen - everything is off and disabled while the mesh is off, and while charging needs the T9 acknowledgement`() {
        content { LendScreen() }
        rule.onNodeWithTag("lend_mesh_off").assertExists()
        rule.onNodeWithTag("lend_now").assertIsNotEnabled()
        rule.onNodeWithTag("serve_locked").assertIsNotEnabled()
        rule.onNodeWithTag("ack_t9").assertIsNotEnabled()
        rule.onNodeWithTag("lend_charging").assertIsNotEnabled()
        rule.onNodeWithTag("t9_text").assertTextContains("locked", substring = true)
        rule.onNodeWithTag("charging_needs").assertExists()
        rule.onNodeWithTag("lend_state").assertTextContains("Closed", substring = true)
        assertFalse(Settings(ctx).lending); assertFalse(Settings(ctx).lendWhileCharging)
    }

    // ---- the lender's engine

    private class FakeEngine(var installed: List<LocalModel>, val present: Boolean = true) : LocalEngine {
        override val hasLocalEngine get() = present
        override fun installedModels() = installed
        override fun describe() = EngineInfo("fake", "abcdef1", "cpu", present)
        override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject = buildJsonObject {
            put("id", "x"); put("model", rawRequest["model"]!!.let { (it as JsonPrimitive).content }); put("choices", kotlinx.serialization.json.buildJsonArray { })
        }
        override fun streamChatCompletion(rawRequest: JsonObject): Flow<JsonObject> = flowOf(buildJsonObject { put("n", 1) }, buildJsonObject { put("n", 2) })
    }

    private val catalogue by lazy { CatalogueParser.parse(java.io.File("../fixtures/catalogue.v1.json").readText()) }

    @Test
    fun `the lender offers only installed models and serves non-stream JSON and SSE with DONE`() {
        val e = FakeEngine(listOf(LocalModel("tiny", 10, true)))
        val lender = LocalEngineLender({ e }, { catalogue })
        assertNotNull(lender.offered("tiny"))
        assertNull(lender.offered("absent"))
        assertNull(LocalEngineLender({ FakeEngine(emptyList(), present = false) }, { catalogue }).offered("tiny"))

        val run = lender.open(EngineRequest("a1", "tiny", InferOp.CHAT, true, """{"messages":[]}""".toByteArray()))
        val events = ArrayList<EngineEvent>()
        while (true) { val ev = run.next(); events += ev; if (ev is EngineEvent.End) break }
        assertTrue(events.first() is EngineEvent.Head)
        val text = events.filterIsInstance<EngineEvent.Chunk>().joinToString("") { String(it.bytes) }
        assertTrue(text, text.startsWith("data: {") && text.trimEnd().endsWith("data: [DONE]"))
        assertEquals(Terminal.DONE, (events.last() as EngineEvent.End).terminal)

        val run2 = lender.open(EngineRequest("a2", "tiny", InferOp.CHAT, false, """{"messages":[]}""".toByteArray()))
        val ev2 = ArrayList<EngineEvent>()
        while (true) { val x = run2.next(); ev2 += x; if (x is EngineEvent.End) break }
        assertTrue(String(ev2.filterIsInstance<EngineEvent.Chunk>().single().bytes).contains("\"choices\""))
    }

    @Test
    fun `the occupancy decorator counts a running request and returns to idle`() = runBlocking {
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val inner = object : LocalEngine by FakeEngine(listOf(LocalModel("tiny", 10, true))) {
            override suspend fun chatCompletion(rawRequest: JsonObject): JsonObject { gate.await(); return buildJsonObject { } }
        }
        val occ = OccupancyEngine(inner)
        assertFalse(occ.occupancy().running)
        val job = launch(kotlinx.coroutines.Dispatchers.Default) { occ.chatCompletion(buildJsonObject { }) }
        while (!occ.occupancy().running) kotlinx.coroutines.delay(5)
        assertEquals(0, occ.occupancy().queued)
        assertEquals("tiny", occ.occupancy().loadedModelId)
        gate.complete(Unit)
        job.join()
        assertFalse(occ.occupancy().running)
    }

}
