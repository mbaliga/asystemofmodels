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
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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

        rule.waitUntil(600_000) {
            runBlocking { WearServiceLocator.host.states().first() }
                .any { it.modelId == modelId && it.status == DownloadStatus.VERIFIED.name }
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
