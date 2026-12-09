package xyz.mdhv.asom.ut

import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import xyz.mdhv.asom.lab.json.JObject
import xyz.mdhv.asom.lab.json.JString
import xyz.mdhv.asom.lab.ledger.CorruptRowException
import xyz.mdhv.asom.lab.ledger.LabRouteRecord
import xyz.mdhv.asom.lab.ledger.LedgerWriteException

/** Where node frames go. */
fun interface FrameSink {
    fun send(frame: NodeFrame)
}

/**
 * The requester pipeline behind `borrow`. UT-0 has none (there is no mesh transport yet, only the lab's shells), so the
 * default implementation answers with the error a peers-only universe with no usable peer gives.
 */
interface Requester {
    fun start(request: UiFrame.Borrow, sink: FrameSink)
    fun cancel(rid: String)
    fun cancelAll()
    fun closeSessions(closedBy: String)
    fun writeInterruptedRows(attemptIds: List<String>)
}

object NoRequester : Requester {
    override fun start(request: UiFrame.Borrow, sink: FrameSink) {
        sink.send(NodeFrame.Error(request.rid, UiErrorCode.NO_PROVIDER_KEY))
    }

    override fun cancel(rid: String) {}
    override fun cancelAll() {}
    override fun closeSessions(closedBy: String) {}
    override fun writeInterruptedRows(attemptIds: List<String>) {}
}

/** The node's own ledger file. Opening it is the fail-closed step of STARTING (FC-1). */
interface LedgerPort {
    fun rows(since: Long, limit: Int): List<JObject>
    fun close()

    /** Appends one row durably. Only the real file ledger can; a read-only port throws (fail closed). */
    fun append(row: LabRouteRecord) {
        throw LedgerWriteException("this ledger is read-only")
    }
}

object ExitStatus {
    const val OK = 0
    const val PROTOCOL_VIOLATION = 65
    const val IO_ERROR = 74
}

/**
 * One UI session on `asom-ut-ctl/1`: `hello`, then any frames of the closed set, until `shutdown` or end of input. Anything
 * outside the set (a bad line, a line over 1 MiB, an unknown type, a second `hello`) ends the session with a fixed code on
 * stderr and no echo of the line (fail closed; ERRATA ERR-UT-CTL-1). Every method that touches state holds one lock, so the
 * watchdog thread and the reader cannot interleave. Nothing may hold that lock for seconds: the watchdog waits for it, and a wait
 * that long looks like a suspend (ERRATA ERR-FX-UT-3). The self-test therefore runs on its own thread and takes the lock only to
 * send its result.
 */
class NodeSession(
    private val reader: LineReader,
    private val out: FrameSink,
    private val lifecycle: NodeLifecycle,
    private val diag: Diag,
    private val openLedger: () -> LedgerPort?,
    private val selfTest: () -> JObject,
    private val requester: Requester = NoRequester,
    private val peers: () -> List<PeerView> = { emptyList() },
    private val catalogueModels: Set<String>? = null,
    private val nodeTag: String = "none",
    private val keyStorage: String = "unknown",
    private val models: ModelsPort = NoModels,
) {
    private val lock = Any()
    @Volatile
    private var ledger: LedgerPort? = null
    private var lastState: Pair<String, Long>? = null
    private var greeted = false
    private val selfTestWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "asom-ut-selftest").apply { isDaemon = true } }

    /** What the model services may do from their own threads: every call takes the session lock, and none does anything once the node stopped. */
    private val modelsContext = object : ModelsContext {
        override fun emit(frame: NodeFrame) {
            try {
                synchronized(lock) { if (!lifecycle.stopped) out.send(frame) }
            } catch (_: IOException) {
            }
        }

        override fun appendLedger(row: LabRouteRecord) {
            val l = ledger ?: throw LedgerWriteException("no ledger")
            l.append(row)
        }

        override fun ledgerLost() {
            try {
                synchronized(lock) { if (!lifecycle.stopped) this@NodeSession.ledgerLost() }
            } catch (_: IOException) {
            }
        }

        override fun workFinished(id: String) {
            try {
                synchronized(lock) {
                    if (!lifecycle.stopped) {
                        settle(lifecycle.apply(LcEvent.AttemptFinished(id)))
                        emitState()
                    }
                }
            } catch (_: IOException) {
            }
        }
    }

    init {
        models.bind(modelsContext)
    }

    fun run(): Int {
        try {
            val hello = when (val first = reader.next()) {
                Line.Eof -> return ExitStatus.OK
                Line.TooLong -> return violate(BadFrame.TOO_LONG)
                is Line.Data -> FrameCodec.decodeUi(first.bytes)
            }
            if (hello is Decoded.Bad) return violate(hello.reason)
            if ((hello as Decoded.Ok<*>).frame != UiFrame.Hello(CtlProtocol.VERSION)) return violate(BadFrame.BAD_FIELD)
            synchronized(lock) {
                out.send(NodeFrame.HelloAck(nodeTag, keyStorage))
                greeted = true
                ledger = openLedger()
                if (ledger != null) {
                    settle(lifecycle.apply(LcEvent.LedgerReady))
                } else {
                    diag.emit(DiagCode.LEDGER_UNAVAILABLE)
                    settle(lifecycle.apply(LcEvent.LedgerFailed))
                }
                emitState()
            }
            while (true) {
                when (val line = reader.next()) {
                    Line.Eof -> {
                        stopModels()
                        awaitSelfTests()
                        return finish(ExitStatus.OK)
                    }
                    Line.TooLong -> return violate(BadFrame.TOO_LONG)
                    is Line.Data -> when (val d = FrameCodec.decodeUi(line.bytes)) {
                        is Decoded.Bad -> return violate(d.reason)
                        is Decoded.Ok -> {
                            if (d.frame == UiFrame.Shutdown) {
                                stopModels()
                                awaitSelfTests()
                            }
                            val exit = synchronized(lock) { handle(d.frame) }
                            if (exit != null) return if (exit == ExitStatus.OK) finish(ExitStatus.OK) else violate(BadFrame.UNKNOWN_TYPE)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            return finish(ExitStatus.IO_ERROR, quiet = true)
        }
    }

    /** One watchdog tick (the plugin's 1 s heartbeat covers the UI side; this covers the node side, UA03). */
    fun tick() {
        val wokeAt = lifecycle.nowMs()
        synchronized(lock) {
            settle(lifecycle.apply(LcEvent.Tick, wokeAt))
            emitState()
        }
    }

    /** A self-test asked for before the end of the session is answered before the session ends, as when it ran on the reader thread. */
    private fun awaitSelfTests() {
        selfTestWorker.shutdown()
        selfTestWorker.awaitTermination(SELFTEST_JOIN_MS, TimeUnit.MILLISECONDS)
    }

    /** The UI is going away: stop every download and generation, and wait (outside the lock) until each has written its own row. */
    private fun stopModels() {
        models.cancelAll()
        models.awaitIdle(MODELS_JOIN_MS)
    }

    private fun startSelfTest() {
        selfTestWorker.execute {
            val result = selfTest()
            try {
                synchronized(lock) { if (!lifecycle.stopped) out.send(NodeFrame.SelfTestResult(result)) }
            } catch (_: IOException) {
            }
        }
    }

    private fun violate(reason: BadFrame): Int {
        diag.emit(DiagCode.PROTOCOL_VIOLATION, reason)
        return finish(ExitStatus.PROTOCOL_VIOLATION, quiet = true)
    }

    private fun finish(code: Int, quiet: Boolean = false): Int {
        stopModels()
        synchronized(lock) {
            if (!lifecycle.stopped) {
                try {
                    settle(lifecycle.apply(LcEvent.Shutdown))
                } catch (e: IOException) {
                    if (!quiet) return ExitStatus.IO_ERROR
                }
            }
            ledger?.close()
        }
        return code
    }

    /** Null to go on; [ExitStatus.OK] when the UI asked to stop; [ExitStatus.PROTOCOL_VIOLATION] for a frame that is not allowed here. */
    private fun handle(frame: UiFrame): Int? {
        when (frame) {
            is UiFrame.Hello -> return ExitStatus.PROTOCOL_VIOLATION
            is UiFrame.Lifecycle -> settle(lifecycle.apply(LcEvent.Ui(frame.state)))
            is UiFrame.Borrow -> borrow(frame)
            is UiFrame.Cancel -> requester.cancel(frame.rid)
            is UiFrame.Peers -> peersScreen(frame)
            is UiFrame.Pair -> out.send(NodeFrame.Error(null, UiErrorCode.UNSUPPORTED_BY_DRIVER))
            is UiFrame.Revoke -> out.send(NodeFrame.Error(null, UiErrorCode.UNSUPPORTED_BY_DRIVER))
            is UiFrame.Export -> out.send(NodeFrame.Error(null, UiErrorCode.UNSUPPORTED_BY_DRIVER))
            is UiFrame.LedgerQuery -> ledgerQuery(frame)
            UiFrame.SelfTest -> startSelfTest()
            UiFrame.CatalogueList -> models.catalogue()
            UiFrame.EngineStatus -> models.engineStatus()
            is UiFrame.DownloadStart -> work(
                "dl:${frame.modelId}",
                refuse = { code -> out.send(NodeFrame.DownloadDone(frame.modelId, if (code == UiErrorCode.LEDGER_UNAVAILABLE) DownloadResults.LEDGER_UNAVAILABLE else DownloadResults.INTERRUPTED, code.message)) },
                start = { models.downloadStart(frame) },
            )
            is UiFrame.DownloadCancel -> models.downloadCancel(frame.modelId)
            is UiFrame.EngineVerify -> work(
                "vf:${frame.modelId}",
                refuse = { code -> out.send(NodeFrame.EngineVerified(frame.modelId, false, emptyList(), null, code.message)) },
                start = { models.verify(frame.modelId) },
            )
            is UiFrame.GenerateStart -> work(
                frame.rid,
                refuse = { code -> out.send(NodeFrame.Error(frame.rid, code)) },
                start = { models.generateStart(frame) },
            )
            is UiFrame.GenerateCancel -> models.generateCancel(frame.rid)
            UiFrame.Shutdown -> {
                settle(lifecycle.apply(LcEvent.Shutdown))
                emitState()
                return ExitStatus.OK
            }
        }
        emitState()
        return null
    }

    /** A ledger that cannot be read is a failed ledger (FC-1): the node says so and stops borrowing; it never ends in a crash. */
    private fun ledgerQuery(frame: UiFrame.LedgerQuery) {
        val l = ledger
        if (lifecycle.state == NodeState.LEDGER_FAIL || l == null) {
            out.send(NodeFrame.Error(null, UiErrorCode.LEDGER_UNAVAILABLE))
            return
        }
        val rows = try {
            l.rows(frame.since, frame.limit.toInt())
        } catch (e: CorruptRowException) {
            return ledgerLost()
        } catch (e: FrameTooLargeException) {
            return ledgerLost()
        } catch (e: IOException) {
            return ledgerLost()
        }
        try {
            out.send(NodeFrame.Rows(rows))
        } catch (e: FrameTooLargeException) {
            ledgerLost()
        }
    }

    private fun ledgerLost() {
        diag.emit(DiagCode.LEDGER_UNAVAILABLE)
        out.send(NodeFrame.Error(null, UiErrorCode.LEDGER_UNAVAILABLE))
        settle(lifecycle.apply(LcEvent.LedgerFailed))
    }

    private fun borrow(req: UiFrame.Borrow) {
        if (lifecycle.state == NodeState.LEDGER_FAIL || lifecycle.state == NodeState.STARTING) {
            out.send(NodeFrame.Error(req.rid, UiErrorCode.LEDGER_UNAVAILABLE))
            return
        }
        val error = ErrorMapping.map(req.model, peers(), catalogueModels)
        if (error != null) {
            out.send(NodeFrame.Error(req.rid, error))
            return
        }
        val step = lifecycle.apply(LcEvent.RequestArrived(req.rid))
        settle(step)
        if (step.refused != null) out.send(NodeFrame.Error(req.rid, step.refused)) else requester.start(req, out)
    }

    /**
     * Long work of the models screens (a download, a verify, a generation). It needs an active UI and a sound ledger, like a borrow;
     * while it runs it is an open attempt, so a freeze cancels it and the node does not idle-close under it (L-UT1, L-UT3).
     */
    private fun work(id: String, refuse: (UiErrorCode) -> Unit, start: () -> Boolean) {
        if (lifecycle.state == NodeState.LEDGER_FAIL || lifecycle.state == NodeState.STARTING) {
            refuse(UiErrorCode.LEDGER_UNAVAILABLE)
            return
        }
        val permit = lifecycle.apply(LcEvent.RequestArrived(id))
        settle(permit)
        permit.refused?.let { refuse(it); return }
        val begun = lifecycle.apply(LcEvent.AttemptStarted(id))
        begun.refused?.let { refuse(it); return }
        if (!start()) settle(lifecycle.apply(LcEvent.AttemptFinished(id)))
    }

    private fun peersScreen(frame: UiFrame.Peers) {
        if (!frame.open) {
            settle(lifecycle.apply(LcEvent.PeersClosed))
            return
        }
        val step = lifecycle.apply(LcEvent.PeersOpened)
        settle(step)
        if (step.refused != null) out.send(NodeFrame.Error(null, step.refused))
        else out.send(NodeFrame.PeersList(peers().map { JObject(listOf("alias" to JString(UiProjection.sanitizeAlias(it.alias)))) }))
    }

    /**
     * Executes the effects and answers the drain and resume phases at once: this host has no work that takes time. Each stop
     * is announced, so the UI sees `interrupted` before the node goes back to `idle` (ubuntu-touch.md 3.5).
     */
    private fun settle(first: LcStep) {
        var step = first
        while (true) {
            execute(step.effects)
            emitState()
            step = when (step.state) {
                NodeState.FREEZING -> lifecycle.apply(LcEvent.Drained)
                NodeState.RESUMING -> lifecycle.apply(LcEvent.Resumed)
                else -> return
            }
        }
    }

    private fun execute(effects: List<LcEffect>) {
        for (e in effects) when (e) {
            LcEffect.CancelAttempts -> {
                requester.cancelAll()
                models.cancelAll()
            }
            is LcEffect.CloseSessions -> requester.closeSessions(e.closedBy)
            is LcEffect.WriteInterruptedRows -> {
                requester.writeInterruptedRows(e.attemptIds)
                models.interrupt(e.attemptIds)
            }
            LcEffect.HoldDisplay, LcEffect.ReleaseDisplay, LcEffect.ForceLedger, LcEffect.ExitNow -> {}
        }
    }

    private companion object {
        const val SELFTEST_JOIN_MS = 60_000L
        const val MODELS_JOIN_MS = 30_000L
    }

    private fun emitState() {
        if (!greeted) return
        val now = lifecycle.wireState() to lifecycle.sessions.toLong()
        if (now == lastState) return
        lastState = now
        out.send(NodeFrame.State(now.first, now.second, NodeStates.LENDING_OFF))
    }
}
