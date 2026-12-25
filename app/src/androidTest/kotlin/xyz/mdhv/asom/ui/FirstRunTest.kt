package xyz.mdhv.asom.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.ServiceLocator

/** The real Status screen on a phone with no key and no model. EMULATOR EVIDENCE only. */
@RunWith(AndroidJUnit4::class)
class FirstRunTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private fun back() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    @Test
    fun aFreshInstallExplainsItselfAndLeadsToKeys() {
        assumeTrue("another test left a key", ServiceLocator.vault.providersWithKeys().isEmpty())
        assumeTrue("another test left a model", ServiceLocator.engineSelection.engine.installedModels().isEmpty())
        rule.waitUntil(10_000) { rule.onAllNodesWithTag("first_run").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag("first_run").assertIsDisplayed()
        rule.onNodeWithTag("first_run_key").performClick()
        rule.onNodeWithTag("screen_keys").assertIsDisplayed()
        back()
        if (rule.onAllNodesWithTag("nav_rail").fetchSemanticsNodes().isEmpty()) {
            rule.onNodeWithTag("screen_more").assertIsDisplayed()
            back()
        }
        rule.onNodeWithTag("screen_status").assertIsDisplayed()
    }
}
