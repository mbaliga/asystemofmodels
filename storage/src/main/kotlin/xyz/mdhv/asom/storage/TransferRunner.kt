package xyz.mdhv.asom.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.CancelToken
import xyz.mdhv.asom.catalogue.download.DownloadHopEvent
import xyz.mdhv.asom.catalogue.download.DownloadLedger
import xyz.mdhv.asom.catalogue.download.DownloadResult
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.contract.RouteRecord

/**
 * One ledger row per HTTP hop, written synchronously through [insert] and NEVER swallowing a failure.
 *
 * Contract of [DownloadLedger]: a throw here makes `ModelDownloader` stop with `LedgerUnavailable` before it reads a
 * single body byte (invariant 3, fail-closed). So [insert] must not be wrapped in `runCatching`; a caller that wants a
 * side effect on failure (the app marks the ledger degraded) does it and then rethrows.
 */
class DownloadLedgerSink(private val insert: (RouteRecord) -> Unit) : DownloadLedger {
    override fun record(event: DownloadHopEvent) {
        insert(event.toRouteRecord(CALLER))
    }

    companion object {
        /** The ledger `callerPkg` of every download hop. */
        const val CALLER = "asom"
    }
}

/** Where progress goes (Room in production, a list in tests). */
fun interface TransferStateSink {
    fun update(modelId: String, status: DownloadStatus, downloaded: Long, total: Long, error: String?)
}

/** What the WorkManager worker should do with a finished transfer. */
enum class TransferVerdict { SUCCESS, RETRY, FAILURE }

data class TransferOutcome(val verdict: TransferVerdict, val status: DownloadStatus, val error: String?, val result: DownloadResult?)

/**
 * The transfer of one model, free of `android.*` so it is unit-tested on the JVM. The WorkManager worker is a thin shell
 * around this: it owns constraints and retry accounting, this owns state transitions.
 */
class TransferRunner(
    private val downloader: ModelDownloader,
    private val layout: ModelLayout,
    private val state: TransferStateSink,
    private val progressIntervalMs: Long = 1_000,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun run(entry: ModelEntry, cancel: CancelToken = CancelToken()): TransferOutcome {
        val total = entry.files.firstOrNull()?.bytes ?: 0L
        // A starter id is accepted only on its compiled-in sha256 (a remote catalogue may add models, never repin one).
        try {
            StarterCatalogue.requirePinned(entry)
        } catch (e: IllegalArgumentException) {
            state.update(entry.id, DownloadStatus.FAILED, 0, total, "catalogue pin mismatch")
            return TransferOutcome(TransferVerdict.FAILURE, DownloadStatus.FAILED, "catalogue pin mismatch", null)
        }
        state.update(entry.id, DownloadStatus.DOWNLOADING, layout.part(entry.id).length(), total, null)
        var last = 0L
        val result = downloader.download(entry, layout, cancel) { downloaded, t ->
            val now = clock()
            if (now - last >= progressIntervalMs) {
                last = now
                state.update(entry.id, DownloadStatus.DOWNLOADING, downloaded, t, null)
            }
        }
        return when (result) {
            is DownloadResult.Ok -> {
                state.update(entry.id, DownloadStatus.VERIFIED, result.bytes, total, null)
                TransferOutcome(TransferVerdict.SUCCESS, DownloadStatus.VERIFIED, null, result)
            }
            is DownloadResult.Cancelled -> {
                state.update(entry.id, DownloadStatus.CANCELLED, layout.part(entry.id).length(), total, null)
                TransferOutcome(TransferVerdict.FAILURE, DownloadStatus.CANCELLED, null, result)
            }
            is DownloadResult.Http -> {
                val error = if (result.code == 0) "network interrupted" else "HTTP ${result.code}"
                state.update(entry.id, DownloadStatus.FAILED, layout.part(entry.id).length(), total, error)
                // 4xx is permanent; 0 (interrupted) and 5xx resume from the kept .part file.
                val verdict = if (result.code in 400..499) TransferVerdict.FAILURE else TransferVerdict.RETRY
                TransferOutcome(verdict, DownloadStatus.FAILED, error, result)
            }
            is DownloadResult.HashMismatch -> fail(entry, total, "sha256 mismatch", result)
            is DownloadResult.SizeMismatch -> fail(entry, total, "size mismatch", result)
            is DownloadResult.HostRefused -> fail(entry, total, "host refused: ${result.reason}", result)
            is DownloadResult.InsufficientStorage -> fail(entry, total, "insufficient storage", result)
            is DownloadResult.LedgerUnavailable -> fail(entry, total, "ledger unavailable: transfer refused", result)
        }
    }

    private fun fail(entry: ModelEntry, total: Long, error: String, r: DownloadResult): TransferOutcome {
        state.update(entry.id, DownloadStatus.FAILED, layout.part(entry.id).length(), total, error)
        return TransferOutcome(TransferVerdict.FAILURE, DownloadStatus.FAILED, error, r)
    }
}

/**
 * Runs the blocking [block] on `Dispatchers.IO` and flips [token] the moment the calling coroutine is cancelled (user
 * cancel, constraint lost). A cancelled `withContext` cannot complete until its blocking body returns, so a completion
 * handler would fire too late; a sibling watcher that awaits cancellation fires immediately and the downloader stops
 * between body reads.
 */
suspend fun <T> runCancellable(token: CancelToken, block: (CancelToken) -> T): T = coroutineScope {
    val watcher = launch { try { awaitCancellation() } finally { token.cancel() } }
    try {
        withContext(Dispatchers.IO) { block(token) }
    } finally {
        watcher.cancel()
    }
}
