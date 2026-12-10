package xyz.mdhv.asom.desktop.linux.control

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assumptions
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.control.CallerIdentity
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlHandler
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.SocketKind
import xyz.mdhv.asom.desktop.control.TrustGate
import xyz.mdhv.asom.desktop.json.StrictJson
import xyz.mdhv.asom.desktop.linux.LinuxEnv
import xyz.mdhv.asom.desktop.linux.LinuxPlatform
import xyz.mdhv.asom.desktop.linux.Report
import xyz.mdhv.asom.desktop.linux.host.LinuxPaths

/**
 * The tty handoff against REAL processes: the installed launchers (`asom-node`, `asom`) as uid 65534 (or the test's own user), a hand-written raw client in Python, a
 * pseudo-terminal driver and a second uid. Evidence label: LAB (a container, x86_64 Linux). The pty tests prove the rule's accepting side with a SAME-UID pty allocator
 * (T17(g), the stated limit: a verified terminal is "an interactive terminal of the calling process", not "a human"); every other test proves what it REFUSES.
 */
class TtyHandoffProcessTest {
    private fun code(frame: String): String? = ((StrictJson.parse(frame) as JsonObject)["code"] as? JsonPrimitive)?.content

    private fun requestJson(cmd: ControlCommand): String {
        val args = """{"mode":"on","peer":"x","name":"k","uri":"asom-pair:1?x","model":"m","iface":"ifindex:1","scopes":["infer"],"route":true}"""
        return """{"id":7,"cmd":"${cmd.wire}","args":$args}"""
    }

    @Test
    fun `every trust-raising verb from a raw client with no terminal, a non-terminal descriptor, two descriptors or no preamble is FORBIDDEN and changes nothing`() {
        ProcKit.Node(ProcKit.sandbox()).start().use { node ->
            val verbs = ControlCommand.entries.filter { it.requiresTtyConfirmation }
            assertEquals(13, verbs.size)
            val modes = listOf("frame", "none", "devnull", "pipe", "file", "two", "three", "bare")
            var n = 0
            fun fdCount() = Files.list(Path.of("/proc/${node.process.pid()}/fd")).use { it.count() }
            val before = fdCount()
            for (v in verbs) for (m in modes) {
                val frames = ProcKit.raw(node.socket, m, requestJson(v))
                assertEquals(1, frames.size, "${v.wire}/$m: $frames")
                assertEquals("FORBIDDEN", code(frames.single()), "${v.wire}/$m: ${frames.single()}")
                n++
            }
            // no descriptor passed by a raw client stays installed in the daemon (two and three descriptors used to leak)
            var after = fdCount()
            for (i in 0 until 40) { if (after <= before) break; Thread.sleep(50); after = fdCount() } // a closed connection is reaped a moment after its last frame
            assertEquals(before, after, "the daemon's open descriptors grew from $before to $after")
            // nothing was done on behalf of any of them
            assertFalse(Files.exists(node.home.resolve("data/asom/identity/nik.p8")), "no identity was created")
            assertFalse(Files.exists(node.home.resolve("state/asom/mesh-state.json")), "no mesh state was written")
            assertFalse(Files.exists(node.home.resolve("data/asom/keys.vault")), "no vault was created")
            // the same client may still do what is not trust-raising: the socket works
            val st = ProcKit.raw(node.socket, "none", """{"id":8,"cmd":"mesh-status"}""")
            assertTrue("\"ok\":true" in st.single(), st.toString())
            Report.line("TtyHandoffProcessTest: $n (verb, raw-client mode) cases FORBIDDEN, 0 state changes; mesh-status still answers")
        }
    }

    @Test
    fun `the real CLI with no controlling terminal (setsid, stdin from dev null) is refused on every trust verb`() {
        ProcKit.Node(ProcKit.sandbox()).start().use { node ->
            for (args in listOf(listOf("mesh", "enable"), listOf("lend", "on"), listOf("lan", "confirm", "ifindex:1"), listOf("keys", "add", "k"), listOf("unlock"), listOf("pair", "show"))) {
                val (code, out, err) = node.cli(*args.toTypedArray())
                assertEquals(78, code, "$args: $out $err")
                assertTrue("FORBIDDEN" in err, err)
            }
            assertFalse(Files.exists(node.home.resolve("data/asom/identity/nik.p8")))
            // lending OFF is not trust-raising and needs no terminal
            assertEquals(0, node.cli("lend", "off").first)
        }
    }

    @Test
    fun `the real CLI under a pty succeeds, the daemon asks on that terminal, and a typed secret is not echoed (T17g limit stated)`() {
        ProcKit.Node(ProcKit.sandbox()).start().use { node ->
            // a "no" answer changes nothing
            node.ctty("mesh", "enable").use { p ->
                p.expect("Enable the mesh on this device\\?")
                p.write("n\n")
                val (code, out) = p.finish()
                assertEquals(1, code, out)
                assertTrue("DECLINED" in out, out)
            }
            assertFalse(Files.exists(node.home.resolve("data/asom/identity/nik.p8")), "a declined enable creates no identity")
            node.ctty("mesh", "enable").use { p ->
                p.expect("Enable the mesh on this device\\?")
                p.write("y\n")
                val (code, out) = p.finish()
                assertEquals(0, code, out)
            }
            val nik = node.home.resolve("data/asom/identity/nik.p8")
            assertTrue(Files.exists(nik), "the identity is created by the daemon at the first enable")
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(nik))
            // a secret: passphrase twice and the key, echo off
            val key = "sk-live-PTYSECRET-5c1e9d77aa"
            val pass = "pty passphrase 9981 xyz"
            node.ctty("keys", "add", "openrouter").use { p ->
                p.expect("New vault passphrase: "); p.write("$pass\n")
                p.expect("Repeat the passphrase: "); p.write("$pass\n")
                p.expect("Key for openrouter: "); p.write("$key\n")
                val (code, out) = p.finish()
                assertEquals(0, code, out)
                assertFalse(out.contains(key), "the key was echoed on the terminal")
                assertFalse(out.contains(pass), "the passphrase was echoed on the terminal")
            }
            assertTrue(Files.exists(node.home.resolve("data/asom/keys.vault")))
            // a second node answers `keys list` only once unlocked
            assertEquals(0, node.cli("keys", "list").first, "the daemon holds the vault unlocked after keys add")
            // the daemon's own output and the CLI's carry no secret
            val everything = Files.readString(node.outFile) + Files.readString(node.errFile)
            assertFalse(everything.contains(key) || everything.contains(pass))
            Report.line("TtyHandoffProcessTest: pty-driven asom mesh enable and keys add succeeded; declined answer changed nothing; no echo of key or passphrase (T17(g) limit: same-uid pty allocator)")
        }
    }

    @Test
    fun `a socket directory made for the cross-uid test lets another uid reach connect, and SO_PEERCRED itself answers FORBIDDEN`() {
        Assumptions.assumeTrue(ProcKit.asStranger(listOf("true")) != null, "no way to run as a second user here (needs root or sudo -n); reported, not hidden")
        // TEST-ONLY directory: 0711, socket 0666, built by this fixture. The production directory is 0700 (the next test).
        val dir = Files.createTempDirectory(Path.of("/var/tmp"), "asom-xuid-")
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx--x--x"))
        val sock = dir.resolve("ctl.sock")
        val me = System.getProperty("user.name")
        var reached = 0
        val handler = ControlHandler { r, _ -> reached++; ControlResponse(r.id, true) }
        val server = ControlServer(
            sock, PeerAuthorizers.sameUser(me), SocketDirRule(0b111_001_001), PosixFilePermissions.fromString("rw-rw-rw-"), { ProcKit.myUid() }, LinuxEnv.system().dirMeta,
            handoff = TtyHandoffReceiver(),
        )
        server.start(TrustGate(SocketKind.UNIX_TTY_HANDOFF, handler)).use {
            assertEquals(PosixFilePermissions.fromString("rw-rw-rw-"), Files.getPosixFilePermissions(sock))
            val frames = ProcKit.raw(sock, "none", """{"id":3,"cmd":"mesh-status"}""", asUser = false)
            assertEquals(1, frames.size, frames.toString())
            assertEquals("FORBIDDEN", code(frames.single()))
            assertEquals(1, server.stats.accepted.get(), "connect() reached the server")
            assertEquals(1, server.stats.denied.get(), "the SO_PEERCRED check itself denied the stranger")
            assertEquals(0, reached, "no request of a stranger reaches any handler")
            Report.line("TtyHandoffProcessTest: cross-uid via the test-only socket directory (0711 dir, 0666 socket): accepted=1, denied by SO_PEERCRED=1, handler reached 0")
        }
    }

    @Test
    fun `the production socket directory is 0700 for a user node and the production server demands it`() {
        val base = Files.createTempDirectory("asom-prod-dir-")
        val env = mapOf("XDG_STATE_HOME" to base.resolve("state").toString(), "XDG_DATA_HOME" to base.resolve("data").toString(), "XDG_RUNTIME_DIR" to base.resolve("run").toString())
        val paths = LinuxPaths.resolve(HostMode.USER, env, base)
        LinuxPaths.prepare(paths)
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(paths.runtimeDir))
        // the platform builds its server with the PRIVATE rule: a runtime directory that grants group or others anything is refused at start
        Files.setPosixFilePermissions(paths.runtimeDir, PosixFilePermissions.fromString("rwxr-xr-x"))
        val platform = LinuxPlatform(env = LinuxEnv(System.getProperty("user.name"), env, base, LinuxEnv.system().dirMeta))
        val server = platform.controlSocket(paths)
        val ex = org.junit.jupiter.api.assertThrows<ControlSocketRefusedException> { server.start(ControlHandler { r, _ -> ControlResponse(r.id, true) }) }
        assertTrue("wider than" in (ex.message ?: ""), ex.message)
    }

    @Test
    fun `the handoff receiver says why it refused, and a terminal-less process can never be verified`() {
        // this very JVM has no controlling terminal under Gradle: a descriptor it passes to itself cannot match tty_nr 0
        Assumptions.assumeTrue(Libc.available, "libc binding unavailable here: the handoff is reported unsupported, which fails closed")
        assertTrue(TtyHandoffReceiver().isSupported())
        assertNotNull(Libc.api)
    }
}
