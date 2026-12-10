package xyz.mdhv.asom.mesh.testkit

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Base64
import xyz.mdhv.asom.mesh.net.LoopbackPolicy
import xyz.mdhv.asom.mesh.transport.MeshConnection
import xyz.mdhv.asom.mesh.transport.TransportCounters
import xyz.mdhv.asom.mesh.trust.Pin
import xyz.mdhv.asom.mesh.wire.ConnMode
import xyz.mdhv.asom.mesh.wire.FrameTypes
import xyz.mdhv.asom.mesh.wire.PeerRole

/**
 * TEST-ONLY decrypted-frame logger (S3_PLAN 7.1). It wraps a [MeshConnection] and writes one JSON line per frame, after decryption on the way in and before
 * encryption on the way out: `{"dir","type","name","stream","len","payloadB64"}`. It exists so that a CI job can grep every frame a node ever sent or received
 * (the key-leak check). It is enabled ONLY when [TestOnlySentinel] is on the class path (it is in `testFixtures`, never in a shipped jar) AND
 * `-Dasom.mesh.testLoopback=true` is set; otherwise [wrap] returns the connection untouched and nothing is written.
 */
class FrameTap(private val file: Path, private val node: String = "node") {
    private val lock = Any()

    /** True when the tap would write: the sentinel is loaded (it is, here) and the test flag is set. */
    val active: Boolean get() = LoopbackPolicy.allowed()

    fun wrap(conn: MeshConnection, label: String): MeshConnection = if (!active) conn else Tapped(conn, label)

    private fun line(label: String, dir: String, type: Int, stream: Long, payload: ByteArray) {
        val name = runCatching { FrameTypes.nameOf(type) }.getOrDefault("0x" + Integer.toHexString(type))
        val s = "{\"node\":\"$node\",\"conn\":\"$label\",\"dir\":\"$dir\",\"type\":$type,\"name\":\"$name\",\"stream\":$stream,\"len\":${payload.size},\"payloadB64\":\"${Base64.getEncoder().encodeToString(payload)}\"}\n"
        synchronized(lock) { Files.writeString(file, s, StandardOpenOption.CREATE, StandardOpenOption.APPEND) }
    }

    /** Re-frames a byte stream: `len(4) type(1) stream(4) payload`, with `len = 5 + payload`. A partial frame waits for more bytes. */
    private inner class Reframer(private val label: String, private val dir: String) {
        private var buf = ByteArray(0)

        @Synchronized fun feed(b: ByteArray, off: Int, len: Int) {
            buf += b.copyOfRange(off, off + len)
            while (buf.size >= 9) {
                val l = ((buf[0].toLong() and 0xFF) shl 24) or ((buf[1].toLong() and 0xFF) shl 16) or ((buf[2].toLong() and 0xFF) shl 8) or (buf[3].toLong() and 0xFF)
                if (l < 5 || l > 16_777_221L) { buf = ByteArray(0); return }
                val total = (4 + l).toInt()
                if (buf.size < total) return
                val type = buf[4].toInt() and 0xFF
                val stream = ((buf[5].toLong() and 0xFF) shl 24) or ((buf[6].toLong() and 0xFF) shl 16) or ((buf[7].toLong() and 0xFF) shl 8) or (buf[8].toLong() and 0xFF)
                line(label, dir, type, stream, buf.copyOfRange(9, total))
                buf = buf.copyOfRange(total, buf.size)
            }
        }
    }

    private inner class Tapped(private val inner: MeshConnection, label: String) : MeshConnection {
        private val rin = Reframer(label, "in")
        private val rout = Reframer(label, "out")
        override val role: PeerRole get() = inner.role
        override val mode: ConnMode get() = inner.mode
        override val peerPin: Pin? get() = inner.peerPin

        override val input: InputStream = object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                while (true) {
                    val n = read(one, 0, 1)
                    if (n < 0) return -1
                    if (n == 1) return one[0].toInt() and 0xFF
                }
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int = inner.input.read(b, off, len).also { if (it > 0) rin.feed(b, off, it) }

            override fun close() = inner.close()
        }

        override val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                rout.feed(b, off, len)
                inner.output.write(b, off, len)
            }

            override fun close() = inner.close()
        }

        override fun counters(): TransportCounters = inner.counters()

        override fun close() = inner.close()
    }
}
