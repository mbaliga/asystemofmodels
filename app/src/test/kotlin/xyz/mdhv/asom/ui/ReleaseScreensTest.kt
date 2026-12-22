package xyz.mdhv.asom.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import xyz.mdhv.asom.ui.theme.asomTypography

/** What a new owner meets: the first-run card, where its buttons lead, the back gesture, a widget's deep link, and what a release build leaves out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
class ReleaseScreensTest {
    @get:Rule
    val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var request by mutableStateOf<OpenRequest?>(null)

    private fun shell(canRunModels: Boolean = true) = rule.setContent {
        MaterialTheme(typography = asomTypography(null)) {
            AsomShell(request = request) { dest ->
                val goTo = LocalOpenDest.current
                if (dest == Dest.Status) FirstRunCard(canRunModels, { goTo(Dest.Keys) }, { goTo(Dest.Models) }) else Text("body ${dest.id}")
            }
        }
    }

    private fun back() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun assertOn(dest: Dest) = rule.onNodeWithTag("screen_${dest.id}").assertIsDisplayed()

    @Test
    fun `a release build lists no placeholder screen`() {
        assertFalse(Dest.Bench in visibleDests(debug = false))
        assertFalse(Dest.Bench in moreDests(debug = false))
        assertEquals(Dest.values().toSet() - Dest.Bench, visibleDests(debug = false).toSet())
        assertEquals(Dest.values().toList(), visibleDests(debug = true))
        // Every screen that is not in the bottom bar can be reached from More.
        assertEquals(visibleDests(debug = false).filter { !it.inBottomBar }.toSet(), moreDests(debug = false).toSet())
    }

    @Test
    fun `nothing set up means no key and no model`() {
        assertTrue(SetUp(cloudKey = false, localModel = false).empty)
        assertFalse(SetUp(cloudKey = true, localModel = false).empty)
        assertFalse(SetUp(cloudKey = false, localModel = true).empty)
    }

    @Test
    fun `the first-run buttons lead to Models and Keys, and back returns step by step`() {
        shell()
        rule.onNodeWithTag("first_run_model").performClick()
        assertOn(Dest.Models)
        back()
        assertOn(Dest.Status)
        rule.onNodeWithTag("first_run_key").performClick()
        assertOn(Dest.Keys)
        back()
        assertOn(Dest.More)
        back()
        assertOn(Dest.Status)
        assertFalse("Status leaves back to the system", rule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
    }

    @Test
    fun `a build that runs no model offers none`() {
        shell(canRunModels = false)
        rule.onNodeWithTag("first_run_model").assertDoesNotExist()
        rule.onNodeWithTag("first_run_key").assertIsDisplayed()
    }

    @Test
    fun `a widget opens its screen, and opens it again after the owner moved on`() {
        request = OpenRequest(Dest.Ledger, 1)
        shell()
        assertOn(Dest.Ledger)
        rule.onNodeWithTag("nav_models").performClick()
        assertOn(Dest.Models)
        rule.runOnUiThread { request = OpenRequest(Dest.Ledger, 2) }
        rule.waitForIdle()
        assertOn(Dest.Ledger)
    }

    @Test
    fun `About carries every licence text`() {
        for (l in LicenceText.values()) assertTrue(l.file, java.io.File("src/main/assets/licences/${l.file}").length() > 500)
        rule.setContent { MaterialTheme(typography = asomTypography(null)) { AboutScreen() } }
        rule.onNodeWithTag("licence_font").performScrollTo().performClick()
        rule.onNodeWithTag("licence_text").assertTextContains("SIL OPEN FONT LICENSE Version 1.1", substring = true)
    }
}
