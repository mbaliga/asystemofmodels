package xyz.mdhv.asom.desktop.ui

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.desktop.models.JsonlLedgerReader

/** The Models screen and the consent panel, offline: nothing in here may touch the network (the transport explodes). */
class ModelsScreenTest {
    @get:Rule val rule = createComposeRule()

    private val gib = 1L shl 30
    private val roomy = DeviceProfile("desktop", "linux", "x86_64", 32 * gib, 500 * gib)
    private val small = DeviceProfile("laptop", "macos", "aarch64", 4 * gib, 100 * gib)

    private fun consentHas(text: String) =
        rule.onAllNodes(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("consent-panel"))).onFirst().assertExists()

    private fun open(s: Screen) {
        rule.onNodeWithTag("nav-${s.name}").performClick()
        rule.waitForIdle()
    }

    @Test fun modelsAreFilteredByFitAndUnfitOnesAppearOnRequestWithTheirReason() {
        val services = Support.servicesWith(small)
        rule.setContent { AsomApp(services, initial = Screen.MODELS) }
        rule.onNodeWithTag("model-smollm2-1.7b-instruct-q4km").assertExists()
        rule.onNodeWithTag("model-qwen3-8b").assertDoesNotExist()
        rule.onNodeWithTag("show-unfit").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("model-qwen3-8b").assertExists()
        rule.onNodeWithTag("fit-qwen3-8b").assertTextContains("Does not fit", substring = true)
        rule.onNodeWithTag("download-qwen3-8b").assertDoesNotExist() // an unfit model cannot be started
    }

    @Test fun ciOnlyModelsAreHiddenUnlessAllowed() {
        val services = Support.servicesWith(roomy)
        assertTrue(services.models.items.none { it.entry.ciOnly })
        val allowed = Support.servicesWith(roomy, allowCiOnly = true)
        assertTrue(allowed.models.items.any { it.entry.id == "stories15m" })
    }

    @Test fun theStarterIsMarked() {
        val services = Support.servicesWith(roomy)
        assertEquals(1, services.models.items.count { it.isStarter })
        rule.setContent { AsomApp(services, initial = Screen.MODELS) }
        rule.onNodeWithText("[Starter]", substring = true).assertExists()
    }

    @Test fun consentShowsEveryFactBeforeAnythingMovesAndDeclineChangesNothing() {
        val transport = Support.ExplodingTransport()
        val services = Support.servicesWith(roomy, transport)
        val id = "smollm2-1.7b-instruct-q4km"
        rule.setContent { AsomApp(services, initial = Screen.MODELS) }
        rule.onNodeWithTag("download-$id").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("consent-panel").assertExists()
        listOf(
            "1055609536 bytes", "Apache-2.0", "model-author", "huggingface.co (the source of the file)", "*.hf.co (the content delivery network",
            "hashed: asom computed", "Free storage", "Fits this device", "Pinned revision",
        ).forEach { consentHas(it) }
        rule.onNodeWithTag("consent-decline").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("consent-panel").assertDoesNotExist()
        assertEquals(0, transport.calls)
        assertFalse(services.layout.dir(id).exists())
        assertTrue(JsonlLedgerReader.read(services.dirs.ledgerFile).isEmpty())
    }

    @Test fun anHfReportedChecksumIsLabelledAsNotHashedByAsom() {
        val services = Support.servicesWith(roomy)
        rule.setContent { AsomApp(services, initial = Screen.MODELS) }
        rule.onNodeWithTag("download-qwen3-4b").performScrollTo().performClick()
        rule.waitForIdle()
        consentHas("hf-reported: the sha256 Hugging Face reports")
    }

    @Test fun anAcceptedConsentThatCannotConnectKeepsNothingAndSaysSo() {
        val transport = Support.ExplodingTransport()
        val services = Support.servicesWith(roomy, transport)
        val id = "smollm2-1.7b-instruct-q4km"
        val entry = services.models.item(id)!!.entry
        val r = services.models.download(entry)
        // The transport failed before headers: one ledger row (status 0) was written, the model is not installed.
        assertTrue(r.toString(), r is xyz.mdhv.asom.catalogue.download.DownloadResult.Http)
        assertEquals(1, transport.calls)
        assertEquals(1, JsonlLedgerReader.read(services.dirs.ledgerFile).size)
        assertFalse(services.layout.weights(id).exists())
    }

    @Test fun loadAndVerifyIsDisabledWhenThereIsNoEngine() {
        val dirs = AppDirs(Files.createTempDirectory("asom-ui-test"))
        val layout = xyz.mdhv.asom.catalogue.download.ModelLayout(dirs.models.toFile())
        val id = "smollm2-1.7b-instruct-q4km"
        val bytes = xyz.mdhv.asom.catalogue.StarterCatalogue.load().model(id)!!.files.first().bytes
        Files.createDirectories(layout.dir(id).toPath())
        java.io.RandomAccessFile(layout.weights(id), "rw").use { it.setLength(bytes) } // sparse placeholder of the right size
        layout.verified(id).writeText("{}")
        val services = AppServices.create(dirs, wiring = { xyz.mdhv.asom.desktop.engine.EngineWiring() }, allowCiOnly = false)
        assertTrue(services.models.states[id] is ModelState.Verified)
        rule.setContent { AsomApp(services, initial = Screen.MODELS) }
        rule.onNodeWithTag("verify-$id").assertIsNotEnabled()
        rule.onNodeWithTag("verify-noengine-$id").assertExists()
    }
}
