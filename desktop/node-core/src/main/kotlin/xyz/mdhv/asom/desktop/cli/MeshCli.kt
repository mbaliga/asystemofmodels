package xyz.mdhv.asom.desktop.cli

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.NodeEnv
import xyz.mdhv.asom.desktop.control.ControlCode
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlRequest
import xyz.mdhv.asom.desktop.control.ControlResponse
import xyz.mdhv.asom.desktop.control.ControlStream
import xyz.mdhv.asom.desktop.control.ControlTransport
import xyz.mdhv.asom.desktop.control.NodeNotRunningException
import xyz.mdhv.asom.desktop.mesh.ExposureRule
import xyz.mdhv.asom.desktop.mesh.MeshFirewall
import xyz.mdhv.asom.desktop.mesh.WeakHost
import xyz.mdhv.asom.desktop.mesh.WinIfaceType

/**
 * The mesh verbs of the `asom` CLI. Each one is one control request; the answer comes back as frames. A trust-raising verb carries no secret: the daemon asks
 * the owner on the terminal this process hands it (the tty handoff, done by the [ControlTransport]), reads the y/N, the typed code, the key or the passphrase
 * from that terminal itself, and answers FORBIDDEN if the terminal is not verified. Exports are written HERE, by this uid, exclusively ([ExportFile]).
 */
class MeshCli(private val env: NodeEnv, private val transport: ControlTransport?, private val json: Boolean, private val nftJson: () -> String? = ::readNft) {

    /** What to do with the frames of one request. */
    private sealed interface Sink {
        data object Stdout : Sink
        class File(val path: Path) : Sink
    }

    private class Plan(val command: ControlCommand, val args: JsonObject = JsonObject(emptyMap()), val sink: Sink = Sink.Stdout, val render: ((JsonObject) -> String)? = null)

    /** Returns the exit code, or null when [words] is not a verb of this class. */
    fun run(words: List<String>): Int? {
        val w = words.toMutableList()
        if (w.firstOrNull() == "mesh" && w.size >= 2 && w[1] in MESH_PREFIXED) w.removeAt(0)
        val plan = try {
            plan(w) ?: return null
        } catch (e: IllegalArgumentException) {
            env.err.println("asom: ${e.message}")
            return ExitCodes.USAGE
        }
        if (plan === DOCTOR) return doctor(ruleOnly = "--rule-only" in w)
        if (plan === FIREWALL) return firewall(w)
        return execute(plan)
    }

    private fun plan(w: List<String>): Plan? {
        fun need(i: Int, what: String): String = w.getOrNull(i) ?: throw IllegalArgumentException("$what is required")
        fun obj(vararg kv: Pair<String, JsonElement>) = JsonObject(kv.toMap())
        fun flag(name: String): String? = w.indexOf(name).takeIf { it >= 0 }?.let { w.getOrNull(it + 1) }
        return when (w.firstOrNull()) {
            "mesh" -> when (w.getOrNull(1)) {
                "enable" -> Plan(ControlCommand.MESH_ENABLE)
                "disable" -> Plan(ControlCommand.MESH_DISABLE)
                "status", null -> Plan(ControlCommand.MESH_STATUS, render = ::renderStatus)
                "trace" -> when (w.getOrNull(2)) {
                    "on" -> Plan(ControlCommand.TRACE_ON)
                    "off" -> Plan(ControlCommand.TRACE_OFF)
                    "export" -> Plan(ControlCommand.TRACE_EXPORT, sink = Sink.File(Path.of(need(3, "the output path"))))
                    else -> throw IllegalArgumentException("usage: asom mesh trace on|off|export <path>")
                }
                "firewall" -> FIREWALL
                else -> throw IllegalArgumentException("usage: asom mesh enable|disable|status|trace|firewall")
            }
            "lan" -> if (w.getOrNull(1) == "confirm") Plan(ControlCommand.LAN_CONFIRM, w.getOrNull(2)?.let { obj("iface" to JsonPrimitive(it)) } ?: JsonObject(emptyMap())) else throw IllegalArgumentException("usage: asom lan confirm [<interface>]")
            "pair" -> when (w.getOrNull(1)) {
                "show" -> Plan(ControlCommand.PAIR_SHOW, flag("--name")?.let { obj("name" to JsonPrimitive(it)) } ?: JsonObject(emptyMap()))
                "join", "scan-link" -> Plan(ControlCommand.PAIR_JOIN, obj("uri" to JsonPrimitive(need(2, "the pairing link"))))
                "confirm" -> Plan(ControlCommand.PAIR_CONFIRM)
                else -> throw IllegalArgumentException("usage: asom pair show|join <link>|confirm")
            }
            "peers" -> when (w.getOrNull(1)) {
                null, "list" -> Plan(ControlCommand.PEERS, render = ::renderPeers)
                "grant" -> {
                    val scopes = flag("--scopes")?.split(',')?.filter { it.isNotEmpty() }
                    val route = flag("--route")?.let { if (it == "on") true else if (it == "off") false else throw IllegalArgumentException("--route takes on or off") }
                    Plan(ControlCommand.PEER_GRANT, buildJsonObject {
                        put("peer", need(2, "the peer"))
                        if (scopes != null) put("scopes", JsonArray(scopes.map { JsonPrimitive(it) }))
                        if (route != null) put("route", route)
                    })
                }
                "revoke" -> Plan(ControlCommand.PEER_REVOKE, obj("peer" to JsonPrimitive(need(2, "the peer"))))
                "suspend" -> Plan(ControlCommand.PEER_SUSPEND, obj("peer" to JsonPrimitive(need(2, "the peer"))))
                "restore" -> Plan(ControlCommand.RESTORE, obj("peer" to JsonPrimitive(need(2, "the peer"))))
                "forget" -> Plan(ControlCommand.PEER_FORGET, obj("peer" to JsonPrimitive(need(2, "the peer"))))
                else -> throw IllegalArgumentException("usage: asom peers [list|grant <peer> [--scopes infer,state] [--route on|off]|revoke|suspend|restore|forget <peer>]")
            }
            "revoke" -> Plan(ControlCommand.PEER_REVOKE, obj("peer" to JsonPrimitive(need(1, "the peer"))))
            "manifest" -> when (w.getOrNull(1)) {
                "show" -> Plan(ControlCommand.MANIFEST_SHOW)
                "share" -> Plan(ControlCommand.MANIFEST_SHARE, obj("peer" to JsonPrimitive(need(2, "the peer"))))
                else -> throw IllegalArgumentException("usage: asom manifest show|share <peer>")
            }
            "keys" -> when (w.getOrNull(1)) {
                "add" -> Plan(ControlCommand.KEYS_ADD, obj("name" to JsonPrimitive(need(2, "the key name"))))
                "list" -> Plan(ControlCommand.KEYS_LIST)
                "remove" -> Plan(ControlCommand.KEYS_REMOVE, obj("name" to JsonPrimitive(need(2, "the key name"))))
                else -> throw IllegalArgumentException("usage: asom keys add <name>|list|remove <name>")
            }
            "unlock" -> Plan(ControlCommand.UNLOCK)
            "identity" -> if (w.getOrNull(1) == "wrap") Plan(ControlCommand.IDENTITY_WRAP) else throw IllegalArgumentException("usage: asom identity wrap")
            "advisor" -> when (w.getOrNull(1)) {
                "on" -> Plan(ControlCommand.ADVISOR, obj("mode" to JsonPrimitive("on"), "model" to JsonPrimitive(need(2, "the advisor model"))))
                "off" -> Plan(ControlCommand.ADVISOR, obj("mode" to JsonPrimitive("off")))
                else -> throw IllegalArgumentException("usage: asom advisor on <modelId>|off")
            }
            "lend" -> when (w.getOrNull(1)) {
                "on" -> Plan(ControlCommand.LEND, obj("mode" to JsonPrimitive("on")))
                "off" -> Plan(ControlCommand.LEND, obj("mode" to JsonPrimitive("off")))
                else -> throw IllegalArgumentException("usage: asom lend on|off")
            }
            "chat" -> {
                val model = need(1, "the model")
                val prompt = w.drop(2).filterNot { it.startsWith("--") }.joinToString(" ").ifEmpty { throw IllegalArgumentException("the prompt is required") }
                Plan(ControlCommand.CHAT, obj("model" to JsonPrimitive(model), "prompt" to JsonPrimitive(prompt), "stream" to JsonPrimitive(true)), sink = Sink.Stdout)
            }
            "route-log" -> if (w.getOrNull(1) == "--explain") Plan(ControlCommand.ROUTE_LOG, obj("explain" to JsonPrimitive(need(2, "the model"))))
                else Plan(ControlCommand.ROUTE_LOG, sink = w.getOrNull(1)?.let { Sink.File(Path.of(it)) } ?: Sink.Stdout)
            "ledger" -> if (w.getOrNull(1) == "export") Plan(ControlCommand.LEDGER_EXPORT, sink = Sink.File(Path.of(need(2, "the output path")))) else throw IllegalArgumentException("usage: asom ledger export <path>")
            "doctor" -> DOCTOR
            "shutdown" -> Plan(ControlCommand.SHUTDOWN)
            else -> null
        }
    }

    private fun execute(plan: Plan): Int {
        val t = transport ?: run {
            env.err.println("asom ${plan.command.wire}: this host has no control transport; use the desktop app (trust verbs are in-process there)")
            return ExitCodes.REFUSED
        }
        var chan: SeekableByteChannel? = null
        val file = (plan.sink as? Sink.File)?.path
        try {
            if (file != null) chan = ExportFile.create(file)
        } catch (e: ExportFile.Refused) {
            env.err.println("asom: ${e.message}")
            return ExitCodes.ERROR
        }
        var wrote = 0L
        val printer = ChatPrinter(env)
        val last = try {
            t.call(ControlRequest(1, plan.command, plan.args)) { f ->
                val text = ControlStream.chunkText(f) ?: return@call
                if (chan != null) {
                    val bytes = text.toByteArray(Charsets.UTF_8)
                    val buf = ByteBuffer.wrap(bytes)
                    while (buf.hasRemaining()) chan.write(buf)
                    wrote += bytes.size
                } else if (plan.command == ControlCommand.CHAT) printer.feed(text) else { env.out.print(text); env.out.flush() }
            }
        } catch (e: NodeNotRunningException) {
            chan?.close(); if (file != null) runCatching { Files.deleteIfExists(file) }
            env.err.println("asom: no running node: ${e.message}")
            return ExitCodes.ERROR
        } catch (e: IOException) {
            chan?.close(); if (file != null) runCatching { Files.deleteIfExists(file) }
            env.err.println("asom: ${e.message}")
            return ExitCodes.ERROR
        }
        chan?.close()
        printer.finish()
        if (!last.ok) {
            if (file != null && wrote == 0L) runCatching { Files.deleteIfExists(file) }
            return failure(plan, last)
        }
        val result = last.result ?: JsonObject(emptyMap())
        if (json) env.out.println(JsonObject(result.filterKeys { it != "more" && it != "chunk" }).toString())
        else if (plan.render != null) env.out.print(plan.render.invoke(result))
        else if (file != null) env.err.println("wrote $wrote bytes to $file")
        else if (plan.command != ControlCommand.CHAT && plan.command != ControlCommand.ROUTE_LOG) env.out.println(summary(plan.command, result))
        return ExitCodes.OK
    }

    private fun failure(plan: Plan, r: ControlResponse): Int {
        val msg = r.message ?: r.code?.name ?: "failed"
        env.err.println("asom ${plan.command.wire}: ${r.code?.name ?: "ERROR"}: $msg")
        return when (r.code) {
            ControlCode.FORBIDDEN -> ExitCodes.REFUSED
            ControlCode.NOT_IMPLEMENTED -> ExitCodes.NOT_IMPLEMENTED
            else -> ExitCodes.ERROR
        }
    }

    private fun summary(cmd: ControlCommand, result: JsonObject): String {
        val parts = result.filterKeys { it != "more" }.entries.joinToString(" ") { (k, v) -> "$k=${(v as? JsonPrimitive)?.contentOrNull ?: v}" }
        return if (parts.isEmpty()) "${cmd.wire}: ok" else "${cmd.wire}: ok $parts"
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ rendering

    private fun renderPeers(r: JsonObject): String {
        val peers = r["peers"] as? JsonArray ?: return "no peers\n"
        if (peers.isEmpty()) return "no paired devices\n"
        return buildString {
            for (p in peers) {
                val o = p as JsonObject
                appendLine("peer - ${s(o, "name")} (self-reported)  tag=${s(o, "tag")}  status=${s(o, "status")}  inbound=${(o["inbound"] as? JsonArray)?.joinToString(",") { (it as JsonPrimitive).content }}  route=${s(o, "route")}")
            }
        }
    }

    private fun renderStatus(r: JsonObject): String = buildString {
        val listener = r["listener"] as? JsonObject
        appendLine("mesh:        ${if (s(r, "enabled") == "true") "enabled" else "disabled"}   node ${s(r, "nodeTag")}   host ${s(r, "hostLabel")}")
        appendLine("lending:     ${s(r, "fsm")}   engine ${s(r, "engine")}")
        val waiting = (r["waitingFor"] as? JsonArray).orEmpty().map { (it as JsonPrimitive).content }
        if (s(r, "fsm") == "ARMED") appendLine("waiting for: ${if (waiting.isEmpty()) "nothing (about to serve)" else waiting.joinToString("; ")}")
        for (n in (r["governorNotes"] as? JsonArray).orEmpty()) appendLine("note:        ${(n as JsonPrimitive).content}")
        appendLine("listener:    ${if (listener?.let { s(it, "open") } == "true") "OPEN (${listener?.let { s(it, "reason") }}) on ${(listener?.get("bound") as? JsonArray)?.joinToString(",") { (it as JsonPrimitive).content }}" else "closed"}   port ${s(r, "port")}")
        listener?.get("gate")?.let { g -> val gs = (g as? JsonPrimitive)?.content; if (gs != null && gs != "open") appendLine("host gate:   CLOSED ($gs) ${listener?.let { s(it, "gateDetail") }}") }
        for (n in (r["networks"] as? JsonArray).orEmpty()) { val o = n as JsonObject; appendLine("network:     ${s(o, "id")} ${s(o, "kind")} ${s(o, "confirmation")}") }
        append(renderPeers(buildJsonObject { put("peers", r["peers"] ?: JsonArray(emptyList())) }))
        appendLine("advisor:     ${(r["advisor"] as? JsonObject)?.let { s(it, "state") + (s(it, "model").takeIf { m -> m != "null" }?.let { m -> " ($m)" } ?: "") }}")
        appendLine("trace:       ${s(r, "trace")}")
        // cloud members: class, provider and the number of models; never a key or an endpoint
        val cloud = (r["cloudMembers"] as? JsonArray).orEmpty().map { it as JsonObject }
        appendLine("cloud:       " + if (cloud.isEmpty()) "no members (a provider key in this node's Keys makes one)" else cloud.joinToString("; ") { "${s(it, "provider")} (${s(it, "class")}, ${(it["models"] as? JsonArray)?.size ?: 0} models)" })
        if (System.getProperty("os.name").orEmpty().startsWith("Linux")) {
            val port = (r["port"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 11436
            appendLine(WeakHost.statusLine(WeakHost.check(nftJson(), port)))
        }
    }

    private fun s(o: JsonObject, k: String): String = (o[k] as? JsonPrimitive)?.content ?: "-"

    // ------------------------------------------------------------------------------------------------------------------------------------ doctor, firewall

    private fun confirmedInterfaces(): Pair<List<String>, Int>? {
        val t = transport ?: return null
        val st = try { t.call(ControlRequest(1, ControlCommand.MESH_STATUS)) {} } catch (_: IOException) { return null }
        val r = st.result ?: return null
        val ids = (r["networks"] as? JsonArray).orEmpty().map { it as JsonObject }.filter { s(it, "confirmation") == "MATCH" }.map { n -> s(n, "name").let { nm -> if (nm == "-") s(n, "id") else nm } }
        return ids to ((r["port"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 11436)
    }

    private fun doctor(ruleOnly: Boolean = false): Int {
        val conf = confirmedInterfaces()
        if (ruleOnly) {
            // stdout carries ONLY the nftables rule (what `nft -f -` reads); every explanation goes to stderr, and without a rule nothing is printed on stdout.
            if (conf == null || conf.first.isEmpty()) {
                env.err.println(if (conf == null) "asom: node not running (or not reachable); no rule to print" else "asom: no confirmed network: nothing to protect yet (asom lan confirm <interface>)")
                return ExitCodes.ERROR
            }
            env.out.print(WeakHost.nftRule(conf.second, conf.first))
            return ExitCodes.OK
        }
        if (conf == null) env.out.println("node: not running (or not reachable); showing no live state")
        else if (conf.first.isEmpty()) env.out.println("no confirmed network: nothing to protect yet (asom lan confirm <interface>)")
        else {
            val rule = WeakHost.nftRule(conf.second, conf.first)
            env.out.println(rule)
            val state = WeakHost.check(nftJson(), conf.second)
            env.out.println(WeakHost.statusLine(state))
            if (state == ExposureRule.UNKNOWN) env.out.println("(the ruleset could not be read without privilege; `sudo nft -j list ruleset` would say)")
        }
        env.out.println(WeakHost.IC1_LINE)
        return ExitCodes.OK
    }

    /**
     * `asom mesh firewall [--type lan|wireless] [--port N]`: prints the Windows rule for the confirmed interface's type and NEVER applies it
     * (S3_PLAN 4.6). With no flag it asks the running node which confirmed networks it has (Ethernet is `lan`, Wi-Fi is `wireless`). It works on
     * every OS because it only prints; the listener's own read-only rule check exists only on Windows.
     */
    private fun firewall(w: List<String>): Int {
        fun flag(name: String): String? = w.indexOf(name).takeIf { it >= 0 }?.let { w.getOrNull(it + 1) }
        val typeArg = flag("--type")
        val portArg = flag("--port")?.let { it.toIntOrNull()?.takeIf { p -> p in 1..65535 } ?: run { env.err.println("asom: --port must be 1 to 65535"); return ExitCodes.USAGE } }
        val types = LinkedHashSet<WinIfaceType>()
        var port = portArg ?: 11436
        if (typeArg != null) {
            types += when (typeArg) {
                "lan" -> WinIfaceType.LAN
                "wireless" -> WinIfaceType.WIRELESS
                else -> { env.err.println("asom: --type is lan or wireless"); return ExitCodes.USAGE }
            }
        } else {
            val t = transport
            val r = t?.let { try { it.call(ControlRequest(1, ControlCommand.MESH_STATUS)) {}.result } catch (_: IOException) { null } }
            if (r == null) { env.err.println("asom: no running node to read the confirmed network from; give --type lan|wireless"); return ExitCodes.USAGE }
            if (portArg == null) port = (r["port"] as? JsonPrimitive)?.content?.toIntOrNull() ?: port
            for (n in (r["networks"] as? JsonArray).orEmpty().map { it as JsonObject }.filter { s(it, "confirmation") == "MATCH" }) {
                when (s(n, "kind")) { "ETHERNET" -> types += WinIfaceType.LAN; "WIFI" -> types += WinIfaceType.WIRELESS }
            }
            if (types.isEmpty()) { env.err.println("asom: no confirmed Wi-Fi or Ethernet network (asom lan confirm <interface>); nothing to print"); return ExitCodes.USAGE }
        }
        for (t in types) env.out.println(MeshFirewall.instructions(port, t))
        env.out.println("The node opens its listener only while a rule with exactly these scopes exists and the network category is Private.")
        return ExitCodes.OK
    }

    companion object {
        private val MESH_PREFIXED = setOf("lend", "advisor", "pair", "peers", "revoke", "lan", "manifest")
        private val DOCTOR = Plan(ControlCommand.STATUS)
        private val FIREWALL = Plan(ControlCommand.STATUS)

        /** `nft -j list ruleset`, read only. Null when nft is absent, not permitted, or fails: the caller then says `unknown`. */
        fun readNft(): String? = try {
            val p = ProcessBuilder("nft", "-j", "list", "ruleset").redirectErrorStream(false).start()
            p.outputStream.close()
            val out = p.inputStream.readAllBytes().toString(Charsets.UTF_8)
            if (p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0) out else null
        } catch (_: Exception) {
            null
        }
    }
}

/** Prints the text of a chat answer: the `delta.content` of SSE events when the bytes are SSE JSON, the raw text otherwise (a lender whose engine speaks plain tokens). */
internal class ChatPrinter(private val env: NodeEnv) {
    private val pending = StringBuilder()
    private var printed = false

    fun feed(text: String) {
        pending.append(text)
        while (true) {
            val nl = pending.indexOf("\n")
            if (nl < 0) break
            val line = pending.substring(0, nl)
            pending.delete(0, nl + 1)
            emitLine(line)
        }
        // plain tokens carry no newline: print them as they come
        if (pending.isNotEmpty() && !pending.startsWith("data:")) { env.out.print(pending.toString()); env.out.flush(); pending.setLength(0); printed = true }
    }

    private fun emitLine(line: String) {
        if (line.isEmpty()) return
        if (!line.startsWith("data:")) { env.out.println(line); printed = true; return }
        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") return
        val content = runCatching {
            val o = xyz.mdhv.asom.desktop.json.StrictJson.parse(payload) as? JsonObject
            ((((o?.get("choices") as? JsonArray)?.firstOrNull() as? JsonObject)?.get("delta") as? JsonObject)?.get("content") as? JsonPrimitive)?.contentOrNull
        }.getOrNull()
        if (content != null) { env.out.print(content); env.out.flush(); printed = true } else if (payload.startsWith("{\"error\"")) { env.err.println(payload) }
    }

    fun finish() {
        if (pending.isNotEmpty()) { emitLine(pending.toString()); pending.setLength(0) }
        if (printed) env.out.println()
    }
}
