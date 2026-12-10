package xyz.mdhv.asom.desktop

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.mesh.InteractiveConsole
import xyz.mdhv.asom.desktop.mesh.InteractiveHost
import xyz.mdhv.asom.desktop.mesh.MeshHooks

/** `asom-node --interactive` (D-S3-14): the node's own console serves the owner verbs, on a host whose control socket is not built. */
class InteractiveHostTest {
    private class Scripted(lines: List<String>) : InteractiveConsole {
        private val rest = ArrayDeque(lines)
        val buf = ByteArrayOutputStream()
        override val out = PrintStream(buf, true, "UTF-8")
        override fun readLine(prompt: String): String? { out.print(prompt); return rest.removeFirstOrNull() }
        override fun readSecret(prompt: String): CharArray? = readLine(prompt)?.toCharArray()
        val text: String get() = buf.toString("UTF-8")
    }

    private val found = HostFinder.find(listOf(FakePlatform()))

    @Test
    fun `words split on blanks and keep a quoted part whole`() {
        assertEquals(listOf("pair", "join", "asom-pair:abc"), InteractiveHost.words("pair  join asom-pair:abc"))
        assertEquals(listOf("chat", "m", "hello there"), InteractiveHost.words("chat m \"hello there\""))
        assertEquals(emptyList(), InteractiveHost.words("   "))
        assertNull(InteractiveHost.words("chat m \"open"))
    }

    @Test
    fun `without a real console the node refuses --interactive and creates nothing`() {
        val cap = Captured()
        val code = NodeMain.runWith(listOf("--foreground", "--interactive"), cap.env(), found, MeshHooks(console = { null }), {})
        assertEquals(ExitCodes.REFUSED, code)
        assertTrue("needs a real console" in cap.errText, cap.errText)
        assertEquals("", cap.outText)
    }

    @Test
    fun `a host with no control socket serves verbs from its console and says so, and exit ends the node`() {
        val console = Scripted(listOf("mesh status", "bogus-verb", "help", "exit"))
        val cap = Captured()
        val code = NodeMain.runWith(listOf("--foreground", "--interactive"), cap.env(), found, MeshHooks(console = { console }), {})
        assertEquals(ExitCodes.OK, code)
        assertTrue("console=interactive" in cap.errText && "NOT_YET_IMPLEMENTED(DL2)" in cap.errText, cap.errText)
        assertTrue("asom> " in console.text && "exit=0" in console.text, console.text)
        assertTrue("unknown verb: bogus-verb" in console.text, console.text)
        assertTrue("verbs: mesh enable" in console.text, console.text)
        assertEquals("", cap.outText, "stdout stays empty: the console is its own stream")
    }

    @Test
    fun `a trust verb asks on the node's own console and a no answer changes nothing`() {
        val console = Scripted(listOf("mesh enable", "n", "mesh status", "exit"))
        val cap = Captured()
        val code = NodeMain.runWith(listOf("--foreground", "--interactive"), cap.env(), found, MeshHooks(console = { console }), {})
        assertEquals(ExitCodes.OK, code)
        assertTrue("Enable the mesh on this device?" in console.text, console.text)
        assertTrue("DECLINED" in console.text, console.text)
    }
}
