package xyz.mdhv.asom.ut

import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.testkit.FixedSituation
import xyz.mdhv.asom.mesh.testkit.NodeKit
import xyz.mdhv.asom.mesh.testkit.ScriptedEngine
import xyz.mdhv.asom.mesh.testkit.StaticInterfaces
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.session.ModelOffer
import xyz.mdhv.asom.mesh.trust.Scope

/**
 * The Ubuntu Touch mesh host against a real second `MeshNode` in the same JVM, over loopback sockets (the core testkit's test-only policy). It proves the
 * rules of the package: the listener exists only inside the owner's 120 s window, on a confirmed WIFI or ETHERNET interface; a wrong typed code is refused; a
 * borrow moves content only with the UI focused; every row is a contract row.
 *
 * What it is NOT: a device, Lomiri, click confinement or a non-loopback network (see docs/s3/UBUNTU_TOUCH.md). The two-process, Ethernet version is the CI job.
 */
class MeshHostTest {
    private val modelId = "stories15m"
    private val sha = StarterCatalogue.pinnedSha256(modelId)!!

    private class CatalogueScripted : EnginePort {
        private val inner = ScriptedEngine(setOf("stories15m"), decodeTps = 400.0, ttftMs = 10)
        override fun offered(model: String): ModelOffer? = inner.offered(model)?.let { ModelOffer(it.servedModel, StarterCatalogue.pinnedSha256("stories15m")!!) }
        /** The testkit engine emits bare words; a real engine emits OpenAI stream events, which is what the requester parses. */
        override fun open(request: EngineRequest): xyz.mdhv.asom.mesh.session.EngineRun {
            val run = inner.open(request)
            return object : xyz.mdhv.asom.mesh.session.EngineRun {
                override fun cancel() = run.cancel()
                override fun next(): xyz.mdhv.asom.mesh.session.EngineEvent = when (val e = run.next()) {
                    is xyz.mdhv.asom.mesh.session.EngineEvent.Chunk -> {
                        val word = String(e.bytes, Charsets.UTF_8)
                        xyz.mdhv.asom.mesh.session.EngineEvent.Chunk("data: {\"choices\":[{\"delta\":{\"content\":\"$word\"}}]}\n\n".toByteArray(Charsets.UTF_8))
                    }
                    else -> e
                }
            }
        }
    }

    private fun fakeIface(kind: IfaceKind, id: String = "if-${kind.name.lowercase()}") =
        Iface(id, id, kind, listOf("127.0.0.1"), Fingerprint.noGateway(kind, "127.0.0.0/8"))

    private class Frames : MutableList<xyz.mdhv.asom.ut.NodeFrame> by CopyOnWriteArrayList() {
        fun <T : NodeFrame> of(c: Class<T>): List<T> = filterIsInstance(c)
    }

    private inner class Rig(ifaces: List<Iface>, windowMs: Long = 120_000) : AutoCloseable {
        val dir: Path = Files.createTempDirectory("asom-ut-mesh-")
        val layout = UtPaths.resolve(mapOf("HOME" to dir.toString())).also { UtPaths.ensure(it) }
        val ledger = FileLedger.open(layout.paths.ledgerDir.resolve("ledger.jsonl"))!!
        val frames = Frames()
        @Volatile var focused = true
        val host = UtMeshHost(layout, { ledger }, StaticInterfaces(ifaces), windowMs = windowMs, port = 0, deviceName = "ut-test").also {
            it.bind({ f -> frames += f }, { focused }, { })
        }

        override fun close() {
            host.close()
            ledger.close()
            dir.toFile().deleteRecursively()
        }
    }

    private fun lender(): xyz.mdhv.asom.mesh.testkit.KitNode {
        val l = NodeKit.build("lender", engine = CatalogueScripted(), models = listOf(modelId))
        l.situation.view = FixedSituation.serving(listOf(modelId)).copy(held = listOf(sha), backend = "cpu")
        return l
    }

    private fun waitFor(ms: Long = 8_000, what: String = "condition", cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            if (cond()) return
            Thread.sleep(10)
        }
        error("timed out waiting for $what")
    }

    private fun canConnect(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 400) }
        true
    } catch (_: java.io.IOException) {
        false
    }

    // ------------------------------------------------------------------------------------------------------------------------------ networks

    @Test
    fun onlyWifiAndEthernetCanBeConfirmed() {
        val kinds = listOf(IfaceKind.WIFI, IfaceKind.ETHERNET, IfaceKind.CELLULAR, IfaceKind.OTHER, IfaceKind.OVERLAY)
        Rig(kinds.map { fakeIface(it) }).use { r ->
            val answers = kinds.associateWith { r.host.netConfirm("if-${it.name.lowercase()}") }
            assertEquals("ok", answers[IfaceKind.WIFI])
            assertEquals("ok", answers[IfaceKind.ETHERNET])
            for (k in listOf(IfaceKind.CELLULAR, IfaceKind.OTHER, IfaceKind.OVERLAY)) assertEquals("KIND_NOT_CONFIRMABLE", answers[k], "$k must be refused")
            val listed = r.host.netList().associate { (it["id"] as xyz.mdhv.asom.manifest.json.JString).value to it }
            assertEquals("other", (listed["if-overlay"]!!["kind"] as xyz.mdhv.asom.manifest.json.JString).value, "an overlay interface is shown as other: UT does not take part in an overlay")
            assertEquals("NO_SUCH_INTERFACE", r.host.netConfirm("if-missing"))
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ the window

    @Test
    fun noWindowWithoutAConfirmedNetworkOrWithoutFocus() {
        Rig(listOf(fakeIface(IfaceKind.WIFI))).use { r ->
            assertEquals("NO_CONFIRMED_NETWORK", r.host.pairOpen())
            assertEquals("ok", r.host.netConfirm("if-wifi"))
            r.focused = false
            assertEquals("NOT_FOCUSED", r.host.pairOpen())
            assertFalse(r.host.windowOpen)
            assertTrue(r.host.boundAddresses.isEmpty(), "nothing listens")
        }
    }

    @Test
    fun theListenerExistsOnlyInsideTheWindowAndClosesWithIt() {
        for (kind in listOf(IfaceKind.WIFI, IfaceKind.ETHERNET)) {
            Rig(listOf(fakeIface(kind)), windowMs = 1_500).use { r ->
                assertEquals("ok", r.host.netConfirm("if-${kind.name.lowercase()}"))
                // confirmed, node not yet enabled: no listener
                assertTrue(r.host.boundAddresses.isEmpty())
                assertEquals("ok", r.host.pairOpen())
                val w = r.frames.of(NodeFrame.PairWindow::class.java).single()
                assertTrue(w.qr.startsWith("asom"), "the QR text is the core's pairing URI")
                assertEquals(1_500, w.windowMs)
                assertTrue(w.png.isNotEmpty())
                val png = java.util.Base64.getDecoder().decode(w.png)
                assertEquals(listOf(0x89, 0x50, 0x4E, 0x47), png.take(4).map { it.toInt() and 0xFF }, "a PNG")
                assertTrue(r.host.windowOpen)
                assertEquals(listOf("127.0.0.1"), r.host.boundAddresses)
                val port = r.host.node!!.boundPorts.single()
                assertTrue(canConnect(port), "$kind: the listener accepts while the window is open")
                waitFor(what = "the window to close") { !r.host.windowOpen }
                waitFor(what = "the listener to close") { r.host.boundAddresses.isEmpty() }
                assertFalse(canConnect(port), "$kind: nothing listens after the window")
                assertTrue(r.frames.of(NodeFrame.PairState::class.java).any { it.state == "CLOSED" && it.detail == "WINDOW_EXPIRED" })
            }
        }
    }

    @Test
    fun anEnabledNodeWithNoWindowBindsNothing() {
        // a borrow needs the node enabled (core couples dialling to enable); the host must still not listen
        lender().let { l ->
            Rig(listOf(fakeIface(IfaceKind.WIFI))).use { r ->
                assertEquals("ok", r.host.netConfirm("if-wifi"))
                val node = r.host.node!!
                assertFalse(node.enabled)
                // enable exactly as the borrow path does, then give the housekeeping thread time to run several ticks
                val enable = UtMeshHost::class.java.getDeclaredMethod("ensureEnabled").also { it.isAccessible = true }
                enable.invoke(r.host)
                assertTrue(node.enabled)
                Thread.sleep(1_500)
                assertTrue(node.boundAddresses.isEmpty(), "enabled for a dial, listening on nothing: ${node.boundAddresses}")
                // pairing a device after a borrow must still bind the window's listener on the already-enabled node
                assertEquals("ok", r.host.pairOpen())
                assertTrue(node.enabled && node.boundAddresses.isNotEmpty(), "the window bound: ${node.boundAddresses}")
                assertEquals("ok", r.host.pairCancel())
                waitFor(what = "the window to close") { !r.host.windowOpen }
            }
            l.node.close()
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ pairing, borrowing, focus

    private fun pairWith(r: Rig, l: xyz.mdhv.asom.mesh.testkit.KitNode, typedOverride: String? = null): String {
        assertEquals("ok", r.host.netConfirm("if-wifi"))
        r.frames.clear()
        assertEquals("ok", r.host.pairOpen())
        val w = r.frames.of(NodeFrame.PairWindow::class.java).single()
        val h = l.node.join(w.qr)
        assertTrue(h.awaitState("SHOW_SAS", 8_000), "the scanner shows the code (state ${h.state}, ${h.detail})")
        val sas = h.sas!!
        l.node.approve(null, true) // the scanner's owner confirms the code it shows
        val typed = when {
            typedOverride == null -> sas
            typedOverride == "wrong" -> if (sas == "999999") "000000" else "999999"
            else -> typedOverride
        }
        assertEquals("ok", r.host.pairTyped(typed))
        return sas
    }

    @Test
    fun aWrongTypedCodeIsRefusedAndTheWindowCloses() {
        val l = lender()
        Rig(listOf(fakeIface(IfaceKind.WIFI))).use { r ->
            val sas = pairWith(r, l, typedOverride = "wrong")
            // the core lets the owner retype a few times, then aborts: every wrong code is refused, none pairs
            var tries = 0
            while (r.frames.of(NodeFrame.PairState::class.java).none { it.state == "ABORTED" || it.state == "DONE" } && tries < 6) {
                Thread.sleep(200)
                r.host.pairTyped(if (sas == "999999") "000000" else "999999")
                tries++
            }
            waitFor(what = "the ceremony to abort") { r.frames.of(NodeFrame.PairState::class.java).any { it.state == "ABORTED" || it.state == "DONE" } }
            assertTrue(r.frames.of(NodeFrame.PairState::class.java).any { it.state == "ABORTED" }, "a wrong typed code never pairs: ${r.frames.of(NodeFrame.PairState::class.java).map { it.state }}")
            assertTrue(r.host.node!!.peers().isEmpty(), "nothing was paired")
            waitFor(what = "the window to close") { !r.host.windowOpen }
            assertTrue(r.host.boundAddresses.isEmpty())
        }
        l.node.close()
    }

    @Test
    fun pairBorrowFiveTimesAndFocusGating() {
        val l = lender()
        Rig(listOf(fakeIface(IfaceKind.WIFI))).use { r ->
            pairWith(r, l)
            waitFor(what = "the pairing to finish") { r.frames.of(NodeFrame.PairState::class.java).any { it.state == "DONE" } }
            waitFor(what = "the window to close") { !r.host.windowOpen }
            val peers = r.host.peersDetail()
            assertEquals(1, peers.size)
            val tag = (peers[0]["peer"] as xyz.mdhv.asom.manifest.json.JString).value
            assertEquals("ok", r.host.peerGrant(tag, borrow = true, status = false))
            assertEquals("ok", r.host.peerEndpoint(tag, "127.0.0.1", l.node.boundPorts.single()))
            val grants = r.host.node!!.peers().single()
            assertTrue(grants.outboundAllowed)
            assertEquals(emptyList(), grants.granted.filter { it != Scope.STATE }, "only Borrow and Status can be granted")

            // five borrows, focused
            for (i in 1..5) {
                val out = Frames()
                r.host.requester().start(UiFrame.Borrow("b$i", modelId, listOf(ChatMessage("user", "hi")), 6, true)) { f -> out += f }
                waitFor(what = "borrow $i to end") { out.any { it is NodeFrame.End || it is NodeFrame.Error } }
                assertTrue(out.none { it is NodeFrame.Error }, "borrow $i: ${out.filterIsInstance<NodeFrame.Error>()}")
                val text = out.filterIsInstance<NodeFrame.Chunk>().joinToString("") { it.delta }
                assertTrue(text.contains("tok0"), "borrow $i streamed the lender's tokens: '$text'")
                val rec = out.filterIsInstance<NodeFrame.End>().single().record
                assertEquals("peer", (rec["egress"] as xyz.mdhv.asom.manifest.json.JString).value)
                assertEquals("peer", (rec["servedClass"] as xyz.mdhv.asom.manifest.json.JString).value)
            }
            assertTrue(r.host.boundAddresses.isEmpty(), "borrowing opened no listener")

            // the ledger holds contract rows for them, written by the same file the session uses
            val rows = LedgerFile.scan(r.layout.paths.ledgerDir.resolve("ledger.jsonl"), 0, 500).map { ContractRows.fromRow(it) }
            val terminals = rows.filter { it.terminal == true }
            assertEquals(5, terminals.size, "one terminal row per borrow")
            assertTrue(terminals.all { it.callerPkg == UT_CALLER_PKG && it.egress == Egress.PEER && it.servedClass == Egress.PEER })
            assertTrue(rows.any { it.meshKind != null }, "the dial and attempt rows are there too")

            // unfocused: no dial, no frame, no new session
            val (admitted0, _) = r.host.gateCounts()
            assertTrue(l.node.sessions.openSessions().isNotEmpty(), "the borrows left a session to the lender open")
            r.focused = false // losing focus alone must close the peer session, with no hand-made goAway
            waitFor(what = "the lender to see 0 open sessions after focus loss") { l.node.sessions.openSessions().isEmpty() }
            // the lender sees the close first; the borrower's own bookkeeping follows a moment later (a race on hosted CI, 2026-12-12), so poll, then assert
            waitFor(what = "the borrower to hold no session either") { r.host.node!!.sessions.openSessions().isEmpty() }
            assertTrue(r.host.node!!.sessions.openSessions().isEmpty(), "the borrower holds no session either")
            Thread.sleep(500) // the session-close rows are written by the driver threads
            val rowsBefore = LedgerFile.scan(r.layout.paths.ledgerDir.resolve("ledger.jsonl"), 0, 500).size
            val out = Frames()
            r.host.requester().start(UiFrame.Borrow("b-unfocused", modelId, listOf(ChatMessage("user", "hi")), 6, true)) { f -> out += f }
            waitFor(what = "the refusal") { out.any { it is NodeFrame.End || it is NodeFrame.Error } }
            assertTrue(out.any { it is NodeFrame.Error }, "an unfocused borrow is refused")
            assertEquals(null, r.host.reason(), "no reason token while unfocused")
            assertEquals(admitted0, r.host.gateCounts().first, "the gate admitted nothing")
            assertEquals(0, l.node.sessions.openSessions().size, "the lender saw no connection")
            val rowsAfter = LedgerFile.scan(r.layout.paths.ledgerDir.resolve("ledger.jsonl"), 0, 500).map { ContractRows.fromRow(it) }
            assertTrue(rowsAfter.drop(rowsBefore).none { it.meshKind != null }, "no dial, offer or attempt row was written for the refused borrow")
            r.focused = true
            assertNotNull(r.host.reason())
        }
        l.node.close()
    }
}
