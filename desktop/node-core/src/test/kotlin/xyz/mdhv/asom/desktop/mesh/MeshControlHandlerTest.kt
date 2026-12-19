package xyz.mdhv.asom.desktop.mesh

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.desktop.Report
import xyz.mdhv.asom.desktop.control.CallerIdentity
import xyz.mdhv.asom.desktop.control.ControlCode
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.SocketKind
import xyz.mdhv.asom.desktop.control.StreamingControlHandler
import xyz.mdhv.asom.desktop.control.TrustGate
import xyz.mdhv.asom.desktop.control.VerifiedTty
import xyz.mdhv.asom.desktop.governor.LenderState
import xyz.mdhv.asom.desktop.vault.FileKeyVault

/** The verbs, behind the trust gate, with a scripted terminal in place of the handed pty. The key and passphrase leak greps and their positive control live here too. */
class MeshControlHandlerTest {
    /** A terminal that answers from a queue and records every prompt and every text the daemon wrote to it. */
    private class ScriptTty(answers: List<String> = emptyList()) : VerifiedTty {
        val queue = LinkedBlockingQueue(answers)
        val shown = StringBuilder()
        val secretsAsked = ArrayList<String>()

        private fun next(): String? = queue.poll(30, TimeUnit.SECONDS)
        override fun confirm(prompt: String): Boolean { shown.append(prompt).append('\n'); return next()?.trim()?.lowercase() in setOf("y", "yes") }
        override fun readSecret(prompt: String): CharArray? { shown.append(prompt).append('\n'); secretsAsked += prompt; return next()?.toCharArray() }
        override fun readLine(prompt: String): String? { shown.append(prompt).append('\n'); return next() }
        override fun write(text: String) { shown.append(text) }
    }

    private class Harness(val m: MeshKit.Machine) : AutoCloseable {
        var reached = 0
        val handler = MeshControlHandler(m.svc, m.ledgerFile)
        val counting = object : StreamingControlHandler {
            override fun stream(request: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) { reached++; handler.stream(request, caller, emit) }
        }
        val gate = TrustGate(SocketKind.UNIX_TTY_HANDOFF, counting)
        private var id = 0L

        fun call(cmd: ControlCommand, args: JsonObject = JsonObject(emptyMap()), tty: VerifiedTty? = null, live: MutableList<ControlResponse>? = null): Pair<List<ControlResponse>, ControlResponse> {
            val frames = java.util.concurrent.CopyOnWriteArrayList<ControlResponse>()
            gate.stream(ControlRequest(++id, cmd, args), CallerIdentity("local-uid:test", tty)) { frames += it; live?.add(it) }
            return frames.toList().dropLast(1) to frames.last()
        }

        override fun close() = m.close()
    }

    private fun harness(name: String = "h", lender: xyz.mdhv.asom.mesh.session.EnginePort? = null) = Harness(MeshKit.machine(name, lender))

    @Test
    fun `every trust-raising verb without a verified terminal is FORBIDDEN and never reaches the handler`() {
        harness().use { h ->
            val args = buildJsonObject { put("mode", "on"); put("peer", "x"); put("name", "k"); put("uri", "asom-pair:1?x"); put("model", "m") }
            val verbs = ControlCommand.entries.filter { it.requiresTtyConfirmation }
            assertEquals(13, verbs.size)
            for (v in verbs) {
                val (_, last) = h.call(v, args)
                assertEquals(ControlCode.FORBIDDEN, last.code, v.wire)
                assertFalse(last.ok)
            }
            assertEquals(0, h.reached, "the handler is never reached")
            // turning lending OFF is not trust-raising
            val (_, off) = h.call(ControlCommand.LEND, buildJsonObject { put("mode", "off") })
            assertTrue(off.ok || off.code != ControlCode.FORBIDDEN, off.message ?: "")
            assertEquals(1, h.reached)
            Report.line("MeshControlHandlerTest: 13 trust-raising verbs FORBIDDEN without a terminal, handler reached 0 times")
        }
    }

    @Test
    fun `mesh enable, lan confirm and lend ask on the terminal and a no answer changes nothing`() {
        harness().use { h ->
            val no = ScriptTty(listOf("n"))
            val (_, r) = h.call(ControlCommand.MESH_ENABLE, tty = no)
            assertEquals(ControlCode.BAD_REQUEST, r.code)
            assertTrue(r.message!!.startsWith("DECLINED"), r.message)
            assertFalse(Files.exists(h.m.svc.paths.identityDir.resolve("nik.p8")), "a declined enable creates no identity")
            val yes = ScriptTty(listOf("y"))
            assertTrue(h.call(ControlCommand.MESH_ENABLE, tty = yes).second.ok)
            assertTrue("identity key" in yes.shown, yes.shown.toString())
            // lan-confirm lists, then confirms only after a yes
            val (_, list) = h.call(ControlCommand.LAN_CONFIRM, tty = ScriptTty())
            assertTrue(list.ok && (list.result!!["interfaces"] as JsonArray).isNotEmpty())
            assertEquals(ControlCode.BAD_REQUEST, h.call(ControlCommand.LAN_CONFIRM, buildJsonObject { put("iface", "ifindex:1") }, ScriptTty(listOf("n"))).second.code)
            assertTrue(h.call(ControlCommand.LAN_CONFIRM, buildJsonObject { put("iface", "ifindex:1") }, ScriptTty(listOf("y"))).second.ok)
            assertEquals(ControlCode.BAD_REQUEST, h.call(ControlCommand.LEND, buildJsonObject { put("mode", "on") }, ScriptTty(listOf("no"))).second.code)
            assertEquals(LenderState.OFF, h.m.rt.fsm.state)
            assertTrue(h.call(ControlCommand.LEND, buildJsonObject { put("mode", "on") }, ScriptTty(listOf("yes"))).second.ok)
            assertEquals(LenderState.ARMED, h.m.rt.fsm.state.takeIf { it != LenderState.SERVING } ?: LenderState.ARMED)
        }
    }

    @Test
    fun `an unknown scope is refused, and trust prompts name the resolved peer by tag and self-reported name`() {
        harness("d", MeshKit.CatalogueScripted()).use { d ->
            harness("sidekick-device").use { s ->
                d.m.svc.meshEnable(); s.m.svc.meshEnable()
                d.m.svc.confirmNetwork("ifindex:1"); s.m.svc.confirmNetwork("ifindex:1")
                val w = d.m.svc.openPairing()
                val h = s.m.svc.joinPairing(w.qr)
                assertTrue(h.awaitState("SHOW_SAS", 20_000))
                val ha = d.m.svc.pairingHandle!!
                MeshKit.await(10_000, "D asks for the typed code") { ha.state == "AWAIT_TYPED_CODE" }
                d.m.svc.approvePairing(h.sas, true); s.m.svc.approvePairing(null, true)
                assertEquals("DONE", ha.await(20_000)); assertEquals("DONE", h.await(20_000))
                val peer = d.m.svc.peers().single()
                val prefix = peer.pin.nodeId.take(6)
                val grantedBefore = peer.inbound
                // unknown scope names are refused, none is silently dropped, and nothing was asked or granted
                for (list in listOf(listOf("bogus"), listOf("infer", "bogus"))) {
                    val tty = ScriptTty(listOf("y"))
                    val (_, r) = d.call(ControlCommand.PEER_GRANT, buildJsonObject { put("peer", prefix); put("scopes", JsonArray(list.map { JsonPrimitive(it) })) }, tty)
                    assertEquals(ControlCode.BAD_REQUEST, r.code, r.message ?: "")
                    assertTrue("unknown scope" in r.message!!, r.message)
                    assertTrue(tty.shown.isEmpty(), "no prompt for a refused request: ${tty.shown}")
                    assertEquals(grantedBefore, d.m.svc.peers().single().inbound, "nothing granted")
                }
                // the prompt carries the tag and the name the peer reports, resolved from the prefix the caller typed
                val tty = ScriptTty(listOf("n"))
                d.call(ControlCommand.PEER_GRANT, buildJsonObject { put("peer", prefix); put("scopes", JsonArray(listOf(JsonPrimitive("infer")))) }, tty)
                assertTrue(peer.pin.nodeTag in tty.shown, tty.shown.toString())
                assertTrue("sidekick-device" in tty.shown, tty.shown.toString())
                val restore = ScriptTty(listOf("n")); d.call(ControlCommand.RESTORE, buildJsonObject { put("peer", prefix) }, restore)
                assertTrue(peer.pin.nodeTag in restore.shown && "sidekick-device" in restore.shown, restore.shown.toString())
                val share = ScriptTty(listOf("n")); d.call(ControlCommand.MANIFEST_SHARE, buildJsonObject { put("peer", prefix) }, share)
                assertTrue(peer.pin.nodeTag in share.shown && "sidekick-device" in share.shown, share.shown.toString())
                // an unknown device is refused before any prompt
                val none = ScriptTty(listOf("y"))
                val (_, r) = d.call(ControlCommand.PEER_GRANT, buildJsonObject { put("peer", "ffffffffff"); put("scopes", JsonArray(listOf(JsonPrimitive("infer")))) }, none)
                assertTrue(!r.ok && none.shown.isEmpty(), none.shown.toString())
            }
        }
    }

    @Test
    fun `pair show on one verb handler and pair join on another complete, with the typed code read from the terminal`() {
        harness("d", MeshKit.CatalogueScripted()).use { d ->
            harness("s").use { s ->
                for (h in listOf(d, s)) {
                    assertTrue(h.call(ControlCommand.MESH_ENABLE, tty = ScriptTty(listOf("y"))).second.ok)
                    assertTrue(h.call(ControlCommand.LAN_CONFIRM, buildJsonObject { put("iface", "ifindex:1") }, ScriptTty(listOf("y"))).second.ok)
                }
                val dTty = ScriptTty() // the typed code is queued when S has shown it
                val dFrames = java.util.concurrent.CopyOnWriteArrayList<ControlResponse>()
                var dResult: Pair<List<ControlResponse>, ControlResponse>? = null
                val dThread = thread { dResult = d.call(ControlCommand.PAIR_SHOW, tty = dTty, live = dFrames) }
                MeshKit.await(15_000, "D streams the link and the QR") { dFrames.any { ControlStream.chunkText(it)?.contains("asom-pair:") == true } }
                val uri = Regex("asom-pair:[^\\s']+").find(dFrames.mapNotNull { ControlStream.chunkText(it) }.joinToString("\n"))!!.value
                assertTrue(dFrames.mapNotNull { ControlStream.chunkText(it) }.joinToString().any { it == '\u2588' || it == '\u2580' || it == '\u2584' }, "a half-block QR is drawn")
                val sTty = ScriptTty(listOf("y"))
                var sResult: Pair<List<ControlResponse>, ControlResponse>? = null
                val sThread = thread { sResult = s.call(ControlCommand.PAIR_JOIN, buildJsonObject { put("uri", uri) }, sTty) }
                MeshKit.await(20_000, "S shows the code") { Regex("other device: (\\d[\\d ]*\\d)").containsMatchIn(sTty.shown.toString()) }
                val code = Regex("other device: (\\d[\\d ]*\\d)").find(sTty.shown.toString())!!.groupValues[1]
                dTty.queue.add(code)
                sThread.join(40_000); dThread.join(40_000)
                assertTrue(sResult!!.second.ok, sResult!!.second.message ?: "")
                assertTrue(dResult!!.second.ok, dResult!!.second.message ?: "")
                assertEquals(1, d.m.svc.peers().size)
                assertEquals(1, s.m.svc.peers().size)
                assertTrue("Type the code shown" in dTty.shown, "D asks for the code on the terminal")
                // the code and the link are never in a response to a different caller: the status of D shows the peer by tag only
                val st = d.call(ControlCommand.MESH_STATUS).second.result.toString()
                assertFalse(st.contains(code.replace(" ", "")), "the pairing code is not in status")
            }
        }
    }

    @Test
    fun `keys add reads the key and the passphrase on the terminal and neither is in any response or file, and the vault decrypts to the key`() {
        harness().use { h ->
            val key = "sk-live-HANDLERSECRET-9f3a77c1d2e4b5a6"
            val pass = "correct horse battery STAPLE 7741"
            val tty = ScriptTty(listOf(pass, pass, key))
            val (frames, last) = h.call(ControlCommand.KEYS_ADD, buildJsonObject { put("name", "openrouter") }, tty)
            assertTrue(last.ok, last.message ?: "")
            assertEquals(3, tty.secretsAsked.size, "passphrase twice, then the key, all asked with echo off")
            // the positive control: a fresh vault object decrypts to the key
            val v2 = FileKeyVault(h.m.svc.paths.dataDir.resolve("keys.vault"))
            v2.unlock(pass.toCharArray())
            assertEquals(key, String(v2.get("openrouter")!!))
            assertEquals(listOf("openrouter"), v2.names())
            // run the rest of the surface so there is something to grep: status, route log, trace, exports, list
            h.call(ControlCommand.TRACE_ON)
            val every = StringBuilder()
            for (c in listOf(ControlCommand.STATUS, ControlCommand.MESH_STATUS, ControlCommand.KEYS_LIST, ControlCommand.LEDGER_EXPORT, ControlCommand.ROUTE_LOG, ControlCommand.TRACE_EXPORT, ControlCommand.PEERS)) {
                val (fs, l) = h.call(c)
                every.append(fs.joinToString("\n") { it.result.toString() }).append(l.result).append(l.message)
            }
            every.append(frames.joinToString("\n") { it.result.toString() }).append(last.result).append(last.message)
            every.append(tty.shown)
            var files = 0
            Files.walk(h.m.dir).use { s ->
                s.filter { Files.isRegularFile(it) && it.fileName.toString() != "keys.vault" }.forEach { f ->
                    val bytes = try {
                        Files.readAllBytes(f)
                    } catch (e: java.io.IOException) {
                        // Windows enforces file locks: a file the running node holds locked cannot be read by this scan (CI 2026-12-12).
                        // Only that case is skipped, and only on Windows; the node's own frames are grepped above. Any other failure names the file.
                        val locked = System.getProperty("os.name").startsWith("Windows") && (e.message.orEmpty().contains("another process") || e.message.orEmpty().contains("locked"))
                        if (!locked) throw java.io.IOException("cannot read $f for the leak scan: ${e.message}", e)
                        println("leak scan: skipped $f (locked by the running node on Windows)")
                        return@forEach
                    }
                    val text = String(bytes, Charsets.ISO_8859_1); files++
                    assertFalse(text.contains(key), "the key is in $f"); assertFalse(text.contains(pass), "the passphrase is in $f")
                }
            }
            assertFalse(every.contains(key) || every.contains(pass), "a response or the terminal text carried a secret")
            // the vault file itself holds neither in clear (names are inside the ciphertext too)
            val vaultText = String(Files.readAllBytes(h.m.svc.paths.dataDir.resolve("keys.vault")), Charsets.ISO_8859_1)
            assertFalse(vaultText.contains(key) || vaultText.contains("openrouter"))
            // a wrong passphrase is refused and says nothing about either value
            val bad = h.call(ControlCommand.UNLOCK, tty = ScriptTty(listOf("nope"))).second
            assertTrue(bad.ok || !(bad.message ?: "").contains(pass))
            Report.line("MeshControlHandlerTest: key and passphrase leak grep over $files files, ${every.length} response/terminal chars: 0 hits; positive control: vault decrypts to the key")
        }
    }

    @Test
    fun `exports are streamed frames with no path, the ledger export is whole rows, and the route log carries no prompt text`() {
        harness().use { h ->
            h.m.svc.meshEnable()
            h.m.ledger.appendLine("""{"ts":1,"callerPkg":"x","requestedModel":"m","egress":"local","latencyMs":1,"status":200}""")
            val (frames, last) = h.call(ControlCommand.LEDGER_EXPORT, buildJsonObject { put("path", "/etc/passwd") })
            assertTrue(last.ok)
            assertTrue(frames.all { !ControlStream.isFinal(it) })
            assertEquals(1, ControlStream.chunkText(frames.single())!!.lines().count { it.startsWith("{") })
            assertEquals(1, (last.result!!["lines"] as JsonPrimitive).content.toInt())
            // there is no verb argument that names a daemon-side path: an extra "path" is ignored, never opened
            assertTrue(frames.single().result.toString().contains("callerPkg"))
        }
    }
}
