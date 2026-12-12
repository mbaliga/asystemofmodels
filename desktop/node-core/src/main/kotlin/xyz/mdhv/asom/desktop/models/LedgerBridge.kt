package xyz.mdhv.asom.desktop.models

import java.nio.file.Files
import java.nio.file.Path
import xyz.mdhv.asom.catalogue.download.DownloadHopEvent
import xyz.mdhv.asom.catalogue.download.DownloadLedger
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink

/**
 * The downloader's [DownloadLedger] over the node's JSONL ledger: one `egress=download` row per HTTP request or redirect hop,
 * built with `DownloadHopEvent.toRouteRecord("desktop")`, durable (written and forced) BEFORE this call returns. It
 * never swallows anything: a failed append propagates (a `LedgerUnavailableException`), the downloader maps it to
 * `DownloadResult.LedgerUnavailable` and reads no body byte (invariant 3, fail-closed).
 */
class JsonlDownloadLedger(private val sink: JsonlLedgerSink, private val callerPkg: String = CALLER) : DownloadLedger {
    override fun record(event: DownloadHopEvent) {
        sink.appendLine(JsonlLedgerSink.JSON.encodeToString(RouteRecord.serializer(), event.toRouteRecord(callerPkg)))
    }

    companion object {
        const val CALLER = "desktop"
    }
}

/** A local generation row: RouteRecord egress LOCAL, servedProvider `local`. Written by the app after a Try run; never network. */
object LocalRows {
    fun row(modelId: String, tokensIn: Long?, tokensOut: Long?, latencyMs: Long, status: Int, ts: Long = System.currentTimeMillis()): RouteRecord =
        RouteRecord(
            ts = ts, callerPkg = JsonlDownloadLedger.CALLER, requestedModel = modelId, servedProvider = "local", servedModel = modelId,
            egress = Egress.LOCAL, tokensIn = tokensIn, tokensOut = tokensOut, latencyMs = latencyMs, status = status,
        )

    fun append(sink: JsonlLedgerSink, record: RouteRecord) =
        sink.appendLine(JsonlLedgerSink.JSON.encodeToString(RouteRecord.serializer(), record))
}

/** Reads the JSONL ledger back (the Ledger screen). A torn or foreign line is skipped, never fatal. */
object JsonlLedgerReader {
    fun read(file: Path): List<RouteRecord> {
        if (!Files.isRegularFile(file)) return emptyList()
        return Files.readAllLines(file, Charsets.UTF_8).mapNotNull { l ->
            if (l.isBlank()) null else runCatching { JsonlLedgerSink.JSON.decodeFromString(RouteRecord.serializer(), l) }.getOrNull()
        }
    }
}
