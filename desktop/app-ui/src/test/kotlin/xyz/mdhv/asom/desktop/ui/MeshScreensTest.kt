package xyz.mdhv.asom.desktop.ui

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import xyz.mdhv.asom.desktop.mesh.InferView
import xyz.mdhv.asom.desktop.mesh.MeshSnapshot
import xyz.mdhv.asom.desktop.mesh.PairingView

/** The Devices and Keys screens over a recording fake port (SYNTHETIC data; the screens say so). No mesh, socket or key exists here. */
class MeshScreensTest {
    @get:Rule val rule = createComposeRule()

    private class Rec(platform: String = "linux", private val pairing: PairingView? = null, enabled: Boolean = true) : DemoMeshPort(platform, enabled) {
        val calls = CopyOnWriteArrayList<String>()
        val keysSeen = CopyOnWriteArrayList<String>()
        override fun snapshot(): MeshSnapshot = super.snapshot().let { if (pairing != null) it.copy(pairing = pairing) else it }
        override fun enable(): String { calls += "enable"; return "ok" }
        override fun confirmNetwork(ifaceId: String): String { calls += "confirm:$ifaceId"; return "ok" }
        override fun setLending(on: Boolean): String { calls += "lend:$on"; return "ok" }
        override fun setPeerBoxes(peerTag: String, borrow: Boolean, lend: Boolean, showState: Boolean): String { calls += "boxes:$peerTag:$borrow:$lend:$showState"; return "ok" }
        override fun revokePeer(peerTag: String): String { calls += "revoke:$peerTag"; return "ok" }
        override fun suspendPeer(peerTag: String): String { calls += "suspend:$peerTag"; return "ok" }
        override fun typeCode(code: String): String { calls += "typed:$code"; return "ok" }
        override fun pairJoin(link: String): String { calls += "join:$link"; return "ok" }
        override fun approveJoin(approve: Boolean): String { calls += "approve:$approve"; return "ok" }
        override fun addEndpoint(peerTag: String, address: String, port: Int): String { calls += "ep:$peerTag:$address:$port"; return if (address == "8.8.8.8") "DESTINATION_PUBLIC" else "ok" }
        override fun addKey(name: String, key: CharArray, passphrase: CharArray?): String { calls += "key:$name:${String(key)}:${passphrase?.let { String(it) }}"; keysSeen += String(key); return super.addKey(name, key, passphrase) }
        override fun removeKey(name: String): String { calls += "rmkey:$name"; return "ok" }
        override fun advisor(model: String?) = super.advisor(model).also { calls += "advisor:$model" }
    }

    private fun waitCall(p: Rec, what: String) = rule.waitUntil(5_000) { p.calls.any { it.startsWith(what) } }

    @Test fun devicesShowsTheCopyTheStatesTheBadgesAndTheWords() {
        val p = Rec()
        val services = Support.meshServices(p)
        rule.setContent { AsomApp(services, initial = Screen.DEVICES) }
        rule.onNodeWithTag("demo-banner").assertTextContains("SYNTHETIC", substring = true)
        rule.onNodeWithTag("amendment3").assertTextContains("Amendment 3", substring = true)
        rule.onNodeWithTag("amendment3").assertTextContains("only to devices you paired with", substring = true)
        rule.onNodeWithTag("mesh-role").assertTextContains("role: borrower (not lending)", substring = true)
        // network states: a word and a glyph, never a colour
        rule.onNodeWithTag("net-state-demo:eth").assertTextContains("[=]", substring = true)
        rule.onNodeWithTag("net-state-demo:eth").assertTextContains("confirmed", substring = true)
        rule.onNodeWithTag("net-state-demo:wifi").assertTextContains("[!]", substring = true)
        rule.onNodeWithTag("net-state-demo:wifi").assertTextContains("changed", substring = true)
        rule.onNodeWithTag("net-state-demo:cell").assertTextContains("[ ] not confirmed", substring = true)
        rule.onNodeWithTag("net-kind-demo:eth").assertTextContains("Ethernet", substring = true)
        rule.onNodeWithTag("net-nope-demo:cell").assertTextContains("cannot be confirmed (cellular)", substring = true)
        rule.onNodeWithTag("net-confirm-demo:cell").assertDoesNotExist()
        // the peer: violet diamond, label, self-reported, tier
        rule.onNodeWithTag("peer-name-DEMO-AAAA").assertTextEquals("peer - demo-studio (self-reported)")
        rule.onNodeWithTag("peer-status-DEMO-AAAA").assertTextContains("platform macos (self-reported)", substring = true)
        rule.onNodeWithTag("self-tier").assertTextContains("runs as shared-uid", substring = true)
        rule.onNodeWithTag("shared-uid-note").assertExists()
        // the three boxes carry the exact words and show their state in text
        rule.onNodeWithTag("box-borrow-DEMO-AAAA-label").assertTextEquals("[x] Send my apps' requests to this device")
        rule.onNodeWithTag("box-lend-DEMO-AAAA-label").assertTextEquals("[ ] Let this device use my compute")
        rule.onNodeWithTag("box-state-DEMO-AAAA-label").assertTextEquals("[x] Let it see my status")
        // endpoints with their sources
        listOf("qr", "hello", "user").forEachIndexed { i, src -> rule.onNodeWithTag("peer-ep-DEMO-AAAA-$i").assertTextContains("from $src", substring = true) }
        // cloud square, advisor, weak host, decisions
        rule.onNodeWithTag("cloud-line").assertTextContains("A key never leaves this node", substring = true)
        rule.onNodeWithTag("advisor-line").assertTextContains("advisor: unavailable", substring = true)
        rule.onNodeWithTag("advisor-unavailable").assertTextContains("no second engine", substring = true)
        rule.onNodeWithTag("weak-host").assertTextEquals("weak-host exposure: rule unknown")
        rule.onNodeWithTag("ic1").assertTextContains("IC-1", substring = true)
        rule.onNodeWithTag("decision-0").assertTextContains("served by cloud demo-provider", substring = true)
        rule.onNodeWithTag("decision-1").assertTextContains("served by peer", substring = true)
        rule.onNodeWithTag("decision-2").assertTextContains("served by this device", substring = true)
        ProvenanceKind.entries.forEach { rule.onAllNodes(hasTestTag("badge-${it.name}")).fetchSemanticsNodes().also { n -> assertTrue("badge ${it.name}", n.isNotEmpty()) } }
    }

    @Test fun theBoxesAndTheRowButtonsCallThePortWithTheOwnersChoice() {
        val p = Rec()
        val services = Support.meshServices(p)
        rule.setContent { AsomApp(services, initial = Screen.DEVICES) }
        rule.onNodeWithTag("box-lend-DEMO-AAAA").performScrollTo().performClick()
        waitCall(p, "boxes:")
        assertEquals("boxes:DEMO-AAAA:true:true:true", p.calls.first { it.startsWith("boxes:") })
        rule.onNodeWithTag("peer-revoke-DEMO-AAAA").performScrollTo().performClick()
        waitCall(p, "revoke:")
        rule.onNodeWithTag("net-confirm-demo:eth").performScrollTo().performClick()
        waitCall(p, "confirm:")
        assertEquals("confirm:demo:eth", p.calls.first { it.startsWith("confirm:") })
        rule.onNodeWithTag("lend-toggle").performScrollTo().performClick()
        waitCall(p, "lend:")
        assertEquals("lend:true", p.calls.first { it.startsWith("lend:") })
        rule.onNodeWithTag("peer-addr-DEMO-AAAA").performScrollTo().performTextInput("8.8.8.8")
        rule.onNodeWithTag("peer-addep-DEMO-AAAA").performScrollTo().performClick()
        waitCall(p, "ep:")
        rule.waitUntil(5_000) { services.meshModel.message == "DESTINATION_PUBLIC" }
        rule.onNodeWithTag("mesh-message").assertTextContains("DESTINATION_PUBLIC", substring = true)
    }

    @Test fun pairingShowsTheQrTheLinkAndTakesTheTypedCode() {
        val p = Rec()
        val services = Support.meshServices(p)
        rule.setContent { AsomApp(services, initial = Screen.DEVICES) }
        rule.onNodeWithTag("pair-show").performScrollTo().performClick()
        rule.waitUntil(5_000) { services.meshModel.shown != null }
        rule.onNodeWithTag("qr").assertExists()
        rule.onNodeWithTag("pair-uri").assertTextContains("asom-pair:", substring = true)
        // D side: the typed-code prompt
        rule.onNodeWithTag("pair-typed-prompt").assertExists()
        rule.onNodeWithTag("pair-typed").performScrollTo().performTextInput("482913")
        rule.onNodeWithTag("pair-typed-go").performScrollTo().performClick()
        waitCall(p, "typed:")
        assertEquals("typed:482913", p.calls.first { it.startsWith("typed:") })
        // S side: the join link
        rule.onNodeWithTag("pair-link").performScrollTo().performTextInput("asom-pair:xyz")
        rule.onNodeWithTag("pair-join").performScrollTo().performClick()
        waitCall(p, "join:")
        assertEquals("join:asom-pair:xyz", p.calls.first { it.startsWith("join:") })
    }

    @Test fun theJoinerSeesTheCodeToReadOutAndApprovesOrDeclines() {
        val p = Rec(pairing = PairingView("SHOW_SAS", "joiner", "739204", null, null))
        val services = Support.meshServices(p)
        rule.setContent { AsomApp(services, initial = Screen.DEVICES) }
        rule.onNodeWithTag("pair-sas").assertTextContains("739204", substring = true)
        rule.onNodeWithTag("pair-sas").assertTextContains("Read this code out on the other device", substring = true)
        rule.onNodeWithTag("pair-approve").performScrollTo().performClick()
        waitCall(p, "approve:")
        assertEquals("approve:true", p.calls.first { it.startsWith("approve:") })
        rule.onNodeWithTag("pair-decline").performScrollTo().performClick()
        rule.waitUntil(5_000) { p.calls.contains("approve:false") }
    }

    @Test fun windowsShowsTheHostGateAndItsFix_macOsShowsTheSM3Limit() {
        val w = Support.meshServices(Rec("windows"))
        rule.setContent { AsomApp(w, initial = Screen.DEVICES) }
        rule.onNodeWithTag("gate-line").assertTextContains("RULE_MISSING", substring = true)
        rule.onNodeWithTag("gate-hint").assertTextContains("asom mesh firewall", substring = true)
        rule.onNodeWithTag("weak-host").assertDoesNotExist()
    }

    @Test fun macOsDevicesAndKeysCarryTheSM3Copy() {
        val m = Support.meshServices(Rec("macos"))
        rule.setContent { AsomApp(m, initial = Screen.DEVICES) }
        rule.onNodeWithTag("macos-sm3-devices").assertTextContains("S-M3", substring = true)
        rule.onNodeWithTag("nav-KEYS").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("macos-sm3").assertTextContains("D-S3-13", substring = true)
        rule.onNodeWithTag("macos-sm3").assertTextContains("not built", substring = true)
    }

    @Test fun keysAreEnteredHereOnlyAndNeverShown() {
        val p = Rec()
        val services = Support.meshServices(p)
        rule.setContent { AsomApp(services, initial = Screen.KEYS) }
        rule.onNodeWithTag("title").assertTextEquals("Keys")
        rule.onNodeWithTag("keys-intro").assertTextContains("never in the Ledger", substring = true)
        rule.onNodeWithTag("keys-intro").assertTextContains("no other device can ask this one for a key", substring = true)
        rule.onNodeWithTag("key-name-demo-provider-key").assertExists()
        rule.onNodeWithTag("badge-CLOUD").assertExists()
        rule.onNodeWithTag("keys-name").performScrollTo().performTextInput("anthropic")
        rule.onNodeWithTag("keys-key").performScrollTo().performTextInput("sk-ant-SECRET-9999")
        // masked on screen: the editable text the toolkit draws is bullets (the typed text is only in the field's own state)
        val shown = rule.onNodeWithTag("keys-key").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
        assertTrue(shown.isNotEmpty() && shown.all { it == '\u2022' })
        rule.onNodeWithTag("keys-add").performScrollTo().performClick()
        waitCall(p, "key:")
        assertEquals("key:anthropic:sk-ant-SECRET-9999:null", p.calls.first { it.startsWith("key:") })
        rule.waitUntil(5_000) { services.meshModel.message.isEmpty() }
        // the fields were cleared when the key was handed over
        rule.waitUntil(5_000) { rule.onNodeWithTag("keys-key").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text.isEmpty() }
        rule.onNodeWithTag("key-remove-demo-provider-key").performScrollTo().performClick()
        waitCall(p, "rmkey:")
    }

    @Test fun aNodeWithoutTheMeshSaysWhyAndShowsNoControl() {
        val services = Support.meshServices(null, unavailable = "This build has no host module for Test OS: nothing was started.")
        rule.setContent { AsomApp(services, initial = Screen.DEVICES) }
        rule.onNodeWithTag("mesh-unavailable").assertTextContains("no host module", substring = true)
        rule.onNodeWithTag("pair-show").assertDoesNotExist()
        rule.onNodeWithTag("nav-KEYS").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("keys-unavailable").assertTextContains("no host module", substring = true)
        rule.onNodeWithTag("keys-add").assertDoesNotExist()
    }

    @Test fun aNodeWithTheMeshOffOffersToTurnItOn() {
        val p = Rec(enabled = false)
        val services = Support.meshServices(p)
        rule.setContent { AsomApp(services, initial = Screen.DEVICES) }
        rule.onNodeWithTag("mesh-role").assertTextContains("mesh off", substring = true)
        rule.onNodeWithTag("self-tier").assertTextContains("no identity yet", substring = true)
        rule.onNodeWithTag("pair-show").assertDoesNotExist()
        rule.onNodeWithTag("mesh-enable").performClick()
        waitCall(p, "enable")
    }

    @Test fun statusShowsTheMeshRoleAndTheLedgerShowsPeerAndCloudRowsWithBadges() {
        val services = Support.meshServices(Rec())
        rule.setContent { AsomApp(services, initial = Screen.STATUS) }
        rule.onNodeWithTag("mesh-role-status").assertTextContains("borrower (not lending)", substring = true)
        // the ledger: a peer row and a cloud row get their badge and not a bare word
        kotlinx.coroutines.runBlocking {
            services.ledger.append(xyz.mdhv.asom.desktop.models.LocalRows.row("m", 1, 1, 5, 200).copy(egress = xyz.mdhv.asom.contract.Egress.PEER))
            services.ledger.append(xyz.mdhv.asom.desktop.models.LocalRows.row("m", 1, 1, 5, 200).copy(egress = xyz.mdhv.asom.contract.Egress.CLOUD))
        }
        services.ledgerTick++
        rule.onNodeWithTag("nav-LEDGER").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ledger-count").assertTextContains("2 rows", substring = true)
        rule.onNodeWithTag("badge-PEER").assertExists()
        rule.onNodeWithTag("badge-CLOUD").assertExists()
    }

    @Test fun tryOnMyDevicesNamesWhoServedTheAnswer() {
        val p = object : DemoMeshPort() {
            override fun infer(model: String, prompt: String, maxTokens: Int, onText: (String) -> Unit): InferView { onText("hello from a peer"); return InferView(200, "peer", null) }
        }
        val services = Support.meshServices(p)
        rule.setContent { AsomApp(services, initial = Screen.TRY) }
        rule.onNodeWithTag("try-use-devices").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("try-generate-devices").performScrollTo().performClick()
        rule.waitUntil(5_000) { services.tryRunner.servedBy != null }
        rule.onNodeWithTag("try-served-by").assertTextContains("served by peer", substring = true)
        rule.onNodeWithTag("try-output").assertTextContains("hello from a peer", substring = true)
        rule.onNodeWithTag("badge-PEER").assertExists()
        assertFalse(services.tryRunner.running)
    }

    @Test fun confirmationWordsAreDistinctAndEachCarriesAGlyphSoColourIsNeverTheOnlySignal() {
        val words = listOf("MATCH", "CHANGED", "GONE", "NONE").map { DevicesCopy.confirmation(it) }
        assertEquals(4, words.toSet().size)
        assertTrue(words.all { it.startsWith("[") && it[2] == ']' })
    }
}
