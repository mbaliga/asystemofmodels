package xyz.mdhv.asom.catalogue.download

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import xyz.mdhv.asom.catalogue.ModelEntry
import xyz.mdhv.asom.catalogue.ModelFile
import xyz.mdhv.asom.contract.Egress

class ModelDownloaderTest {
    private lateinit var server: HttpServer
    private lateinit var tmp: File
    private lateinit var layout: ModelLayout
    private val data = Random(7).nextBytes(1_500_000)
    private val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    // Server behaviour switches.
    @Volatile var serveData: ByteArray = data
    @Volatile var ignoreRange = false
    @Volatile var killAfter = -1
    @Volatile var wrongContentRangeStart = false
    private val requests = CopyOnWriteArrayList<String>()
    private val rangeHeaders = CopyOnWriteArrayList<String?>()
    private val bodyBytesRead = AtomicLong(0)

    private val events = CopyOnWriteArrayList<DownloadHopEvent>()
    private val bodyAtRecord = CopyOnWriteArrayList<Long>()
    private val ledger = DownloadLedger {
        bodyAtRecord += bodyBytesRead.get()
        events += it
    }

    /** Counts body bytes the downloader actually reads. */
    private val countingTransport = object : Transport {
        private val inner = HttpUrlConnectionTransport()
        override fun get(url: URL, headers: Map<String, String>): TransportResponse {
            val r = inner.get(url, headers)
            return object : TransportResponse by r {
                override fun body(): InputStream = object : FilterInputStream(r.body()) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int =
                        super.read(b, off, len).also { if (it > 0) bodyBytesRead.addAndGet(it.toLong()) }
                }
            }
        }
    }

    private val port get() = server.address.port

    @BeforeTest
    fun setUp() {
        tmp = kotlin.io.path.createTempDirectory("dl-test").toFile()
        layout = ModelLayout(File(tmp, "models"))
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/start") { redirect(it, "/data") }
        server.createContext("/bad") { redirect(it, "http://localhost:$port/data") }
        server.createContext("/loop") { redirect(it, "/loop") }
        server.createContext("/missing") { it.sendResponseHeaders(404, -1); it.close() }
        server.createContext("/data") { serveBody(it) }
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop(0)
        tmp.deleteRecursively()
    }

    private fun redirect(ex: HttpExchange, to: String) {
        requests += "${ex.requestURI.path} 302"
        ex.responseHeaders.add("Location", to)
        ex.sendResponseHeaders(302, -1)
        ex.close()
    }

    private fun serveBody(ex: HttpExchange) {
        val range = ex.requestHeaders.getFirst("Range")
        rangeHeaders += range
        requests += "/data"
        val body = serveData
        var start = 0
        if (range != null && !ignoreRange) {
            start = Regex("bytes=(\\d+)-").find(range)!!.groupValues[1].toInt()
            val lie = wrongContentRangeStart
            wrongContentRangeStart = false // lie once; the restart (no Range header) gets a plain 200
            val advertised = if (lie) start + 1 else start
            ex.responseHeaders.add("Content-Range", "bytes $advertised-${body.size - 1}/${body.size}")
            ex.sendResponseHeaders(206, (body.size - start).toLong())
        } else {
            ex.sendResponseHeaders(200, body.size.toLong())
        }
        val out = ex.responseBody
        try {
            if (killAfter >= 0) {
                out.write(body, start, killAfter)
                out.flush()
                ex.close() // fewer bytes than Content-Length: the client sees a premature EOF
            } else {
                out.write(body, start, body.size - start)
                out.close()
            }
        } catch (_: Exception) {
        }
    }

    private fun entry(path: String = "/start", hosts: List<String> = listOf("127.0.0.1"), sha256: String = sha, bytes: Long = data.size.toLong()) =
        ModelEntry(
            id = "m1", family = "f", kind = "chat",
            files = listOf(ModelFile("http://127.0.0.1:$port$path", sha256, bytes, revision = "a".repeat(40), format = "gguf", hosts = hosts)),
        )

    private fun dl(
        e: ModelEntry = entry(),
        cancel: CancelToken = CancelToken(),
        ledgerSink: DownloadLedger = ledger,
        free: (File) -> Long = { Long.MAX_VALUE },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ) = ModelDownloader(ledgerSink, countingTransport, freeSpace = free, allowLoopbackHttpForTests = true)
        .download(e, layout, cancel, onProgress)

    @Test
    fun `302 then 200 writes two rows in order, both before any body byte`() {
        val r = dl()
        assertIs<DownloadResult.Ok>(r)
        assertEquals(listOf(302, 200), events.map { it.status })
        assertEquals(listOf(0L, 0L), bodyAtRecord.toList(), "a row must be durable before the body is read")
        assertEquals(listOf("127.0.0.1", "127.0.0.1"), events.map { it.host })
        assertEquals("start", events[0].fileName) // file name comes from the catalogue URL path
        assertContentEquals(data, layout.weights("m1").readBytes())
        assertFalse(layout.part("m1").exists())
        val verified = layout.verified("m1").readText()
        assertTrue(verified.contains(sha) && verified.contains("\"modelId\":\"m1\"") && verified.contains("verifiedAt"))
        assertEquals(data.size.toLong(), bodyBytesRead.get())
    }

    @Test
    fun `hop event maps to a download RouteRecord`() {
        val e = DownloadHopEvent("m1", "weights.gguf", "us.aws.cdn.hf.co", 200, 42, 1000)
        val rec = e.toRouteRecord("pkg")
        assertEquals(Egress.DOWNLOAD, rec.egress)
        assertEquals("m1", rec.requestedModel)
        assertEquals("us.aws.cdn.hf.co", rec.servedProvider)
        assertEquals("weights.gguf", rec.servedModel)
        assertEquals(0, rec.bytesOut)
        assertEquals(200, rec.status)
        assertEquals(42, rec.latencyMs)
        assertEquals("pkg", rec.callerPkg)
    }

    @Test
    fun `resume after a mid-stream kill uses Range against the original url`() {
        killAfter = 400_000
        val first = dl()
        assertEquals(DownloadResult.Http(0), first)
        val partLen = layout.part("m1").length()
        assertTrue(partLen in 1 until data.size, "part kept: $partLen")
        assertFalse(layout.weights("m1").exists())

        killAfter = -1
        requests.clear(); rangeHeaders.clear(); events.clear()
        val second = dl()
        assertIs<DownloadResult.Ok>(second)
        assertEquals("bytes=$partLen-", rangeHeaders.filterNotNull().single())
        assertEquals("/start 302", requests.first(), "resume starts at the ORIGINAL url")
        assertContentEquals(data, layout.weights("m1").readBytes())
    }

    @Test
    fun `200 instead of 206 restarts from zero`() {
        layout.dir("m1").mkdirs()
        layout.part("m1").writeBytes(data.copyOf(1000))
        ignoreRange = true
        val r = dl()
        assertIs<DownloadResult.Ok>(r)
        assertContentEquals(data, layout.weights("m1").readBytes())
        assertEquals(data.size.toLong(), bodyBytesRead.get(), "the whole file was re-sent")
    }

    @Test
    fun `206 with a Content-Range at the wrong offset truncates and restarts`() {
        layout.dir("m1").mkdirs()
        layout.part("m1").writeBytes(data.copyOf(2000))
        wrongContentRangeStart = true
        val r = dl()
        assertIs<DownloadResult.Ok>(r)
        assertContentEquals(data, layout.weights("m1").readBytes())
    }

    @Test
    fun `tampered bytes are refused and the file is absent`() {
        serveData = data.copyOf().also { it[777] = (it[777] + 1).toByte() }
        val r = dl()
        assertIs<DownloadResult.HashMismatch>(r)
        assertEquals(sha, r.expected)
        assertFalse(layout.weights("m1").exists())
        assertFalse(layout.part("m1").exists())
        assertFalse(layout.verified("m1").exists())
    }

    @Test
    fun `wrong pinned size is a SizeMismatch and leaves no file`() {
        val r = dl(entry(bytes = data.size - 10L))
        assertIs<DownloadResult.SizeMismatch>(r)
        assertFalse(layout.weights("m1").exists())
        assertFalse(layout.part("m1").exists())
    }

    @Test
    fun `an unlisted redirect host is refused with a row for the 302 only`() {
        val r = dl(entry("/bad"))
        assertIs<DownloadResult.HostRefused>(r)
        assertEquals("localhost", r.host)
        assertEquals(listOf(302), events.map { it.status })
        assertEquals(0, bodyBytesRead.get())
        assertEquals(listOf("/bad 302"), requests.toList())
        assertFalse(layout.weights("m1").exists())
    }

    @Test
    fun `a ledger that throws aborts with zero body bytes read`() {
        val r = dl(ledgerSink = DownloadLedger { throw IllegalStateException("disk full") })
        assertIs<DownloadResult.LedgerUnavailable>(r)
        assertEquals(0, bodyBytesRead.get())
        assertEquals(listOf("/start 302"), requests.toList(), "the second hop must never be requested")
        assertFalse(layout.weights("m1").exists())
    }

    @Test
    fun `a ledger that throws on the final hop reads no body`() {
        var n = 0
        val r = dl(ledgerSink = DownloadLedger { if (++n == 2) throw IllegalStateException("sink down") else ledger.record(it) })
        assertIs<DownloadResult.LedgerUnavailable>(r)
        assertEquals(0, bodyBytesRead.get())
        assertFalse(layout.part("m1").exists() && layout.part("m1").length() > 0)
    }

    @Test
    fun `connect failure writes a status 0 row`() {
        val dead = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        val deadPort = dead.address.port
        dead.stop(0)
        val e = entry().let { it.copy(files = listOf(it.files[0].copy(url = "http://127.0.0.1:$deadPort/x"))) }
        val r = dl(e)
        assertEquals(DownloadResult.Http(0), r)
        assertEquals(listOf(0), events.map { it.status })
    }

    @Test
    fun `404 is typed Http and ledgered`() {
        val r = dl(entry("/missing"))
        assertEquals(DownloadResult.Http(404), r)
        assertEquals(listOf(404), events.map { it.status })
    }

    @Test
    fun `redirect loop stops after five hops`() {
        val r = dl(entry("/loop"))
        assertIs<DownloadResult.HostRefused>(r)
        assertEquals(ModelDownloader.MAX_HOPS + 1, events.size)
    }

    @Test
    fun `cancel stops mid-stream and keeps the part`() {
        val cancel = CancelToken()
        val r = dl(cancel = cancel, onProgress = { done, _ -> if (done > 200_000) cancel.cancel() })
        assertEquals(DownloadResult.Cancelled, r)
        assertTrue(layout.part("m1").exists())
        assertFalse(layout.weights("m1").exists())
    }

    @Test
    fun `cancelled before start makes no request`() {
        val cancel = CancelToken().also { it.cancel() }
        assertEquals(DownloadResult.Cancelled, dl(cancel = cancel))
        assertTrue(events.isEmpty())
    }

    @Test
    fun `insufficient storage is typed and makes no request`() {
        val r = dl(free = { 1000 })
        assertIs<DownloadResult.InsufficientStorage>(r)
        assertEquals(data.size.toLong(), r.neededBytes)
        assertTrue(events.isEmpty())
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `cleartext to a non-loopback host is refused even with the test flag`() {
        val e = ModelEntry(
            "m1", "f", "chat",
            files = listOf(ModelFile("http://example.com/x", sha, 10, hosts = listOf("example.com"))),
        )
        val r = dl(e)
        assertIs<DownloadResult.HostRefused>(r)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `cleartext loopback is refused without the test flag`() {
        val r = ModelDownloader(ledger, countingTransport).download(entry(), layout)
        assertIs<DownloadResult.HostRefused>(r)
        assertTrue(events.isEmpty())
    }

    @Test
    fun `a file with no hosts is refused`() {
        assertIs<DownloadResult.HostRefused>(dl(entry(hosts = emptyList())))
    }

    @Test
    fun `import accepts only a sha match and writes no ledger row`() {
        val dl = ModelDownloader(ledger, countingTransport)
        val src = File(tmp, "src.gguf").also { it.writeBytes(data) }
        val ok = dl.importLocalFile(src, entry(), layout)
        assertIs<DownloadResult.Ok>(ok)
        assertContentEquals(data, layout.weights("m1").readBytes())
        assertTrue(layout.verified("m1").exists())
        assertTrue(events.isEmpty())

        val other = ModelLayout(File(tmp, "m2"))
        val bad = File(tmp, "bad.gguf").also { it.writeBytes(data.copyOf().also { b -> b[0] = (b[0] + 1).toByte() }) }
        assertIs<DownloadResult.HashMismatch>(dl.importLocalFile(bad, entry(), other))
        assertFalse(other.weights("m1").exists())
        val short = File(tmp, "short.gguf").also { it.writeBytes(ByteArray(5)) }
        assertIs<DownloadResult.SizeMismatch>(dl.importLocalFile(short, entry(), other))
    }
}
