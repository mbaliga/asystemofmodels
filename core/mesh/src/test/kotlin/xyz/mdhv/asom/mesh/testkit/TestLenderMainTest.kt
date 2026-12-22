package xyz.mdhv.asom.mesh.testkit

import java.io.BufferedReader
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The labelled test binary, started as real processes: the lender prints a QR and the requester pairs with it, over real TLS on loopback. */
class TestLenderMainTest {
    private class Proc(val p: Process, val out: BufferedReader) {
        val lines = ArrayList<String>()

        fun until(prefix: String, timeoutMs: Long = 60_000): String? {
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                if (out.ready()) {
                    val l = out.readLine() ?: return null
                    lines += l
                    if (l.startsWith(prefix)) return l
                } else if (!p.isAlive) { while (out.ready()) lines += out.readLine(); return lines.firstOrNull { it.startsWith(prefix) } } else Thread.sleep(10)
            }
            return null
        }

        fun rest(timeoutMs: Long = 60_000): List<String> {
            p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            while (out.ready()) lines += out.readLine() ?: break
            return lines
        }
    }

    private fun start(vararg args: String, flag: Boolean = true): Proc {
        // The JVM running this test, by name: "the first java* file without a c" also matches javap and depends on directory order (CI 2026-12-10).
        val java = java.nio.file.Paths.get(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
        val cmd = ArrayList<String>().apply {
            add(java.toString()); if (flag) add("-Dasom.mesh.testLoopback=true"); add("-cp"); add(System.getProperty("java.class.path"))
            add("xyz.mdhv.asom.mesh.testkit.TestLenderMain"); addAll(args)
        }
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        val pr = pb.start()
        return Proc(pr, pr.inputStream.bufferedReader())
    }

    private fun freePort() = java.net.ServerSocket(0).use { it.localPort }

    @Test
    fun `without the test flag the binary refuses to start`() {
        val p = start("--loopback", flag = false)
        assertTrue(p.rest(30_000).any { it.startsWith("REFUSED") })
        assertEquals(2, p.p.exitValue())
    }

    @Test
    fun `a lender and a requester pair by QR and a typed SAS and the requester streams from the fake engine`() {
        val port = freePort()
        val lender = start("--loopback", "--port", "$port", "--decode-tps", "400", "--ttft-ms", "1", "--dir", Files.createTempDirectory("tl-l").toString(), "--serve-seconds", "120")
        try {
            val qr = lender.until("QR: ")
            assertNotNull(qr, "lender output: ${lender.lines}")
            val req = start("--loopback", "--role", "requester", "--port", "${freePort()}", "--join", qr.removePrefix("QR: "), "--approve", "--requests", "3", "--max-tokens", "6", "--dir", Files.createTempDirectory("tl-r").toString())
            val out = req.rest(90_000)
            assertEquals(0, req.p.exitValue(), "requester: $out / lender: ${lender.lines}")
            assertEquals(3, out.count { it.startsWith("ATTEMPT") && "Completed" in it }, "$out")
            assertTrue(lender.until("PAIRED ") != null, "lender: ${lender.lines}")
            assertTrue(lender.lines.any { it.startsWith("SAS: ") }, "the default auto-approve prints the SAS: ${lender.lines}")
        } finally {
            lender.p.destroyForcibly()
        }
    }

    @Test
    fun `a handshake that dies before any frame is reported on the lender's stdout`() {
        val port = freePort()
        val lender = start("--loopback", "--port", "$port", "--dir", Files.createTempDirectory("tl-l3").toString(), "--serve-seconds", "60")
        try {
            assertNotNull(lender.until("QR: "))
            java.net.Socket("127.0.0.1", port).use { it.getOutputStream().apply { write("GET / HTTP/1.0\r\n\r\n".toByteArray()); flush() }; Thread.sleep(500) }
            lender.until("REFUSAL ", 8_000)  // reads (and records) every line up to it; an accept error line is recorded on the way
            assertTrue(lender.lines.any { it.startsWith("REFUSAL ") || it.startsWith("ACCEPT-ERROR ") }, "no refusal or accept error was printed: ${lender.lines}")
        } finally {
            lender.p.destroyForcibly()
        }
    }

    @Test
    fun `a lender given the wrong SAS refuses the ceremony`() {
        val port = freePort()
        val lender = start("--loopback", "--port", "$port", "--sas", "000000", "--dir", Files.createTempDirectory("tl-l2").toString(), "--serve-seconds", "60")
        try {
            val qr = lender.until("QR: ")
            assertNotNull(qr)
            val req = start("--loopback", "--role", "requester", "--port", "${freePort()}", "--join", qr.removePrefix("QR: "), "--approve", "--requests", "1", "--dir", Files.createTempDirectory("tl-r2").toString())
            val out = req.rest(60_000)
            assertTrue(req.p.exitValue() != 0, "$out")
            assertTrue(out.any { it.startsWith("PAIRING ABORTED") }, "$out")
            assertTrue(lender.until("PAIRING ABORTED") != null, "${lender.lines}")
        } finally {
            lender.p.destroyForcibly()
        }
    }
}
