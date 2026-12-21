package xyz.mdhv.asom.desktop.mesh

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import xyz.mdhv.asom.desktop.control.CallerIdentity
import xyz.mdhv.asom.desktop.control.ControlCode
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.StreamingControlHandler
import xyz.mdhv.asom.desktop.control.VerifiedTty
import xyz.mdhv.asom.desktop.vault.VaultException
import xyz.mdhv.asom.mesh.trust.Scope

/**
 * The handler behind [xyz.mdhv.asom.desktop.control.TrustGate]: one function per control verb. A trust-raising verb only reaches it with a verified tty (the
 * gate), and it STILL asks the owner on that tty (y/N, the typed pairing code, the key, the passphrase), which the DAEMON reads itself with echo off: a secret
 * is never a frame. It names no caller path: exports are streamed back and the CLI writes them.
 *
 * Every typed refusal comes back as `BAD_REQUEST` with `result.refused = <CODE>`; the message never carries a key, a passphrase or a token.
 */
class MeshControlHandler(
    private val svc: MeshService,
    private val ledgerFile: Path,
    private val onShutdown: () -> Unit = {},
) : StreamingControlHandler {

    override fun stream(request: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        val id = request.id
        try {
            dispatch(request, caller, emit)
        } catch (e: MeshRefused) {
            emit(ControlResponse(id, false, ControlCode.BAD_REQUEST, "${e.code}: ${e.message}", JsonObject(mapOf("refused" to JsonPrimitive(e.code)))))
        } catch (e: VaultException) {
            emit(ControlResponse(id, false, ControlCode.BAD_REQUEST, "VAULT: ${e.message}", JsonObject(mapOf("refused" to JsonPrimitive("VAULT")))))
        } catch (e: IllegalArgumentException) {
            emit(ControlResponse(id, false, ControlCode.BAD_REQUEST, "BAD_REQUEST: ${e.message}"))
        }
    }

    private fun ok(id: Long, result: JsonObject) = ControlResponse(id, true, null, null, result)

    private fun denied(id: Long, what: String) = ControlResponse(id, false, ControlCode.BAD_REQUEST, "DECLINED: $what was not confirmed", JsonObject(mapOf("refused" to JsonPrimitive("DECLINED"))))

    private fun needTty(id: Long, caller: CallerIdentity): VerifiedTty? = caller.tty

    private fun dispatch(r: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        val id = r.id
        val a = r.args
        when (r.command) {
            ControlCommand.STATUS, ControlCommand.MESH_STATUS -> emit(ok(id, svc.status()))
            ControlCommand.WATCH -> emit(ControlResponse.notImplemented(id, "watch", "DL2"))
            ControlCommand.BENCH -> emit(ControlResponse.notImplemented(id, "bench", "DL5"))
            ControlCommand.SHUTDOWN -> {
                emit(ok(id, buildJsonObject { put("stopping", true) }))
                onShutdown()
            }
            ControlCommand.IDENTITY_WRAP -> emit(ControlResponse.notImplemented(id, "identity wrap: core FileNikStore has no re-wrap API (BLOCKED core)", "s3-desktop"))

            ControlCommand.MESH_ENABLE -> {
                val tty = needTty(id, caller)
                if (tty != null && !tty.confirm("Enable the mesh on this device? This creates this device's identity key (kept outside the ledger, not for backups). [y/N] ")) return emit(denied(id, "mesh-enable"))
                emit(ok(id, svc.meshEnable()))
            }
            ControlCommand.MESH_DISABLE -> emit(ok(id, svc.meshDisable()))
            ControlCommand.LAN_CONFIRM -> lanConfirm(r, caller, emit)
            ControlCommand.LEND -> {
                val on = a.str("mode") != "off"
                if (on) {
                    val tty = caller.tty
                    if (tty != null && !tty.confirm("Lend this machine's compute to your paired devices? [y/N] ")) return emit(denied(id, "lend"))
                }
                emit(ok(id, svc.setLending(on)))
            }
            ControlCommand.PAIR_SHOW -> pairShow(r, caller, emit)
            ControlCommand.PAIR_JOIN -> pairJoin(r, caller, emit)
            ControlCommand.PAIR_CONFIRM -> {
                val tty = caller.tty ?: return emit(ControlResponse(id, false, ControlCode.FORBIDDEN, "no tty"))
                val typed = tty.readLine("Type the code shown on the other device: ") ?: return emit(denied(id, "pair-confirm"))
                svc.approvePairing(typed, true)
                emit(ok(id, buildJsonObject { put("submitted", true) }))
            }
            ControlCommand.PEERS -> emit(ok(id, buildJsonObject { put("peers", svc.status()["peers"] ?: JsonArray(emptyList())) }))
            ControlCommand.PEER_GRANT -> {
                val peer = a.str("peer") ?: throw IllegalArgumentException("peer is required")
                val scopes = (a["scopes"] as? JsonArray)?.map { e ->
                    val name = (e as? JsonPrimitive)?.content ?: throw IllegalArgumentException("scopes must be names")
                    Scope.of(name) ?: throw IllegalArgumentException("unknown scope \"${name.take(24)}\"")
                }?.toSet() ?: emptySet()
                val who = svc.describePeer(peer)
                val route = a.bool("route")
                val tty = caller.tty
                val what = "scopes=" + scopes.joinToString(",") { it.wire }.ifEmpty { "none" } + (route?.let { " route=$it" } ?: "")
                if (tty != null && !tty.confirm("Grant $who: $what? [y/N] ")) return emit(denied(id, "peer-grant"))
                emit(ok(id, svc.grant(peer, scopes, route)))
            }
            ControlCommand.PEER_REVOKE -> emit(ok(id, svc.revoke(a.str("peer") ?: throw IllegalArgumentException("peer is required"))))
            ControlCommand.PEER_SUSPEND -> emit(ok(id, svc.suspend(a.str("peer") ?: throw IllegalArgumentException("peer is required"))))
            ControlCommand.PEER_FORGET -> emit(ok(id, svc.forget(a.str("peer") ?: throw IllegalArgumentException("peer is required"))))
            ControlCommand.RESTORE -> {
                val peer = a.str("peer") ?: throw IllegalArgumentException("peer is required")
                val who = svc.describePeer(peer)
                val tty = caller.tty
                if (tty != null && !tty.confirm("Restore $who to paired? [y/N] ")) return emit(denied(id, "restore"))
                emit(ok(id, svc.restore(peer)))
            }
            ControlCommand.MANIFEST_SHOW -> emit(ok(id, svc.manifestShow()))
            ControlCommand.MANIFEST_SHARE -> {
                val peer = a.str("peer") ?: throw IllegalArgumentException("peer is required")
                val who = svc.describePeer(peer)
                val digest = svc.manifestShow().str("bodyDigest")
                val tty = caller.tty
                if (tty != null && !tty.confirm("Let $who read this device's manifest (body digest ${digest ?: "none"})? [y/N] ")) return emit(denied(id, "manifest-share"))
                emit(ok(id, svc.manifestShare(peer)))
            }
            ControlCommand.ADVISOR -> {
                if (a.str("mode") == "off") return emit(ok(id, svc.borrow.advisorOff()))
                val model = a.str("model") ?: throw IllegalArgumentException("model is required")
                val tty = caller.tty
                if (tty != null && !tty.confirm("Turn the advisor on with model $model on its own engine? Advice is bounded and only ever reorders attempts. [y/N] ")) return emit(denied(id, "advisor"))
                emit(ok(id, svc.borrow.advisorOn(model)))
            }
            ControlCommand.TRACE_ON -> { svc.borrow.traceOn(); emit(ok(id, buildJsonObject { put("trace", true) })) }
            ControlCommand.TRACE_OFF -> { svc.borrow.traceOff(); emit(ok(id, buildJsonObject { put("trace", false) })) }
            ControlCommand.TRACE_EXPORT -> streamLines(id, svc.borrow.traceLines(), emit)
            ControlCommand.ROUTE_LOG -> streamLines(id, a.str("explain")?.let { svc.borrow.explain(it) } ?: svc.borrow.routeLog(), emit)
            ControlCommand.LEDGER_EXPORT -> streamLines(id, ledgerLines(), emit)
            ControlCommand.CHAT, ControlCommand.INFER -> infer(r, caller, emit)
            ControlCommand.KEYS_ADD -> keysAdd(r, caller, emit)
            ControlCommand.KEYS_LIST -> emit(ok(id, buildJsonObject { put("names", JsonArray(svc.vault.names().map { JsonPrimitive(it) })) }))
            ControlCommand.KEYS_REMOVE -> emit(ok(id, buildJsonObject { put("removed", svc.vault.remove(a.str("name") ?: throw IllegalArgumentException("name is required"))) }))
            ControlCommand.UNLOCK -> {
                val tty = caller.tty ?: return emit(ControlResponse(id, false, ControlCode.FORBIDDEN, "no tty"))
                if (svc.vault.needsPassphrase) {
                    val pass = tty.readSecret("Vault passphrase: ") ?: return emit(denied(id, "unlock"))
                    try { svc.vault.unlock(pass) } finally { pass.fill('\u0000') }
                } else {
                    svc.vault.unlock(CharArray(0)) // the operating system unwraps the data key; no passphrase exists
                }
                emit(ok(id, buildJsonObject { put("locked", svc.vault.locked) }))
            }
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ verbs

    private fun lanConfirm(r: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        val id = r.id
        val iface = r.args.str("iface")
        if (iface == null) {
            val states = svc.confirmationStates()
            return emit(ok(id, buildJsonObject {
                put("interfaces", buildJsonArray {
                    for (i in svc.listInterfaces()) add(buildJsonObject {
                        put("id", i.id); put("kind", i.kind.name); put("fingerprint", i.fingerprint); put("confirmation", states[i.id] ?: "NONE")
                    })
                })
            }))
        }
        val i = svc.listInterfaces().firstOrNull { it.id == iface } ?: throw MeshRefused("NO_SUCH_INTERFACE", "no interface \"$iface\"")
        val tty = caller.tty
        if (tty != null && !tty.confirm("Confirm ${i.id} (${i.kind}, fingerprint ${i.fingerprint.take(24)}...) as a trusted network for mesh traffic? Anyone on it who is paired can reach this device. [y/N] ")) return emit(denied(id, "lan-confirm"))
        emit(ok(id, svc.confirmNetwork(iface)))
    }

    private fun pairShow(r: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        val id = r.id
        if (r.args.str("name") != null) throw IllegalArgumentException("--name is not supported in this build; the device name is the host name")
        val tty = caller.tty ?: return emit(ControlResponse(id, false, ControlCode.FORBIDDEN, "no tty"))
        val w = svc.openPairing()
        val art = runCatching { QrText.render(w.qr) }.getOrDefault("")
        emit(ControlStream.chunk(id, "Pairing window open for 120 seconds. On the other device run:\n  asom pair join '${w.qr}'\n\n$art"))
        tty.write("Pairing window open. Waiting for the other device...\n")
        val h = svc.pairingHandle ?: throw MeshRefused("NO_PAIRING", "the pairing window did not open")
        val end = System.currentTimeMillis() + 125_000
        var asked = 0
        while (!h.finished && System.currentTimeMillis() < end) {
            if (h.state == "AWAIT_TYPED_CODE") {
                val typed = tty.readLine("Type the code shown on the other device: ")
                if (typed == null) { svc.cancelPairing(); break }
                svc.approvePairing(typed, true)
                asked++
                // A wrong code that is not the last allowed one leaves the handle in AWAIT_TYPED_CODE (a legitimate re-prompt); the last one finishes the ceremony. On a loaded
                // node the finishing step can take longer than a fixed 150 ms, and re-prompting then blocks in readLine on a ceremony that has already ended (hosted iOS e2e, run
                // 50791826833: a 4th prompt after three wrong codes). So wait, bounded, for the handle to finish or leave the typed-code state before deciding to ask again.
                val settle = System.currentTimeMillis() + 2_000
                Thread.sleep(150)
                while (!h.finished && h.state == "AWAIT_TYPED_CODE" && System.currentTimeMillis() < settle) Thread.sleep(50)
                if (asked > 3) break
            } else {
                Thread.sleep(50)
            }
        }
        val st = h.await(2_000)
        if (st != "DONE") {
            if (!h.finished) svc.cancelPairing()
            return emit(ControlResponse(id, false, ControlCode.BAD_REQUEST, "PAIRING_${h.state}: ${h.detail ?: "not completed"}", JsonObject(mapOf("refused" to JsonPrimitive("PAIRING_" + h.state)))))
        }
        emit(ControlStream.end(id, mapOf("paired" to JsonPrimitive(h.peer?.nodeTag), "state" to JsonPrimitive(st))))
    }

    private fun pairJoin(r: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        val id = r.id
        val uri = r.args.str("uri") ?: throw IllegalArgumentException("uri is required")
        val tty = caller.tty ?: return emit(ControlResponse(id, false, ControlCode.FORBIDDEN, "no tty"))
        val h = svc.joinPairing(uri)
        if (!h.awaitState("SHOW_SAS", 20_000)) {
            return emit(ControlResponse(id, false, ControlCode.BAD_REQUEST, "PAIRING_${h.state}: ${h.detail ?: "no code was reached"}", JsonObject(mapOf("refused" to JsonPrimitive("PAIRING_" + h.state)))))
        }
        val sas = h.sas ?: ""
        tty.write("Read this code out on the other device: $sas\n")
        emit(ControlStream.chunk(id, "Code to type on the other device: $sas\n"))
        if (!tty.confirm("Does the other device ask for this code? Pair with it? [y/N] ")) {
            svc.approvePairing(null, false)
            svc.cancelPairing()
            return emit(denied(id, "pair-join"))
        }
        svc.approvePairing(null, true)
        val st = h.await(30_000)
        if (st != "DONE") return emit(ControlResponse(id, false, ControlCode.BAD_REQUEST, "PAIRING_${h.state}: ${h.detail ?: "not completed"}", JsonObject(mapOf("refused" to JsonPrimitive("PAIRING_" + h.state)))))
        emit(ControlStream.end(id, mapOf("paired" to JsonPrimitive(h.peer?.nodeTag), "state" to JsonPrimitive(st))))
    }

    private fun infer(r: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        val id = r.id
        val a = r.args
        val body: JsonObject = if (r.command == ControlCommand.CHAT) {
            val model = a.str("model") ?: throw IllegalArgumentException("model is required")
            val prompt = a.str("prompt") ?: throw IllegalArgumentException("prompt is required")
            buildJsonObject {
                put("model", model)
                put("stream", a.bool("stream") ?: true)
                put("messages", buildJsonArray { add(buildJsonObject { put("role", "user"); put("content", prompt) }) })
                a["max_tokens"]?.let { put("max_tokens", it) }
            }
        } else {
            a["body"] as? JsonObject ?: throw IllegalArgumentException("body must be an object")
        }
        val res = svc.borrow.infer(caller.callerPkg, body) { bytes ->
            for (c in ControlStream.chunks(String(bytes, Charsets.UTF_8))) emit(ControlStream.chunk(id, c))
        }
        val rec = res.record
        emit(
            ControlStream.end(
                id,
                mapOf(
                    "status" to JsonPrimitive(res.status),
                    "egress" to JsonPrimitive(rec.egress.wire),
                    "servedProvider" to JsonPrimitive(rec.servedProvider),
                    "servedModel" to JsonPrimitive(rec.servedModel),
                    "interrupted" to JsonPrimitive(res.interrupted),
                    "attempts" to JsonPrimitive(res.attempts),
                    "headers" to JsonObject(res.headers.mapValues { JsonPrimitive(it.value) }),
                    "error" to JsonPrimitive(res.errorCode?.name),
                ),
            ),
        )
    }

    private fun keysAdd(r: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit) {
        val id = r.id
        val name = r.args.str("name") ?: throw IllegalArgumentException("name is required")
        if (name.isEmpty() || name.length > 64 || name.any { it.isISOControl() }) throw IllegalArgumentException("name must be 1 to 64 printable characters")
        val tty = caller.tty ?: return emit(ControlResponse(id, false, ControlCode.FORBIDDEN, "no tty"))
        val vault = svc.vault
        if (!vault.needsPassphrase) {
            // the operating system wraps the data key (Windows DPAPI): nothing to type, only the key itself
            if (!vault.exists()) vault.create(CharArray(0)) else if (vault.locked) vault.unlock(CharArray(0))
        } else if (!vault.exists()) {
            val p1 = tty.readSecret("New vault passphrase: ") ?: return emit(denied(id, "keys-add"))
            val p2 = tty.readSecret("Repeat the passphrase: ")
            try {
                if (p2 == null || !p1.contentEquals(p2)) throw MeshRefused("PASSPHRASE_MISMATCH", "the two passphrases differ")
                vault.create(p1)
            } finally {
                p1.fill('\u0000'); p2?.fill('\u0000')
            }
        } else if (vault.locked) {
            val p = tty.readSecret("Vault passphrase: ") ?: return emit(denied(id, "keys-add"))
            try { vault.unlock(p) } finally { p.fill('\u0000') }
        }
        val key = tty.readSecret("Key for $name: ") ?: return emit(denied(id, "keys-add"))
        try {
            if (key.isEmpty()) throw MeshRefused("EMPTY_KEY", "no key was typed")
            vault.add(name, key)
        } finally {
            key.fill('\u0000')
        }
        emit(ok(id, buildJsonObject { put("added", name) }))
    }

    private fun streamLines(id: Long, lines: List<String>, emit: (ControlResponse) -> Unit) {
        val sb = StringBuilder()
        var count = 0
        for (l in lines) {
            sb.append(l).append('\n')
            count++
            if (sb.length >= ControlStream.CHUNK_CHARS / 2) { emit(ControlStream.chunk(id, sb.toString())); sb.setLength(0) }
        }
        if (sb.isNotEmpty()) emit(ControlStream.chunk(id, sb.toString()))
        emit(ControlStream.end(id, mapOf("lines" to JsonPrimitive(count))))
    }

    /** Whole rows of the daemon's own ledger file (up to the last newline, so a torn tail is never sent). The path is the daemon's, never the caller's. */
    private fun ledgerLines(): List<String> {
        if (!Files.isRegularFile(ledgerFile, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val bytes = Files.newByteChannel(ledgerFile, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { ch ->
            val buf = java.nio.ByteBuffer.allocate(ch.size().toInt().coerceAtMost(256 * 1024 * 1024))
            while (buf.hasRemaining() && ch.read(buf) > 0) Unit
            buf.array().copyOf(buf.position())
        }
        val end = bytes.lastIndexOf('\n'.code.toByte()) + 1
        return String(bytes, 0, end, Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }.toList()
    }
}
