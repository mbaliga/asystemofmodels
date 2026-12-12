package xyz.mdhv.asom.wear.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.wear.compose.material.MaterialTheme
import kotlin.test.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.mdhv.asom.inference.NoopEngine
import xyz.mdhv.asom.wear.models.WearHost
import xyz.mdhv.asom.wear.ui.theme.WearFonts
import xyz.mdhv.asom.wear.ui.theme.wearTypography

/**
 * Robolectric + Compose UI walk of the watch app (E2 evidence). The viewport is deliberately
 * tall (a lazy list composes only what fits) so every item of a screen is in the tree and can
 * be asserted; the real round-screen layout is exercised by the emulator test. Fonts are not
 * loaded under Robolectric (typography without a family); the emulator test asserts the Hyle
 * typefaces load.
 */
@Composable
private fun TestRoot(host: WearHost = FakeWearHost(engine = NoopEngine)) {
    MaterialTheme(typography = wearTypography(null)) { WearApp(host) }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w300dp-h1600dp-round")
class WearRobolectricTest {
    @get:Rule
    val rule = createComposeRule()

    private fun open(dest: WearDest) {
        rule.onNodeWithTag("chip_${dest.id}").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("screen_${dest.id}").assertExists()
        rule.onNodeWithTag("title_${dest.id}", useUnmergedTree = true).assertTextContains(dest.title)
    }

    @Test
    fun homeListsTheFourScreens() {
        rule.setContent { TestRoot() }
        rule.onNodeWithTag("screen_home").assertExists()
        rule.onNodeWithTag("title_home", useUnmergedTree = true).assertExists()
        for (dest in listOf(WearDest.Status, WearDest.Models, WearDest.Devices, WearDest.About)) {
            rule.onNodeWithTag("chip_${dest.id}").assertExists()
        }
    }

    @Test
    fun statusIsHonestAboutTheEngine() {
        rule.setContent { TestRoot() }
        open(WearDest.Status)
        rule.onNodeWithTag("status_engine").assertTextContains("No local engine in this build", substring = true)
    }

    @Test
    fun modelsListsTheStarterWithFitAndOpensTheConsent() {
        val host = FakeWearHost(engine = NoopEngine)
        rule.setContent { TestRoot(host) }
        open(WearDest.Models)
        rule.onNodeWithTag("model_smollm2-360m-instruct-q8").assertExists()
        rule.onNodeWithText("starter", substring = true).assertExists()
        rule.onNodeWithTag("model_smollm2-360m-instruct-q8").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("consent_bytes").assertTextContains("368.5 MB", substring = true)
        rule.onNodeWithTag("consent_licence").assertTextContains("Apache-2.0", substring = true)
        rule.onNodeWithTag("consent_hosts").assertTextContains("huggingface.co and its download CDN *.hf.co", substring = true)
        rule.onNodeWithTag("consent_checksum").assertTextContains("verified by asom project", substring = true)
        rule.onNodeWithTag("consent_wifi").assertTextContains("on", substring = true)
        rule.onNodeWithTag("consent_download").performClick()
        assertEquals(listOf("smollm2-360m-instruct-q8" to true), host.downloads)
    }

    @Test
    fun aVerifiedModelOffersTryAndAnswersInProcess() {
        val engine = FakeEngine("hello from the watch")
        val host = FakeWearHost(engine = engine)
        host.markVerified("smollm2-360m-instruct-q8")
        rule.setContent { TestRoot(host) }
        open(WearDest.Models)
        rule.onNodeWithTag("model_smollm2-360m-instruct-q8").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("provenance_badge_local").assertExists()
        rule.onNodeWithTag("try_open").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("try_send").performClick()
        // the answer streams in after the first engine call: wait for the text itself, not for the call
        rule.waitUntil(5_000) {
            runCatching { rule.onNodeWithTag("try_text").assertTextContains("hello from the watch", substring = true) }.isSuccess
        }
        rule.onNodeWithTag("try_text").assertTextContains("hello from the watch", substring = true)
    }

    @Test
    fun withoutAnEngineTryIsDisabledAndSaysWhy() {
        val host = FakeWearHost(engine = NoopEngine)
        host.markVerified("smollm2-360m-instruct-q8")
        rule.setContent { TestRoot(host) }
        open(WearDest.Models)
        rule.onNodeWithTag("model_smollm2-360m-instruct-q8").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("try_open").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("try_no_engine").assertTextContains("No local engine in this build", substring = true)
    }

    @Test
    fun devicesWithoutAMeshSaysSoAndShowsAllThreeBadges() {
        rule.setContent { TestRoot() }
        open(WearDest.Devices)
        rule.onNodeWithTag("devices_no_mesh").assertExists()
        for (kind in listOf("local", "peer", "cloud")) {
            rule.onNodeWithTag("provenance_badge_$kind").assertExists()
        }
        rule.onNodeWithText("this device").assertExists()
        rule.onNodeWithText("peer").assertExists()
        rule.onNodeWithText("cloud").assertExists()
    }

    @Test
    fun aboutShowsFontCommitSpecimensAndLicence() {
        rule.setContent { TestRoot() }
        open(WearDest.About)
        rule.onNodeWithTag("about_font_name").assertTextContains(WearFonts.NAME, substring = true)
        rule.onNodeWithTag("about_hyle_commit").assertTextContains("f2d9d47", substring = true)
        rule.onNodeWithTag("about_licence_name").assertTextContains("SIL Open Font License 1.1", substring = true)
        rule.onNodeWithTag("about_licence_note").assertTextContains("SIL Open Font License", substring = true)
        for (face in WearFonts.Face.values()) {
            rule.onNodeWithTag("specimen_${face.label.lowercase()}").assertExists()
        }
    }

    @Test
    fun devicesWithTheMeshOffShowsAmendment3AndOnlyTheSwitch_keylessRequester() {
        val ctx = org.robolectric.RuntimeEnvironment.getApplication()
        val mesh = xyz.mdhv.asom.wear.mesh.WearMesh(
            ctx, ctx.getSharedPreferences("t", android.content.Context.MODE_PRIVATE), { throw UnsupportedOperationException("no ledger before the first enable") },
            { NoopEngine }, { xyz.mdhv.asom.catalogue.StarterCatalogue.load() },
        )
        rule.setContent { TestRoot(FakeWearHost(NoopEngine, mesh)) }
        open(WearDest.Devices)
        rule.onNodeWithTag("mesh_state").assertTextContains("OFF", substring = true)
        rule.onNodeWithTag("amendment3_copy").assertTextContains("never lends", substring = true)
        rule.onNodeWithTag("mesh_switch").assertExists()
        rule.onNodeWithTag("show_code").assertDoesNotExist()
        rule.onNodeWithTag("confirm_wlan0").assertDoesNotExist()
        // the consent step comes first; nothing is created by the first tap
        rule.onNodeWithTag("mesh_switch").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("mesh_consent_yes").assertExists()
        kotlin.test.assertNull(mesh.node)
    }
}
