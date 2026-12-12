package xyz.mdhv.asom.ui.theme

import android.content.res.AssetManager
import android.graphics.Typeface
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

/**
 * Hyle Grotesk Classic, loaded from `assets/fonts/hyle/` (vendored byte for byte; see
 * `app/HYLE_VENDOR.json`). Assets, not `res/font`, so the TTF names stay unchanged.
 * Monospace elsewhere in the app stays `FontFamily.Monospace`.
 */
object HyleFonts {
    const val NAME: String = "Hyle Grotesk Classic"
    const val DIR: String = "fonts/hyle"
    const val LICENSE_NOTE_PATH: String = "fonts/hyle/LICENSE-NOTE.txt"
    const val LICENSE_NAME: String = "SIL Open Font License 1.1"
    const val HYLE_COMMIT_SHORT: String = "f2d9d47"

    enum class Face(val file: String, val weight: Int, val label: String) {
        Light("HyleGroteskClassic-Light.ttf", HyleSeam.TypeExtras.WeightLight, "Light"),
        Regular("HyleGroteskClassic-Regular.ttf", HyleSeam.TypeExtras.WeightRegular, "Regular"),
        Medium("HyleGroteskClassic-Medium.ttf", HyleSeam.TypeExtras.WeightMedium, "Medium"),
        Bold("HyleGroteskClassic-Bold.ttf", HyleSeam.TypeExtras.WeightBold, "Bold"),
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
