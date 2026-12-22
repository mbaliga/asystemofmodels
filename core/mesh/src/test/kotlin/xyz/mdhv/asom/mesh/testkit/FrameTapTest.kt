package xyz.mdhv.asom.mesh.testkit

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.node.ReasonToken
import xyz.mdhv.asom.mesh.session.OfferSpec
import xyz.mdhv.asom.mesh.transport.MeshConnection
import xyz.mdhv.asom.mesh.transport.TransportCounters
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.wire.ConnMode
import xyz.mdhv.asom.mesh.wire.InferOp
import xyz.mdhv.asom.mesh.wire.PeerRole

/** The decrypted-frame tap exists only under the sentinel and the flag, and sees every frame of a real session, in both directions. */
class FrameTapTest {
    @BeforeTest fun on() { System.setProperty(LoopbackPolicy.FLAG, "true") }

    @AfterTest fun off() { System.clearProperty(LoopbackPolicy.FLAG) }

    private class Stub(val inBytes: ByteArray) : MeshConnection {
        val sent = ByteArrayOutputStream()
        override val role = PeerRole.TLS_CLIENT
        override val mode = ConnMode.ESTABLISHED
        override val input: InputStream = ByteArrayInputStream(inBytes)
        override val output: OutputStream = sent
        override val peerPin: Pin? = null
        override fun counters() = TransportCounters(0, 0, true)
        override fun close() {}
    }

    private fun frame(type: Int, stream: Long, payload: ByteArray): ByteArray {
        val len = 5L + payload.size
        return byteArrayOf((len ushr 24).toByte(), (len ushr 16).toByte(), (len ushr 8).toByte(), len.toByte(), type.toByte(), (stream ushr 24).toByte(), (stream ushr 16).toByte(), (stream ushr 8).toByte(), stream.toByte()) + payload
    }

    @Test
    fun `without the flag the tap writes nothing and returns the connection untouched`() {
        val file = Files.createTempFile("tap", ".jsonl").also { Files.delete(it) }
        val tap = FrameTap(file)
        System.clearProperty(LoopbackPolicy.FLAG)
        val c = Stub(frame(0x01, 0, "{}".toByteArray()))
        assertSame(c, tap.wrap(c, "x"))
        c.input.readBytes()
        assertTrue(!Files.exists(file))
    }

    @Test
    fun `with the flag it logs a frame split across reads and a frame written in two parts`() {
        val file = Files.createTempFile("tap", ".jsonl")
        val tap = FrameTap(file, "n1")
        val inbound = frame(0x15, 3, "secret-token".toByteArray())
        val c = Stub(inbound)
        val w = tap.wrap(c, "L")
        val buf = ByteArray(5)
        var n: Int
        while (w.input.read(buf, 0, buf.size).also { n = it } >= 0) Unit
        val out = frame(0x10, 1, "{\"a\":1}".toByteArray())
        w.output.write(out, 0, 4)
        w.output.write(out, 4, out.size - 4)
        val lines = Files.readAllLines(file)
        assertEquals(2, lines.size, lines.toString())
        assertTrue("\"dir\":\"in\"" in lines[0] && "\"type\":21" in lines[0] && java.util.Base64.getEncoder().encodeToString("secret-token".toByteArray()) in lines[0])
        assertTrue("\"dir\":\"out\"" in lines[1] && "\"type\":16" in lines[1])
        assertEquals(out.toList(), c.sent.toByteArray().toList(), "the tap passes bytes through unchanged")
    }

    @Test
    fun `a node built with the tap logs every frame of a real pairing and attempt`() {
        val dir = Files.createTempDirectory("tapnode")
        val tapD = FrameTap(dir.resolve("d.jsonl"), "D")
        val tapS = FrameTap(dir.resolve("s.jsonl"), "S")
        val d = NodeKit.build("tap-lender", engine = ScriptedEngine(setOf("m"), 1000.0, 1), decorate = { c, l -> tapD.wrap(c, l) })
        val s = NodeKit.build("tap-requester", decorate = { c, l -> tapS.wrap(c, l) })
        try {
            val hs = s.node.join(d.node.openPairingWindow().qr)
            assertTrue(hs.awaitState("SHOW_SAS", 10_000))
            d.node.approve(hs.sas!!)
            s.node.approve()
            assertEquals("DONE", hs.await(10_000))
            val dPin = Pin.fromNodeId(d.nik.pin)!!
            s.node.setRoute(dPin, true)
            val key = "sk-test-DUMMY-KEY-0123456789"
            val r = s.node.executor.execute(dPin, OfferSpec("app", "r", 0, "m", InferOp.CHAT, 60_000, 4, 3, true), "{\"model\":\"m\",\"max_tokens\":3,\"x\":\"$key\"}".toByteArray(), ReasonToken.LOCAL_CALLER_REQUEST).await(15_000)
            assertTrue(r is xyz.mdhv.asom.mesh.node.PeerOutcome.Completed, "$r")
            val sFrames = Files.readAllLines(dir.resolve("s.jsonl"))
            val dFrames = Files.readAllLines(dir.resolve("d.jsonl"))
            for (name in listOf("PAIR_HELLO", "PAIR_CHALLENGE", "PAIR_DECISION", "PAIR_COMMIT", "PAIR_COMMIT_ACK", "HELLO", "HELLO_ACK", "INFER_OFFER", "INFER_BODY", "INFER_CHUNK", "INFER_END")) {
                assertTrue(sFrames.any { "\"name\":\"$name\"" in it }, "S saw $name: ${sFrames.size} frames")
                assertTrue(dFrames.any { "\"name\":\"$name\"" in it }, "D saw $name")
            }
            // the tap is how a CI job proves where a body went (the key-leak grep): decode each logged payload and look for the dummy key. Positive control: both ends hold it in INFER_BODY.
            fun carriers(lines: List<String>) = lines.filter { l ->
                val p = Regex("\"payloadB64\":\"([^\"]*)\"").find(l)!!.groupValues[1]
                key in String(java.util.Base64.getDecoder().decode(p), Charsets.ISO_8859_1)
            }.map { Regex("\"name\":\"([A-Z_]+)\"").find(it)!!.groupValues[1] }
            assertEquals(listOf("INFER_BODY"), carriers(sFrames))
            assertEquals(listOf("INFER_BODY"), carriers(dFrames))
        } finally {
            s.node.close(); d.node.close()
        }
    }
}
