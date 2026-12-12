package xyz.mdhv.asom.mesh.testkit

import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import xyz.mdhv.asom.mesh.net.LoopbackPolicy

/** W08 live against a real node in BOTH roles (the node is the TLS server in one, the TLS client in the other), then the same through the `W08ServerMain` process. */
@Timeout(600)
class W08ServerMainTest {
    @BeforeTest fun on() { System.setProperty(LoopbackPolicy.FLAG, "true") }

    @AfterTest fun off() { System.clearProperty(LoopbackPolicy.FLAG) }

    private fun runRole(role: String) {
        val lines = ArrayList<String>()
        val w = W08Server { lines += it; println(it) }
        val ok = w.run(role)
        assertTrue(ok, "W08 failed in role $role: ${w.failures}")
        assertEquals(0, w.acceptedBadChains.get())
        assertEquals(0, w.honestPskClientHellos.get())
        assertTrue(w.cases.get() >= if (role == "both") 30 else 15, "cases=${w.cases.get()}")
    }

    @Test fun `W08 with the node as the TLS server (hostile client)`() = runRole("lender")

    @Test fun `W08 with the node as the TLS client (hostile server)`() = runRole("requester")

    @Test
    fun `W08ServerMain runs as its own process in both roles and exits 0`() {
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val p = ProcessBuilder(java, "-Dasom.mesh.testLoopback=true", "-cp", System.getProperty("java.class.path"), "xyz.mdhv.asom.mesh.testkit.W08ServerMain", "--role", "both").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(300, TimeUnit.SECONDS))
        assertEquals(0, p.exitValue(), out.takeLast(3000))
        assertTrue(out.contains("W08-server: PASS"), out.takeLast(2000))
        println(out.lines().filter { it.startsWith("W08-server") }.joinToString("\n"))
    }

    @Test
    fun `without the test flag the W08 main refuses to start`() {
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val p = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "xyz.mdhv.asom.mesh.testkit.W08ServerMain").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(60, TimeUnit.SECONDS)
        assertEquals(2, p.exitValue())
        assertTrue(out.contains("REFUSED"))
    }
}
