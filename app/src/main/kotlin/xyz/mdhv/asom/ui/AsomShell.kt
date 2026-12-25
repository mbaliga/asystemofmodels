package xyz.mdhv.asom.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import xyz.mdhv.asom.BuildConfig
import xyz.mdhv.asom.ui.theme.AsomTokens

/** Every destination of the dashboard. [More] is compact-width only (it lists the rest). */
enum class Dest(val id: String, val title: String, val inBottomBar: Boolean) {
    Status("status", "Status", true),
    Models("models", "Models", true),
    Ledger("ledger", "Ledger", true),
    Devices("devices", "Devices", true),
    More("more", "More", true),
    Hotspot("hotspot", "Hotspot", false),
    Keys("keys", "Keys", false),
    Try("try", "Try", false),
    Lend("lend", "Lend", false),
    Bench("bench", "Bench", false),
    About("about", "About", false),
}

/**
 * What a build shows. Bench is a placeholder until the benchmark exists, so only a debug build lists it;
 * pure, so a JVM test can check the release answer.
 */
internal fun visibleDests(debug: Boolean): List<Dest> = Dest.values().filter { debug || it != Dest.Bench }

/** Destinations behind the compact-width "More" entry. */
internal fun moreDests(debug: Boolean): List<Dest> =
    listOf(Dest.Hotspot, Dest.Keys, Dest.Try, Dest.Lend, Dest.Bench, Dest.About).filter { it in visibleDests(debug) }

private val MoreDests = moreDests(BuildConfig.DEBUG)

/** Destinations shown in the expanded-width rail (everything except the "More" menu). */
private val RailDests = visibleDests(BuildConfig.DEBUG).filter { it != Dest.More }

/** A screen asked for from outside the shell (a widget tap). A new [serial] asks again, even for the same screen. */
data class OpenRequest(val dest: Dest, val serial: Long)

/** Lets a screen send the owner to another one (the first-run card's buttons). Outside the shell it does nothing. */
val LocalOpenDest = staticCompositionLocalOf<(Dest) -> Unit> { {} }

@Composable
fun isExpandedWidth(): Boolean =
    LocalConfiguration.current.screenWidthDp >= AsomTokens.Layout.EXPANDED_MIN_WIDTH_DP

/**
 * Dashboard shell: bottom navigation on compact width, NavigationRail plus a detail
 * pane on expanded width (tablet). Each screen sits in a [ScreenFrame] with a visible
 * title and a `screen_<id>` test tag. [content] supplies the body of each destination
 * (production wires the real screens; tests may stub the ones that need the service).
 */
@Composable
fun AsomShell(request: OpenRequest? = null, content: @Composable (Dest) -> Unit) {
    var selectedId by rememberSaveable { mutableStateOf((request?.dest ?: Dest.Status).id) }
    var servedRequest by rememberSaveable { mutableLongStateOf(request?.serial ?: 0L) }
    LaunchedEffect(request) {
        if (request != null && request.serial != servedRequest) {
            servedRequest = request.serial
            selectedId = request.dest.id
        }
    }
    val selected = Dest.values().firstOrNull { it.id == selectedId } ?: Dest.Status
    val expanded = isExpandedWidth()
    val select: (Dest) -> Unit = { selectedId = it.id }

    // Back steps out one level (a screen under More, then More, then Status) and only Status leaves the app.
    BackHandler(enabled = selected != Dest.Status) {
        select(if (!expanded && selected in MoreDests) Dest.More else Dest.Status)
    }

    val body: @Composable () -> Unit = {
        CompositionLocalProvider(LocalOpenDest provides select) {
            if (selected == Dest.More) {
                ScreenFrame(Dest.More) { MoreMenu(select) }
            } else {
                ScreenFrame(selected) { content(selected) }
            }
        }
    }

    if (expanded) {
        Row(Modifier.fillMaxSize().testTag("shell_expanded")) {
            NavigationRail(Modifier.testTag("nav_rail")) {
                // eleven destinations no longer fit a tablet's rail height: the items scroll inside the rail
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RailDests.forEach { dest ->
                        NavigationRailItem(
                            selected = selected == dest,
                            onClick = { select(dest) },
                            icon = { Text(if (selected == dest) AsomTokens.StateGlyph.ACTIVE else AsomTokens.StateGlyph.INACTIVE) },
                            label = { Text(dest.title) },
                            modifier = Modifier.testTag("nav_${dest.id}"),
                        )
                    }
                }
            }
            // The rail keeps clear of its own edges; the pane keeps clear of the rest, the keyboard included.
            Box(
                Modifier.weight(1f).fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))
                    .testTag("detail_pane"),
            ) { body() }
        }
    } else {
        Scaffold(
            modifier = Modifier.testTag("shell_compact"),
            bottomBar = {
                NavigationBar(Modifier.testTag("nav_bottom")) {
                    Dest.values().filter { it.inBottomBar }.forEach { dest ->
                        val isOn = selected == dest || (dest == Dest.More && selected in MoreDests)
                        NavigationBarItem(
                            selected = isOn,
                            onClick = { select(dest) },
                            icon = { Text(if (isOn) AsomTokens.StateGlyph.ACTIVE else AsomTokens.StateGlyph.INACTIVE) },
                            label = { Text(dest.title) },
                            modifier = Modifier.testTag("nav_${dest.id}"),
                        )
                    }
                }
            },
        ) { padding ->
            Box(Modifier.padding(padding).consumeWindowInsets(padding).imePadding().fillMaxSize()) { body() }
        }
    }
}

/** Visible title + test tag around a destination's body. */
@Composable
fun ScreenFrame(dest: Dest, body: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().statusBarsPadding().testTag("screen_${dest.id}")) {
        Text(
            dest.title,
            Modifier.padding(AsomTokens.Space.S4).testTag("title_${dest.id}"),
            style = MaterialTheme.typography.titleLarge,
        )
        Box(Modifier.weight(1f).fillMaxWidth()) { body() }
    }
}

@Composable
private fun MoreMenu(select: (Dest) -> Unit) {
    Column(
        Modifier.verticalScroll(rememberScrollState()).padding(AsomTokens.Space.S4),
        verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(AsomTokens.Space.S2),
    ) {
        MoreDests.forEach { dest ->
            OutlinedButton(
                onClick = { select(dest) },
                modifier = Modifier.fillMaxWidth().testTag("more_${dest.id}"),
            ) { Text(dest.title) }
        }
    }
}
