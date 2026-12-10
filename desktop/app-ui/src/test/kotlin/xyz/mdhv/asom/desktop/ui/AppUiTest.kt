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

    private val services = Support.noopServices(allowCiOnly = true)

    private fun open(s: Screen) {
        rule.onNodeWithTag("nav-${s.name}").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("title").assertTextEquals(s.title)
    }

    @Test fun everyScreenIsReachableAndTitled() {
        rule.setContent { AsomApp(services) }
        rule.onNodeWithTag("title").assertTextEquals("Status")
        Screen.entries.forEach { open(it) }
    }

    @Test fun statusShowsNoEngineInANoopBuildAndHostFacts() {
        rule.setContent { AsomApp(services) }
        rule.onNodeWithTag("no-engine").assertTextEquals("No local engine in this build")
        rule.onNodeWithText("Architecture").assertExists()
        rule.onNodeWithText("Host module").assertExists()
        rule.onNodeWithTag("device-class").assertExists()
    }

    @Test fun benchAndLedgerPlaceholdersAndAnEmptyLedger() {
        rule.setContent { AsomApp(services) }
        open(Screen.BENCH); rule.onNodeWithText("The benchmark arrives in step 4").assertExists()
        open(Screen.LEDGER); rule.onNodeWithTag("ledger-empty").assertTextEquals("No network events yet")
    }

    @Test fun devicesShowsTheThreeBadgesWithLabels() {
        rule.setContent { AsomApp(services) }
        open(Screen.DEVICES)
        // with no host module on the class path the mesh says so, and shows no pairing control
        rule.onNodeWithTag("mesh-unavailable").assertExists()
        rule.onNodeWithTag("pair-show").assertDoesNotExist()
        rule.onNodeWithText("this device").assertExists()
        rule.onNodeWithText("peer").assertExists()
        rule.onNodeWithText("cloud").assertExists()
        ProvenanceKind.entries.forEach { rule.onNodeWithTag("badge-${it.name}").assertExists() }
    }

    @Test fun aboutShowsHyleCommitLicencesAndSpecimen() {
        rule.setContent { AsomApp(services) }
        open(Screen.ABOUT)
        rule.onNodeWithText("f2d9d47").assertExists()
        rule.onNodeWithText("Hyle Grotesk Classic").assertExists()
        rule.onNodeWithTag("ofl").assertTextEquals("SIL Open Font License 1.1")
        rule.onNodeWithTag("llama-licence").assertExists()
        rule.onNodeWithText("llama.cpp (ggml-org), MIT licence", substring = true).assertExists()
    }
}
