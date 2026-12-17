package xyz.mdhv.asom.wear

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.storage.DownloadStatus

/**
 * Wear one-click end to end on an emulator: the PRODUCT downloader against Hugging Face, then an IN-PROCESS answer from the
 * real llama.cpp engine (the watch has no server). EMULATOR EVIDENCE (E3): nothing here is a watch-hardware result.
 * stories15m is not a watch model, so it is listed under a phone-class fit ONLY with `-e asom.ci.allowCiOnly true` in a
 * debug build (docs/s2/ANDROID.md); the engine runs with the watch config (nThreads 2, nCtx 1024).
 */
@RunWith(AndroidJUnit4::class)
class OneClickWearE2ETest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val modelId = "stories15m"
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        WearServiceLocator.configureCiOnly(InstrumentationRegistry.getArguments().getString("asom.ci.allowCiOnly"))
    }

    private fun exists(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Displayed, not merely composed: a lazy row at the round screen's edge exists but a tap at its centre misses. */
    private fun displayed(tag: String) = exists(tag) && runCatching { rule.onNodeWithTag(tag).assertIsDisplayed() }.isSuccess

    private fun scrollTo(tag: String) {
        repeat(12) {
            if (displayed(tag)) return
            rule.onNodeWithTag("screen_${currentScreen()}").performTouchInput { swipeUp() }
            rule.waitForIdle()
        }
    }

    private fun currentScreen(): String =
        listOf("try", "model", "models", "home").first { exists("screen_$it") }

    /**
     * Decisive diagnostics for a wait that never completes (the 600 s timeout of 64b0070 left only "condition still not satisfied"): what the
     * app's ConnectivityManager sees (the download worker needs a validated INTERNET network; unmetered too when Wi-Fi only is on), the stored
     * download state, the ledger tail and the visible semantic tree. Never contains a key (none exists on the watch).
     */
    private fun evidence(): String {
        val sb = StringBuilder()
        runCatching {
            val cm = instrumentation.targetContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val active = cm.activeNetwork
            sb.append("activeNetwork=").append(active).append(" activeMetered=").append(cm.isActiveNetworkMetered)
                .append(" restrictBackground=").append(cm.restrictBackgroundStatus).append('\n')
            for (n in cm.allNetworks) {
                val c = cm.getNetworkCapabilities(n)
                fun has(x: Int) = c?.hasCapability(x) == true
                fun tr(x: Int) = c?.hasTransport(x) == true
                sb.append("  net ").append(n).append(if (n == active) " (active)" else "").append(" internet=").append(has(NetworkCapabilities.NET_CAPABILITY_INTERNET))
                    .append(" validated=").append(has(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
                    .append(" notMetered=").append(has(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
                    .append(" cellular=").append(tr(NetworkCapabilities.TRANSPORT_CELLULAR)).append(" wifi=").append(tr(NetworkCapabilities.TRANSPORT_WIFI))
                    .append(" ethernet=").append(tr(NetworkCapabilities.TRANSPORT_ETHERNET)).append('\n')
            }
            if (cm.allNetworks.isEmpty()) sb.append("  (ConnectivityManager lists no network for this app)\n")
        }.onFailure { sb.append("network evidence failed: ").append(it).append('\n') }
        runCatching {
            val states = runBlocking { WearServiceLocator.host.states().first() }
            sb.append("download states: ").append(states.joinToString { "${it.modelId}=${it.status} ${it.bytesDownloaded}/${it.bytesTotal} err=${it.error}" }).append('\n')
        }.onFailure { sb.append("download state evidence failed: ").append(it).append('\n') }
        runCatching {
            val rows = runBlocking { WearServiceLocator.ledgerDb.dao().recent(8).first() }
            sb.append("ledger tail (").append(rows.size).append("): ")
                .append(rows.joinToString { "${it.requestedModel}/${it.egress}/${it.status}/${it.phase}" }).append('\n')
        }.onFailure { sb.append("ledger evidence failed: ").append(it).append('\n') }
        runCatching { sb.append("semantic tree:\n").append(rule.onRoot().printToString(maxDepth = 6)).append('\n') }
            .onFailure { sb.append("semantic tree failed: ").append(it).append('\n') }
        return sb.toString()
    }

    /** waitUntil that names the condition and attaches [evidence] when it times out. */
    private fun waitOrDiagnose(what: String, timeoutMillis: Long, condition: () -> Boolean) {
        try {
            rule.waitUntil(timeoutMillis, condition)
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("waiting for [$what] timed out after $timeoutMillis ms\n${evidence()}", e)
        }
    }

    private fun screenshot(name: String) {
        val bitmap = rule.onNodeWithTag("screen_${currentScreen()}").captureToImage().asAndroidBitmap()
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { File(it) }
            ?: File(instrumentation.targetContext.externalMediaDirs.first(), "additional_test_output")
        dir.mkdirs()
        File(dir, "s2_wear_$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun oneClickThenAnswerInProcess() {
        val engine = WearServiceLocator.engine
        assertTrue("native engine missing: ${WearServiceLocator.engineFailure}", engine.hasLocalEngine)

        scrollTo("chip_models")
        rule.onNodeWithTag("chip_models").performClick()
        rule.waitForIdle()
        scrollTo("model_$modelId")
        rule.onNodeWithTag("model_$modelId").performClick()
        rule.waitForIdle()
        rule.waitUntil(10_000) { exists("screen_model") }
        screenshot("consent")
        scrollTo("consent_wifi")
        rule.onNodeWithTag("consent_wifi").performClick() // the emulator's network is not guaranteed to be "unmetered"
        scrollTo("consent_download")
        rule.onNodeWithTag("consent_download").performClick()

        // Stage 1 fails fast (4 min) when the download never starts (no network the worker accepts): that is an environment fact with its own
        // evidence, not a 10 minute silence. A FAILED state ends the wait at once with the stored error.
        fun state() = runBlocking { WearServiceLocator.host.states().first() }.firstOrNull { it.modelId == modelId }
        waitOrDiagnose("the download to start (QUEUED is not enough: the worker needs its network constraint)", 240_000) {
            val st = state()
            if (st?.status == DownloadStatus.FAILED.name) throw AssertionError("download FAILED: ${st.error}\n${evidence()}")
            st != null && st.status != DownloadStatus.QUEUED.name && st.status != DownloadStatus.NOT_DOWNLOADED.name
        }
        waitOrDiagnose("the download to be VERIFIED", 600_000) {
            val st = state()
            if (st?.status == DownloadStatus.FAILED.name) throw AssertionError("download FAILED: ${st.error}\n${evidence()}")
            st?.status == DownloadStatus.VERIFIED.name
        }
        rule.waitForIdle()
        screenshot("verified")

        scrollTo("try_open")
        rule.onNodeWithTag("try_open").performClick()
        rule.waitForIdle()
        scrollTo("try_send")
        rule.onNodeWithTag("try_send").performClick()
        rule.waitUntil(180_000) {
            rule.onAllNodesWithTag("try_text").fetchSemanticsNodes().firstOrNull()
                ?.config?.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.any { t -> t.text.isNotBlank() } == true
        }
        screenshot("try")
    }
}
