package xyz.mdhv.asom.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import xyz.mdhv.asom.ui.theme.AsomTheme

/**
 * Placeholder-functional dashboard (invariant §1.7): functional Compose/M3
 * against the token seam, zero visual ambition. S1: bottom nav (compact) / rail (expanded)
 * over Status, Hotspot, Models, Keys, Ledger, Devices, Bench, About.
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AsomTheme {
                NotificationPermissionGate()
                Dashboard()
            }
        }
    }
}

/**
 * The FGS notification is the daemon's only ambient live-state surface (§11
 * P8). On SDK 33+ it is suppressed until the user grants POST_NOTIFICATIONS,
 * so the dashboard asks once on open.
 */
@Composable
private fun NotificationPermissionGate() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

@Composable
private fun Dashboard() {
    AsomShell { dest ->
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
