package xyz.mdhv.asom.wear.ui.theme

import android.content.res.AssetManager
import android.graphics.Typeface
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

/**
 * Hyle Grotesk Classic from `assets/fonts/hyle/` (vendored byte for byte; see
 * `wear/HYLE_VENDOR.json`). Assets, not `res/font`, so the TTF names stay unchanged.
 */
object WearFonts {
    const val NAME: String = "Hyle Grotesk Classic"
    const val DIR: String = "fonts/hyle"
    const val LICENSE_NOTE_PATH: String = "fonts/hyle/LICENSE-NOTE.txt"
    const val LICENSE_NAME: String = "SIL Open Font License 1.1"
    const val HYLE_COMMIT_SHORT: String = "f2d9d47"

    enum class Face(val file: String, val weight: Int, val label: String) {
        Light("HyleGroteskClassic-Light.ttf", WearSeam.Weight.Light, "Light"),
        Regular("HyleGroteskClassic-Regular.ttf", WearSeam.Weight.Regular, "Regular"),
        Medium("HyleGroteskClassic-Medium.ttf", WearSeam.Weight.Medium, "Medium"),
        Bold("HyleGroteskClassic-Bold.ttf", WearSeam.Weight.Bold, "Bold"),
    }

    fun family(assets: AssetManager): FontFamily = FontFamily(
        Face.values().map { face ->
            Font(path = "$DIR/${face.file}", assetManager = assets, weight = FontWeight(face.weight))
        },
    )

    /** The platform [Typeface] for [face], or null when the asset cannot be loaded. */
    fun typefaceOrNull(assets: AssetManager, face: Face): Typeface? =
        try {
            Typeface.createFromAsset(assets, "$DIR/${face.file}")
        } catch (e: RuntimeException) {
            null
        }

    fun readLicenseNote(assets: AssetManager): String =
        try {
            assets.open(LICENSE_NOTE_PATH).bufferedReader().use { it.readText() }
        } catch (e: java.io.IOException) {
            "LICENSE-NOTE.txt could not be read from app assets."
        }
}
