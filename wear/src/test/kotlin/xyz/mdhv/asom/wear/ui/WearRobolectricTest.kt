package xyz.mdhv.asom.wear.ui

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.wear.compose.material.MaterialTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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
private fun TestRoot() {
    MaterialTheme(typography = wearTypography(null)) { WearApp() }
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
        rule.onNodeWithTag("status_engine").assertTextContains("No local engine yet", substring = true)
    }

    @Test
    fun modelsIsAPlaceholder() {
        rule.setContent { TestRoot() }
        open(WearDest.Models)
        rule.onNodeWithText("Watch models arrive in step 2").assertExists()
    }

    @Test
    fun devicesShowsPlaceholderAndAllThreeBadges() {
        rule.setContent { TestRoot() }
        open(WearDest.Devices)
        rule.onNodeWithText("Pairing arrives in step 3").assertExists()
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
}
