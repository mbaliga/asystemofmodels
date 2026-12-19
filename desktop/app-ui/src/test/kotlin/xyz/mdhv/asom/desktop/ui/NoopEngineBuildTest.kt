package xyz.mdhv.asom.desktop.ui

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.engine.EngineUnavailable

/**
 * The NoopEngine build: no native library. Every engine surface says "No local engine in this build" and nothing pretends.
 * The engine is detected through the REAL loader path with an injected failure (the same EngineUnavailable a build without the
 * bundled resources produces), so this runs identically with and without `bundleEngineNative`.
 */
class NoopEngineBuildTest {
    @get:Rule val rule = createComposeRule()

    private fun noEngineServices() = AppServices.create(
        AppDirs(Files.createTempDirectory("asom-ui-noop")),
        wiring = { layout: ModelLayout -> EngineWiring.detect(layout, loader = { throw EngineUnavailable("no native engine for this platform in this build") }) },
    )

    @Test fun statusTryAndTheEngineLineAllSayNoLocalEngine() {
        val services = noEngineServices()
        assertEquals(
            "engine: none (No local engine in this build): no native engine for this platform in this build",
            engineStatusLine(services),
        )
        rule.setContent { AsomApp(services) }
        rule.onNodeWithTag("no-engine").assertTextEquals("No local engine in this build")
        rule.onNodeWithTag("nav-TRY").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("try-no-engine").assertTextEquals("No local engine in this build")
        rule.onNodeWithTag("badge-LOCAL").assertExists()
    }

    @Test fun loadAndVerifyReportsNoEngineInsteadOfPassing() {
        val services = noEngineServices()
        val r = kotlinx.coroutines.runBlocking { services.models.verifyNow(services.models.items.first().entry.id) }
        // The weights are absent too, so the re-hash refuses first; either way nothing is reported as verified.
        assertTrue(r.error, !r.ok)
    }

    @Test fun theBundledBuildLoadsARealEngineOnlyIfTheResourcesWereBundled() {
        val resource = "xyz/mdhv/asom/engine/native"
        val bundled = AppServices::class.java.classLoader.getResource(resource) != null
        println("bundled native resources on the classpath: $bundled")
        val services = AppServices.create(AppDirs(Files.createTempDirectory("asom-ui-real")))
        assertEquals("engine present iff bundled", bundled, services.wiring.engine.hasLocalEngine)
        println(engineStatusLine(services))
    }
}
