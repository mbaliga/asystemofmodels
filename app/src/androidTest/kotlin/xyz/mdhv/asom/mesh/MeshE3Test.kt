package xyz.mdhv.asom.mesh

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.Settings
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.node.PeerOutcome
import xyz.mdhv.asom.mesh.node.PeerCall
import xyz.mdhv.asom.mesh.session.OfferSpec
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.wire.InferOp

/**
 * E3 EMULATOR EVIDENCE (CI only, orchestrated by `mesh-android/ci/emulator_mesh.sh`; never device evidence). Each test is one numbered case of the S3 brief F and
 * runs only when the driver names it (`-e asom.e3.case cN`). The test drives the real `MeshController` of the NORMAL debug app (Keystore NIK, platform TLS, Room
 * registry and ledger): nothing test-only is in `app/main`. The host side is the core testkit (host JVM only, loopback allowed there, labelled).
 *
 * The driver and the test talk through (a) logcat lines `ASOM_E3 key=value` that the test prints, and (b) small files in `getExternalFilesDir("e3")` that the driver
 * pushes (`qr.txt` of the other device, `sas.txt` the code to type) or pulls (`my-qr.txt`, `ledger.json`, `result.txt`). The emulator is reached from the host through
 * `adb emu redir`, never `adb forward`; the emulator reaches the host lender at 10.0.2.2 (RFC 1918, so eligible with no test mode).
 */
@RunWith(AndroidJUnit4::class)
class MeshE3Test {
    private val args = InstrumentationRegistry.getArguments()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir: File get() = (ctx.getExternalFilesDir("e3") ?: ctx.filesDir).also { it.mkdirs() }
    private val mesh get() = ServiceLocator.mesh

    @Before fun gate() {
        assumeTrue("the driver names the case", args.getString("asom.e3.case") != null)
    }

    private fun only(case: String) = assumeTrue(args.getString("asom.e3.case") == case)

    private fun say(k: String, v: Any?) { Log.i("ASOM_E3", "$k=$v"); println("ASOM_E3 $k=$v") }

    private fun waitFor(what: String, ms: Long, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(200) }
        throw AssertionError("timed out waiting for $what")
    }

    private fun file(name: String): String? = File(dir, name).takeIf { it.isFile }?.readText()?.trim()

    /** Enable the mesh (creates the Keystore NIK), confirm the guest's Wi-Fi or Ethernet network, and say which interface and address the listener will use. */
    private fun enableAndConfirm(): String {
        ServiceLocator.init(ctx)
        assertEquals(null, mesh.enableMesh(), "enable")
        val i = mesh.ui.value.ifaces.firstOrNull { it.kind == IfaceKind.WIFI } ?: mesh.ui.value.ifaces.firstOrNull { it.kind == IfaceKind.ETHERNET }
            ?: throw AssertionError("no WIFI or ETHERNET interface: ${mesh.ui.value.ifaces}")
        mesh.confirmNetwork(i.id)
        say("IFACE", "${i.id} ${i.kind}")
        say("ADDR", i.addresses.joinToString(","))
        say("KEYSTORAGE", mesh.ui.value.keyStorage)
        return i.id
    }

    /** Export every ledger row of this phone as the export screen would (the metadata JSON). The driver joins it with the host's ledger. */
    private fun exportLedger() {
        File(dir, "ledger.json").writeText(xyz.mdhv.asom.ledger.LedgerExport.toJson(ServiceLocator.ledgerDb.dao().allForExport()))
    }

    private fun borrow(peer: Pin, n: Int, maxTokens: Int = 16, model: String = "stories15m"): List<PeerOutcome> = (1..n).map { i ->
        val spec = OfferSpec("e3", "e3-$i-${System.nanoTime()}", 0, model, InferOp.CHAT, 60_000, 8, maxTokens.toLong(), true)
        val body = """{"model":"$model","max_tokens":$maxTokens,"messages":[{"role":"user","content":"hello"}]}""".toByteArray()
        val call: PeerCall = mesh.node!!.executor.execute(peer, spec, body)
        call.await(90_000)
    }

    // ------------------------------------------------------------------------------------------------------------------ (2) the emulator is S

    @Test fun c2_pairAsSWithHostLenderTypedSasThenTenBorrows() {
        only("c2")
        enableAndConfirm()
        waitFor("the host's pairing text", 60_000) { file("qr.txt") != null }
        val h = mesh.join(file("qr.txt")!!) ?: throw AssertionError("the node is not enabled")
        assertTrue(h.awaitState("SHOW_SAS", 30_000), "SHOW_SAS, got ${h.state} ${h.detail}")
        say("SAS", h.sas)
        // the owner reads the code to D (the driver does, from logcat) and confirms here that D shows the same pairing
        mesh.approve(null)
        val st = h.await(120_000)
        say("PAIRING", st)
        assertEquals("DONE", st, h.detail)
        val peer = h.peer!!
        mesh.setBorrow(peer, true) // T5: the separate box
        val outcomes = borrow(peer, 10)
        outcomes.forEachIndexed { i, o -> say("BORROW_${i + 1}", o::class.simpleName) }
        assertEquals(10, outcomes.count { it is PeerOutcome.Completed }, "ten borrows complete")
        exportLedger()
        // our own side of the two-sided join: an INFER_SENT intent AND outcome row per attempt, both durable
        val rows = ServiceLocator.ledgerDb.dao().allForExport().filter { it.meshKind == "INFER_SENT" }
        assertTrue(rows.count { it.phase == "INTENT" } >= 10 && rows.count { it.phase == "OUTCOME" } >= 10, "rows ${rows.size}")
        File(dir, "result.txt").writeText("c2 PASS")
    }

    // ------------------------------------------------------------------------------------------------------------------ (3) the emulator lends

    @Test fun c3_lendFromTheLendScreenAndTheHostBorrows() {
        only("c3")
        val iface = enableAndConfirm()
        val s = Settings(ctx)
        s.lending = true
        mesh.lendScreenFront = true // PF mode: the Lend screen is the frontmost UI
        val qr = mesh.showCode() ?: throw AssertionError("no pairing window: ${mesh.ui.value.message}")
        File(dir, "my-qr.txt").writeText(qr)
        say("LISTEN", mesh.ui.value.boundAddresses.joinToString(","))
        waitFor("the code typed from the host's screen", 90_000) { file("sas.txt") != null }
        mesh.approve(file("sas.txt")!!)
        waitFor("pairing", 60_000) { mesh.node!!.peers().isNotEmpty() }
        val peer = mesh.node!!.peers().first().pin
        mesh.setInbound(peer, infer = true, state = true) // T5: "Let this device use my compute"
        say("PAIRED", peer.nodeId)
        say("READY_TO_LEND", iface)
        val serve = (args.getString("asom.e3.serveSeconds") ?: "90").toLong() * 1000
        Thread.sleep(serve)
        exportLedger()
        val served = ServiceLocator.ledgerDb.dao().allForExport().count { it.meshKind == "INFER_SERVED" }
        say("SERVED_ROWS", served)
        assertTrue(served > 0, "the lender wrote INFER_SERVED rows")
        mesh.lendScreenFront = false
        s.lending = false
        File(dir, "result.txt").writeText("c3 PASS")
    }

    // ------------------------------------------------------------------------------------------------------------------ (4) the host lender is killed mid-stream

    @Test fun c4_hostLenderKilledMidStreamIsAnInterruptionThenSelfServes() {
        only("c4")
        enableAndConfirm()
        waitFor("the host's pairing text", 60_000) { file("qr.txt") != null }
        val h = mesh.join(file("qr.txt")!!)!!
        assertTrue(h.awaitState("SHOW_SAS", 30_000)); say("SAS", h.sas); mesh.approve(null)
        assertEquals("DONE", h.await(120_000), h.detail)
        val peer = h.peer!!
        mesh.setBorrow(peer, true)
        say("STREAMING", "long attempt starts; the driver kills the host lender now")
        val spec = OfferSpec("e3", "e3-kill-${System.nanoTime()}", 0, "stories15m", InferOp.CHAT, 120_000, 8, 400, true)
        val body = """{"model":"stories15m","max_tokens":400,"messages":[{"role":"user","content":"hello"}]}""".toByteArray()
        val out = mesh.node!!.executor.execute(peer, spec, body).await(120_000)
        say("OUTCOME", out::class.simpleName)
        assertFalse(out is PeerOutcome.Completed, "a killed lender cannot have completed the stream")
        // SELF serves the same request locally (the native build with stories15M installed; the driver sets asom.e3.self=true then)
        if (args.getString("asom.e3.self") == "true") {
            val e = xyz.mdhv.asom.models.LocalChatClient.completeOnce(ServiceLocator.devToken, "stories15m", "Once upon a time", "local-only")
            say("SELF_STATUS", e.status); say("SELF_EGRESS", e.egress)
            assertEquals(200, e.status); assertEquals("local", e.egress)
        }
        exportLedger()
        File(dir, "result.txt").writeText("c4 PASS")
    }

    // ------------------------------------------------------------------------------------------------------------------ (5) quiescence

    @Test fun c5_quiescenceIdleWithTheMeshOnSendsNothing() {
        only("c5")
        enableAndConfirm()
        Settings(ctx).setAppUsesMesh("device-owner", true) // borrowing armed: the node is enabled and listening, nothing uses it
        mesh.reevaluate()
        say("LISTEN", mesh.ui.value.boundAddresses.joinToString(","))
        val idle = (args.getString("asom.e3.idleSeconds") ?: "180").toLong()
        say("IDLE_START", System.currentTimeMillis())
        Thread.sleep(idle * 1000)
        say("IDLE_END", System.currentTimeMillis())
        val mesh_rows = ServiceLocator.ledgerDb.dao().allForExport().filter { it.meshKind in setOf("DIAL", "INFER_SENT", "CONTROL", "SESSION") && it.ts > System.currentTimeMillis() - idle * 1000 }
        assertEquals(0, mesh_rows.size, "no dial, frame or session row while idle: $mesh_rows")
        Settings(ctx).setAppUsesMesh("device-owner", false)
        File(dir, "result.txt").writeText("c5 PASS")
    }

    // ------------------------------------------------------------------------------------------------------------------ (6) a wrong SAS is refused

    /** (6a) the emulator is S; the host D is told a WRONG code to type (`--sas`), so D refuses. */
    @Test fun c6a_hostTypesAWrongCodeAndRefuses() {
        only("c6a")
        enableAndConfirm()
        waitFor("the host's pairing text", 60_000) { file("qr.txt") != null }
        val h = mesh.join(file("qr.txt")!!)!!
        assertTrue(h.awaitState("SHOW_SAS", 30_000)); say("SAS", h.sas); mesh.approve(null)
        val st = h.await(120_000)
        say("PAIRING", st)
        assertTrue(st != "DONE", "a wrong typed code must not pair; state=$st ${h.detail}")
        assertTrue(mesh.node!!.peers().isEmpty(), "no peer was registered")
        File(dir, "result.txt").writeText("c6a PASS")
    }

    /** (6b) the emulator is D and types a WRONG code; it refuses. */
    @Test fun c6b_emulatorTypesAWrongCodeAndRefuses() {
        only("c6b")
        enableAndConfirm()
        val qr = mesh.showCode() ?: throw AssertionError("no pairing window")
        File(dir, "my-qr.txt").writeText(qr)
        waitFor("the host joined", 90_000) { mesh.node!!.pairingHandle?.state == "AWAIT_TYPED_CODE" }
        mesh.approve("000000")
        val h = mesh.node!!.pairingHandle!!
        say("AFTER_WRONG", "${h.state} ${h.detail}")
        assertTrue(h.state != "DONE", "state=${h.state}")
        assertTrue(mesh.node!!.peers().isEmpty())
        mesh.cancelPairing()
        File(dir, "result.txt").writeText("c6b PASS")
    }

    // ------------------------------------------------------------------------------------------------------------------ (7) a Network change closes the listener

    @Test fun c7_aNewNetworkClosesTheListenerUntilReconfirmed() {
        only("c7")
        val iface = enableAndConfirm()
        Settings(ctx).lending = true
        mesh.lendScreenFront = true
        mesh.reevaluate()
        waitFor("a bound listener", 30_000) { mesh.ui.value.boundAddresses.isNotEmpty() }
        say("LISTEN", mesh.ui.value.boundAddresses.joinToString(","))
        say("READY_FOR_NETWORK_CHANGE", iface) // the driver now toggles the guest's Wi-Fi (svc wifi disable/enable)
        waitFor("the listener to close and the banner to appear", 120_000) { mesh.reevaluate(); mesh.ui.value.reconfirmWhy.isNotEmpty() && mesh.ui.value.boundAddresses.isEmpty() }
        say("CLOSED", mesh.ui.value.reconfirmWhy.first())
        assertEquals("RECONFIRM_NETWORK", (mesh.ui.value.lend as xyz.mdhv.asom.mesh.android.LendDecision.Closed).code)
        // the one-tap reconfirm opens it again
        val now = mesh.ui.value.ifaces.first { it.kind == IfaceKind.WIFI || it.kind == IfaceKind.ETHERNET }.id
        mesh.confirmNetwork(now)
        waitFor("the listener to reopen", 30_000) { mesh.reevaluate(); mesh.ui.value.boundAddresses.isNotEmpty() }
        say("REOPENED", mesh.ui.value.boundAddresses.joinToString(","))
        mesh.lendScreenFront = false
        Settings(ctx).lending = false
        File(dir, "result.txt").writeText("c7 PASS")
        assertNotNull(file("result.txt"))
    }
}
