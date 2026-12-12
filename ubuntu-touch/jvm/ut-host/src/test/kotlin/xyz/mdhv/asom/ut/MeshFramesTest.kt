package xyz.mdhv.asom.ut

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.mesh.net.Fingerprint
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.IfaceKind
import xyz.mdhv.asom.mesh.testkit.StaticInterfaces

/** The closed message types S3 added to `asom-ut-ctl/1` (private to the app), their strict decoding, and the session wiring over stdio. */
class MeshFramesTest {
    private fun decodeUi(text: String) = FrameCodec.decodeUi(text.toByteArray(Charsets.UTF_8))

    @Test
    fun everyNewUiFrameRoundTrips() {
        val frames = listOf(
            UiFrame.NetList, UiFrame.PairOpen, UiFrame.NetConfirm("eth0"), UiFrame.NetUnconfirm("eth0"), UiFrame.PairCancel,
            UiFrame.PeerOp("abcdefgh", "suspend"), UiFrame.PeerOp("abcdefgh", "restore"), UiFrame.PeerOp("abcdefgh", "forget"),
            UiFrame.PeerGrant("abcdefgh", borrow = true, status = false), UiFrame.PeerEndpoint("abcdefgh", "192.168.1.20", 11436),
        )
        for (f in frames) {
            val d = FrameCodec.decodeUi(FrameCodec.encodeUi(f))
            assertTrue(d is Decoded.Ok<*> && d.frame == f, "round trip of $f: $d")
        }
    }

    @Test
    fun newUiFramesAreStrict() {
        fun bad(text: String, why: BadFrame) = assertEquals(why, (decodeUi(text) as Decoded.Bad).reason, text)
        bad("""{"t":"peer.op","peer":"x","op":"revoke"}""", BadFrame.BAD_FIELD) // revoke is the S2 frame, not a peer.op
        bad("""{"t":"peer.op","peer":"x","op":"delete"}""", BadFrame.BAD_FIELD)
        bad("""{"t":"peer.grant","peer":"x","borrow":true}""", BadFrame.MISSING_FIELD)
        bad("""{"t":"peer.grant","peer":"x","borrow":true,"status":false,"infer":true}""", BadFrame.UNKNOWN_FIELD) // nothing but Borrow and Status can be granted
        bad("""{"t":"peer.endpoint","peer":"x","addr":"1.2.3.4","port":0}""", BadFrame.BAD_FIELD)
        bad("""{"t":"peer.endpoint","peer":"x","addr":"1.2.3.4","port":70000}""", BadFrame.BAD_FIELD)
        bad("""{"t":"net.confirm"}""", BadFrame.MISSING_FIELD)
        bad("""{"t":"net.list","x":1}""", BadFrame.UNKNOWN_FIELD)
        bad("""{"t":"pair.window"}""", BadFrame.UNKNOWN_TYPE) // a node frame is not a UI frame
        bad("""{"t":"net.discover"}""", BadFrame.UNKNOWN_TYPE) // no discovery
    }

    @Test
    fun everyNewNodeFrameRoundTrips() {
        val frames = listOf(
            NodeFrame.Net(listOf(JObject(listOf("id" to JString("eth0"))))),
            NodeFrame.PairWindow("asom-pair://x", "AAAA", 120_000, 11436, listOf("192.168.1.2")),
            NodeFrame.PairState("AWAIT_TYPED_CODE", "", ""),
            NodeFrame.MeshResult("net.confirm", "ok"),
        )
        for (f in frames) {
            val d = FrameCodec.decodeNode(FrameCodec.encode(f))
            assertTrue(d is Decoded.Ok<*> && d.frame == f, "round trip of $f: $d")
        }
        assertEquals(BadFrame.BAD_FIELD, (FrameCodec.decodeNode("""{"t":"mesh.result","what":"discover","code":"ok"}""".toByteArray()) as Decoded.Bad).reason)
    }

    private fun lines(vararg l: String) = (l.joinToString("\n") + "\n").toByteArray()

    private val hello = """{"t":"hello","v":1}"""

    private fun wifi() = Iface("wlan0", "wlan0", IfaceKind.WIFI, listOf("127.0.0.1"), Fingerprint.noGateway(IfaceKind.WIFI, "127.0.0.0/8"))
    private fun cell() = Iface("rmnet0", "rmnet0", IfaceKind.CELLULAR, listOf("10.9.9.9"), Fingerprint.noGateway(IfaceKind.CELLULAR, "10.0.0.0/8"))

    /** A whole session over the real framing with the real host: the network screen, a refused cellular confirmation, an owner act with a stale UI. */
    @Test
    fun theSessionRoutesMeshFramesAndRefusesAStaleUi() {
        val dir = Files.createTempDirectory("asom-ut-frames-")
        try {
            val layout = UtPaths.resolve(mapOf("HOME" to dir.toString())).also { UtPaths.ensure(it) }
            val ledger = FileLedger.open(layout.paths.ledgerDir.resolve("ledger.jsonl"))
            val host = UtMeshHost(layout, { ledger }, StaticInterfaces(listOf(wifi(), cell())), port = 0, deviceName = "frames-test")
            val frames = ArrayList<NodeFrame>()
            val clock = FakeClock()
            val err = ByteArrayOutputStream()
            val rc = NodeSession(
                LineReader(ByteArrayInputStream(lines(hello, """{"t":"lifecycle","state":"active"}""", """{"t":"net.list"}""", """{"t":"net.confirm","id":"rmnet0"}""",
                    """{"t":"net.confirm","id":"wlan0"}""", """{"t":"pair.open"}""", """{"t":"peers","op":"open"}""", """{"t":"pair.cancel"}""", """{"t":"shutdown"}"""))),
                { frames += it }, NodeLifecycle(clock), Diag(err), { ledger }, { JObject(emptyList()) }, mesh = host,
            ).run()
            assertEquals(0, rc)
            val net = frames.filterIsInstance<NodeFrame.Net>().single().list
            assertEquals(listOf("wifi", "cellular"), net.map { (it["kind"] as JString).value })
            val results = frames.filterIsInstance<NodeFrame.MeshResult>().map { it.what to it.code }
            assertEquals(
                listOf("net.confirm" to "KIND_NOT_CONFIRMABLE", "net.confirm" to "ok", "pair.open" to "ok", "pair.cancel" to "ok"),
                results,
            )
            val w = frames.filterIsInstance<NodeFrame.PairWindow>().single()
            assertEquals(120_000, w.windowMs)
            val peers = frames.filterIsInstance<NodeFrame.PeersList>().single()
            assertTrue(peers.list.isEmpty())
            assertTrue(frames.filterIsInstance<NodeFrame.PairState>().any { it.state == "CLOSED" && it.detail == "CANCELLED" })
            assertTrue(host.boundAddresses.isEmpty(), "the session ended: nothing listens")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun withoutAMeshTheMeshFramesAreUnsupportedExactlyAsInS2() {
        val frames = ArrayList<NodeFrame>()
        val rc = NodeSession(
            LineReader(ByteArrayInputStream(lines(hello, """{"t":"net.list"}""", """{"t":"pair.open"}""", """{"t":"revoke","peer":"x"}""", """{"t":"peer.grant","peer":"x","borrow":true,"status":true}""", """{"t":"shutdown"}"""))),
            { frames += it }, NodeLifecycle(FakeClock()), Diag(ByteArrayOutputStream()), { null }, { JObject(emptyList()) },
        ).run()
        assertEquals(0, rc)
        assertEquals(4, frames.filterIsInstance<NodeFrame.Error>().count { it.code == UiErrorCode.UNSUPPORTED_BY_DRIVER })
    }
}
