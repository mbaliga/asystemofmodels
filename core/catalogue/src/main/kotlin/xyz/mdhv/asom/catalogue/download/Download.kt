package xyz.mdhv.asom.catalogue.download

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord

/**
 * One HTTP request (including each redirect hop) of a model download. The ledger row for the hop is
 * built from this event ([toRouteRecord]); `status` is 0 when connect/IO failed before headers arrived.
 */
data class DownloadHopEvent(
    val modelId: String,
    val fileName: String,
    val host: String,
    val status: Int,
    val latencyMs: Long,
    val ts: Long,
) {
    fun toRouteRecord(callerPkg: String): RouteRecord = RouteRecord(
        ts = ts,
        callerPkg = callerPkg,
        requestedModel = modelId,
        servedProvider = host,
        servedModel = fileName,
        egress = Egress.DOWNLOAD,
        bytesOut = 0,
        latencyMs = latencyMs,
        status = status,
    )
}

/**
 * Persists one `egress=download` ledger row per HTTP request or redirect hop.
 *
 * Contract: [record] MUST persist synchronously (durably) and MUST THROW if it cannot. The downloader
 * calls it as soon as response headers arrive and BEFORE any body byte is read; a throw aborts the
 * transfer with [DownloadResult.LedgerUnavailable] and zero body bytes read (fail-closed).
 *
 * A sink that swallows errors, buffers rows for later, or "degrades" silently violates invariant 3
 * (every network event writes a ledger row) and is a build-failing defect.
 */
fun interface DownloadLedger {
    fun record(event: DownloadHopEvent)
}

/** Cooperative cancellation; checked between body reads. */
class CancelToken {
    @Volatile
    var cancelled: Boolean = false
        private set

    fun cancel() {
        cancelled = true
    }
}

/** On-disk names shared with `:storage` ModelStore. */
class ModelLayout(val root: File) {
    fun dir(modelId: String): File = File(root, modelId)
    fun weights(modelId: String): File = File(dir(modelId), "weights.gguf")
    fun part(modelId: String): File = File(dir(modelId), "weights.gguf.part")
    fun verified(modelId: String): File = File(dir(modelId), "verified.json")
}

sealed interface DownloadResult {
    data class Ok(val file: File, val sha256: String, val bytes: Long) : DownloadResult
    data class HashMismatch(val expected: String, val actual: String) : DownloadResult
    data class SizeMismatch(val expected: Long, val actual: Long) : DownloadResult
    data class HostRefused(val host: String, val reason: String) : DownloadResult

    /** Non-success HTTP status, or 0 for a connect / mid-stream IO failure (the part file is kept for resume). */
    data class Http(val code: Int) : DownloadResult
    data class InsufficientStorage(val neededBytes: Long, val freeBytes: Long) : DownloadResult
    data object Cancelled : DownloadResult
    data class LedgerUnavailable(val cause: Throwable) : DownloadResult
}

/** Minimal HTTP seam. The only production implementation is [HttpUrlConnectionTransport]. */
interface Transport {
    /** Issues one GET without following redirects. @throws IOException on connect failure. */
    fun get(url: URL, headers: Map<String, String>): TransportResponse
}

interface TransportResponse : Closeable {
    val status: Int
    fun header(name: String): String?

    /** The body stream; must not be touched before the ledger row for this hop is written. */
    fun body(): InputStream
}

/** `java.net.HttpURLConnection` only (Android minSdk 29 and JVM 17 compatible). Never follows redirects itself. */
class HttpUrlConnectionTransport(
    private val connectTimeoutMs: Int = 30_000,
    private val readTimeoutMs: Int = 60_000,
) : Transport {
    override fun get(url: URL, headers: Map<String, String>): TransportResponse {
        val c = url.openConnection() as HttpURLConnection
        c.instanceFollowRedirects = false
        c.connectTimeout = connectTimeoutMs
        c.readTimeout = readTimeoutMs
        c.requestMethod = "GET"
        c.setRequestProperty("User-Agent", "asom-model-download")
        c.setRequestProperty("Accept-Encoding", "identity")
        headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        val status = try {
            c.responseCode
        } catch (e: IOException) {
            c.disconnect()
            throw e
        }
        return object : TransportResponse {
            override val status: Int = status
            override fun header(name: String): String? = c.getHeaderField(name)
            override fun body(): InputStream =
                (if (status >= 400) c.errorStream else c.inputStream) ?: java.io.ByteArrayInputStream(ByteArray(0))

            override fun close() {
                c.disconnect()
            }
        }
    }
}
