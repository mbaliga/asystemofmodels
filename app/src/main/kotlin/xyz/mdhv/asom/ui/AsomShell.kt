package xyz.mdhv.asom.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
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

/** Destinations behind the compact-width "More" entry. */
private val MoreDests = listOf(Dest.Hotspot, Dest.Keys, Dest.Try, Dest.Lend, Dest.Bench, Dest.About)

/** Destinations shown in the expanded-width rail (everything except the "More" menu). */
private val RailDests = Dest.values().filter { it != Dest.More }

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
fun AsomShell(content: @Composable (Dest) -> Unit) {
    var selectedId by rememberSaveable { mutableStateOf(Dest.Status.id) }
    val selected = Dest.values().firstOrNull { it.id == selectedId } ?: Dest.Status
    val expanded = isExpandedWidth()
    val select: (Dest) -> Unit = { selectedId = it.id }

    val body: @Composable () -> Unit = {
        if (selected == Dest.More) {
            ScreenFrame(Dest.More) { MoreMenu(select) }
        } else {
            ScreenFrame(selected) { content(selected) }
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
            Box(Modifier.weight(1f).fillMaxSize().testTag("detail_pane")) { body() }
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
            Box(Modifier.padding(padding).fillMaxSize()) { body() }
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
