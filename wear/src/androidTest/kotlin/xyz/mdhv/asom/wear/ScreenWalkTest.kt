package xyz.mdhv.asom.wear

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.wear.ui.WearDest
import xyz.mdhv.asom.wear.ui.theme.WearFonts

/**
 * Wear emulator walk: launches MainActivity, opens each screen from the menu, asserts its
 * title exists, screenshots it. EMULATOR EVIDENCE only, not device validation (DV-S1 open).
 */
@RunWith(AndroidJUnit4::class)
class ScreenWalkTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private fun nodeExists(tag: String): Boolean =
        rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Swipes the menu up until [tag] is in the tree (round screens show only a few chips). */
    private fun scrollMenuTo(tag: String) {
        repeat(6) {
            if (nodeExists(tag)) return
            rule.onNodeWithTag("screen_home").performTouchInput { swipeUp() }
            rule.waitForIdle()
        }
    }

    private fun screenshot(name: String) {
        val bitmap = rule.onNodeWithTag("screen_$name").captureToImage().asAndroidBitmap()
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")?.let { File(it) }
            ?: File(
                InstrumentationRegistry.getInstrumentation().targetContext.externalMediaDirs.first(),
                "additional_test_output",
            )
        dir.mkdirs()
        File(dir, "s1_wear_$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun everyScreenHasATitleAndIsCaptured() {
        screenshot("home")
        for (dest in listOf(WearDest.Status, WearDest.Models, WearDest.Devices, WearDest.About)) {
            scrollMenuTo("chip_${dest.id}")
            rule.onNodeWithTag("chip_${dest.id}").performClick()
            rule.waitForIdle()
            rule.onNodeWithTag("screen_${dest.id}").assertExists()
            // The header is item 0 of a ScalingLazyColumn: on a small round screen with a long list it may be off-screen
            // and not composed (Models since S2), so scroll the list to it before asserting.
            // ScalingLazyColumn exposes no scroll-to-index action: swipe down to the top, where the header is
            repeat(6) { rule.onNodeWithTag("screen_${dest.id}").performTouchInput { swipeDown() }; rule.waitForIdle() }
            rule.waitForIdle()
            rule.onNodeWithTag("title_${dest.id}", useUnmergedTree = true).assertExists()
            screenshot(dest.id)
            // Back to the menu through the activity's back dispatcher (swipe-dismiss equivalent).
            InstrumentationRegistry.getInstrumentation().runOnMainSync { rule.activity.onBackPressedDispatcher.onBackPressed() }
            rule.waitForIdle()
        }
    }

    @Test
    fun hyleFontsLoadFromAssets() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        for (face in WearFonts.Face.values()) {
            assertNotNull("Hyle ${face.label} typeface must load from assets", WearFonts.typefaceOrNull(assets, face))
        }
        assertTrue(WearFonts.readLicenseNote(assets).contains("SIL Open Font License"))
    }
}
