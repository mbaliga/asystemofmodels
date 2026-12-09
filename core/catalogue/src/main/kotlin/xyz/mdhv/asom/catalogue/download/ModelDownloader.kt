package xyz.mdhv.asom.catalogue.download

import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import xyz.mdhv.asom.catalogue.HostPattern
import xyz.mdhv.asom.catalogue.ModelEntry

/** `verified.json` written next to weights.gguf after a successful, hash-verified download or import. */
@Serializable
data class VerifiedRecord(
    val modelId: String,
    val sha256: String,
    val bytes: Long,
    val revision: String? = null,
    val verifiedAt: String,
)

/**
 * Resumable, sha256-verified, fail-closed model downloader.
 *
 * Invariants enforced here (and tested):
 *  - Every HTTP request/redirect hop writes ONE ledger row via [ledger] before any body byte is read.
 *    If the ledger throws, the transfer aborts with [DownloadResult.LedgerUnavailable], zero body bytes read.
 *  - Redirects are followed manually (max [MAX_HOPS]); each hop must be https (loopback http only when
 *    [allowLoopbackHttpForTests]) with a host matching `file.hosts`.
 *  - A file is accepted only if size == entry bytes AND sha256 == entry sha256.
 */
class ModelDownloader(
    private val ledger: DownloadLedger,
    private val transport: Transport = HttpUrlConnectionTransport(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Test seam: usable bytes of the volume holding [File]. */
    private val freeSpace: (File) -> Long = { it.usableSpace },
    /**
     * Tests only. Permits cleartext `http://` to LOOPBACK hosts (127.0.0.0/8, localhost, ::1); a
     * non-loopback http host is still refused. Never set in production code.
     */
    private val allowLoopbackHttpForTests: Boolean = false,
) {
    fun download(
        entry: ModelEntry,
        layout: ModelLayout,
        cancel: CancelToken = CancelToken(),
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): DownloadResult {
        val file = entry.files.firstOrNull()
            ?: return DownloadResult.HostRefused("", "model has no file")
        val dir = layout.dir(entry.id)
        dir.mkdirs()
        val part = layout.part(entry.id)
        val expectedBytes = file.bytes
        var restarted = false

        while (true) {
            if (part.length() > expectedBytes) part.delete()
            val partLen = part.length()
            if (partLen == expectedBytes) return finish(entry, layout)

            val remaining = expectedBytes - partLen
            val free = freeSpace(dir)
            if (free < remaining) return DownloadResult.InsufficientStorage(remaining, free)
            if (cancel.cancelled) return DownloadResult.Cancelled

            // Follow redirects manually, a ledger row per hop.
            var url = URL(file.url)
            var hops = 0
            var resp: TransportResponse? = null
            while (true) {
                refusal(url, file.hosts)?.let { return DownloadResult.HostRefused(url.host.orEmpty(), it) }
                val headers = if (partLen > 0) mapOf("Range" to "bytes=$partLen-") else emptyMap()
                val t0 = clock()
                val r = try {
                    transport.get(url, headers)
                } catch (e: IOException) {
                    try {
                        ledger.record(DownloadHopEvent(entry.id, fileName(file.url), url.host, 0, clock() - t0, clock()))
                    } catch (le: Throwable) {
                        return DownloadResult.LedgerUnavailable(le)
                    }
                    return DownloadResult.Http(0)
                }
                try {
                    // Fail-closed: the row is durable BEFORE any body byte is read.
                    ledger.record(DownloadHopEvent(entry.id, fileName(file.url), url.host, r.status, clock() - t0, clock()))
                } catch (le: Throwable) {
                    r.close()
                    return DownloadResult.LedgerUnavailable(le)
                }
                if (r.status in REDIRECTS) {
                    val loc = r.header("Location")
                    r.close()
                    if (loc == null) return DownloadResult.Http(r.status)
                    if (++hops > MAX_HOPS) return DownloadResult.HostRefused(url.host, "more than $MAX_HOPS redirects")
                    url = URL(url.toURI().resolve(loc).toString())
                    continue
                }
                resp = r
                break
            }

            resp!!.use { r ->
                when {
                    r.status == 416 && partLen > 0 && !restarted -> {
                        part.delete(); restarted = true
                        return@use // loop again from zero
                    }
                    r.status == 200 || r.status == 206 -> {
                        val resume: Boolean
                        if (r.status == 206) {
                            val start = contentRangeStart(r.header("Content-Range"))
                            if (start != partLen) {
                                // Server did not honour our offset: truncate and restart.
                                part.delete()
                                if (restarted) return DownloadResult.Http(206)
                                restarted = true
                                return@use
                            }
                            resume = partLen > 0
                        } else {
                            resume = false // 200 to a Range request: full body, restart.
                        }
                        return stream(entry, layout, r, resume, cancel, onProgress)
                    }
                    else -> return DownloadResult.Http(r.status)
                }
            }
            // fall through: restart loop (416 / bad Content-Range)
        }
    }

    private fun stream(
        entry: ModelEntry,
        layout: ModelLayout,
        r: TransportResponse,
        resume: Boolean,
        cancel: CancelToken,
        onProgress: (Long, Long) -> Unit,
    ): DownloadResult {
        val file = entry.files.first()
        val part = layout.part(entry.id)
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        var thisResponse = 0L
        if (resume) {
            // Re-hash the existing part so the streaming digest covers the whole file.
            part.inputStream().use { ins ->
                val buf = ByteArray(BUF)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    written += n
                }
            }
        } else {
            part.delete()
        }
        try {
            java.io.FileOutputStream(part, resume).use { out ->
                r.body().use { ins ->
                    val buf = ByteArray(BUF)
                    while (true) {
                        if (cancel.cancelled) return DownloadResult.Cancelled
                        val n = ins.read(buf)
                        if (n < 0) break
                        if (written + n > file.bytes) {
                            // More bytes than the pinned size: stop reading, report below.
                            digest.update(buf, 0, n); out.write(buf, 0, n); written += n
                            break
                        }
                        digest.update(buf, 0, n)
                        out.write(buf, 0, n)
                        written += n
                        thisResponse += n
                        onProgress(written, file.bytes)
                    }
                }
            }
        } catch (e: IOException) {
            // Mid-stream failure: keep the part for resume.
            return DownloadResult.Http(0)
        }
        val declared = r.header("Content-Length")?.toLongOrNull()
        if (written < file.bytes && declared != null && thisResponse < declared) {
            // The connection ended before the server's own Content-Length: an interruption, resumable.
            return DownloadResult.Http(0)
        }
        if (written != file.bytes) {
            part.delete()
            return DownloadResult.SizeMismatch(file.bytes, written)
        }
        val actual = hex(digest.digest())
        if (!actual.equals(file.sha256, ignoreCase = true)) {
            part.delete()
            return DownloadResult.HashMismatch(file.sha256, actual)
        }
        return commit(entry, layout, actual)
    }

    /** The part already holds the full byte count (e.g. a previous run died before the move). */
    private fun finish(entry: ModelEntry, layout: ModelLayout): DownloadResult {
        val file = entry.files.first()
        val part = layout.part(entry.id)
        val actual = sha256Of(part)
        if (!actual.equals(file.sha256, ignoreCase = true)) {
            part.delete()
            return DownloadResult.HashMismatch(file.sha256, actual)
        }
        return commit(entry, layout, actual)
    }

    /** Offline import: accepted only on a sha256 + size match; writes no ledger row (no network event). */
    fun importLocalFile(file: File, entry: ModelEntry, layout: ModelLayout): DownloadResult {
        val f = entry.files.firstOrNull() ?: return DownloadResult.HostRefused("", "model has no file")
        if (file.length() != f.bytes) return DownloadResult.SizeMismatch(f.bytes, file.length())
        val actual = sha256Of(file)
        if (!actual.equals(f.sha256, ignoreCase = true)) return DownloadResult.HashMismatch(f.sha256, actual)
        layout.dir(entry.id).mkdirs()
        val part = layout.part(entry.id)
        Files.copy(file.toPath(), part.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return commit(entry, layout, actual)
    }

    private fun commit(entry: ModelEntry, layout: ModelLayout, sha: String): DownloadResult {
        val file = entry.files.first()
        val part = layout.part(entry.id)
        val dest = layout.weights(entry.id)
        try {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(part.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        val rec = VerifiedRecord(entry.id, sha, file.bytes, file.revision, Instant.ofEpochMilli(clock()).toString())
        layout.verified(entry.id).writeText(Json.encodeToString(VerifiedRecord.serializer(), rec))
        return DownloadResult.Ok(dest, sha, file.bytes)
    }

    private fun refusal(url: URL, hosts: List<String>): String? {
        val host = url.host.orEmpty()
        when (url.protocol) {
            "https" -> Unit
            "http" -> if (!(allowLoopbackHttpForTests && isLoopback(host))) return "cleartext http is refused"
            else -> return "scheme '${url.protocol}' is refused"
        }
        if (hosts.isEmpty() || !HostPattern.matches(host, hosts)) return "host '$host' is not in the file's allowed hosts"
        return null
    }

    private fun isLoopback(host: String): Boolean {
        val h = host.removePrefix("[").removeSuffix("]")
        return h == "localhost" || h == "::1" || Regex("^127(\\.\\d{1,3}){3}$").matches(h)
    }

    private fun contentRangeStart(v: String?): Long? {
        val m = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$").find(v?.trim() ?: return null) ?: return null
        return m.groupValues[1].toLongOrNull()
    }

    private fun fileName(url: String): String = URI(url).path.substringAfterLast('/')

    private fun sha256Of(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(BUF)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
            }
        }
        return hex(d.digest())
    }

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            sb.append(HEXCHARS[(x.toInt() shr 4) and 0xf]).append(HEXCHARS[x.toInt() and 0xf])
        }
        return sb.toString()
    }

    companion object {
        const val MAX_HOPS = 5
        private const val BUF = 64 * 1024
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private const val HEXCHARS = "0123456789abcdef"
    }
}
