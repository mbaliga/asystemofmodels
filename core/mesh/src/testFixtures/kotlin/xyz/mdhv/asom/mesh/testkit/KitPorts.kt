package xyz.mdhv.asom.mesh.testkit

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException
import xyz.mdhv.asom.mesh.ledger.MeshLedgerSink
import xyz.mdhv.asom.mesh.net.Iface
import xyz.mdhv.asom.mesh.net.InterfaceProvider
import xyz.mdhv.asom.mesh.node.Clock
import xyz.mdhv.asom.mesh.node.SituationProbe
import xyz.mdhv.asom.mesh.policy.BatteryBand
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.mesh.policy.LenderLocalView
import xyz.mdhv.asom.mesh.policy.PresenceSignals
import xyz.mdhv.asom.mesh.session.EnginePort
import xyz.mdhv.asom.mesh.session.EngineEvent
import xyz.mdhv.asom.mesh.session.EngineRequest
import xyz.mdhv.asom.mesh.session.EngineRun
import xyz.mdhv.asom.mesh.session.ModelOffer
import xyz.mdhv.asom.mesh.wire.Terminal

/** In-memory ports for tests and the labelled test binaries. Nothing here is shipped (`ShippedJarHasNoTestkit`). */

class StaticInterfaces(@Volatile var ifaces: List<Iface>) : InterfaceProvider {
    override fun list(): List<Iface> = ifaces
}

/** A clock a test moves by hand. */
class ManualClock(start: Long = 1_800_000_000_000L) : Clock {
    private val t = AtomicLong(start)

    override fun nowMs(): Long = t.get()

    fun advance(ms: Long): Long = t.addAndGet(ms)
}

/** Collects every row; [failFrom] makes the sink throw from the n-th append on (a full disk), the fail-closed trigger. */
class ListLedgerSink : MeshLedgerSink {
    val rows = CopyOnWriteArrayList<RouteRecord>()

    @Volatile var failFrom: Int = Int.MAX_VALUE

    override fun append(r: RouteRecord) {
        if (rows.size >= failFrom) throw LedgerWriteException("injected: the ledger cannot write")
        rows += r
    }
}

/** A durable JSONL ledger of contract rows: one `RouteRecord` per line, forced to disk before `append` returns, throws when it cannot. */
class JsonlRouteSink(path: Path) : MeshLedgerSink, AutoCloseable {
    private val channel: FileChannel = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)
    private val json = Json

    @Synchronized override fun append(r: RouteRecord) {
        try {
            val line = (json.encodeToString(RouteRecord.serializer(), r) + "\n").toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.wrap(line)
            while (buf.hasRemaining()) channel.write(buf)
            channel.force(true)
        } catch (e: IOException) {
            throw LedgerWriteException("jsonl append failed: ${e.message}", e)
        }
    }

    override fun close() = channel.close()

    companion object {
        fun read(path: Path): List<RouteRecord> = Files.readAllLines(path).filter { it.isNotBlank() }.map { Json.decodeFromString(RouteRecord.serializer(), it) }
    }
}

/** An idle, serving, plugged-in lender with no presence: what a test lender reports. */
class FixedSituation(@Volatile var view: LenderLocalView = serving()) : SituationProbe {
    override fun view(): LenderLocalView = view

    companion object {
        fun serving(models: List<String> = emptyList(), fsm: Fsm = Fsm.SERVING) = LenderLocalView(
            fsm = fsm, powerSource = "ac", charging = true, batteryBand = BatteryBand.GE80, batteryPercentExact = null, thermalBand = 0, governor = Governor.RUN,
            backend = "test", commit = "0000000", confVersion = "0.2.0", held = emptyList(), localQueued = 0, peerQueued = 0, loadedModels = models,
            freeMemoryBytes = 1L shl 30, manifestSeq = null, manifestDigest = null,
            presence = PresenceSignals(false, 3_600_000, true, null, false, null, null, 0),
        )
    }
}

/**
 * A deterministic fake lender engine. It "generates" `max_tokens` tokens named `tok0 tok1 ...`: the first after [ttftMs], each next one after `1000 / decodeTps` ms
 * (with [realTime] false nothing sleeps). After [failAfterTokens] tokens (when >= 0) the run ends with an error terminal, as a lender whose engine died mid-stream.
 */
class ScriptedEngine(
    private val models: Set<String>,
    private val decodeTps: Double = 20.0,
    private val ttftMs: Long = 200,
    private val failAfterTokens: Int = -1,
    private val realTime: Boolean = true,
) : EnginePort {
    override fun offered(model: String): ModelOffer? = if (model in models) ModelOffer(model, "e".repeat(64)) else null

    override fun open(request: EngineRequest): EngineRun {
        val want = Regex("\"max_tokens\"\\s*:\\s*(\\d+)").find(String(request.body, Charsets.UTF_8))?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 4096) ?: 16
        return object : EngineRun {
            private var step = -1
            @Volatile private var cancelled = false

            override fun cancel() { cancelled = true }

            override fun next(): EngineEvent {
                if (cancelled) return EngineEvent.End(Terminal.CANCELLED, 499, null)
                step++
                if (step == 0) {
                    if (realTime && ttftMs > 0) Thread.sleep(ttftMs)
                    return EngineEvent.Head(200, request.model)
                }
                val tokenIndex = step - 1
                if (failAfterTokens in 0..tokenIndex) return EngineEvent.End(Terminal.ERROR, 500, null)
                if (tokenIndex >= want) return EngineEvent.End(Terminal.DONE, 200, 8)
                if (realTime && decodeTps > 0) Thread.sleep((1000.0 / decodeTps).toLong())
                return EngineEvent.Chunk("tok$tokenIndex ".toByteArray(Charsets.UTF_8))
            }
        }
    }
}
