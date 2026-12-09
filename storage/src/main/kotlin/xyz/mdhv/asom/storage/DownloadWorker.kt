package xyz.mdhv.asom.storage

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.download.CancelToken
import xyz.mdhv.asom.catalogue.download.DownloadLedger
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.catalogue.download.ModelLayout

/**
 * Resumable model download (S2): WorkManager owns the constraints (Wi-Fi only by default, storage not low) and retry
 * accounting; the transfer itself is `ModelDownloader` through [TransferRunner] into `filesDir/models/{modelId}/`.
 *
 * Every HTTP hop (a redirect is a hop) writes one ledger row through the process-wide [DownloadLedgerBridge.sink] BEFORE
 * any body byte is read, and a sink failure stops the transfer (fail-closed). The sink is installed by the app's
 * `Application.onCreate`; if it is absent the worker refuses to start rather than move bytes unrecorded.
 */
class DownloadWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val modelId = inputData.getString(KEY_MODEL_ID) ?: return Result.failure()
        if (!ModelStore.isValidModelId(modelId)) {
            return Result.failure(workDataOf(KEY_ERROR to "invalid modelId"))
        }
        val ledger: DownloadLedger = DownloadLedgerBridge.sink ?: return retryOrGiveUp("ledger sink absent")
        val entry: ModelEntry = DownloadLedgerBridge.lookup?.invoke(modelId)
            ?: return Result.failure(workDataOf(KEY_ERROR to "model not in catalogue"))

        val db = StorageDatabase.open(applicationContext)
        val pinned = db.dao().get(modelId)?.pinned == true
        val state = TransferStateSink { id, status, downloaded, total, error ->
            db.dao().upsert(
                ModelDownloadEntity(
                    modelId = id, status = status.name, bytesDownloaded = downloaded, bytesTotal = total,
                    pinned = pinned, error = error, updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        val layout = ModelLayout(ModelStore(applicationContext).root)
        val runner = TransferRunner(ModelDownloader(ledger), layout, state)

        val outcome = withContext(Dispatchers.IO) {
            val token = CancelToken()
            // Stopping the worker (user cancel, constraint lost) cancels the blocking transfer between body reads.
            coroutineContext.job.invokeOnCompletion { cause -> if (cause != null) token.cancel() }
            runner.run(entry, token)
        }
        return when (outcome.verdict) {
            TransferVerdict.SUCCESS -> Result.success()
            TransferVerdict.RETRY -> retryOrGiveUp(outcome.error ?: "retry")
            TransferVerdict.FAILURE -> Result.failure(workDataOf(KEY_ERROR to (outcome.error ?: "cancelled")))
        }
    }

    /** Retries are bounded: a permanently broken URL must not re-transfer forever. The .part file is kept for Range resume. */
    private fun retryOrGiveUp(error: String): Result =
        if (runAttemptCount >= MAX_ATTEMPTS - 1) Result.failure(workDataOf(KEY_ERROR to error)) else Result.retry()

    companion object {
        const val KEY_MODEL_ID = "modelId"
        const val KEY_ERROR = "error"
        private const val MAX_ATTEMPTS = 5

        fun enqueue(context: Context, modelId: String, wifiOnly: Boolean = true) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresStorageNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<DownloadWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_MODEL_ID to modelId))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("download-$modelId", ExistingWorkPolicy.KEEP, request)
        }

        fun cancel(context: Context, modelId: String) {
            WorkManager.getInstance(context).cancelUniqueWork("download-$modelId")
        }
    }
}

/** Process-wide bridge so the WorkManager worker (no DI) can reach the app's ledger and catalogue. */
object DownloadLedgerBridge {
    /** The per-hop ledger sink; null means "not the asom app process": the worker refuses to start. */
    @Volatile
    var sink: DownloadLedger? = null

    /** Catalogue lookup (merged v1 fixture + StarterCatalogue) installed by the app next to the sink. */
    @Volatile
    var lookup: ((String) -> ModelEntry?)? = null
}
