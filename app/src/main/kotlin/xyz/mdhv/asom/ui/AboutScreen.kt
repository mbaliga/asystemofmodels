package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import xyz.mdhv.asom.BuildConfig
import xyz.mdhv.asom.ui.theme.AsomTokens
import xyz.mdhv.asom.ui.theme.HyleFonts
import xyz.mdhv.asom.ui.theme.HyleSpecimenLine

/** Version, build, Hyle commit, the bundled font with one specimen per weight, and its licence. */
@Composable
fun AboutScreen() {
    val assets = LocalContext.current.assets
    val licenceNote = remember(assets) { HyleFonts.readLicenseNote(assets) }
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(AsomTokens.Space.S4),
        verticalArrangement = Arrangement.spacedBy(AsomTokens.Space.S3),
    ) {
        Text("App version ${BuildConfig.VERSION_NAME} (build ${BuildConfig.BUILD_SHA})", Modifier.testTag("about_version"))
        Text("Hyle design system commit ${HyleFonts.HYLE_COMMIT_SHORT}", Modifier.testTag("about_hyle_commit"))
        Text("Font: ${HyleFonts.NAME}", Modifier.testTag("about_font_name"))
        HyleFonts.Face.values().forEach { HyleSpecimenLine(it) }
        Text("Font licence: ${HyleFonts.LICENSE_NAME}", Modifier.testTag("about_licence_name"))
        SelectionContainer {
            Text(
                licenceNote,
                Modifier.testTag("about_licence_note"),
                color = AsomTokens.OnSurfaceDim,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
