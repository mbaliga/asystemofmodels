package xyz.mdhv.asom.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import xyz.mdhv.asom.ui.theme.AsomTheme
import xyz.mdhv.asom.widget.WidgetLinks
import xyz.mdhv.asom.widget.model.Destination

/**
 * Placeholder-functional dashboard (invariant §1.7): functional Compose/M3
 * against the token seam, zero visual ambition. S1: bottom nav (compact) / rail (expanded)
 * over Status, Hotspot, Models, Keys, Ledger, Devices, Bench, About.
 *
 * Nothing is asked for at launch: the notification permission is requested when the owner first
 * starts asom ([rememberStartAsom]), the camera when they tap Scan.
 */
class MainActivity : ComponentActivity() {

    /** The screen a home-screen widget tap asked for; null for an ordinary launch. */
    private var request by mutableStateOf<OpenRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Edge to edge on every version, as Android 15 and later draw it anyway. The app is dark only, so the bars carry light icons.
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        // A recreated activity keeps the screen the shell saved.
        if (savedInstanceState == null) request = openRequest(intent)
        setContent {
            AsomTheme { Dashboard(request) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        openRequest(intent)?.let { request = it }
    }

    /** Only a known widget destination opens a screen; anything else is ignored. */
    private fun openRequest(intent: Intent?): OpenRequest? =
        Destination.fromWire(intent?.getStringExtra(WidgetLinks.EXTRA_DESTINATION))
            ?.let { target -> Dest.values().firstOrNull { it.id == target.wire } }
            ?.let { OpenRequest(it, SystemClock.elapsedRealtimeNanos()) }
}

@Composable
private fun Dashboard(request: OpenRequest?) {
    AsomShell(request = request) { dest ->
        when (dest) {
            Dest.Status -> StatusScreen()
            Dest.Hotspot -> HotspotScreen()
            Dest.Models -> ModelsScreen()
            Dest.Keys -> KeysScreen()
            Dest.Ledger -> LedgerScreen()
            Dest.Devices -> DevicesScreen()
            Dest.Try -> TryScreen()
            Dest.Lend -> LendScreen()
            Dest.Bench -> BenchScreen()
            Dest.About -> AboutScreen()
            Dest.More -> Unit // rendered by the shell itself
        }
    }
}
