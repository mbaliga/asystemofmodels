package xyz.mdhv.asom.desktop.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag

enum class Screen(val title: String) {
    STATUS("Status"),
    MODELS("Models"),
    TRY("Try"),
    DEVICES("Devices"),
    KEYS("Keys"),
    BENCH("Bench"),
    LEDGER("Ledger"),
    ABOUT("About"),
    ;

    companion object {
        /** The six screens of S1: `--render-screens` still writes exactly these six PNGs (the S1 workflow counts them). */
        val S1: List<Screen> = listOf(STATUS, MODELS, DEVICES, BENCH, LEDGER, ABOUT)

        /** The S3 screenshots (`--render-screens <dir> --s3`): Devices, Keys and Status with the mesh role. */
        val S3: List<Screen> = listOf(DEVICES, KEYS, STATUS)
    }
}

@Composable
fun AsomTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = HyleSeam.colorScheme) {
        Surface(Modifier.fillMaxSize(), color = HyleSeam.field) { content() }
    }
}

/** NavigationRail plus the selected screen. No glyph icons: the label is the control, so nothing depends on colour or an icon font. */
@Composable
fun AsomApp(services: AppServices, initial: Screen = Screen.STATUS, initialConsent: String? = null) {
    var current by remember { mutableStateOf(initial) }
    remember(initialConsent) { if (initialConsent != null) services.models.requestConsent(initialConsent); initialConsent }
    AsomTheme {
        Row(Modifier.fillMaxSize()) {
            NavigationRail(containerColor = HyleSeam.surface) {
                Screen.entries.forEach { s ->
                    NavigationRailItem(
                        selected = s == current,
                        onClick = { current = s },
                        icon = {},
                        label = { Text(if (s == current) "> ${s.title}" else s.title, style = HyleSeam.body) },
                        alwaysShowLabel = true,
                        modifier = Modifier.testTag("nav-${s.name}").padding(vertical = HyleSeam.space1),
                    )
                }
            }
            when (current) {
                Screen.STATUS -> StatusScreen(services)
                Screen.MODELS -> ModelsScreen(services)
                Screen.TRY -> TryScreen(services)
                Screen.DEVICES -> DevicesScreen(services)
                Screen.KEYS -> KeysScreen(services)
                Screen.BENCH -> BenchScreen()
                Screen.LEDGER -> LedgerScreen(services)
                Screen.ABOUT -> AboutScreen(services)
            }
        }
    }
}
