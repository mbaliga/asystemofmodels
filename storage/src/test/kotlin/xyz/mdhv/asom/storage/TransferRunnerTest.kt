package xyz.mdhv.asom.storage

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.ModelFile
import xyz.mdhv.asom.catalogue.download.DownloadResult
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.catalogue.download.Transport
import xyz.mdhv.asom.catalogue.download.TransportResponse
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord

/**
 * JVM tests of the S2 download path in `:storage`: the per-hop ledger sink and [TransferRunner]. No socket, no Android:
 * the transport is a scripted fake (a 302 from huggingface.co, then a 200 from a *.hf.co CDN host).
 */
class TransferRunnerTest {
    private lateinit var tmp: File
    private lateinit var layout: ModelLayout
    private val data = ByteArray(300_000) { (it * 31 + 7).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private val bodyBytesRead = AtomicLong(0)
    private val log = CopyOnWriteArrayList<String>()

    private fun entry(sha256: String = sha) = ModelEntry(
        id = "tiny", family = "test", kind = "chat", licence = "Apache-2.0",
        files = listOf(
            ModelFile(
                url = "https://huggingface.co/x/y/resolve/${"a".repeat(40)}/tiny.gguf", sha256 = sha256, bytes = data.size.toLong(),
                revision = "a".repeat(40), format = "gguf", kvBytesPerToken = 1024, hosts = listOf("huggingface.co", "*.hf.co"),
            ),
        ),
    )

    /** huggingface.co answers 302 to us.aws.cdn.hf.co, which answers 200 with [payload]. Body reads are counted. */
    private fun transport(payload: () -> ByteArray = { data }) = object : Transport {
        override fun get(url: URL, headers: Map<String, String>): TransportResponse {
            val redirect = url.host == "huggingface.co"
            return object : TransportResponse {
                override val status = if (redirect) 302 else 200
                override fun header(name: String): String? = when {
                    redirect && name == "Location" -> "https://us.aws.cdn.hf.co/blob/tiny.gguf"
                    !redirect && name == "Content-Length" -> payload().size.toString()
                    else -> null
                }

                override fun body(): InputStream = object : ByteArrayInputStream(payload()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        super.read(b, off, len).also { if (it > 0) bodyBytesRead.addAndGet(it.toLong()) }
                }

                override fun close() = Unit
            }
        }
    }

    private val states = CopyOnWriteArrayList<DownloadStatus>()
    private val stateSink = TransferStateSink { _, status, _, _, _ -> states += status }

    @BeforeTest
    fun setUp() {
        tmp = kotlin.io.path.createTempDirectory("transfer-test").toFile()
        layout = ModelLayout(File(tmp, "models"))
    }

    @AfterTest
    fun tearDown() {
        tmp.deleteRecursively()
    }

    private fun runner(insert: (RouteRecord) -> Unit, payload: () -> ByteArray = { data }) =
        TransferRunner(ModelDownloader(DownloadLedgerSink(insert), transport(payload)), layout, stateSink, progressIntervalMs = 0)

    @Test
    fun `a 302 then a 200 write two download rows, both before the first body byte`() {
        val rows = CopyOnWriteArrayList<RouteRecord>()
        val bodyAtRow = CopyOnWriteArrayList<Long>()
        val out = runner({ bodyAtRow += bodyBytesRead.get(); rows += it }).run(entry())

        assertEquals(TransferVerdict.SUCCESS, out.verdict)
        assertIs<DownloadResult.Ok>(out.result)
        assertEquals(listOf(302, 200), rows.map { it.status })
        assertEquals(listOf("huggingface.co", "us.aws.cdn.hf.co"), rows.map { it.servedProvider })
        assertTrue(rows.all { it.egress == Egress.DOWNLOAD && it.callerPkg == "asom" && it.requestedModel == "tiny" })
        assertEquals(listOf(0L, 0L), bodyAtRow, "no body byte may be read before its hop's ledger row")
        assertTrue(layout.weights("tiny").exists() && layout.verified("tiny").exists())
        assertEquals(DownloadStatus.VERIFIED, states.last())
    }

    @Test
    fun `a tampered body is refused and leaves no weights file`() {
        val tampered = data.copyOf().also { it[1000] = (it[1000] + 1).toByte() }
        val rows = CopyOnWriteArrayList<RouteRecord>()
        val out = runner({ rows += it }, payload = { tampered }).run(entry())

        assertEquals(TransferVerdict.FAILURE, out.verdict)
        assertIs<DownloadResult.HashMismatch>(out.result)
        assertFalse(layout.weights("tiny").exists())
        assertFalse(layout.part("tiny").exists())
        assertEquals(2, rows.size, "the hop rows are written even though the bytes are then refused")
        assertEquals(DownloadStatus.FAILED, states.last())
    }

    @Test
    fun `a throwing ledger DB is LedgerUnavailable and no body byte is read`() {
        val out = runner({ throw IllegalStateException("database is locked") }).run(entry())

        assertIs<DownloadResult.LedgerUnavailable>(out.result)
        assertEquals(TransferVerdict.FAILURE, out.verdict)
        assertEquals(0L, bodyBytesRead.get())
        assertFalse(layout.weights("tiny").exists())
        assertEquals(DownloadStatus.FAILED, states.last())
    }

    @Test
    fun `the sink rethrows what the database throws and does not swallow it`() {
        val sink = DownloadLedgerSink { throw java.io.IOException("disk full") }
        val event = xyz.mdhv.asom.catalogue.download.DownloadHopEvent("tiny", "tiny.gguf", "huggingface.co", 302, 5, 1)
        val thrown = runCatching { sink.record(event) }.exceptionOrNull()
        assertIs<java.io.IOException>(thrown)
    }

    @Test
    fun `offline import accepts the right bytes and writes no ledger row`() {
        val src = File(tmp, "src.gguf").apply { writeBytes(data) }
        val rows = CopyOnWriteArrayList<RouteRecord>()
        val downloader = ModelDownloader(DownloadLedgerSink { rows += it }, transport())
        val ok = downloader.importLocalFile(src, entry(), layout)
        assertIs<DownloadResult.Ok>(ok)
        assertTrue(rows.isEmpty())
        val bad = downloader.importLocalFile(src, entry(sha256 = "0".repeat(64)), ModelLayout(File(tmp, "other")))
        assertIs<DownloadResult.HashMismatch>(bad)
    }

    @Test
    fun `cancelling the coroutine mid-body stops the transfer as CANCELLED, never VERIFIED`() {
        val started = java.util.concurrent.CountDownLatch(1)
        // A slow body: reads block-by-block with a pause so the cancel lands mid-transfer.
        val slowTransport = object : Transport {
            override fun get(url: URL, headers: Map<String, String>): TransportResponse {
                val redirect = url.host == "huggingface.co"
                return object : TransportResponse {
                    override val status = if (redirect) 302 else 200
                    override fun header(name: String): String? = when {
                        redirect && name == "Location" -> "https://us.aws.cdn.hf.co/blob/tiny.gguf"
                        !redirect && name == "Content-Length" -> data.size.toString()
                        else -> null
                    }
                    override fun body(): InputStream = object : ByteArrayInputStream(data) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            started.countDown()
                            Thread.sleep(20)
                            return super.read(b, off, minOf(len, 1000))
                        }
                    }
                    override fun close() = Unit
                }
            }
        }
        val r = TransferRunner(ModelDownloader(DownloadLedgerSink { }, slowTransport), layout, stateSink, progressIntervalMs = 0)
        var outcome: TransferOutcome? = null
        kotlinx.coroutines.runBlocking {
            val job = launch {
                runCancellable(xyz.mdhv.asom.catalogue.download.CancelToken()) { t -> r.run(entry(), t).also { outcome = it } }
            }
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { started.await() }
            job.cancelAndJoin()
        }
        assertIs<DownloadResult.Cancelled>(outcome?.result)
        assertEquals(DownloadStatus.CANCELLED, states.last())
        assertFalse(states.contains(DownloadStatus.VERIFIED))
        assertFalse(layout.weights("tiny").exists())
    }
}
