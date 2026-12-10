package xyz.mdhv.asom.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ListHeader
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.Text
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import xyz.mdhv.asom.contract.Asom
import xyz.mdhv.asom.wear.BuildConfig
import xyz.mdhv.asom.wear.models.WearHost
import xyz.mdhv.asom.wear.ui.theme.ProvenanceBadge
import xyz.mdhv.asom.wear.ui.theme.ProvenanceKind
import xyz.mdhv.asom.wear.ui.theme.WearFonts
import xyz.mdhv.asom.wear.ui.theme.WearSpecimenLine
import xyz.mdhv.asom.wear.ui.theme.WearTokens

/** Destinations of the watch app. [Home] is the menu; the rest are the four S1 screens. */
enum class WearDest(val id: String, val title: String) {
    Home("home", "asom"),
    Status("status", "Status"),
    Models("models", "Models"),
    Model("model", "Model"),
    Try("try", "Try"),
    Devices("devices", "Devices"),
    About("about", "About"),
}

private val MenuDests = listOf(WearDest.Status, WearDest.Models, WearDest.Devices, WearDest.About)

/** Swipe-to-dismiss navigation over the menu and the screens (round-screen safe lists). [host] is the app behind the screens. */
@Composable
fun WearApp(host: WearHost) {
    val nav = rememberSwipeDismissableNavController()
    var selected by rememberSaveable { mutableStateOf("") }
    SwipeDismissableNavHost(navController = nav, startDestination = WearDest.Home.id) {
        composable(WearDest.Home.id) {
            WearScreen(WearDest.Home) {
                MenuDests.forEach { dest ->
                    item {
                        Chip(
                            onClick = { nav.navigate(dest.id) },
                            label = { Text(dest.title) },
                            modifier = Modifier.fillMaxWidth().testTag("chip_${dest.id}"),
                        )
                    }
                }
            }
        }
        composable(WearDest.Status.id) { WearScreen(WearDest.Status) { statusItems(host) } }
        composable(WearDest.Models.id) {
            WearScreen(WearDest.Models) {
                modelsItems(host) { id -> selected = id; nav.navigate(WearDest.Model.id) }
            }
        }
        composable(WearDest.Model.id) {
            WearScreen(WearDest.Model) { modelDetailItems(host, selected) { nav.navigate(WearDest.Try.id) } }
        }
        composable(WearDest.Try.id) { WearScreen(WearDest.Try) { tryItems(host, selected) } }
        composable(WearDest.Devices.id) { WearScreen(WearDest.Devices) { devicesItems(host) } }
        composable(WearDest.About.id) { WearScreen(WearDest.About) { aboutItems() } }
    }
}

/** A titled, tagged ScalingLazyColumn; [body] adds the destination's items. */
@Composable
fun WearScreen(dest: WearDest, body: androidx.wear.compose.foundation.lazy.ScalingLazyListScope.() -> Unit) {
    val state = rememberScalingLazyListState()
    ScalingLazyColumn(
        modifier = Modifier.fillMaxWidth().testTag("screen_${dest.id}"),
        state = state,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WearTokens.Space.S2),
    ) {
        item {
            ListHeader {
                Text(dest.title, Modifier.testTag("title_${dest.id}"), style = MaterialTheme.typography.title2)
            }
        }
        body()
    }
}

private fun androidx.wear.compose.foundation.lazy.ScalingLazyListScope.statusItems(host: WearHost) {
    item { Text(host.engineStatus, Modifier.testTag("status_engine"), textAlign = TextAlign.Center) }
    item {
        val info = host.engine.describe()
        if (host.engine.hasLocalEngine) {
            Text("${info.name} ${info.engineCommit.take(12)} · ${info.backend}", Modifier.testTag("status_engine_info"), textAlign = TextAlign.Center)
        }
    }
    item { Text("Contract ${Asom.VERSION}", color = WearTokens.OnSurfaceDim, textAlign = TextAlign.Center) }
}

private fun androidx.wear.compose.foundation.lazy.ScalingLazyListScope.devicesItems(host: WearHost) {
    val mesh = host.mesh
    if (mesh == null) {
        item { Text("This build has no mesh.", Modifier.testTag("devices_no_mesh"), textAlign = TextAlign.Center) }
    } else {
        wearDevicesItems(mesh)
    }
    item { Text("Where a result comes from is shown with a shape and a word:", color = WearTokens.OnSurfaceDim, textAlign = TextAlign.Center) }
    ProvenanceKind.values().forEach { kind -> item { ProvenanceBadge(kind) } }
}

private fun androidx.wear.compose.foundation.lazy.ScalingLazyListScope.aboutItems() {
    item { Text("v${BuildConfig.VERSION_NAME} build ${BuildConfig.BUILD_SHA}", Modifier.testTag("about_version")) }
    item { Text("Hyle commit ${WearFonts.HYLE_COMMIT_SHORT}", Modifier.testTag("about_hyle_commit")) }
    item { Text("Font: ${WearFonts.NAME}", Modifier.testTag("about_font_name")) }
    WearFonts.Face.values().forEach { face -> item { WearSpecimenLine(face) } }
    item { Text("Font licence: ${WearFonts.LICENSE_NAME}", Modifier.testTag("about_licence_name")) }
    item { LicenceNote() }
}

@Composable
private fun LicenceNote() {
    val assets = LocalContext.current.assets
    val note = androidx.compose.runtime.remember(assets) { WearFonts.readLicenseNote(assets) }
    Text(
        note,
        Modifier.testTag("about_licence_note"),
        color = WearTokens.OnSurfaceDim,
        style = MaterialTheme.typography.caption2,
    )
}
