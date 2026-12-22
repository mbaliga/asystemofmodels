package xyz.mdhv.asom.ui

import android.Manifest
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import xyz.mdhv.asom.ui.theme.HyleFonts

/**
 * Emulator walk of the real dashboard: launches MainActivity, visits every destination
 * (rail on expanded width, bottom bar plus More on compact), asserts each visible title and
 * screenshots it. EMULATOR EVIDENCE only, not device validation (DV-S1 stays open).
 */
@RunWith(AndroidJUnit4::class)
class ScreenWalkTest {

    @get:Rule(order = 0)
    val permission: GrantPermissionRule = GrantPermissionRule.grant(
        *(if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()),
    )

    @get:Rule(order = 1)
    val rule = createAndroidComposeRule<MainActivity>()

    private fun exists(tag: String): Boolean =
        rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun open(dest: Dest) {
        when {
            exists("nav_rail") -> rule.onNodeWithTag("nav_${dest.id}").performClick()
            dest.inBottomBar -> rule.onNodeWithTag("nav_${dest.id}").performClick()
            else -> {
                rule.onNodeWithTag("nav_more").performClick()
                rule.onNodeWithTag("more_${dest.id}").performClick()
            }
        }
        rule.waitForIdle()
    }

    private fun screenshot(name: String) {
        val bitmap = rule.onNodeWithTag("screen_${name}").captureToImage().asAndroidBitmap()
        val args = InstrumentationRegistry.getArguments()
        val dir = args.getString("additionalTestOutputDir")?.let { File(it) }
            ?: File(
                InstrumentationRegistry.getInstrumentation().targetContext.externalMediaDirs.first(),
                "additional_test_output",
            )
        dir.mkdirs()
        val width = rule.activity.resources.configuration.screenWidthDp
        File(dir, "s1_${name}_w${width}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun everyScreenHasATitleAndIsCaptured() {
        for (dest in Dest.values()) {
            if (dest == Dest.More && exists("nav_rail")) continue // the rail has no More menu
            open(dest)
            rule.onNodeWithTag("screen_${dest.id}").assertIsDisplayed()
            rule.onNodeWithTag("title_${dest.id}").assertIsDisplayed()
            screenshot(dest.id)
        }
    }

    @Test
    fun hyleFontsLoadFromAssets() {
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        for (face in HyleFonts.Face.values()) {
            assertNotNull("Hyle ${face.label} typeface must load from assets", HyleFonts.typefaceOrNull(assets, face))
        }
        assertTrue(HyleFonts.readLicenseNote(assets).contains("SIL Open Font License"))
    }

    @Test
    fun aboutShowsTheFontName() {
        open(Dest.About)
        rule.onNodeWithTag("about_font_name").assertIsDisplayed()
        rule.onNodeWithTag("about_licence_name").assertExists()
    }
}
