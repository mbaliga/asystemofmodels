package xyz.mdhv.asom.storage

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.Flow
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.download.DownloadResult
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.catalogue.download.ModelLayout

/**
 * Dashboard-facing facade over [ModelStore] + [DownloadWorker] + Room state
 * (brief §10: download, progress, pin, evict, per-model/total storage stats).
 */
class ModelDownloadManager(
    private val context: Context,
    private val catalogue: () -> Catalogue,
) {
    private val store = ModelStore(context)
    private val db = StorageDatabase.open(context)

    fun observeAll(): Flow<List<ModelDownloadEntity>> = db.dao().observeAll()

    fun download(modelId: String, wifiOnly: Boolean = true) {
        val model = catalogue().model(modelId) ?: return
        if (ModelStore.primaryFile(model) == null) return
        db.dao().upsert(
            ModelDownloadEntity(
                modelId = modelId, status = DownloadStatus.QUEUED.name,
                bytesDownloaded = 0, bytesTotal = model.files.first().bytes, pinned = isPinned(modelId),
                updatedAt = System.currentTimeMillis(),
            ),
        )
        DownloadWorker.enqueue(context, modelId, wifiOnly)
    }

    /**
     * Offline import (no network event, so no ledger row): accepted only on a size AND sha256 match, then recorded
     * VERIFIED exactly like a downloaded file. Blocking; call it off the main thread.
     */
    fun importLocalFile(modelId: String, source: File): DownloadResult {
        val model = catalogue().model(modelId) ?: return DownloadResult.HostRefused("", "unknown model")
        val result = ModelDownloader(ledger = { }).importLocalFile(source, model, ModelLayout(store.root))
        if (result is DownloadResult.Ok) {
            db.dao().upsert(
                ModelDownloadEntity(
                    modelId = modelId, status = DownloadStatus.VERIFIED.name,
                    bytesDownloaded = result.bytes, bytesTotal = result.bytes, pinned = isPinned(modelId),
                    updatedAt = System.currentTimeMillis(),
                ),
            )
        }
        return result
    }

    fun cancel(modelId: String) {
        DownloadWorker.cancel(context, modelId)
    }

    fun pin(modelId: String, pinned: Boolean) {
        db.dao().setPinned(modelId, pinned)
    }

    fun isPinned(modelId: String): Boolean = db.dao().get(modelId)?.pinned == true

    /** Deletes the weights; refuses if pinned (dashboard must unpin first). */
    fun evict(modelId: String): Boolean {
        if (isPinned(modelId)) return false
        store.evict(modelId)
        db.dao().delete(modelId)
        return true
    }

    fun totalBytesOnDisk(): Long = store.totalBytesOnDisk()

    fun bytesOnDisk(modelId: String): Long = store.bytesOnDisk(modelId)

    fun isDownloaded(modelId: String): Boolean = fileFor(modelId) != null

    /**
     * Weights file for read-only fd sharing (§5.8) — null unless the model is
     * recorded VERIFIED (or the S1 spelling DOWNLOADED). Existence alone is not an admission gate: the file
     * is on disk before the SHA-256 verify, and `modelId` arrives from a
     * caller-controlled URI segment, so both are checked here.
     */
    fun fileFor(modelId: String): File? {
        if (!ModelStore.isValidModelId(modelId)) return null
        val status = db.dao().get(modelId)?.status
        if (status != DownloadStatus.VERIFIED.name && status != DownloadStatus.DOWNLOADED.name) return null
        return store.fileFor(modelId).takeIf { it.exists() && store.isInsideRoot(it) }
    }
}
