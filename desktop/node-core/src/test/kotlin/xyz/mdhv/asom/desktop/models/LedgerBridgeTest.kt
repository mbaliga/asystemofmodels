package xyz.mdhv.asom.desktop.models

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import xyz.mdhv.asom.catalogue.download.DownloadHopEvent
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink
import xyz.mdhv.asom.desktop.ledger.LedgerUnavailableException

class LedgerBridgeTest {
    private val event = DownloadHopEvent("stories15m", "m.gguf", "huggingface.co", 302, 12, 1_700_000_000_000)

    @Test
    fun `a hop is one durable download row built with toRouteRecord desktop`() {
        val dir = Files.createTempDirectory("asom-ledger-bridge")
        val file = dir.resolve("ledger").resolve("ledger.jsonl")
        JsonlLedgerSink.open(file).use { sink ->
            JsonlDownloadLedger(sink).record(event)
            // durable BEFORE record returned: the row is already readable through the file
            val rows = JsonlLedgerReader.read(file)
            assertEquals(1, rows.size)
            assertEquals(event.toRouteRecord("desktop"), rows[0])
            assertEquals(Egress.DOWNLOAD, rows[0].egress)
            assertEquals("huggingface.co", rows[0].servedProvider)
            assertEquals(302, rows[0].status)
        }
    }

    @Test
    fun `a failed append is rethrown, never swallowed (fail-closed)`() {
        val dir = Files.createTempDirectory("asom-ledger-bridge")
        val sink = JsonlLedgerSink.open(dir.resolve("l.jsonl"))
        sink.close() // a closed channel: the next append must fail
        assertFailsWith<LedgerUnavailableException> { JsonlDownloadLedger(sink).record(event) }
    }

    @Test
    fun `local rows are egress LOCAL with servedProvider local and read back in order`() {
        val dir = Files.createTempDirectory("asom-ledger-bridge")
        val file = dir.resolve("l.jsonl")
        JsonlLedgerSink.open(file).use { sink ->
            JsonlDownloadLedger(sink).record(event)
            LocalRows.append(sink, LocalRows.row("stories15m", 4, 16, 900, 200, ts = 5))
        }
        val rows = JsonlLedgerReader.read(file)
        assertEquals(listOf(Egress.DOWNLOAD, Egress.LOCAL), rows.map { it.egress })
        assertEquals("local", rows[1].servedProvider)
        assertEquals(4L, rows[1].tokensIn)
        assertEquals(0L, rows[1].bytesOut)
        assertTrue(JsonlLedgerReader.read(dir.resolve("absent.jsonl")).isEmpty())
    }
}
