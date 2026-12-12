package xyz.mdhv.asom.ut

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import xyz.mdhv.asom.catalogue.Catalogue
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.OneClickCatalogue
import xyz.mdhv.asom.catalogue.OneClickItem
import xyz.mdhv.asom.catalogue.RamRule
import xyz.mdhv.asom.catalogue.StarterCatalogue
import xyz.mdhv.asom.catalogue.download.CancelToken
import xyz.mdhv.asom.catalogue.download.DownloadHopEvent
import xyz.mdhv.asom.catalogue.download.DownloadLedger
import xyz.mdhv.asom.catalogue.download.DownloadResult
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.catalogue.download.Transport
import xyz.mdhv.asom.contract.AsomException
import xyz.mdhv.asom.desktop.engine.EngineWiring
import xyz.mdhv.asom.inference.conformance.CheckStatus
import xyz.mdhv.asom.inference.conformance.ConformanceOptions
import xyz.mdhv.asom.inference.conformance.EngineConformance
import xyz.mdhv.asom.manifest.json.JArray
import xyz.mdhv.asom.manifest.json.JBool
import xyz.mdhv.asom.manifest.json.JInt
import xyz.mdhv.asom.manifest.json.JNull
import xyz.mdhv.asom.manifest.json.JObject
import xyz.mdhv.asom.manifest.json.JString
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.mesh.ledger.LedgerWriteException

/**
 * The one-click model services of the Ubuntu Touch node (S2). The node does nothing on the network until `download.start` has been
 * checked against the consent the owner saw. Every HTTP request or redirect hop of a download is a ledger row, durable BEFORE its
 * body is read; a ledger that cannot be written aborts the transfer (fail closed). Inference runs in this process (OD-S2-1): no
 * listener. Every local generation writes an egress-local row.
 *
 * [engine] is the wiring decided at start-up: a real llama.cpp engine iff the native library loaded, else NoopEngine.
 * [allowCiOnly] is true only for the CI-only `--selftest-engine` run; no frame can set it.
 */
class ModelsService(
    private val layout: ModelLayout,
    private val catalogue: Catalogue,
    private val profile: () -> DeviceProfile,
    private val engine: EngineWiring,
    private val transport: Transport? = null,
    private val allowCiOnly: Boolean = false,
    private val freeSpace: ((File) -> Long)? = null,
    private val progressStepBytes: Long = 256L * 1024,
) : ModelsPort {
    private lateinit var ctx: ModelsContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val downloads = ConcurrentHashMap<String, CancelToken>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val ownerCancelled = ConcurrentHashMap.newKeySet<String>()
    private val active = AtomicInteger(0)

    override fun bind(ctx: ModelsContext) {
        this.ctx = ctx
    }

    // ------------------------------------------------------------------ catalogue and engine status

    private fun items(p: DeviceProfile): List<OneClickItem> = OneClickCatalogue.list(catalogue, p, includeCiOnly = allowCiOnly)

    override fun catalogue() {
        val p = profile()
        val models = items(p).map { modelJson(it) }
        ctx.emit(NodeFrame.Catalogue(profileJson(p), models))
    }

    private fun profileJson(p: DeviceProfile) = JObject(
        listOf(
            "class" to JString(p.deviceClass), "os" to JString(p.os), "arch" to JString(p.arch),
            "totalRamBytes" to JInt(p.totalRamBytes), "availableAppBytes" to (p.availableAppBytes?.let { JInt(it) } ?: JNull),
            "freeStorageBytes" to JInt(p.freeStorageBytes),
        ),
    )

    private fun modelJson(item: OneClickItem): JObject {
        val e = item.entry
        val f = e.files.first()
        val (state, partial) = diskState(e.id, f.bytes)
        return JObject(
            listOf(
                "id" to JString(e.id), "bytes" to JInt(f.bytes), "licence" to JString(e.licence ?: "none listed"),
                "publisher" to JString(e.publisher ?: "unknown"), "revision" to JString(f.revision ?: "unknown"),
                "sha256" to JString(f.sha256), "shaSource" to JString(f.shaSource ?: "unknown"),
                "hosts" to JArray(f.hosts.map { JString(it) }), "fitOk" to JBool(item.fit.ok),
                "fitReasons" to JArray(item.fit.reasons.map { JString(it) }), "needRamBytes" to (item.fit.needBytes?.let { JInt(it) } ?: JNull),
                "starter" to JBool(item.isStarter), "ciOnly" to JBool(e.ciOnly), "state" to JString(state), "partialBytes" to JInt(partial),
            ),
        )
    }

    private fun diskState(id: String, bytes: Long): Pair<String, Long> {
        val weights = layout.weights(id)
        if (layout.verified(id).isFile && weights.isFile && weights.length() == bytes) return "verified" to 0L
        val part = layout.part(id)
        if (part.isFile && part.length() > 0) return "partial" to part.length()
        return "absent" to 0L
    }

    override fun engineStatus() {
        val present = engine.engine.hasLocalEngine
        ctx.emit(
            NodeFrame.EngineStatusReport(
                JObject(
                    listOf(
                        "present" to JBool(present), "backend" to JString(engine.backend),
                        "commit" to JString(if (present) engine.info.engineCommit else ""),
                        "reason" to JString(if (present) "" else NO_ENGINE),
                        "nCtx" to JInt(RamRule.classNCtx("phone").toLong()),
                        "installed" to JArray(engine.engine.installedModels().map { JString(it.id) }),
                    ),
                ),
            ),
        )
    }

    // ------------------------------------------------------------------ download

    override fun downloadStart(f: UiFrame.DownloadStart): Boolean {
        val id = f.modelId
        fun refuse(result: String, detail: String): Boolean {
            ctx.emit(NodeFrame.DownloadDone(id, result, detail))
            return false
        }
        val item = items(profile()).firstOrNull { it.entry.id == id } ?: return refuse(DownloadResults.UNKNOWN_MODEL, "this model is not in the one-click list")
        val file = item.entry.files.first()
        // CONSENT: what the owner saw must be what this node will fetch. Nothing has touched the network yet.
        if (f.bytes != file.bytes || f.sha256 != file.sha256) {
            return refuse(DownloadResults.CONSENT_MISMATCH, "the size or checksum shown to you is not the one this node would fetch")
        }
        if (!item.fit.ok) return refuse(DownloadResults.NOT_FIT, item.fit.reasons.firstOrNull() ?: "this model does not fit this phone")
        val entry = try {
            StarterCatalogue.requirePinned(item.entry)
        } catch (e: IllegalArgumentException) {
            return refuse(DownloadResults.CONSENT_MISMATCH, "the entry disagrees with the checksum compiled into this app")
        }
        if (diskState(id, file.bytes).first == "verified") return refuse(DownloadResults.OK, "already installed; nothing was fetched")
        val token = CancelToken()
        if (downloads.isNotEmpty() || downloads.putIfAbsent(id, token) != null) return refuse(DownloadResults.BUSY, "another download is running")
        begin()
        val t = Thread({ runDownload(entry.id, entry, token) }, "asom-ut-download")
        t.isDaemon = true
        t.start()
        return true
    }

    override fun downloadCancel(modelId: String) {
        downloads[modelId]?.cancel()
    }

    private fun hopRow(ev: DownloadHopEvent) = RouteRecord(
        ts = ev.ts, callerPkg = UtPaths.PKG, requestedModel = ev.modelId, servedProvider = ev.host, servedModel = ev.fileName,
        egress = Egress.DOWNLOAD, bytesOut = 0, latencyMs = ev.latencyMs, status = ev.status,
    )

    private fun runDownload(id: String, entry: ModelEntry, token: CancelToken) {
        var ledgerFailed = false
        try {
            // Sink contract: persist synchronously and THROW on failure. The downloader maps a throw to LedgerUnavailable with zero body bytes read.
            val ledger = DownloadLedger { ev -> ctx.appendLedger(hopRow(ev)) }
            val space = freeSpace ?: { d: File -> d.usableSpace }
            val downloader = if (transport != null) ModelDownloader(ledger, transport, freeSpace = space) else ModelDownloader(ledger, freeSpace = space)
            var lastSent = -progressStepBytes
            val total = entry.files.first().bytes
            val result = try {
                downloader.download(entry, layout, token) { done, all ->
                    if (done - lastSent >= progressStepBytes || done == all) {
                        lastSent = done
                        ctx.emit(NodeFrame.DownloadProgress(id, done, all))
                    }
                }
            } catch (e: RuntimeException) {
                DownloadResult.Http(0)
            }
            val (code, detail) = when (result) {
                is DownloadResult.Ok -> DownloadResults.OK to "verified ${result.bytes} bytes, sha256 matches"
                is DownloadResult.HashMismatch -> DownloadResults.HASH_MISMATCH to "the file does not match its checksum; it was deleted"
                is DownloadResult.SizeMismatch -> DownloadResults.SIZE_MISMATCH to "the file is ${result.actual} bytes, expected ${result.expected}; it was deleted"
                is DownloadResult.HostRefused -> DownloadResults.HOST_REFUSED to "host refused: ${result.host.take(60)}"
                is DownloadResult.Http -> DownloadResults.HTTP_ERROR to (if (result.code == 0) "the connection was lost; the partial file is kept" else "the server answered HTTP ${result.code}; the partial file is kept")
                is DownloadResult.InsufficientStorage -> DownloadResults.INSUFFICIENT_STORAGE to "needs ${result.neededBytes} bytes, ${result.freeBytes} free"
                DownloadResult.Cancelled -> DownloadResults.CANCELLED to (if (layout.part(id).length() in 1 until total) "stopped; the partial file is kept" else "stopped")
                is DownloadResult.LedgerUnavailable -> {
                    ledgerFailed = true
                    DownloadResults.LEDGER_UNAVAILABLE to "the ledger row could not be made durable, so the transfer was refused before any body byte"
                }
            }
            // The slot and the attempt are released BEFORE the UI hears "done", so its next request (Resume) is never refused as busy.
            downloads.remove(id)
            ctx.workFinished("dl:$id")
            ctx.emit(NodeFrame.DownloadDone(id, code, detail))
            if (ledgerFailed) ctx.ledgerLost()
        } finally {
            downloads.remove(id)
            end()
        }
    }

    // ------------------------------------------------------------------ verify

    override fun verify(modelId: String): Boolean {
        val item = items(profile()).firstOrNull { it.entry.id == modelId }
        if (item == null) {
            ctx.emit(NodeFrame.EngineVerified(modelId, false, emptyList(), null, "this model is not in the one-click list"))
            return false
        }
        val workId = "vf:$modelId"
        begin()
        val job = scope.launch {
            try {
                runVerify(modelId, item)
            } finally {
                jobs.remove(workId)
                ctx.workFinished(workId)
                end()
            }
        }
        jobs[workId] = job
        return true
    }

    private suspend fun runVerify(id: String, item: OneClickItem) {
        val file = item.entry.files.first()
        fun report(ok: Boolean, checks: List<JObject>, tps: Long?, reason: String) = ctx.emit(NodeFrame.EngineVerified(id, ok, checks, tps, reason))
        try {
            val weights = layout.weights(id)
            val actual = if (weights.isFile) sha256Of(weights) else "missing"
            if (weights.length() != file.bytes || !actual.equals(file.sha256, ignoreCase = true)) {
                engine.unload()
                layout.verified(id).delete() // the engine lists a model only with verified.json: it is no longer served
                report(false, emptyList(), null, "the file on disk does not match the pinned checksum; it will not be loaded")
                return
            }
            if (!engine.engine.hasLocalEngine) {
                report(false, emptyList(), null, NO_ENGINE)
                return
            }
            val results = EngineConformance.run(engine.engine, id, ConformanceOptions())
            val byId = results.associateBy { it.id }
            val required = listOf("C1", "C2", "C3").all { byId[it]?.status == CheckStatus.PASS }
            val ok = required && results.none { it.status == CheckStatus.FAIL }
            val tps = Regex("tokPerSec=([0-9.]+)").find(byId["C7"]?.detail.orEmpty())?.groupValues?.get(1)?.toDoubleOrNull()?.let { (it * 10).toLong() }
            val checks = results.map {
                JObject(listOf("id" to JString(it.id), "status" to JString(it.status.name), "detail" to JString(it.detail.take(160))))
            }
            report(ok, checks, tps, if (ok) "" else "conformance failed on this device")
        } catch (e: CancellationException) {
            withContext(NonCancellable) { report(false, emptyList(), null, "stopped") }
            throw e
        } catch (e: IOException) {
            report(false, emptyList(), null, "the model file could not be read")
        }
    }

    private suspend fun sha256Of(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                d.update(buf, 0, n)
                currentCoroutineContext().ensureActive()
            }
        }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    // ------------------------------------------------------------------ generate

    override fun generateStart(f: UiFrame.GenerateStart): Boolean {
        if (!engine.engine.hasLocalEngine) {
            ctx.emit(NodeFrame.Error(f.rid, UiErrorCode.LOCAL_ENGINE_ABSENT))
            return false
        }
        if (engine.engine.installedModels().none { it.id == f.modelId }) {
            ctx.emit(NodeFrame.Error(f.rid, UiErrorCode.MODEL_UNKNOWN))
            return false
        }
        if (jobs.containsKey(f.rid)) {
            ctx.emit(NodeFrame.Error(f.rid, UiErrorCode.UNSUPPORTED_BY_DRIVER))
            return false
        }
        begin()
        val job = scope.launch {
            try {
                runGenerate(f)
            } finally {
                jobs.remove(f.rid)
                ownerCancelled.remove(f.rid)
                ctx.workFinished(f.rid)
                end()
            }
        }
        jobs[f.rid] = job
        return true
    }

    override fun generateCancel(rid: String) {
        ownerCancelled += rid
        jobs[rid]?.cancel()
    }

    private suspend fun runGenerate(f: UiFrame.GenerateStart) {
        val req = buildJsonObject {
            put("model", f.modelId)
            put("messages", buildJsonArray { f.messages.forEach { m -> add(buildJsonObject { put("role", m.role); put("content", m.content) }) } })
            put("stream", true)
            put("max_tokens", f.maxTokens.toInt())
            put("temperature", f.temperaturePermille / 1000.0)
            putJsonObject("stream_options") { put("include_usage", true) }
        }
        val t0 = System.nanoTime()
        var firstAt = 0L
        var pieces = 0
        var usage: JsonObject? = null
        var finish = "stop"
        var status = 200
        var uiError: UiErrorCode? = null
        var interrupted = false
        try {
            engine.engine.streamChatCompletion(req).collect { chunk ->
                chunk["usage"]?.let { usage = it.jsonObject }
                val choice = (chunk["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
                choice?.get("finish_reason")?.jsonPrimitive?.contentOrNull?.let { finish = it }
                val text = choice?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull.orEmpty()
                if (text.isNotEmpty()) {
                    if (firstAt == 0L) firstAt = System.nanoTime()
                    pieces++
                    ctx.emit(NodeFrame.GenerateToken(f.rid, text))
                }
            }
        } catch (e: CancellationException) {
            status = 499
            interrupted = f.rid !in ownerCancelled
        } catch (e: AsomException) {
            status = e.code.httpStatus
            uiError = UiErrorCode.fromWire(e.code.name) ?: UiErrorCode.UNSUPPORTED_BY_DRIVER
        } catch (e: RuntimeException) {
            status = 500
            uiError = UiErrorCode.UNSUPPORTED_BY_DRIVER
        }
        val nowNs = System.nanoTime()
        val ms = (nowNs - t0) / 1_000_000
        val promptTokens = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull?.toLong()
        val outTokens = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull?.toLong() ?: pieces.takeIf { it > 0 }?.toLong()
        val served = status == 200
        val row = RouteRecord(
            ts = System.currentTimeMillis(), callerPkg = "self-ui:${UtPaths.PKG}", requestedModel = f.modelId,
            servedProvider = if (served) "local" else null, servedModel = if (served) f.modelId else null, egress = Egress.LOCAL,
            tokensIn = promptTokens, tokensOut = outTokens, latencyMs = ms, status = status, requestId = f.rid,
            reach = Egress.LOCAL, terminal = true, servedClass = if (served) Egress.LOCAL else null,
        )
        // The row is written even for a cancelled or failed run, and even when this coroutine is being cancelled.
        val written = withContext(NonCancellable) {
            try {
                ctx.appendLedger(row)
                true
            } catch (e: LedgerWriteException) {
                false
            }
        }
        if (!written) {
            ctx.emit(NodeFrame.Error(f.rid, UiErrorCode.LEDGER_UNAVAILABLE))
            ctx.ledgerLost()
            return
        }
        when {
            served -> {
                val genMs = ((nowNs - (if (firstAt == 0L) t0 else firstAt)) / 1_000_000).coerceAtLeast(1)
                val tps = if (outTokens != null && outTokens > 1) outTokens * 10_000 / genMs else 0L
                ctx.emit(NodeFrame.GenerateEnd(f.rid, UiProjection.project(row), promptTokens ?: 0, outTokens ?: 0, tps, finish))
            }
            interrupted -> ctx.emit(NodeFrame.Error(f.rid, UiErrorCode.INTERRUPTED_BY_SUSPEND))
            uiError != null -> ctx.emit(NodeFrame.Error(f.rid, uiError))
        }
    }

    // ------------------------------------------------------------------ stopping

    override fun cancelAll() {
        downloads.values.forEach { it.cancel() }
        jobs.values.forEach { it.cancel() }
    }

    override fun interrupt(ids: List<String>) {
        for (id in ids) {
            if (id.startsWith("dl:")) downloads[id.removePrefix("dl:")]?.cancel() else jobs[id]?.cancel()
        }
    }

    override fun awaitIdle(timeoutMs: Long): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (active.get() > 0) {
            if (System.nanoTime() > end) return false
            Thread.sleep(5)
        }
        return true
    }

    /** Stops the coroutine scope. Called once, when the process is ending. */
    fun close() {
        cancelAll()
        scope.cancel()
    }

    private fun begin() {
        active.incrementAndGet()
    }

    private fun end() {
        active.decrementAndGet()
    }

    companion object {
        const val NO_ENGINE = "No local engine in this build"
    }
}
