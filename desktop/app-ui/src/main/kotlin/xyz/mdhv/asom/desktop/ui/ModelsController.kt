package xyz.mdhv.asom.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.launch
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.OneClickCatalogue
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.CancelToken
import xyz.mdhv.asom.catalogue.download.DownloadResult
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.inference.conformance.CheckResult
import xyz.mdhv.asom.inference.conformance.CheckStatus
import xyz.mdhv.asom.inference.conformance.ConformanceOptions
import xyz.mdhv.asom.inference.conformance.EngineConformance

/** What the Models screen shows for one model. Always rendered as a text label; colour never carries it. */
sealed interface ModelState {
    data object NotInstalled : ModelState

    /** A partial file is on disk; Resume continues it with a Range request. */
    data class Partial(val bytes: Long) : ModelState
    data class Downloading(val downloaded: Long, val total: Long) : ModelState
    data class Verified(val bytes: Long) : ModelState
    data class Failed(val message: String, val resumable: Boolean) : ModelState
}

/** Everything the owner is told before the first byte moves (the consent panel). */
data class Consent(
    val modelId: String,
    val bytes: Long,
    val licence: String,
    val publisher: String,
    val revision: String,
    val sha256: String,
    /** `Fit`-style: sha256 comes from "hashed" (computed by us) or "hf-reported" (Hugging Face x-linked-etag only). */
    val checksumSource: String,
    /** Every host the download may touch, with the role of each. */
    val hosts: List<String>,
    val freeStorageBytes: Long,
    val storageNeededBytes: Long,
    val needRamBytes: Long?,
    val ramLimitBytes: Long,
    val fitOk: Boolean,
    val fitReasons: List<String>,
)

data class VerifyReport(
    val modelId: String,
    val ok: Boolean,
    val backend: String,
    val commit: String,
    val tokPerSec: String?,
    val checks: List<CheckResult>,
    val error: String?,
)

/**
 * The one-click flow, without any UI: list by fit, consent, resumable sha256-verified download (a ledger row per hop, fail-closed),
 * evict, and "Load & verify" (re-hash, then EngineConformance on this device). State is Compose snapshot state so the screens
 * recompose; every long step runs on the services' IO scope.
 */
class ModelsController(private val s: AppServices) {
    val items: List<OneClickItem> = OneClickCatalogue.list(s.catalogue, s.profile, includeCiOnly = s.allowCiOnly)

    val states = mutableStateMapOf<String, ModelState>()
    val reports = mutableStateMapOf<String, VerifyReport>()
    val verifying = mutableStateMapOf<String, Boolean>()

    /** The model whose consent panel is open, or null. */
    var consentFor: String? by mutableStateOf(null)

    private val tokens = ConcurrentHashMap<String, CancelToken>()

    init {
        items.forEach { states[it.entry.id] = diskState(it.entry) }
    }

    fun item(id: String): OneClickItem? = items.firstOrNull { it.entry.id == id }

    private fun diskState(e: ModelEntry): ModelState {
        val f = e.files.first()
        val weights = s.layout.weights(e.id)
        if (s.layout.verified(e.id).isFile && weights.isFile && weights.length() == f.bytes) return ModelState.Verified(f.bytes)
        val part = s.layout.part(e.id)
        if (part.isFile && part.length() > 0) return ModelState.Partial(part.length())
        return ModelState.NotInstalled
    }

    // ------------------------------------------------------------------ consent

    fun consent(item: OneClickItem): Consent {
        val e = item.entry
        val f = e.files.first()
        val hosts = f.hosts.map { h ->
            if (h.startsWith("*.")) "$h (the content delivery network the source redirects to; every hop is ledgered)"
            else "$h (the source of the file)"
        }
        val kv = f.kvBytesPerToken
        val limit = s.profile.totalRamBytes * RamRule.permille(s.profile.deviceClass) / 1000
        return Consent(
            modelId = e.id,
            bytes = f.bytes,
            licence = e.licence ?: "none listed (CI-only test model)",
            publisher = e.publisher ?: "unknown",
            revision = f.revision ?: "unknown",
            sha256 = f.sha256,
            checksumSource = when (f.shaSource) {
                "hashed" -> "hashed: asom computed this sha256 from the file"
                "hf-reported" -> "hf-reported: the sha256 Hugging Face reports (x-linked-etag); not hashed by asom"
                else -> "unknown"
            },
            hosts = hosts,
            freeStorageBytes = s.profile.freeStorageBytes,
            storageNeededBytes = f.bytes + RamRule.STORAGE_MARGIN_BYTES,
            needRamBytes = kv?.let { RamRule.need(f.bytes, it, RamRule.classNCtx(s.profile.deviceClass)) },
            ramLimitBytes = limit,
            fitOk = item.fit.ok,
            fitReasons = item.fit.reasons,
        )
    }

    fun requestConsent(id: String) {
        consentFor = id
    }

    fun decline() {
        consentFor = null
    }

    /** The owner accepted the consent panel: start the download. */
    fun accept() {
        val id = consentFor ?: return
        consentFor = null
        startDownload(id)
    }

    // ------------------------------------------------------------------ download

    fun startDownload(id: String) {
        val entry = item(id)?.entry ?: return
        if (states[id] is ModelState.Downloading) return
        val token = CancelToken()
        tokens[id] = token
        states[id] = ModelState.Downloading(s.layout.part(id).length(), entry.files.first().bytes)
        s.scope.launch { download(entry, token) }
    }

    fun cancel(id: String) {
        tokens[id]?.cancel()
    }

    /** Blocking. The result is also reflected in [states]. */
    fun download(entry: ModelEntry, token: CancelToken = CancelToken()): DownloadResult {
        val id = entry.id
        val total = entry.files.first().bytes
        var lastShown = 0L
        val result = try {
            // A starter model is accepted only on the compiled-in sha256 (OD-17), never on a remote entry that disagrees.
            val pinned = StarterCatalogue.requirePinned(entry)
            ModelDownloader({ ev -> s.downloadLedger.record(ev); s.ledgerTick++ }, s.transport).download(pinned, s.layout, token) { done, all ->
                if (done - lastShown >= PROGRESS_STEP || done == all) {
                    lastShown = done
                    states[id] = ModelState.Downloading(done, all)
                }
            }
        } catch (e: IllegalArgumentException) {
            DownloadResult.HostRefused("", e.message ?: "catalogue entry refused")
        }
        states[id] = when (result) {
            is DownloadResult.Ok -> ModelState.Verified(result.bytes)
            is DownloadResult.HashMismatch -> ModelState.Failed("Refused: sha256 mismatch (expected ${result.expected.take(12)}..., got ${result.actual.take(12)}...). The file was deleted.", false)
            is DownloadResult.SizeMismatch -> ModelState.Failed("Refused: size mismatch (expected ${result.expected} bytes, got ${result.actual}). The file was deleted.", false)
            is DownloadResult.HostRefused -> ModelState.Failed("Refused: host '${result.host}': ${result.reason}", false)
            is DownloadResult.Http -> ModelState.Failed(
                if (result.code == 0) "Interrupted (connection lost). The partial file is kept; Resume continues it." else "The server answered HTTP ${result.code}. The partial file is kept.",
                s.layout.part(id).length() > 0,
            )
            is DownloadResult.InsufficientStorage -> ModelState.Failed("Not enough free storage: needs ${result.neededBytes} bytes, ${result.freeBytes} free.", false)
            DownloadResult.Cancelled -> partialOrNone(id, total)
            is DownloadResult.LedgerUnavailable -> ModelState.Failed("LedgerUnavailable: the ledger row could not be made durable, so the download was refused before any body byte (${result.cause.message}).", false)
        }
        tokens.remove(id)
        return result
    }

    private fun partialOrNone(id: String, total: Long): ModelState {
        val len = s.layout.part(id).length()
        return if (len in 1 until total) ModelState.Partial(len) else ModelState.NotInstalled
    }

    // ------------------------------------------------------------------ evict

    fun evict(id: String) {
        s.scope.launch { evictNow(id) }
    }

    suspend fun evictNow(id: String) {
        cancel(id)
        s.wiring.unload() // a loaded model's file is mapped; release it first (Windows cannot delete a mapped file)
        s.layout.dir(id).takeIf { it.isDirectory }?.deleteRecursively()
        reports.remove(id)
        states[id] = ModelState.NotInstalled
    }

    // ------------------------------------------------------------------ Load & verify

    fun loadAndVerify(id: String) {
        if (verifying[id] == true) return
        verifying[id] = true
        s.scope.launch {
            try {
                verifyNow(id)
            } finally {
                verifying[id] = false
            }
        }
    }

    /**
     * Re-hashes the weights against the pinned sha256 (a tampered file is refused and no longer served), then runs
     * [EngineConformance] on this device. C1-C3 must pass and nothing may fail.
     */
    suspend fun verifyNow(id: String): VerifyReport {
        val entry = item(id)?.entry ?: return VerifyReport(id, false, "none", "", null, emptyList(), "unknown model").also { reports[id] = it }
        val file = entry.files.first()
        val weights = s.layout.weights(id)
        val actual = if (weights.isFile) sha256Of(weights) else "missing"
        if (weights.length() != file.bytes || !actual.equals(file.sha256, ignoreCase = true)) {
            s.wiring.unload()
            s.layout.verified(id).delete() // the engine lists a model only with verified.json: it is not served any more
            val msg = "Refused: the file on disk does not match the pinned sha256 (tampered or damaged). It will not be loaded."
            states[id] = ModelState.Failed(msg, false)
            return VerifyReport(id, false, s.wiring.backend, s.wiring.info.engineCommit, null, emptyList(), msg).also { reports[id] = it }
        }
        if (!s.wiring.engine.hasLocalEngine) {
            return VerifyReport(id, false, "none", "", null, emptyList(), NO_ENGINE).also { reports[id] = it }
        }
        val checks = EngineConformance.run(s.wiring.engine, id, ConformanceOptions())
        val byId = checks.associateBy { it.id }
        val required = listOf("C1", "C2", "C3").all { byId[it]?.status == CheckStatus.PASS }
        val ok = required && checks.none { it.status == CheckStatus.FAIL }
        val tps = Regex("tokPerSec=([0-9.]+)").find(byId["C7"]?.detail.orEmpty())?.groupValues?.get(1)
        val info = s.wiring.info
        return VerifyReport(id, ok, info.backend, info.engineCommit, tps, checks, if (ok) null else "conformance failed").also { reports[id] = it }
    }

    private fun sha256Of(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val NO_ENGINE = "No local engine in this build"
        private const val PROGRESS_STEP = 256L * 1024
    }
}
