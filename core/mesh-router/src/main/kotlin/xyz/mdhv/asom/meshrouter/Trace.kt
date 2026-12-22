package xyz.mdhv.asom.meshrouter

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Where trace lines go. The only platform implementation is [FileTraceSink], which writes inside the node's state directory (mode 0600). There is no API that takes an
 * arbitrary path: a trace never leaves the device and never goes anywhere the owner did not put it (invariant 1).
 */
fun interface TraceSink {
    fun write(line: String)
}

class MemoryTraceSink : TraceSink {
    val lines = java.util.concurrent.CopyOnWriteArrayList<String>()

    override fun write(line: String) {
        lines += line
    }
}

/**
 * `<stateDir>/mesh-trace.jsonl`, created `0600` where the file system has POSIX permissions (the open fails if that cannot be set), opened without following links, and a
 * path that is not a regular file is refused. [stateDir] is the node's own state directory, never a user-supplied file path.
 */
class FileTraceSink(stateDir: Path) : TraceSink, AutoCloseable {
    private val file: Path = stateDir.resolve(FILE_NAME)
    private val ch: java.nio.channels.FileChannel

    init {
        require(Files.isDirectory(stateDir, LinkOption.NOFOLLOW_LINKS)) { "the state directory is not a directory" }
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "the trace path is not a regular file" }
        val posix = Files.getFileStore(stateDir).supportsFileAttributeView("posix")
        ch = if (posix) {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            } else {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"))
            }
            java.nio.channels.FileChannel.open(file, StandardOpenOption.WRITE, StandardOpenOption.APPEND, LinkOption.NOFOLLOW_LINKS)
        } else {
            java.nio.channels.FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
        }
    }

    @Synchronized override fun write(line: String) {
        ch.write(java.nio.ByteBuffer.wrap((line + "\n").toByteArray(Charsets.UTF_8)))
    }

    override fun close() = ch.close()

    companion object {
        const val FILE_NAME = "mesh-trace.jsonl"
    }
}

/** A canonical, order-independent rendering of the router's immutable inputs and outputs, so that a digest does not depend on map insertion order. */
object Canon {
    fun render(v: Any?): String = StringBuilder().also { put(it, v) }.toString()

    fun sha256Hex(s: String): String = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    fun digest(v: Any?): String = sha256Hex(render(v))

    private fun put(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> sb.append('"').append(v.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
            is Number, is Boolean, is Char -> sb.append(v.toString())
            is Enum<*> -> sb.append(v.javaClass.simpleName).append('.').append(v.name)
            is Map<*, *> -> {
                sb.append('{')
                v.entries.map { render(it.key) to it.value }.sortedBy { it.first }.forEachIndexed { i, (k, x) ->
                    if (i > 0) sb.append(',')
                    sb.append(k).append(':'); put(sb, x)
                }
                sb.append('}')
            }
            is Set<*> -> {
                sb.append('[')
                v.map { render(it) }.sorted().forEachIndexed { i, x -> if (i > 0) sb.append(','); sb.append(x) }
                sb.append(']')
            }
            is Iterable<*> -> {
                sb.append('[')
                v.forEachIndexed { i, x -> if (i > 0) sb.append(','); put(sb, x) }
                sb.append(']')
            }
            is Pair<*, *> -> { sb.append('('); put(sb, v.first); sb.append(','); put(sb, v.second); sb.append(')') }
            else -> {
                val c = v.javaClass
                if (c.name.startsWith("xyz.mdhv.asom.")) {
                    sb.append(c.simpleName).append('(')
                    c.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.forEachIndexed { i, f ->
                        if (i > 0) sb.append(',')
                        f.isAccessible = true
                        sb.append(f.name).append('='); put(sb, f.get(v))
                    }
                    sb.append(')')
                } else {
                    sb.append(v.toString())
                }
            }
        }
    }
}

/**
 * The decision trace: one JSON line per decision, chained (`h = SHA-256(prevH || body)`), written only through a [TraceSink]. It records numbers, ids and digests; it never
 * records prompt text, keys or an app's alias. Replay ([Replay.verify]) re-plans from the same inputs and compares digests.
 *
 * "advice unavailable" is logged at most once per [unavailableEveryMs] (default 60 s), not once per request.
 */
class MeshTrace(private val sink: TraceSink, private val unavailableEveryMs: Long = 60_000) {
    private var seq = 0L
    private var prevH = "0".repeat(64)
    private var lastUnavailableMs: Long? = null

    @Synchronized private fun emit(kind: String, atMs: Long, fields: List<Pair<String, String>>) {
        val body = buildString {
            append("{\"seq\":").append(seq).append(",\"t\":").append(atMs).append(",\"kind\":").append(q(kind))
            for ((k, v) in fields) append(',').append(q(k)).append(':').append(q(v))
        }
        val h = Canon.sha256Hex(prevH + body)
        sink.write("$body,\"prev\":\"$prevH\",\"h\":\"$h\"}")
        prevH = h
        seq++
    }

    private fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** The placement decision of one request: digests of the frozen inputs, the deterministic plan and the advised plan. */
    fun plan(requestId: String, atMs: Long, q: MeshQuery, s: MeshSnapshot, plan: MeshPlan?, errorCode: String?, advised: AdvisedPlan?) {
        emit(
            "plan", atMs,
            listOf(
                "req" to requestId, "snap" to snapshotDigest(q, s), "plan" to planDigest(plan, errorCode),
                "top" to (plan?.attempts?.firstOrNull()?.let { (it.nodeId ?: "cloud") + "/" + it.reason } ?: "-"),
                "advice" to (advised?.code ?: AdviceCodes.NONE), "adviceDetail" to (advised?.detail ?: ""), "advised" to adviceDigest(advised),
            ),
        )
    }

    fun attempt(requestId: String, atMs: Long, index: Int, node: String, status: String, adviceCode: String) =
        emit("attempt", atMs, listOf("req" to requestId, "i" to index.toString(), "node" to node, "status" to status, "advice" to adviceCode))

    fun kick(atMs: Long, node: String, kind: KickKind, untilMonoMs: Long) = emit("kick", atMs, listOf("node" to node, "kind" to kind.name, "until" to untilMonoMs.toString()))

    fun reservation(atMs: Long, op: String, attemptId: String, node: String, ms: Long) = emit("reservation", atMs, listOf("op" to op, "attempt" to attemptId, "node" to node, "ms" to ms.toString()))

    /** Throttled: at most once per [unavailableEveryMs]. Returns whether a line was written. */
    @Synchronized fun adviceUnavailable(atMs: Long): Boolean {
        val last = lastUnavailableMs
        if (last != null && atMs - last < unavailableEveryMs) return false
        lastUnavailableMs = atMs
        emit("advice-unavailable", atMs, listOf("advice" to AdviceCodes.UNAVAILABLE))
        return true
    }

    companion object {
        fun snapshotDigest(q: MeshQuery, s: MeshSnapshot): String = Canon.digest(q to s)

        fun planDigest(plan: MeshPlan?, errorCode: String?): String = if (plan == null) Canon.sha256Hex("ERR:" + (errorCode ?: "")) else Canon.digest(plan)

        fun adviceDigest(a: AdvisedPlan?): String = if (a == null) "-" else Canon.digest(a)
    }
}

class ReplayReport(val checked: Int, val mismatches: List<String>) {
    val ok: Boolean get() = mismatches.isEmpty()
}

/** `Replay.verify`: checks the hash chain and re-plans every `plan` line from the inputs [resolve] returns, comparing the three digests. Pure apart from [resolve]. */
object Replay {
    fun verify(lines: List<String>, resolve: (String) -> Pair<MeshQuery, MeshSnapshot>?): ReplayReport {
        val bad = ArrayList<String>()
        var prev = "0".repeat(64)
        var checked = 0
        for ((i, line) in lines.withIndex()) {
            val o: JsonObject = try {
                Json.parseToJsonElement(line).jsonObject
            } catch (e: Exception) {
                bad += "line $i: not JSON"
                continue
            }
            fun f(k: String) = o[k]?.jsonPrimitive?.content
            val hIdx = line.lastIndexOf(",\"prev\":")
            val body = if (hIdx >= 0) line.substring(0, hIdx) else line
            if (f("prev") != prev || f("h") != Canon.sha256Hex(prev + body)) bad += "line $i: chain broken"
            prev = f("h") ?: prev
            if (f("kind") != "plan") continue
            checked++
            val req = f("req") ?: run { bad += "line $i: no request id"; null } ?: continue
            val (q, s) = resolve(req) ?: run { bad += "line $i: inputs of $req not available"; null } ?: continue
            if (MeshTrace.snapshotDigest(q, s) != f("snap")) { bad += "line $i: snapshot digest differs"; continue }
            var plan: MeshPlan? = null
            var err: String? = null
            try { plan = MeshRouter().plan(q, s) } catch (e: MeshPlanException) { err = e.code }
            if (MeshTrace.planDigest(plan, err) != f("plan")) bad += "line $i: plan differs on replay"
            val advised = plan?.let { AdviceBounds.apply(it, q, s) }
            if (MeshTrace.adviceDigest(advised) != f("advised")) bad += "line $i: advised plan differs on replay"
            if ((advised?.code ?: AdviceCodes.NONE) != f("advice")) bad += "line $i: advice code differs on replay"
        }
        return ReplayReport(checked, bad)
    }
}
