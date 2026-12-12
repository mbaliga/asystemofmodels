package xyz.mdhv.asom.desktop.linux.control

import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import xyz.mdhv.asom.desktop.linux.Report
import xyz.mdhv.asom.desktop.vault.FileKeyVault
import xyz.mdhv.asom.meshrouter.FileTraceSink

/**
 * TWO REAL asom-node PROCESSES on loopback (the test-only loopback policy: sentinel class and -Dasom.mesh.testLoopback=true; the launcher is `NodeTestLauncher` from the
 * testkit, which runs the same `NodeMain` wiring as the installed node), two real CLIs per step under real pseudo-terminals, one real TLS 1.3 connection between them.
 * Pairing by link and typed code (a wrong code first), three streamed requests borrowed from the lender, the lender SIGKILLed (failover to the borrower's own engine), a
 * restart and a revoke, and then a leak grep for the key and the vault passphrase over every file, log, ledger, trace, decrypted peer frame and the recorded control-socket
 * traffic, with the vault as the positive control. Evidence label: LAB (one container, x86_64 Linux, JDK 21), VIRTUALIZED, NOT DEVICE EVIDENCE.
 * T17(g): the pty is a same-uid pty allocator; what the test proves is the accepting path for a terminal and (TtyHandoffProcessTest) the refusing paths for everything else.
 */
class MeshProcessIT {
    private val testkit = Path.of(System.getProperty("asom.testkitDir") ?: error("asom.testkitDir not set"))

    private fun port(): Int = java.net.ServerSocket(0).use { it.localPort }

    private fun node(name: String, vararg flags: String, home: Path = ProcKit.sandbox("asom-mesh-$name-")): ProcKit.Node {
        val cfg = home.resolve("node.json")
        // a restart keeps its configuration, so a peer's stored endpoint (this node's address and port) is still right
        if (!Files.exists(cfg)) Files.writeString(cfg, nodeConfigJson(port()))
        Files.setPosixFilePermissions(cfg, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        val tap = home.resolve("tap")
        Files.createDirectories(tap)
        Files.setPosixFilePermissions(tap, java.nio.file.attribute.PosixFilePermissions.fromString("rwxrwxrwx"))
        val cmd = listOf(
            "java", "-Dasom.mesh.testLoopback=true", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED", "-cp", "$testkit/lib/*", "xyz.mdhv.asom.desktop.testkit.NodeTestLauncher",
            "--name", name, "--dir", tap.toString(), "--config", cfg.toString(),
        ) + flags
        return ProcKit.Node(home, launcher = cmd).start()
    }

    /**
     * The governor will not serve until "other" CPU has been below eligiblePermille (default 20%) and it holds a 10-minute hold-down after a contention signal. Two JVMs, Gradle and
     * a JIT warm-up on a shared 2-core runner are above that, so the lender never left ARMED (the CI failure). The contention gates are not the test's subject, so they are set so
     * a sample below 100% is eligible and none is a drain (a permille never exceeds 1000). Everything else (power, thermal, hold-down FSM) stays real.
     */
    private fun nodeConfigJson(meshPort: Int): String =
        """{"meshPort":$meshPort,"eligibleHoldMs":0,"sampleIntervalMs":100,"cpuOtherDrainPermille":1000,"gpuOtherDrainPermille":1000,"eligiblePermille":1000}"""

    private fun diagnostics(n: ProcKit.Node): String =
        listOf(listOf("mesh", "status"), listOf("route-log"), listOf("peers")).joinToString("\n") { a -> "$ asom ${a.joinToString(" ")}\n" + n.cli(*a.toTypedArray()).let { "(${it.first}) ${it.second}${it.third}" } } +
            "\n--- node.err ---\n" + runCatching { Files.readString(n.errFile) }.getOrDefault("(unreadable)")

    private fun yes(p: ProcKit.Pty, prompt: String) { p.expect(prompt); p.write("y\n") }

    private fun enable(n: ProcKit.Node) {
        n.ctty("mesh", "enable").use { yes(it, "Enable the mesh"); assertEquals(0, it.finish().first) }
        n.ctty("lan", "confirm", "ifindex:1").use { yes(it, "Confirm ifindex:1"); assertEquals(0, it.finish().first) }
    }

    private fun tagOf(n: ProcKit.Node): String =
        Regex("tag=(\\S+)").find(n.cli("peers").second)?.groupValues?.get(1) ?: error("no peer on ${n.home}: " + n.cli("peers").second)

    private fun pair(d: ProcKit.Node, s: ProcKit.Node, typed: (String) -> List<String>): Pair<Pair<Int, String>, Pair<Int, String>> {
        d.ctty("pair", "show").use { dp ->
            val uri = dp.expect("(asom-pair:[^\\s']+)").single()
            s.ctty("pair", "join", uri).use { sp ->
                val sas = sp.expect("other device: (\\d[\\d ]*\\d)").single()
                sp.expect("Pair with it\\?"); sp.write("y\n")
                for (code in typed(sas)) { dp.expect("Type the code shown on the other device: "); dp.write("$code\n") }
                return dp.finish(90) to sp.finish(90)
            }
        }
    }

    private fun cliOk(n: ProcKit.Node, vararg a: String): String { val r = n.cli(*a); assertEquals(0, r.first, "${a.toList()}: ${r.second} ${r.third}"); return r.second }

    @Test
    fun `two node processes pair by link and typed code, borrow streamed requests, fail over, revoke, and leak nothing`() {
        val a = node("lender", "--lender")
        val b = node("borrower", "--local-busy")
        try {
            enable(a); enable(b)

            // 1. a wrong typed code is refused three times and nothing is paired
            val (dBad, sBad) = pair(a, b) { listOf("000000", "000000", "000000") }
            assertTrue(dBad.first != 0, "D must refuse a wrong code: $dBad")
            assertTrue(sBad.first != 0, "S must not be paired after a wrong code: $sBad")
            assertTrue("no paired devices" in cliOk(a, "peers") && "no paired devices" in cliOk(b, "peers"))

            // 2. the right code pairs, two-sided
            val (dOk, sOk) = pair(a, b) { listOf(it.replace(" ", "")) }
            assertEquals(0, dOk.first, dOk.second); assertEquals(0, sOk.first, sOk.second)
            val bTag = tagOf(a); val aTag = tagOf(b)
            assertTrue("status=PAIRED" in cliOk(a, "peers") && "status=PAIRED" in cliOk(b, "peers"))
            assertTrue("(self-reported)" in cliOk(a, "peers"), "a peer is shown as self-reported")

            // 3. the lender grants infer and starts lending; the borrower routes to the lender
            a.ctty("peers", "grant", bTag, "--scopes", "infer,state").use { yes(it, "Grant "); assertEquals(0, it.finish().first) }
            b.ctty("peers", "grant", aTag, "--route", "on").use { yes(it, "Grant "); assertEquals(0, it.finish().first) }
            a.ctty("lend", "on").use { yes(it, "Lend this machine"); assertEquals(0, it.finish().first) }
            val end = System.currentTimeMillis() + 30_000
            while (!cliOk(a, "mesh", "status").contains("SERVING")) { check(System.currentTimeMillis() < end) { "lender never SERVING within 30 s after `lend on`:\n" + diagnostics(a) }; Thread.sleep(300) }
            assertTrue("OPEN (lending)" in cliOk(a, "mesh", "status"), "the listener is open only for lending")

            // the borrower records a trace from here on (the leak grep below must cover a trace that exists)
            cliOk(b, "mesh", "trace", "on")
            val traceFile = b.home.resolve("state/asom/${FileTraceSink.FILE_NAME}")

            // 4. three streamed requests, served by the peer, with the answer printed by the CLI
            repeat(3) { i ->
                val out = cliOk(b, "chat", "stories15m", "hello there $i")
                assertTrue("tok0" in out, "request $i: $out")
            }
            val log = cliOk(b, "route-log")
            assertEquals(3, log.lines().count { it.contains("\"egress\":\"PEER\"") }, log)
            assertFalse(log.contains("hello there"), "no prompt text in the route log")
            Report.line("MeshProcessIT: wrong code refused x3, then paired; 3 streamed requests served by the peer process (E0 loopback, VIRTUALIZED)")

            // 5. the lender is killed: the next request fails over to the borrower's own engine
            a.process.destroyForcibly(); a.process.waitFor(30, TimeUnit.SECONDS)
            val rawFrames = ProcKit.raw(b.socket, "none", """{"id":41,"cmd":"chat","args":{"model":"stories15m","prompt":"still there?"}}""")
            val after = rawFrames.joinToString("\n")
            assertTrue("loc0" in after, "failover to the borrower's own engine: $after")
            val attempts = Regex("\"attempts\":\\s*(\\d+)").find(rawFrames.last())?.groupValues?.get(1)?.toInt()
            // Whether a peer attempt was made and failed (attempts >= 2) or the borrower had already seen the lender's session close and went straight
            // to its own engine (attempts = 1) is a race between the SIGKILL's EOF and this request (hosted CI, 2026-12-12). Both are correct; what is
            // required is that the request was answered by the local engine (above) and that the terminal row is LOCAL (below).
            assertTrue(attempts != null && attempts >= 1, "the chat result reports its attempts (attempts=$attempts): ${rawFrames.last()}")
            assertTrue(cliOk(b, "route-log").lines().last { it.contains("\"terminal\":true") }.contains("\"egress\":\"LOCAL\""))

            // 6. the lender comes back (identity, registry and mesh state persist; lending is OFF again), lends again, and the borrower revokes it
            a.close()
            val a2 = node("lender", "--lender", home = a.home)
            try {
                assertTrue("OPEN" !in cliOk(a2, "mesh", "status"), "a restarted node has no listener and is not lending")
                a2.ctty("lend", "on").use { yes(it, "Lend this machine"); assertEquals(0, it.finish().first) }
                val end2 = System.currentTimeMillis() + 30_000
                while (!cliOk(a2, "mesh", "status").contains("SERVING")) { check(System.currentTimeMillis() < end2) { "restarted lender never SERVING:\n" + diagnostics(a2) }; Thread.sleep(300) }
                // the router keeps a failed peer out for its cool-down (reservation residue, breaker): the requests are answered locally until it is usable again, then by the peer
                val back = System.currentTimeMillis() + 60_000
                var again = ""
                while (true) {
                    again = cliOk(b, "chat", "stories15m", "again")
                    if ("tok0" in again) break
                    check(System.currentTimeMillis() < back) { "the restarted lender was never used again: $again\nB: " + b.cli("mesh", "status") + "\nexplain: " + b.cli("route-log", "--explain", "stories15m").second }
                    Thread.sleep(2_000)
                }
                cliOk(b, "peers", "revoke", aTag)
                assertTrue("status=REVOKED" in cliOk(b, "peers"), "b peers")
                val frames = Files.readAllLines(b.home.resolve("tap/frames.jsonl")).size
                val afterRevoke = cliOk(b, "chat", "stories15m", "after revoke")
                assertTrue("loc0" in afterRevoke, "a revoked peer is not used: $afterRevoke")
                assertEquals(frames, Files.readAllLines(b.home.resolve("tap/frames.jsonl")).size, "no frame is exchanged with a revoked peer")
                cliOk(a2, "peers", "revoke", bTag)
                assertTrue("status=REVOKED" in cliOk(a2, "peers"), "a2 peers")
            } finally {
                a2.close()
            }

            // 7. secrets: a key and a vault passphrase go through the daemon's terminal; then every byte anywhere is searched
            val key = "sk-live-ITSECRET-4d2f8a90c1e7b3"
            val pass = "it passphrase 3391 correct horse"
            val proxyLog = b.home.resolve("proxy.log")
            b.cttyViaProxy(proxyLog, "keys", "add", "openrouter").use { p ->
                p.expect("New vault passphrase: "); p.write("$pass\n")
                p.expect("Repeat the passphrase: "); p.write("$pass\n")
                p.expect("Key for openrouter: "); p.write("$key\n")
                val (code, out) = p.finish()
                assertEquals(0, code, out)
                assertFalse(out.contains(key) || out.contains(pass), "echoed on the terminal")
            }
            assertTrue(Files.readString(proxyLog).contains("keys-add"), "the proxy really sat between the CLI and the daemon and captured the request")
            assertTrue(Files.isRegularFile(traceFile) && Files.size(traceFile) > 0, "the trace exists and is not empty, so the grep over it checks something: $traceFile")
            var files = 0; var frameLines = 0
            for (home in listOf(a.home, b.home)) Files.walk(home).use { s ->
                s.filter { Files.isRegularFile(it) && it.fileName.toString() != "keys.vault" }.forEach { f ->
                    val bytes = Files.readAllBytes(f); files++
                    val text = String(bytes, Charsets.ISO_8859_1)
                    assertFalse(text.contains(key), "the key is in $f"); assertFalse(text.contains(pass), "the passphrase is in $f")
                    if (f.fileName.toString() == "frames.jsonl") for (line in text.lines().filter { it.contains("payloadB64") }) {
                        frameLines++
                        val payload = Regex("\"payloadB64\":\"([^\"]*)\"").find(line)!!.groupValues[1]
                        val dec = String(Base64.getDecoder().decode(payload), Charsets.ISO_8859_1)
                        assertFalse(dec.contains(key) || dec.contains(pass), "a decrypted peer frame carries a secret")
                    }
                }
            }
            val vaultBytes = String(Files.readAllBytes(b.home.resolve("data/asom/keys.vault")), Charsets.ISO_8859_1)
            assertFalse(vaultBytes.contains(key) || vaultBytes.contains(pass) || vaultBytes.contains("openrouter"))
            // positive control: the vault is real and decrypts to the key with the passphrase
            val v = FileKeyVault(b.home.resolve("data/asom/keys.vault")); v.unlock(pass.toCharArray())
            assertEquals(key, String(v.get("openrouter")!!))
            assertTrue(frameLines > 0 && files > 10, "the grep covered frames and files: frames=$frameLines files=$files")
            Report.line("MeshProcessIT: key/passphrase leak grep: $files files, $frameLines decrypted peer frames, proxy capture ${Files.size(proxyLog)} bytes: 0 hits; positive control: vault decrypts to the key")
        } finally {
            b.close(); a.close()
        }
    }
}
