package xyz.mdhv.asom.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.ServiceLocator
import xyz.mdhv.asom.catalogue.download.DownloadResult
import xyz.mdhv.asom.catalogue.download.ModelDownloader
import xyz.mdhv.asom.catalogue.download.ModelLayout
import xyz.mdhv.asom.contract.Asom
import xyz.mdhv.asom.contract.AsomHeaders
import xyz.mdhv.asom.ledger.RouteLogEntity
import xyz.mdhv.asom.service.AsomService
import xyz.mdhv.asom.storage.DownloadLedgerBridge

/**
 * The one-click end to end on an emulator, with the PRODUCT downloader against Hugging Face and the real llama.cpp engine.
 * EMULATOR EVIDENCE (E3), x86 variants only: it proves nothing about an ARM device (DV-S2 rows stay NEEDS-DEVICE-VALIDATION).
 *
 * Needs the native build (`-Pasom.engine.native=true`) and `-e asom.ci.allowCiOnly true`, which lists the tiny CI-only models.
 */
@RunWith(AndroidJUnit4::class)
class OneClickE2ETest {
    @get:Rule(order = 0)
    val permission: GrantPermissionRule = GrantPermissionRule.grant(
        *(if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()),
    )

    @get:Rule(order = 1)
    val rule = createAndroidComposeRule<MainActivity>()

    private val modelId = "stories15m"
    private val args = InstrumentationRegistry.getArguments()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        ServiceLocator.configureCiOnly(args.getString("asom.ci.allowCiOnly"))
        ServiceLocator.failDownloadLedgerForTests = false
        // Start clean: no installed copy from an earlier run.
        ServiceLocator.modelDownloadManager.let { it.pin(modelId, false); it.evict(modelId) }
    }

    @After
    fun tearDown() {
        ServiceLocator.failDownloadLedgerForTests = false
        shell("svc wifi enable")
        shell("svc data enable")
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** The Models list is lazy: rows below the fold are not composed, so scroll the list to the row's node first. */
    private fun scrollModelsTo(tag: String, timeoutMs: Long) {
        // Poll outside waitUntil: a scroll action inside waitUntil's condition can run during a layout pass and fail
        // with "performMeasureAndLayout called during measure layout" (CI 2026-12-10, twice).
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            rule.waitForIdle()
            if (exists(tag)) return
            if (exists("models_list")) {
                runCatching { rule.onNodeWithTag("models_list").performScrollToNode(hasTestTag(tag)) }
                rule.waitForIdle()
                if (exists(tag)) return
            }
            Thread.sleep(250)
        }
        throw AssertionError("$tag not found in the models list within $timeoutMs ms")
    }

    private fun networkValidated(): Boolean {
        val cm = instrumentation.targetContext.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) } ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun shell(cmd: String) {
        instrumentation.uiAutomation.executeShellCommand(cmd).close()
    }

    private fun screenshot(tag: String, name: String) {
        val bitmap = rule.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val dir = args.getString("additionalTestOutputDir")?.let { File(it) }
            ?: File(instrumentation.targetContext.externalMediaDirs.first(), "additional_test_output")
        dir.mkdirs()
        val width = rule.activity.resources.configuration.screenWidthDp
        File(dir, "s2_${name}_w$width.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun openModels() {
        if (exists("nav_rail")) rule.onNodeWithTag("nav_models").performClick() else rule.onNodeWithTag("nav_models").performClick()
        rule.waitForIdle()
    }

    private fun ledger(): List<RouteLogEntity> = ServiceLocator.ledgerDb.dao().allForExport()

    private data class Reply(val status: Int, val text: String, val egress: String?, val servedBy: String?)

    private fun chat(stream: Boolean): Reply {
        val conn = URL("http://${Asom.BIND_HOST}:${Asom.DEFAULT_PORT}/v1/chat/completions").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 5_000
            conn.readTimeout = 120_000
            conn.setRequestProperty("Authorization", "Bearer ${ServiceLocator.devToken}")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty(AsomHeaders.POLICY, "local-only")
            val body = """{"model":"$modelId","stream":$stream,"max_tokens":24,"messages":[{"role":"user","content":"Once upon a time"}]}"""
            conn.outputStream.use { it.write(body.toByteArray()) }
            val status = conn.responseCode
            val raw = (if (status < 400) conn.inputStream else conn.errorStream).bufferedReader().readText()
            val text = if (stream) {
                raw.lineSequence().filter { it.startsWith("data:") && !it.contains("[DONE]") }.joinToString("") { line ->
                    Json.parseToJsonElement(line.removePrefix("data:").trim()).jsonObject["choices"]!!.jsonArray
                        .firstOrNull()?.jsonObject?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.content.orEmpty()
                }
            } else {
                Json.parseToJsonElement(raw).jsonObject["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
            }
            return Reply(status, text, conn.getHeaderField(AsomHeaders.EGRESS), conn.getHeaderField(AsomHeaders.SERVED_BY))
        } finally {
            conn.disconnect()
        }
    }

    @Test
    fun oneClickDownloadVerifyServeTamperAndLedgerFailure() {
        // A CPU backend is present (asom_backend_info lists it): the ggml DL variants were extracted to nativeLibraryDir.
        val engine = ServiceLocator.engineSelection.engine
        assertTrue("native engine missing: ${ServiceLocator.engineSelection.reason}", engine.hasLocalEngine)
        assertTrue("no CPU backend: ${engine.describe()}", engine.describe().backend.contains("CPU", ignoreCase = true))

        // 1. One click: the CI-only model is listed, consent shows, the product downloader fetches it.
        val rowsBefore = ledger().size
        openModels()
        scrollModelsTo("download_$modelId", 30_000)
        screenshot("screen_models", "models_list")
        rule.onNodeWithTag("download_$modelId").performClick()
        rule.waitUntil(10_000) { exists("consent_$modelId") }
        screenshot("consent_$modelId", "consent")
        rule.onNodeWithTag("consent_wifi").performClick() // the emulator's network is not guaranteed to be "unmetered"
        rule.onNodeWithTag("consent_download").performClick()
        rule.waitUntil(600_000) { ServiceLocator.modelDownloadManager.fileFor(modelId) != null }
        rule.waitForIdle()

        // 2. At least two hop rows (302 from huggingface.co, 200 from a *.hf.co host), written before any body byte.
        val rows = ledger().drop(rowsBefore).filter { it.egress == "download" && it.requestedModel == modelId }
        assertTrue("expected >= 2 download rows, got ${rows.map { "${it.servedProvider}:${it.status}" }}", rows.size >= 2)
        assertEquals("huggingface.co", rows.first().servedProvider)
        assertEquals(302, rows.first().status)
        assertTrue(rows.last().servedProvider!!.endsWith(".hf.co"))
        assertEquals(200, rows.last().status)
        val verified = File(instrumentation.targetContext.filesDir, "models/$modelId/verified.json")
        assertTrue(verified.exists())
        assertTrue("hop rows must precede the verified record", rows.all { it.ts <= verified.lastModified() })

        // 3. Load and verify (C1-C3, C7) on the emulator.
        scrollModelsTo("verify_$modelId", 30_000)
        rule.onNodeWithTag("verify_$modelId").performClick()
        // no scrolling while the run is in flight: the result appears in the row that is already on screen
        rule.waitUntil(300_000) { exists("verify_result_$modelId") }
        screenshot("screen_models", "verified")

        // 4. Real inference through 127.0.0.1:11435, local-only, stream and non-stream; headers equal the ledger row.
        AsomService.start(instrumentation.targetContext)
        rule.waitUntil(30_000) { AsomService.running.value }
        for (stream in listOf(false, true)) {
            val before = ledger().size
            val r = chat(stream)
            assertEquals(200, r.status)
            assertTrue("empty answer (stream=$stream)", r.text.isNotBlank())
            assertEquals("local", r.egress)
            assertEquals("local:$modelId", r.servedBy)
            // a streamed answer's row is appended just after the last byte: wait for it
            rule.waitUntil(10_000) { ledger().drop(before).any { it.requestedModel == modelId } }
            val row = ledger().drop(before).last { it.requestedModel == modelId }
            assertEquals("local", row.egress)
            assertEquals(modelId, row.servedModel)
            assertEquals(200, row.status)
        }

        // 5. Offline still answers: nothing in the local path needs a network.
        shell("svc wifi disable")
        shell("svc data disable")
        Thread.sleep(3_000)
        assertTrue(chat(stream = false).text.isNotBlank())
        shell("svc wifi enable")
        shell("svc data enable")
        // the network takes a few seconds to come back: the next step downloads again, so wait for a validated network
        rule.waitUntil(60_000) { networkValidated() }

        // 6. Tamper refused: the same bytes with a wrong pinned hash leave no file, but the hop rows are written.
        val entry = ServiceLocator.catalogue.model(modelId)!!
        val tampered = entry.copy(id = "$modelId-tamper", files = listOf(entry.files.first().copy(sha256 = "0".repeat(64))))
        val tamperDir = File(instrumentation.targetContext.cacheDir, "tamper").apply { deleteRecursively() }
        val tamperLayout = ModelLayout(tamperDir)
        val ledgerSink = DownloadLedgerBridge.sink!!
        val beforeTamper = ledger().size
        val tamperResult = ModelDownloader(ledgerSink).download(tampered, tamperLayout)
        assertTrue("expected HashMismatch, got $tamperResult", tamperResult is DownloadResult.HashMismatch)
        assertFalse(tamperLayout.weights(tampered.id).exists())
        assertTrue(ledger().drop(beforeTamper).count { it.requestedModel == tampered.id } >= 2)

        // 7. Ledger failure injection: LedgerUnavailable, no file, no body byte read.
        ServiceLocator.failDownloadLedgerForTests = true
        val injected = ModelDownloader(ledgerSink).download(entry.copy(id = "$modelId-nolog"), ModelLayout(File(tamperDir, "nolog")))
        ServiceLocator.failDownloadLedgerForTests = false
        assertTrue("expected LedgerUnavailable, got $injected", injected is DownloadResult.LedgerUnavailable)
        assertFalse(File(tamperDir, "nolog/$modelId-nolog/weights.gguf").exists())
        assertFalse(File(tamperDir, "nolog/$modelId-nolog/weights.gguf.part").exists())
        assertNotNull(ServiceLocator.ledgerDegraded.value.takeIf { it })
    }
}
