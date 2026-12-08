package xyz.mdhv.asom.desktop.ui

import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test

class AppUiTest {
    @get:Rule val rule = createComposeRule()

    private fun open(s: Screen) {
        rule.onNodeWithTag("nav-${s.name}").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("title").assertTextEquals(s.title)
    }

    @Test fun everyScreenIsReachableAndTitled() {
        rule.setContent { AsomApp() }
        rule.onNodeWithTag("title").assertTextEquals("Status")
        Screen.entries.forEach { open(it) }
    }

    @Test fun statusShowsNoEngineAndHostFacts() {
        rule.setContent { AsomApp() }
        rule.onNodeWithTag("no-engine").assertTextEquals("No local engine yet")
        rule.onNodeWithText("Architecture").assertExists()
        rule.onNodeWithText("Host module").assertExists()
    }

    @Test fun placeholderScreensSayWhichStepBringsThem() {
        rule.setContent { AsomApp() }
        open(Screen.MODELS); rule.onNodeWithText("One-click models arrive in step 2").assertExists()
        open(Screen.BENCH); rule.onNodeWithText("The benchmark arrives in step 4").assertExists()
        open(Screen.LEDGER); rule.onNodeWithText("No network events yet").assertExists()
    }

    @Test fun devicesShowsTheThreeBadgesWithLabels() {
        rule.setContent { AsomApp() }
        open(Screen.DEVICES)
        rule.onNodeWithText("Pairing and the mesh arrive in step 3").assertExists()
        rule.onNodeWithText("this device").assertExists()
        rule.onNodeWithText("peer").assertExists()
        rule.onNodeWithText("cloud").assertExists()
        ProvenanceKind.entries.forEach { rule.onNodeWithTag("badge-${it.name}").assertExists() }
    }

    @Test fun aboutShowsHyleCommitLicenceAndSpecimen() {
        rule.setContent { AsomApp() }
        open(Screen.ABOUT)
        rule.onNodeWithText("f2d9d47").assertExists()
        rule.onNodeWithText("Hyle Grotesk Classic").assertExists()
        rule.onNodeWithTag("ofl").assertTextEquals("SIL Open Font License 1.1")
    }
}
