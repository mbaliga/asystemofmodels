package xyz.mdhv.asom.wear

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.node.PeerOutcome
import xyz.mdhv.asom.mesh.session.OfferSpec
import xyz.mdhv.asom.mesh.wire.InferOp

/**
 * E3 EMULATOR EVIDENCE (CI only, driven by `mesh-android/ci/emulator_mesh.sh`; the Wear OS emulator, API 34): the watch is D. It shows its code on its confirmed
 * address, the host requester (`TestLenderMain --role requester`, whose `a=` endpoint the driver points at the emulator console redirect) joins and the driver types the
 * code shown to it; then, with the SAME host identity serving as a lender advertised at 10.0.2.2, the watch borrows ONE answer. The watch never lends and holds no key.
 * Phones and real watches are NEEDS-DEVICE-VALIDATION.
 */
@RunWith(AndroidJUnit4::class)
class WearMeshE3Test {
    private val args = InstrumentationRegistry.getArguments()
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val dir: File get() = (ctx.getExternalFilesDir("e3") ?: ctx.filesDir).also { it.mkdirs() }

    private fun say(k: String, v: Any?) { Log.i("ASOM_E3", "$k=$v"); println("ASOM_E3 $k=$v") }

    private fun waitFor(what: String, ms: Long, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return; Thread.sleep(200) }
        throw AssertionError("timed out waiting for $what")
    }

    private fun file(name: String): String? = File(dir, name).takeIf { it.isFile }?.readText()?.trim()

    @Test fun w1_watchShowsItsCodeThePeerJoinsAndOneBorrowCompletes() {
        assumeTrue(args.getString("asom.e3.case") == "w1")
        WearServiceLocator.init(ctx)
        val mesh = WearServiceLocator.mesh
        assertEquals(null, mesh.enable(), "enable")
        val i = mesh.ui.value.ifaces.firstOrNull { it.kind == IfaceKind.WIFI } ?: mesh.ui.value.ifaces.firstOrNull { it.kind == IfaceKind.ETHERNET }
            ?: throw AssertionError("no WIFI or ETHERNET interface: ${mesh.ui.value.ifaces}")
        mesh.confirm(i.id)
        say("IFACE", "${i.id} ${i.kind}"); say("ADDR", i.addresses.joinToString(","))
        say("KEYSTORAGE", mesh.ui.value.nodeEnabled.let { mesh.node?.config?.keyTier?.wire })
        val qr = mesh.showCode() ?: throw AssertionError("no pairing window: ${mesh.ui.value.message}")
        File(dir, "my-qr.txt").writeText(qr)
        say("LISTEN", mesh.node!!.boundAddresses.joinToString(","))
        // D role: the host requester joined; the driver reads its SAS and pushes sas.txt
        waitFor("the code typed from the host's screen", 120_000) { file("sas.txt") != null }
        mesh.approve(file("sas.txt")!!)
        waitFor("pairing", 60_000) { mesh.node!!.peers().isNotEmpty() }
        val peer = mesh.node!!.peers().first().pin
        mesh.setBorrow(peer, true) // the one T5 box a watch has; it grants nothing inbound
        say("PAIRED", peer.nodeId)
        assertTrue(mesh.node!!.peers().first().granted.none { it.wire == "infer" }, "the watch never lends: no inbound infer scope")

        // phase B: the same host identity now serves as a lender at 10.0.2.2:<port>
        waitFor("the host lender", 120_000) { file("phase-b.txt") != null }
        val hostPort = file("phase-b.txt")!!.toInt()
        say("ENDPOINT", mesh.node!!.addUserEndpoint(peer, "10.0.2.2", hostPort)::class.simpleName)
        val spec = OfferSpec("e3-wear", "wear-1-${System.nanoTime()}", 0, "stories15m", InferOp.CHAT, 60_000, 8, 16, true)
        val body = """{"model":"stories15m","max_tokens":16,"messages":[{"role":"user","content":"hello"}]}""".toByteArray()
        val out = mesh.node!!.executor.execute(peer, spec, body).await(90_000)
        say("BORROW", out::class.simpleName)
        assertTrue(out is PeerOutcome.Completed, "one borrow from the host lender completes: $out")
        File(dir, "ledger.json").writeText(xyz.mdhv.asom.ledger.LedgerExport.toJson(WearServiceLocator.ledgerDb.dao().allForExport()))
        File(dir, "result.txt").writeText("w1 PASS")
    }
}
