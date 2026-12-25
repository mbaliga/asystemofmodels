package xyz.mdhv.asom.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
import android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
import android.provider.Settings.ACTION_SETTINGS
import android.provider.Settings.EXTRA_APP_PACKAGE
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import xyz.mdhv.asom.service.AsomService

/**
 * Starts asom from a button. While it runs, asom's one sign of life outside the app is its notification, so on
 * Android 13 and later the permission is asked for here, at the first Start, where the reason is plain. asom starts whatever
 * the answer is (Android allows the service without it), and Status then says that notifications are off.
 */
@Composable
fun rememberStartAsom(): () -> Unit {
    val context = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { AsomService.start(context) }
    return remember(context, ask) {
        { if (shouldAskForNotifications(context)) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else AsomService.start(context) }
    }
}

private fun shouldAskForNotifications(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

/** [read] again each time the owner comes back to the screen, for example from the system settings. */
@Composable
fun <T> rememberOnResume(key: Any?, read: () -> T): State<T> {
    val state = remember(key) { mutableStateOf(read()) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, key) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) state.value = read() }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return state
}

/** True when the phone may put asom to sleep to save battery. Reading this needs no permission. */
fun isBatteryRestricted(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == false

fun openNotificationSettings(context: Context) =
    openSettings(context, Intent(ACTION_APP_NOTIFICATION_SETTINGS).putExtra(EXTRA_APP_PACKAGE, context.packageName))

/** The system's own list, where the owner decides. asom does not hold the permission that would let it ask for the exemption itself. */
fun openBatterySettings(context: Context) = openSettings(context, Intent(ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))

/** Some phones leave a settings page out; the main settings always exist. */
private fun openSettings(context: Context, intent: Intent) {
    val opened = runCatching { context.startActivity(intent) }.isSuccess
    if (!opened) runCatching { context.startActivity(Intent(ACTION_SETTINGS)) }
}
