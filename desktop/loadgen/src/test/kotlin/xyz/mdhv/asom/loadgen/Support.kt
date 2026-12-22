package xyz.mdhv.asom.loadgen

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.mdhv.asom.desktop.control.ControlCode
import xyz.mdhv.asom.desktop.control.ControlCommand
import xyz.mdhv.asom.desktop.control.ControlResponse

/** Report lines go to stdout and to `build/reports/desktop/report.txt`, which `desktopTest` prints at the end. */
object Report0 {
    fun line(text: String) {
        println(text)
        val f = System.getProperty("asom.report")?.let { File(it) } ?: return
        f.parentFile.mkdirs()
        f.appendText(text + "\n")
    }
}

val FIXTURES: Path = Path.of(System.getProperty("asom.fixtures") ?: error("asom.fixtures is not set"))
val TWO_PROCESS: Path = FIXTURES.resolve("two-process")

/** Virtual time: a sleep advances the clocks and returns at once, so a ten minute profile runs in milliseconds. */
class FakeClock(private val wallBase: Long = 1_800_000_000_000) : LoadClock {
    private val mono = AtomicLong(0)
    override fun nowMs(): Long = wallBase + mono.get()
    override fun monoMs(): Long = mono.get()
    override fun sleepMs(ms: Long) { if (ms > 0) mono.addAndGet(ms) }
}

class Streams {
    val outBytes = ByteArrayOutputStream()
    val errBytes = ByteArrayOutputStream()
    val out = PrintStream(outBytes, true, "UTF-8")
    val err = PrintStream(errBytes, true, "UTF-8")
    fun env(clock: LoadClock = FakeClock(), vars: Map<String, String> = emptyMap()) = LoadgenEnv(vars, out, err, clock)
    val outText: String get() = outBytes.toString("UTF-8")
    val errText: String get() = errBytes.toString("UTF-8")
}

/** A node that answers `infer` with a scripted outcome and the five reads with canned text. */
class FakeNode(
    private val answer: (JsonObject) -> ControlResponse = { ok() },
    private val ledger: String = "",
    private val trace: String = "",
    private val tag: String? = "faketag00000000x",
) : NodeLink {
    val seen = java.util.Collections.synchronizedList(ArrayList<ControlCommand>())
    val inFlight = java.util.concurrent.atomic.AtomicInteger()
    val maxInFlight = java.util.concurrent.atomic.AtomicInteger()

    override fun call(cmd: ControlCommand, args: JsonObject, onChunk: (String) -> Unit): ControlResponse {
        seen += cmd
        return when (cmd) {
            ControlCommand.INFER -> {
                val n = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(n) { a, b -> maxOf(a, b) }
                try {
                    Thread.sleep(2)
                    onChunk("data: {\"tok\":1}\n\n")
                    onChunk("data: [DONE]\n\n")
                    answer(args["body"] as JsonObject)
                } finally {
                    inFlight.decrementAndGet()
                }
            }
            ControlCommand.MESH_STATUS -> ControlResponse(1, true, null, null, JsonObject(mapOf("nodeTag" to JsonPrimitive(tag), "hostLabel" to JsonPrimitive("foreground"))))
            ControlCommand.LEDGER_EXPORT -> { onChunk(ledger); ControlResponse(1, true, null, null, JsonObject(mapOf("more" to JsonPrimitive(false)))) }
            ControlCommand.TRACE_EXPORT -> { onChunk(trace); ControlResponse(1, true, null, null, JsonObject(mapOf("more" to JsonPrimitive(false)))) }
            ControlCommand.ROUTE_LOG -> ControlResponse(1, true, null, null, JsonObject(mapOf("more" to JsonPrimitive(false))))
            else -> ControlResponse(1, false, ControlCode.FORBIDDEN, "not for the generator")
        }
    }

    companion object {
        fun ok(egress: String = "local", servedBy: String? = "local:stories15m", failover: String? = null, status: Long = 200, interrupted: Boolean = false) = ControlResponse(
            1, true, null, null,
            JsonObject(
                mapOf(
                    "more" to JsonPrimitive(false), "status" to JsonPrimitive(status), "egress" to JsonPrimitive(egress), "interrupted" to JsonPrimitive(interrupted), "attempts" to JsonPrimitive(1),
                    "headers" to JsonObject(
                        buildMap {
                            put("X-Asom-Egress", JsonPrimitive(egress))
                            servedBy?.let { put("X-Asom-Served-By", JsonPrimitive(it)) }
                            failover?.let { put("X-Asom-Failover", JsonPrimitive(it)) }
                        },
                    ),
                ),
            ),
        )
    }
}
