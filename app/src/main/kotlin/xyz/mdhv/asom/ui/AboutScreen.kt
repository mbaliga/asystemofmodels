package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import xyz.mdhv.asom.BuildConfig
import xyz.mdhv.asom.catalogue.StarterCatalogue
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
        Text(
            "llama.cpp (MIT licence) ${BuildConfig.LLAMA_TAG} ${BuildConfig.LLAMA_COMMIT}",
            Modifier.testTag("about_llama"),
        )
        Text(
            "Model licences: " + remember { StarterCatalogue.load() }.models.filter { it.oneClick != null && !it.ciOnly }
                .mapNotNull { m -> m.licence?.let { "${m.id} $it" } }.joinToString("; "),
            Modifier.testTag("about_model_licences"),
            style = MaterialTheme.typography.bodySmall,
        )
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
        Licences()
    }
}

/** The licence texts asom has to carry, from `assets/licences/`. */
internal enum class LicenceText(val file: String, val title: String) {
    Notices("notices.txt", "What asom is built with"),
    Font("hyle-grotesk-classic-OFL.txt", "Font licence (SIL OFL 1.1)"),
    Llama("llama.cpp-MIT.txt", "llama.cpp licence (MIT)"),
    Apache("Apache-2.0.txt", "Apache License 2.0"),
}

@Composable
private fun Licences() {
    val assets = LocalContext.current.assets
    var shown by remember { mutableStateOf<LicenceText?>(null) }
    Text("Open-source licences", style = MaterialTheme.typography.titleMedium)
    LicenceText.values().forEach { l ->
        OutlinedButton(onClick = { shown = l }, modifier = Modifier.fillMaxWidth().testTag("licence_${l.name.lowercase()}")) { Text(l.title) }
    }
    shown?.let { l ->
        val text = remember(l) {
            runCatching { assets.open("licences/${l.file}").bufferedReader().use { it.readText() } }.getOrElse { "${l.file} is missing from this build." }
        }
        AlertDialog(
            onDismissRequest = { shown = null },
            title = { Text(l.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(text, Modifier.testTag("licence_text"), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { shown = null }) { Text("Close") } },
        )
    }
}
