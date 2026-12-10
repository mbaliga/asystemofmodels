package xyz.mdhv.asom.desktop.control

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import xyz.mdhv.asom.desktop.json.StrictJson
import xyz.mdhv.asom.desktop.json.StrictJsonException

/**
 * The owner-CLI command set (CD-24, linux.md 7.3): CLOSED. The first twelve wires are the S2 set and are frozen; the rest
 * are the S3 mesh verbs (OD-S3-1, S3_PLAN 4.7). `requiresTtyConfirmation` marks the trust-raising verbs. [LEND] and
 * [ADVISOR] raise trust only when not turned exactly "off", so [raisesTrust] looks at the arguments for those two.
 */
enum class ControlCommand(val wire: String, val requiresTtyConfirmation: Boolean = false) {
    STATUS("status"),
    WATCH("watch"),
    CHAT("chat"),
    LEND("lend", requiresTtyConfirmation = true),
    LAN_CONFIRM("lan-confirm", requiresTtyConfirmation = true),
    PAIR_CONFIRM("pair-confirm", requiresTtyConfirmation = true),
    PEERS("peers"),
    LEDGER_EXPORT("ledger-export"),
    BENCH("bench"),
    UNLOCK("unlock", requiresTtyConfirmation = true),
    SHUTDOWN("shutdown"),
    RESTORE("restore", requiresTtyConfirmation = true),

    // ---- S3 (s3-desktop) ----
    MESH_ENABLE("mesh-enable", requiresTtyConfirmation = true),
    MESH_DISABLE("mesh-disable"),
    MESH_STATUS("mesh-status"),
    PAIR_SHOW("pair-show", requiresTtyConfirmation = true),
    PAIR_JOIN("pair-join", requiresTtyConfirmation = true),
    PEER_GRANT("peer-grant", requiresTtyConfirmation = true),
    PEER_REVOKE("peer-revoke"),
    PEER_SUSPEND("peer-suspend"),
    PEER_FORGET("peer-forget"),
    MANIFEST_SHOW("manifest-show"),
    MANIFEST_SHARE("manifest-share", requiresTtyConfirmation = true),
    ADVISOR("advisor", requiresTtyConfirmation = true),
    TRACE_ON("trace-on"),
    TRACE_OFF("trace-off"),
    TRACE_EXPORT("trace-export"),
    ROUTE_LOG("route-log"),
    KEYS_ADD("keys-add", requiresTtyConfirmation = true),
    KEYS_LIST("keys-list"),
    KEYS_REMOVE("keys-remove"),
    IDENTITY_WRAP("identity-wrap", requiresTtyConfirmation = true),
    INFER("infer");

    /** Verbs that only ever raise trust when their `mode` argument is `on`; turning them off is always allowed. */
    private val conditional: Boolean get() = this == LEND || this == ADVISOR

    /** True when this request raises trust and therefore needs a verified tty (Linux, macOS) or is refused over the socket (Windows). */
    fun raisesTrust(args: JsonObject): Boolean {
        if (!requiresTtyConfirmation) return false
        if (!conditional) return true
        // Fail closed: only the exact string "off" is exempt. Missing, non-string, "ON", "enable", true, 1 all raise trust.
        val mode = (args["mode"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return mode != "off"
    }

    companion object {
        fun fromWire(w: String): ControlCommand? = entries.firstOrNull { it.wire == w }
    }
}

enum class ControlCode { NOT_IMPLEMENTED, BAD_REQUEST, UNKNOWN_COMMAND, FORBIDDEN, FRAME_TOO_LARGE, INTERNAL }

data class ControlRequest(val id: Long, val command: ControlCommand, val args: JsonObject = JsonObject(emptyMap()))

data class ControlResponse(
    val id: Long,
    val ok: Boolean,
    val code: ControlCode? = null,
    val message: String? = null,
    val result: JsonObject? = null,
) {
    companion object {
        fun notImplemented(id: Long, feature: String, track: String) =
            ControlResponse(id, ok = false, code = ControlCode.NOT_IMPLEMENTED, message = "$feature ($track)")
    }
}

/** What the OS reports about the local caller: `local-uid:<user name>` (Linux, macOS), `local-sid:<sid>(acl)` (Windows). */
data class CallerIdentity(val callerPkg: String, val tty: VerifiedTty? = null, val ttyRefusal: String? = null)

fun interface ControlHandler {
    fun handle(request: ControlRequest, caller: CallerIdentity): ControlResponse
}

/**
 * A handler that can answer one request with several frames: the exports (`ledger-export`, `trace-export`, `route-log`) and `infer` stream chunked frames.
 * A chunk frame is `ok:true` with `result = {chunk: <UTF-8 text>, more: true}`; the last frame has `more` absent or false, or `ok:false`. A plain handler answers with
 * exactly one frame, which is the last one.
 */
interface StreamingControlHandler : ControlHandler {
    fun stream(request: ControlRequest, caller: CallerIdentity, emit: (ControlResponse) -> Unit)

    override fun handle(request: ControlRequest, caller: CallerIdentity): ControlResponse {
        var last: ControlResponse? = null
        stream(request, caller) { last = it }
        return last ?: ControlResponse(request.id, false, ControlCode.INTERNAL, "no response")
    }
}

object ControlStream {
    /** Chunks are at most this many UTF-16 units so that a frame (with JSON escapes) stays far below the 1 MiB frame cap. */
    const val CHUNK_CHARS = 32 * 1024

    fun chunk(id: Long, text: String): ControlResponse =
        ControlResponse(id, true, null, null, JsonObject(mapOf("chunk" to JsonPrimitive(text), "more" to JsonPrimitive(true))))

    fun end(id: Long, extra: Map<String, JsonElement> = emptyMap()): ControlResponse =
        ControlResponse(id, true, null, null, JsonObject(extra + ("more" to JsonPrimitive(false))))

    fun isFinal(r: ControlResponse): Boolean = !r.ok || (r.result?.get("more") as? JsonPrimitive)?.content != "true"

    fun chunkText(r: ControlResponse): String? = (r.result?.get("chunk") as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Splits [text] on code point boundaries into frames of at most [CHUNK_CHARS]. */
    fun chunks(text: String): Sequence<String> = sequence {
        var i = 0
        while (i < text.length) {
            var end = minOf(text.length, i + CHUNK_CHARS)
            if (end < text.length && Character.isHighSurrogate(text[end - 1])) end--
            yield(text.substring(i, end))
            i = end
        }
    }
}

class ControlFrameException(val code: ControlCode, message: String) : IllegalArgumentException(message)

/** 4-byte big-endian length + UTF-8 JSON, at most 1 MiB, integers only (C1). */
object ControlFrames {
    const val MAX_FRAME_BYTES = 1 shl 20

    fun frame(payloadUtf8: ByteArray): ByteArray {
        if (payloadUtf8.size > MAX_FRAME_BYTES) throw ControlFrameException(ControlCode.FRAME_TOO_LARGE, "frame exceeds 1 MiB")
        val n = payloadUtf8.size
        return byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()) + payloadUtf8
    }

    fun write(out: OutputStream, payload: String) {
        out.write(frame(payload.toByteArray(Charsets.UTF_8)))
        out.flush()
    }

    /** Reads one frame. The length is checked BEFORE any allocation, so a hostile length cannot exhaust memory. */
    fun read(input: InputStream): String {
        val h = ByteArray(4)
        readFully(input, h)
        val n = ((h[0].toInt() and 0xff) shl 24) or ((h[1].toInt() and 0xff) shl 16) or ((h[2].toInt() and 0xff) shl 8) or (h[3].toInt() and 0xff)
        if (n < 0 || n > MAX_FRAME_BYTES) throw ControlFrameException(ControlCode.FRAME_TOO_LARGE, "declared length exceeds 1 MiB")
        val body = ByteArray(n)
        readFully(input, body)
        return decodeUtf8(body)
    }

    /** Strict UTF-8 (linux.md 7.3, C1): overlong forms, encoded surrogates, code points above U+10FFFF and stray bytes are refused, never replaced by U+FFFD. */
    fun decodeUtf8(body: ByteArray): String = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(body)).toString()
    } catch (_: CharacterCodingException) {
        throw ControlFrameException(ControlCode.BAD_REQUEST, "frame body is not valid UTF-8")
    }

    private fun readFully(input: InputStream, into: ByteArray) {
        var off = 0
        while (off < into.size) {
            val r = input.read(into, off, into.size - off)
            if (r < 0) throw EOFException("truncated frame")
            off += r
        }
    }

    fun encodeRequest(r: ControlRequest): String {
        val m = LinkedHashMap<String, JsonElement>()
        m["id"] = JsonPrimitive(r.id)
        m["cmd"] = JsonPrimitive(r.command.wire)
        if (r.args.isNotEmpty()) m["args"] = r.args
        return JsonObject(m).toString()
    }

    fun decodeRequest(text: String): ControlRequest {
        val root = try {
            StrictJson.parse(text)
        } catch (e: StrictJsonException) {
            throw ControlFrameException(ControlCode.BAD_REQUEST, e.message ?: "bad JSON")
        }
        val obj = root as? JsonObject ?: throw ControlFrameException(ControlCode.BAD_REQUEST, "request must be an object")
        val extra = obj.keys - setOf("id", "cmd", "args")
        if (extra.isNotEmpty()) throw ControlFrameException(ControlCode.BAD_REQUEST, "unknown request field ${extra.first()}")
        val id = (obj["id"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
            ?: throw ControlFrameException(ControlCode.BAD_REQUEST, "id must be an integer")
        val cmdName = (obj["cmd"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            ?: throw ControlFrameException(ControlCode.BAD_REQUEST, "cmd must be a string")
        val cmd = ControlCommand.fromWire(cmdName) ?: throw ControlFrameException(ControlCode.UNKNOWN_COMMAND, "unknown command")
        val args = when (val a = obj["args"]) {
            null -> JsonObject(emptyMap())
            is JsonObject -> a
            else -> throw ControlFrameException(ControlCode.BAD_REQUEST, "args must be an object")
        }
        return ControlRequest(id, cmd, args)
    }

    fun encodeResponse(r: ControlResponse): String {
        val m = LinkedHashMap<String, JsonElement>()
        m["id"] = JsonPrimitive(r.id)
        m["ok"] = JsonPrimitive(r.ok)
        m["code"] = r.code?.let { JsonPrimitive(it.name) } ?: JsonNull
        if (r.message != null) m["message"] = JsonPrimitive(r.message)
        if (r.result != null) m["result"] = r.result
        return JsonObject(m).toString()
    }
}
