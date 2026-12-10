package xyz.mdhv.asom.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.mdhv.asom.ui.theme.AsomTokens
import xyz.mdhv.asom.ui.theme.HyleFonts
import xyz.mdhv.asom.ui.theme.asomTypography

/**
 * Robolectric + Compose UI walk of the dashboard shell (E2 evidence). The screens that need the
 * running service (Status, Hotspot, Models, Keys, Ledger) are replaced by a stub body here, so
 * this proves navigation, titles and test tags for them but not their content; the emulator
 * test (androidTest) walks the real screens. Devices, Bench and About are the real composables.
 * Fonts are not loaded under Robolectric (typography without a family); the emulator test
 * asserts the Hyle typefaces load.
 */
@Composable
private fun TestContent(dest: Dest) {
    when (dest) {
        Dest.Devices -> DevicesScreen()
        Dest.Bench -> BenchScreen()
        Dest.About -> AboutScreen()
        else -> Text("stub body ${dest.id}")
    }
}

@Composable
private fun TestRoot() {
    // The real Devices screen reads the app-scope mesh controller (built lazily; with the switch off it touches no key, no node, no network).
    val appContext = androidx.compose.ui.platform.LocalContext.current
    androidx.compose.runtime.remember(appContext) { xyz.mdhv.asom.ServiceLocator.init(appContext); true }
    MaterialTheme(typography = asomTypography(null)) {
        AsomShell { dest -> TestContent(dest) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class ShellCompactRobolectricTest {
    @get:Rule
    val rule = createComposeRule()

    private fun assertScreen(dest: Dest) {
        rule.onNodeWithTag("screen_${dest.id}").assertIsDisplayed()
        rule.onNodeWithTag("title_${dest.id}").assertIsDisplayed().assertTextContains(dest.title)
    }

    @Test
    fun compactUsesBottomNavigationAndVisitsEveryScreen() {
        rule.setContent { TestRoot() }
        rule.onNodeWithTag("shell_compact").assertExists()
        rule.onNodeWithTag("nav_bottom").assertExists()
        rule.onNodeWithTag("nav_rail").assertDoesNotExist()
        assertScreen(Dest.Status)

        for (dest in listOf(Dest.Models, Dest.Ledger, Dest.Devices)) {
            rule.onNodeWithTag("nav_${dest.id}").performClick()
            assertScreen(dest)
        }
        rule.onNodeWithTag("nav_more").performClick()
        assertScreen(Dest.More)
        for (dest in listOf(Dest.Hotspot, Dest.Keys, Dest.Try, Dest.Lend, Dest.Bench, Dest.About)) {
            rule.onNodeWithTag("nav_more").performClick()
            rule.onNodeWithTag("more_${dest.id}").performClick()
            assertScreen(dest)
        }
    }

    @Test
    fun devicesShowsTheSwitchOffByDefaultAmendment3AndAllThreeProvenanceBadges() {
        rule.setContent { TestRoot() }
        rule.onNodeWithTag("nav_devices").performClick()
        rule.onNodeWithTag("devices_screen").assertExists()
        rule.onNodeWithTag("mesh_state").assertTextContains("OFF", substring = true)
        rule.onNodeWithTag("amendment3_copy").assertExists()
        rule.onNodeWithTag("mesh_off_note").assertExists()
        rule.onNodeWithTag("show_code").assertDoesNotExist()
        for (kind in listOf("local", "peer", "cloud")) {
            rule.onNodeWithTag("provenance_badge_$kind").assertExists()
        }
        rule.onNodeWithText("this device").assertExists()
        rule.onNodeWithText("peer").assertExists()
        rule.onNodeWithText("cloud").assertExists()
    }

    @Test
    fun benchShowsPlaceholder() {
        rule.setContent { TestRoot() }
        rule.onNodeWithTag("nav_more").performClick()
        rule.onNodeWithTag("more_bench").performClick()
        rule.onNodeWithText("The benchmark arrives in step 4").assertExists()
    }

    @Test
    fun aboutShowsFontCommitSpecimensAndLicence() {
        rule.setContent { TestRoot() }
        rule.onNodeWithTag("nav_more").performClick()
        rule.onNodeWithTag("more_about").performClick()
        rule.onNodeWithTag("about_font_name").assertTextContains(HyleFonts.NAME, substring = true)
        rule.onNodeWithTag("about_hyle_commit").assertTextContains("f2d9d47", substring = true)
        rule.onNodeWithTag("about_licence_name").assertTextContains("SIL Open Font License 1.1", substring = true)
        rule.onNodeWithTag("about_licence_note").assertTextContains("SIL Open Font License", substring = true)
        rule.onNodeWithTag("about_version").assertExists()
        for (face in HyleFonts.Face.values()) {
            rule.onNodeWithTag("specimen_${face.label.lowercase()}").assertExists()
        }
    }

    @Test
    fun expandedBreakpointIsTheSeamValue() {
        assertEquals(600, AsomTokens.Layout.EXPANDED_MIN_WIDTH_DP)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1024dp-h768dp")
class ShellExpandedRobolectricTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun expandedUsesRailAndDetailPaneAndVisitsEveryScreen() {
        rule.setContent { TestRoot() }
        rule.onNodeWithTag("shell_expanded").assertExists()
        rule.onNodeWithTag("nav_rail").assertExists()
        rule.onNodeWithTag("detail_pane").assertExists()
        rule.onNodeWithTag("nav_bottom").assertDoesNotExist()
        for (dest in Dest.values().filter { it != Dest.More }) {
            // eleven rail items are taller than the 768 dp window: the rail scrolls, so bring the item into view first
            rule.onNodeWithTag("nav_${dest.id}").performScrollTo().performClick()
            rule.onNodeWithTag("screen_${dest.id}").assertIsDisplayed()
            rule.onNodeWithTag("title_${dest.id}").assertTextContains(dest.title)
        }
    }
}
