package xyz.mdhv.asom.loadgen

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.mdhv.asom.desktop.ExitCodes
import xyz.mdhv.asom.desktop.HostFinder
import xyz.mdhv.asom.desktop.HostMode
import xyz.mdhv.asom.desktop.cli.ExportFile
import xyz.mdhv.asom.desktop.control.ControlCommand

/**
 * `asom-loadgen run|export|report|replay|chaos`. Exit codes follow the node's: 0 ok, 1 failed, 2 usage, 69 no host or no control transport, 78 refused.
 * The generator is test tooling for the owner's own fleet: it sends no content anywhere but to its own node, and what it writes stays in the directory the owner named.
 */
const val MAX_CONTROL_CONCURRENCY = 6

class Cli(private val env: LoadgenEnv, private val opener: (HostMode) -> HostLink.Opened = { HostLink.open(it, HostFinder.find()) }) {

    private class Args(val words: List<String>) {
        val flags = HashMap<String, String>()
        val bare = ArrayList<String>()

        init {
            var i = 0
            while (i < words.size) {
                val w = words[i]
                if (w.startsWith("--")) {
                    val k = w.removePrefix("--")
                    val eq = k.indexOf('=')
                    if (eq >= 0) flags[k.substring(0, eq)] = k.substring(eq + 1)
                    else if (k in SWITCHES) flags[k] = "true"
                    else flags[k] = words.getOrNull(++i) ?: throw IllegalArgumentException("--$k needs a value")
                } else bare += w
                i++
            }
        }

        fun long(k: String): Long? = flags[k]?.toLongOrNull() ?: flags[k]?.let { throw IllegalArgumentException("--$k must be a whole number") }
        fun need(k: String): String = flags[k] ?: throw IllegalArgumentException("--$k is required")

        companion object {
            val SWITCHES = setOf("dry-run", "no-export", "help")
        }
    }

    fun run(argv: List<String>): Int {
        if (argv.isEmpty() || argv[0] in setOf("--help", "help", "-h")) return usage(null, if (argv.isEmpty()) ExitCodes.USAGE else ExitCodes.OK)
        val a = try {
            Args(argv.drop(1))
        } catch (e: IllegalArgumentException) {
            return usage(e.message, ExitCodes.USAGE)
        }
        return try {
            when (argv[0]) {
                "run" -> doRun(a)
                "export" -> doExport(a)
                "report" -> doReport(a)
                "replay" -> doReplay(a)
                "chaos" -> doChaos(a)
                else -> usage("unknown command: ${argv[0]}", ExitCodes.USAGE)
            }
        } catch (e: IllegalArgumentException) {
            usage(e.message, ExitCodes.USAGE)
        } catch (e: ExportFile.Refused) {
            env.err.println("asom-loadgen: ${e.message}")
            ExitCodes.REFUSED
        } catch (e: IOException) {
            env.err.println("asom-loadgen: ${e.message}")
            ExitCodes.ERROR
        }
    }

    private fun usage(why: String?, code: Int): Int {
        why?.let { env.err.println("asom-loadgen: $it") }
        val o = if (code == ExitCodes.OK) env.out else env.err
        o.println("usage: asom-loadgen run --profile <file|builtin:mixed|builtin:burst|builtin:sustained> --out <dir> [--duration <s>] [--rps <n>] [--concurrency <n>] [--seed <n>] [--model <id>] [--node-name <name>] [--mode foreground|user|system] [--dry-run] [--no-export]")
        o.println("       asom-loadgen export --out <dir> [--node-name <name>]")
        o.println("       asom-loadgen report --run <dir> [--out <file>] [--window-from <ms> --window-to <ms>] [--idle-from <ms> --idle-to <ms>]")
        o.println("       asom-loadgen replay --trace <file>")
        o.println("       asom-loadgen chaos --plan <file> [--out <file>]      (CI only: needs ASOM_LOADGEN_CHAOS=1)")
        return code
    }

    private fun open(a: Args): NodeLink? {
        val mode = a.flags["mode"]?.let { HostMode.parse(it) ?: throw IllegalArgumentException("unknown mode $it") } ?: HostMode.FOREGROUND
        val o = opener(mode)
        if (o.link == null) env.err.println("asom-loadgen: ${o.why}")
        lastExit = o.exit
        return o.link
    }

    private var lastExit = ExitCodes.OK

    // ------------------------------------------------------------------------------------------------------------------------------------ run

    private fun doRun(a: Args): Int {
        val profile = Profile.resolve(a.need("profile")).with(a.long("duration")?.let { it * 1000 }, a.flags["rps"]?.toDoubleOrNull(), a.long("concurrency")?.toInt(), a.flags["model"])
        val seed = a.long("seed") ?: 1L
        // the node's control server takes 8 connections at a time and refuses the rest (ControlLimits.maxConnections); the generator stays at 6 so that the owner's own `asom` verbs still get in
        val clamped = profile.phases.any { it.concurrency > MAX_CONTROL_CONCURRENCY }
        val schedule = Schedule.build(if (clamped) profile.copy(phases = profile.phases.map { it.copy(concurrency = minOf(it.concurrency, MAX_CONTROL_CONCURRENCY)) }) else profile, seed)
        if (clamped) env.out.println("note: concurrency is capped at $MAX_CONTROL_CONCURRENCY (the node's control server accepts 8 connections); a request waits for a slot and records it as queuedMs")
        env.out.println("profile ${profile.name}: ${schedule.size} requests over ${profile.totalMs / 1000} s, seed $seed, model ${profile.model}, schedule sha256 ${Schedule.digest(schedule)}")
        if ("dry-run" in a.flags) return ExitCodes.OK
        val out = Path.of(a.need("out"))
        val link = open(a) ?: return lastExit
        ensureDir(out)
        val results: SeekableByteChannel = ExportFile.create(out.resolve("loadgen.jsonl"))
        val summary = try {
            Runner(link, env.clock) { line -> write(results, line + "\n") }.run(schedule) { done, total -> if (done % 100 == 0 || done == total) env.out.println("progress $done/$total") }
        } finally {
            results.close()
        }
        env.out.println("run done: planned=${summary.planned} completed=${summary.completed} ok=${summary.ok} failed=${summary.failed}")
        val runJson = jobj(
            "schema" to JsonPrimitive("asom.loadgen-run/1"), "profile" to JsonPrimitive(profile.name), "seed" to jnum(seed), "model" to JsonPrimitive(profile.model),
            "scheduleSha256" to JsonPrimitive(summary.scheduleDigest), "planned" to jnum(summary.planned.toLong()), "ok" to jnum(summary.ok.toLong()), "failed" to jnum(summary.failed.toLong()),
            "startedWallMs" to jnum(summary.startedWallMs), "endedWallMs" to jnum(summary.endedWallMs),
        )
        writeNew(out.resolve("run.json"), Report.json.encodeToString(JsonObject.serializer(), runJson))
        if ("no-export" !in a.flags) {
            val rc = export(link, out, a.flags["node-name"])
            if (rc != ExitCodes.OK) return rc
        }
        return if (summary.completed > 0 && summary.ok == 0 && summary.failed == summary.completed) ExitCodes.ERROR else ExitCodes.OK
    }

    private fun doExport(a: Args): Int {
        val out = Path.of(a.need("out"))
        val link = open(a) ?: return lastExit
        ensureDir(out)
        return export(link, out, a.flags["node-name"])
    }

    /** The five reads of the local node (S3_PLAN 7.1: mesh-status, ledger-export, trace-export, route-log), each written as its own exclusive 0600 file. */
    private fun export(link: NodeLink, out: Path, name: String?): Int {
        val status = StringBuilder()
        val r = link.call(ControlCommand.MESH_STATUS) { status.append(it) }
        val st = r.result
        if (!r.ok || st == null) { env.err.println("asom-loadgen: mesh-status failed: ${r.code} ${r.message}"); return ExitCodes.ERROR }
        writeNew(out.resolve("status.json"), st.toString())
        val tag = st.str("nodeTag")
        val ident = jobj("name" to JsonPrimitive(name ?: out.fileName.toString()), "tag" to jstr(tag), "hostLabel" to jstr(st.str("hostLabel")))
        writeNew(out.resolve("identity.json"), ident.toString())
        for ((cmd, file) in listOf(ControlCommand.LEDGER_EXPORT to "ledger.jsonl", ControlCommand.TRACE_EXPORT to "trace.jsonl", ControlCommand.ROUTE_LOG to "route-log.jsonl")) {
            val ch = ExportFile.create(out.resolve(file))
            var n = 0L
            val last = try {
                link.call(cmd) { c -> write(ch, c); n += c.length }
            } finally {
                ch.close()
            }
            if (!last.ok) {
                // the ledger is the evidence; a trace that was never switched on or a route log of a closed node is a warning, and its (empty) file says nothing was exported
                env.err.println("asom-loadgen: ${cmd.wire} failed: ${last.code} ${last.message}")
                if (cmd == ControlCommand.LEDGER_EXPORT) return ExitCodes.ERROR
            } else env.out.println("exported ${cmd.wire} -> $file ($n chars)")
        }
        return ExitCodes.OK
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ report, replay, chaos

    private fun doReport(a: Args): Int {
        val (nodes, results) = Report.loadRun(Path.of(a.need("run")))
        val rep = Report.build(nodes, results, ReportOptions(a.long("window-from"), a.long("window-to"), a.long("idle-from"), a.long("idle-to")))
        val text = Report.json.encodeToString(JsonObject.serializer(), rep)
        a.flags["out"]?.let { writeNew(Path.of(it), text) } ?: env.out.println(text)
        val laws = rep["laws"] as JsonObject
        for ((k, v) in laws) env.out.println("law $k: cases=${(v as JsonObject).long("cases")} violations=${v.long("violationCount")}")
        return if (laws.values.all { (it as JsonObject).bool("ok") == true }) ExitCodes.OK else ExitCodes.ERROR
    }

    private fun doReplay(a: Args): Int {
        val lines = Files.readAllLines(Path.of(a.need("trace")), Charsets.UTF_8).filter { it.isNotBlank() }
        val c = TraceCheck.verify(lines)
        env.out.println(Report.json.encodeToString(JsonObject.serializer(), c.toJson()))
        env.out.println("replay: lines=${c.lines} plan=${c.planLines} integrityFailures=${c.integrityFailures.size} replanUnavailable=${c.replanUnavailable}")
        return if (c.chainOk) ExitCodes.OK else ExitCodes.ERROR
    }

    private fun doChaos(a: Args): Int {
        if (env.vars["ASOM_LOADGEN_CHAOS"] != "1") {
            env.err.println("asom-loadgen: chaos runs only in CI (set ASOM_LOADGEN_CHAOS=1); it executes the argv lists of the plan")
            return ExitCodes.REFUSED
        }
        val plan = Json.parseToJsonElement(Files.readString(Path.of(a.need("plan")), Charsets.UTF_8)) as? JsonObject ?: throw IllegalArgumentException("a chaos plan is a JSON object")
        require(plan.str("schema") == "asom.loadgen-chaos/1") { "chaos plan schema must be asom.loadgen-chaos/1" }
        val steps = (plan["steps"] as? JsonArray)?.map { it as JsonObject }?.sortedBy { it.long("atMs") ?: 0 } ?: throw IllegalArgumentException("steps is required")
        val log = a.flags["out"]?.let { ExportFile.create(Path.of(it)) }
        val t0 = env.clock.monoMs()
        try {
            for (s in steps) {
                val wait = (s.long("atMs") ?: 0) - (env.clock.monoMs() - t0)
                if (wait > 0) env.clock.sleepMs(wait)
                val argv = (s["argv"] as? JsonArray)?.map { (it as JsonPrimitive).content } ?: throw IllegalArgumentException("a step needs argv")
                val started = env.clock.nowMs()
                val code = try {
                    ProcessBuilder(argv).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor()
                } catch (e: IOException) {
                    -1
                }
                val line = jobj("label" to JsonPrimitive(s.str("label") ?: argv.first()), "atMs" to jnum(s.long("atMs") ?: 0), "startedWallMs" to jnum(started), "endedWallMs" to jnum(env.clock.nowMs()), "exit" to jnum(code.toLong()))
                env.out.println("chaos $line")
                log?.let { write(it, line.toString() + "\n") }
            }
        } finally {
            log?.close()
        }
        return ExitCodes.OK
    }

    // ------------------------------------------------------------------------------------------------------------------------------------ files

    private fun ensureDir(d: Path) {
        if (!Files.isDirectory(d)) {
            try {
                Files.createDirectories(d, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rwx------")))
            } catch (e: UnsupportedOperationException) {
                Files.createDirectories(d)
            }
        }
    }

    private fun write(ch: SeekableByteChannel, text: String) {
        val buf = ByteBuffer.wrap(text.toByteArray(Charsets.UTF_8))
        while (buf.hasRemaining()) ch.write(buf)
    }

    private fun writeNew(p: Path, text: String) {
        ExportFile.create(p).use { write(it, text + (if (text.endsWith("\n")) "" else "\n")) }
    }
}
