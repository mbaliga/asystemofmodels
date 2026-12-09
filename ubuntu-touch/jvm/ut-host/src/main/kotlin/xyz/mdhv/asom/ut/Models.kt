package xyz.mdhv.asom.ut

import xyz.mdhv.asom.lab.ledger.LabRouteRecord
import xyz.mdhv.asom.lab.ledger.LedgerWriteException

/**
 * What the model services may ask of the session that hosts them (S2, s2-ubuntu-touch). Every method is safe from any thread:
 * the session serialises them behind its one lock, and once the session has stopped they do nothing (or throw, for the ledger).
 */
interface ModelsContext {
    /** Sends a frame to the UI. */
    fun emit(frame: NodeFrame)

    /** Appends one row to the node's own ledger, durably. Throws [LedgerWriteException] when it cannot (fail closed). */
    fun appendLedger(row: LabRouteRecord)

    /** The ledger could not be written: the node reports it and stops doing work (FC-1). */
    fun ledgerLost()

    /** The work item [id] (the id the session registered as an attempt) has ended. */
    fun workFinished(id: String)
}

/**
 * The one-click model frames of `asom-ut-ctl/1`. The session decides WHETHER work may start (UI active, ledger sound); an
 * implementation decides whether the request is valid, and returns false when it refused without starting anything (it has
 * then answered the UI itself). Nothing in an implementation may touch the network before [downloadStart] has checked consent.
 */
interface ModelsPort {
    fun bind(ctx: ModelsContext)
    fun catalogue()
    fun engineStatus()
    fun downloadStart(f: UiFrame.DownloadStart): Boolean
    fun downloadCancel(modelId: String)
    fun verify(modelId: String): Boolean
    fun generateStart(f: UiFrame.GenerateStart): Boolean
    fun generateCancel(rid: String)

    /** The UI went away or the node is stopping: stop all work. Each worker writes its own outcome row. */
    fun cancelAll()

    /** The lifecycle FSM interrupted these work ids. */
    fun interrupt(ids: List<String>)

    /** Waits until no worker is running, or the timeout passes. Returns whether it is idle. */
    fun awaitIdle(timeoutMs: Long): Boolean
}

/** A node built without model services (every existing test): the frames are understood and answered as unsupported. */
object NoModels : ModelsPort {
    private var ctx: ModelsContext? = null
    override fun bind(ctx: ModelsContext) {
        this.ctx = ctx
    }

    override fun catalogue() = unsupported()
    override fun engineStatus() = unsupported()
    override fun downloadStart(f: UiFrame.DownloadStart): Boolean = unsupported().let { false }
    override fun downloadCancel(modelId: String) {}
    override fun verify(modelId: String): Boolean = unsupported().let { false }
    override fun generateStart(f: UiFrame.GenerateStart): Boolean {
        ctx?.emit(NodeFrame.Error(f.rid, UiErrorCode.UNSUPPORTED_BY_DRIVER))
        return false
    }

    override fun generateCancel(rid: String) {}
    override fun cancelAll() {}
    override fun interrupt(ids: List<String>) {}
    override fun awaitIdle(timeoutMs: Long): Boolean = true

    private fun unsupported() {
        ctx?.emit(NodeFrame.Error(null, UiErrorCode.UNSUPPORTED_BY_DRIVER))
    }
}
