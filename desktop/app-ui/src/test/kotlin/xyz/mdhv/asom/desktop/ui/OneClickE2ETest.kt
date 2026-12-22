package xyz.mdhv.asom.desktop.ui

import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import java.io.File
import java.io.InputStream
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runners.MethodSorters
import xyz.mdhv.asom.catalogue.download.CancelToken
import xyz.mdhv.asom.catalogue.download.DownloadLedger
import xyz.mdhv.asom.catalogue.download.DownloadResult
import xyz.mdhv.asom.catalogue.download.HttpUrlConnectionTransport
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.catalogue.download.Transport
import xyz.mdhv.asom.catalogue.download.TransportResponse
import xyz.mdhv.asom.contract.Egress
import xyz.mdhv.asom.contract.RouteRecord
import xyz.mdhv.asom.desktop.ledger.LedgerUnavailableException
import xyz.mdhv.asom.desktop.models.JsonlLedgerReader

private fun assertTrue(cond: Boolean, message: String? = null) = org.junit.Assert.assertTrue(message ?: "assertion failed", cond)
private fun assertEquals(expected: Any?, actual: Any?, message: String? = null) = org.junit.Assert.assertEquals(message, expected, actual)
private fun <T : Any> assertNotNull(v: T?, message: String? = null): T = org.junit.Assert.assertNotNull(message, v).let { v!! }

/**
 * Headless one-click end-to-end (run by `./gradlew -p desktop :app-ui:oneClickE2E`, under xvfb-run on Linux).
 *
 * REAL network and REAL in-process inference: stories15m (a 19 MB TinyStories model, CI-only in the catalogue) is downloaded
 * from Hugging Face by the product downloader, every hop ledgered, then verified, loaded, conformance-checked and run.
 * Evidence label: E4, "VIRTUALIZED - NOT DEVICE EVIDENCE" when this runs on a CI runner (a VM CPU, not a device).
 *
 * The methods run in name order; `a_` always uses the real network. The cache (`b_`) is used ONLY by the offline cache-hit test.
 */
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class OneClickE2ETest {
    @get:Rule val rule = createComposeRule()

    private val id = "stories15m"

    @Before fun enabled() {
        assumeTrue("run through :app-ui:oneClickE2E (needs the real network)", System.getProperty("asom.e2e") == "true")
    }

    // ------------------------------------------------------------------ helpers

    private class Req(val host: String, val rangeHeader: String?, val status: Int)

    /** Wraps the real transport and checks, at the first body read of each response, that its ledger row is already on disk. */
    private class AuditingTransport(private val inner: Transport, private val ledgerFile: File) : Transport {
        val requests = mutableListOf<Req>()
        val violations = mutableListOf<String>()

        /** Rows already in the file when this auditor was made (an earlier run's). */
        private val baseRows = JsonlLedgerReader.read(ledgerFile.toPath()).size
        @Volatile var bodyReads = 0
        @Volatile var gets = 0

        override fun get(url: URL, headers: Map<String, String>): TransportResponse {
            val r = inner.get(url, headers)
            val n = ++gets
            requests += Req(url.host, headers["Range"], r.status)
            return object : TransportResponse by r {
                override fun body(): InputStream {
                    bodyReads++
                    val rows = JsonlLedgerReader.read(ledgerFile.toPath())
                    val row = rows.getOrNull(baseRows + n - 1)
                    if (row == null || row.egress != Egress.DOWNLOAD || row.servedProvider != url.host || row.status != r.status) {
                        violations += "body of request #$n (${url.host} ${r.status}) read before its ledger row was durable; rows=${rows.size}"
                    }
                    return r.body()
                }
            }
        }
    }

    /** Cancels [token] once [afterBytes] of a body were read (deterministic mid-download cancel). */
    private class CancelAfter(private val inner: Transport, private val token: CancelToken, private val afterBytes: Long) : Transport {
        override fun get(url: URL, headers: Map<String, String>): TransportResponse {
            val r = inner.get(url, headers)
            return object : TransportResponse by r {
                override fun body(): InputStream {
                    val ins = r.body()
                    return object : InputStream() {
                        var n = 0L
                        override fun read(): Int = ins.read().also { if (it >= 0 && ++n >= afterBytes) token.cancel() }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = ins.read(b, off, len).also { if (it > 0) { n += it; if (n >= afterBytes) token.cancel() } }
                        override fun close() = ins.close()
                    }
                }
            }
        }
    }

    private fun freshDirs(name: String): AppDirs {
        val d = File(System.getProperty("asom.e2e.dir") ?: error("asom.e2e.dir"), name)
        d.deleteRecursively()
        d.mkdirs()
        return AppDirs(d.toPath())
    }

    private val expectEngine get() = System.getProperty("asom.e2e.expectEngine") == "true"

    private fun nav(s: Screen) {
        rule.onNodeWithTag("nav-${s.name}").performClick()
        rule.waitForIdle()
    }

    private fun await(what: String, timeoutMs: Long, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            check(System.currentTimeMillis() < end) { "timed out after $timeoutMs ms waiting for: $what" }
            rule.waitForIdle()
            Thread.sleep(100)
        }
    }

    private fun dump(title: String, rows: List<RouteRecord>) {
        println("E2E ledger rows ($title): ${rows.size}")
        rows.forEach { println("E2E   ${xyz.mdhv.asom.desktop.ledger.JsonlLedgerSink.JSON.encodeToString(RouteRecord.serializer(), it)}") }
    }

    // ------------------------------------------------------------------ a: the whole one-click flow, real network

    @Test fun a_modelsConsentDownloadVerifyLoadTryTamperAndScreens() {
        println("E2E (E4, VIRTUALIZED - NOT DEVICE EVIDENCE on a CI runner) os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")}")
        val dirs = freshDirs("data-a")
        val audit = AuditingTransport(HttpUrlConnectionTransport(), dirs.ledgerFile.toFile())
        val services = AppServices.create(dirs, transport = audit, allowCiOnly = true)
        assertEquals(expectEngine, services.wiring.engine.hasLocalEngine, "engine presence (reason: ${services.wiring.unavailableReason})")
        println("E2E ${engineStatusLine(services)}")
        println("E2E profile ${services.profile}")
        rule.setContent { AsomApp(services) }

        // Models, filtered by fit; the CI-only model is offered only because asom.ci.allowCiOnly=true.
        nav(Screen.MODELS)
        rule.onNodeWithTag("model-$id").performScrollTo().assertExists()
        rule.onNodeWithTag("download-$id").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("consent-panel").assertExists()
        rule.onNodeWithTag("consent-title").assertTextContains(id, substring = true)
        rule.onNodeWithTag("consent-accept").performScrollTo().performClick()

        await("download of $id", 300_000) { services.models.states[id].let { it is ModelState.Verified || it is ModelState.Failed } }
        val state = services.models.states[id]
        assertTrue(state is ModelState.Verified, "download ended in $state")
        rule.waitForIdle()
        rule.onNodeWithTag("state-$id").performScrollTo().assertTextContains("VERIFIED", substring = true)

        // Ledger: one row per hop, durable BEFORE the first body byte; a 302 from huggingface.co then a 200 from *.hf.co.
        val rows = JsonlLedgerReader.read(dirs.ledgerFile)
        dump("after download", rows)
        assertTrue(rows.size >= 2, "expected >= 2 download rows, got ${rows.size}")
        assertTrue(rows.all { it.egress == Egress.DOWNLOAD && it.callerPkg == "desktop" })
        assertEquals("huggingface.co", rows[0].servedProvider); assertEquals(302, rows[0].status)
        assertTrue(rows[1].servedProvider!!.endsWith(".hf.co"), rows[1].servedProvider); assertEquals(200, rows[1].status)
        assertEquals(emptyList<String>(), audit.violations)
        assertTrue(audit.bodyReads >= 1)
        println("E2E durable-before-body: ${audit.bodyReads} body read(s), 0 violations; requests=${audit.requests.map { "${it.host} ${it.status}" }}")

        // Keep one verified copy for the offline cache-hit test (b_).
        val cache = File(System.getProperty("asom.e2e.dir"), "model-cache").also { it.mkdirs() }
        Files.copy(services.layout.weights(id).toPath(), File(cache, "$id.gguf").toPath(), StandardCopyOption.REPLACE_EXISTING)

        if (expectEngine) {
            // Load & verify: EngineConformance C1-C3 (plus C4a, C7) in-process.
            rule.onNodeWithTag("verify-$id").performScrollTo().performClick()
            await("Load & verify of $id", 300_000) { services.models.reports[id] != null }
            val report = services.models.reports.getValue(id)
            println("E2E Load&verify: ok=${report.ok} backend=${report.backend} commit=${report.commit} tokPerSec=${report.tokPerSec}")
            report.checks.forEach { println("E2E   ${it.id} ${it.status} ${it.millis} ms ${it.detail}") }
            assertTrue(report.ok, "conformance: ${report.error}")
            listOf("C1", "C2", "C3").forEach { c -> assertEquals("PASS", report.checks.first { it.id == c }.status.name, c) }
            assertNotNull(report.tokPerSec)
            rule.waitForIdle()
            rule.onNodeWithTag("report-line-$id").performScrollTo().assertTextContains("VERIFIED ON THIS DEVICE", substring = true)

            // Try: stream tokens in-process, LOCAL badge, then a local ledger row.
            nav(Screen.TRY)
            rule.onNodeWithTag("badge-LOCAL").assertExists()
            rule.onNodeWithTag("try-prompt").assertTextContains("Once upon a time")
            rule.onNodeWithTag("try-generate").performClick()
            await("Try generation", 120_000) { services.tryRunner.summary.isNotEmpty() || services.tryRunner.error != null }
            println("E2E Try output: ${services.tryRunner.output.take(200).replace('\n', ' ')}")
            println("E2E Try summary: ${services.tryRunner.summary}")
            assertEquals(null, services.tryRunner.error)
            assertTrue(services.tryRunner.output.isNotBlank(), "Try produced no text")
            val after = JsonlLedgerReader.read(dirs.ledgerFile)
            val local = after.last()
            assertEquals(Egress.LOCAL, local.egress); assertEquals("local", local.servedProvider); assertEquals(id, local.servedModel)
            assertEquals(0L, local.bytesOut)
            dump("after Try", after)
        } else {
            nav(Screen.MODELS)
            rule.onNodeWithTag("verify-noengine-$id").performScrollTo().assertExists()
        }

        // Screenshots of Models, consent, Try, Ledger, Status (--render-screens --s2 does the same from the command line).
        val shots = File(System.getProperty("asom.e2e.dir"), "screens")
        shots.deleteRecursively()
        assertEquals(0, renderS2Screens(shots, System.out, System.err, services))
        listOf("models", "consent", "try", "ledger", "status").forEach { n ->
            val f = File(shots, "$n.png")
            assertTrue(f.isFile && f.length() > 1000, "$n.png missing or empty")
            assertEquals(listOf<Byte>(0x89.toByte(), 0x50, 0x4e, 0x47), f.readBytes().take(4), "$n.png is not a PNG")
        }

        // Tamper: one flipped byte in weights.gguf is refused by Load & verify, and the model is no longer served.
        java.io.RandomAccessFile(services.layout.weights(id), "rw").use { raf ->
            raf.seek(1000)
            val b = raf.read()
            raf.seek(1000)
            raf.write(b xor 0x01)
        }
        services.models.reports.remove(id)
        nav(Screen.MODELS)
        val tampered = kotlinx.coroutines.runBlocking { services.models.verifyNow(id) }
        println("E2E tamper: ${tampered.error}")
        assertTrue(!tampered.ok && tampered.error!!.contains("pinned sha256"), tampered.error)
        assertTrue(!services.layout.verified(id).exists(), "a tampered model must lose verified.json")
        assertTrue(services.wiring.engine.installedModels().none { it.id == id }, "a tampered model must not be served")
        assertTrue(services.models.states[id] is ModelState.Failed)

        // Evict deletes the files.
        kotlinx.coroutines.runBlocking { services.models.evictNow(id) }
        assertTrue(!services.layout.dir(id).exists())
        assertEquals(ModelState.NotInstalled, services.models.states[id])
    }

    // ------------------------------------------------------------------ b: the cache, used only here, offline

    @Test fun b_cacheHitNeedsNoNetworkAndWritesNoDownloadRows() {
        val cached = File(System.getProperty("asom.e2e.dir"), "model-cache/$id.gguf")
        assumeTrue("no cached copy: a_ did not run", cached.isFile)
        val dirs = freshDirs("data-b")
        val boom = Support.ExplodingTransport()
        val services = AppServices.create(dirs, transport = boom, allowCiOnly = true)
        val entry = services.models.item(id)!!.entry
        val r = ModelDownloader(services.downloadLedger, boom).importLocalFile(cached, entry, services.layout)
        assertTrue(r is DownloadResult.Ok, r.toString())
        assertEquals(0, boom.calls)
        assertEquals(0, JsonlLedgerReader.read(dirs.ledgerFile).size, "an offline import is not a network event")
        if (expectEngine) {
            val report = kotlinx.coroutines.runBlocking { services.models.verifyNow(id) }
            println("E2E cache-hit Load&verify: ok=${report.ok} tokPerSec=${report.tokPerSec}")
            assertTrue(report.ok, report.error)
        }
        println("E2E cache-hit: imported from cache, 0 network calls, 0 ledger rows")
    }

    // ------------------------------------------------------------------ c: a tampered partial file is refused

    @Test fun c_aTamperedPartialFileIsRefusedAndDeleted() {
        val dirs = freshDirs("data-c")
        val boom = Support.ExplodingTransport()
        val services = AppServices.create(dirs, transport = boom, allowCiOnly = true)
        val entry = services.models.item(id)!!.entry
        java.nio.file.Files.createDirectories(services.layout.dir(id).toPath())
        val junk = ByteArray(entry.files.first().bytes.toInt()) { (it * 31).toByte() }
        services.layout.part(id).writeBytes(junk)
        val r = services.models.download(entry)
        assertTrue(r is DownloadResult.HashMismatch, r.toString())
        assertTrue(!services.layout.part(id).exists() && !services.layout.weights(id).exists(), "a mismatching file is deleted, never kept")
        assertTrue(services.models.states[id] is ModelState.Failed)
        assertEquals(0, boom.calls)
        println("E2E tamper (part): ${(services.models.states[id] as ModelState.Failed).message}")
    }

    // ------------------------------------------------------------------ d: a ledger failure refuses the download before any body byte

    @Test fun d_aLedgerSinkFailureGivesLedgerUnavailableAndNoBodyByteIsRead() {
        val dirs = freshDirs("data-d")
        val audit = AuditingTransport(HttpUrlConnectionTransport(), dirs.ledgerFile.toFile())
        val failing = DownloadLedger { throw LedgerUnavailableException("injected: the ledger cannot be written") }
        val services = AppServices.create(dirs, transport = audit, downloadLedger = { failing }, allowCiOnly = true)
        val entry = services.models.item(id)!!.entry
        val r = services.models.download(entry)
        println("E2E ledger failure: $r; body reads=${audit.bodyReads}; state=${services.models.states[id]}")
        assertTrue(r is DownloadResult.LedgerUnavailable, r.toString())
        assertEquals(0, audit.bodyReads, "no body byte may be read when the ledger row failed")
        assertTrue(!services.layout.part(id).exists() && !services.layout.weights(id).exists())
        assertTrue((services.models.states[id] as ModelState.Failed).message.startsWith("LedgerUnavailable"))
    }

    // ------------------------------------------------------------------ e: cancel mid-download, keep the part, resume with Range

    @Test fun e_cancelKeepsThePartialFileAndResumeContinuesItWithARangeRequest() {
        val dirs = freshDirs("data-e")
        val token = CancelToken()
        val cancelling = CancelAfter(HttpUrlConnectionTransport(), token, 4L shl 20)
        val first = AppServices.create(dirs, transport = cancelling, allowCiOnly = true)
        val entry = first.models.item(id)!!.entry
        val r1 = first.models.download(entry, token)
        assertEquals(DownloadResult.Cancelled, r1)
        val partial = first.layout.part(id).length()
        println("E2E cancel: partial=$partial of ${entry.files.first().bytes}")
        assertTrue(partial in 1 until entry.files.first().bytes)
        assertTrue(first.models.states[id] is ModelState.Partial)
        val rowsAfterCancel = JsonlLedgerReader.read(dirs.ledgerFile).size
        first.close()

        val audit = AuditingTransport(HttpUrlConnectionTransport(), dirs.ledgerFile.toFile())
        val second = AppServices.create(dirs, transport = audit, allowCiOnly = true)
        assertTrue(second.models.states[id] is ModelState.Partial, "a new run finds the partial file")
        val r2 = second.models.download(entry)
        assertTrue(r2 is DownloadResult.Ok, r2.toString())
        assertTrue(audit.requests.any { it.rangeHeader == "bytes=$partial-" }, "resume must send Range: bytes=$partial-; saw ${audit.requests.map { it.rangeHeader }}")
        assertEquals(emptyList<String>(), audit.violations)
        val rows = JsonlLedgerReader.read(dirs.ledgerFile)
        assertTrue(rows.size >= rowsAfterCancel + 2, "resume writes its own rows per hop")
        println("E2E resume: ${audit.requests.map { "${it.host} ${it.status} range=${it.rangeHeader}" }}")
        dump("after cancel+resume", rows)
    }
}
