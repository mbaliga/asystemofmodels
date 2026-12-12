package xyz.mdhv.asom

import android.content.Context

/**
 * Local-only toggles (no ledger row — these aren't egress). Boot-start
 * defaults OFF (brief P8): nothing runs unless the user starts it.
 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("asom-settings", Context.MODE_PRIVATE)

    var bootStartEnabled: Boolean
        get() = prefs.getBoolean(KEY_BOOT_START, false) // default OFF
        set(value) = prefs.edit().putBoolean(KEY_BOOT_START, value).apply()

    /** Verbose mode (§9): opt-in, stores request/response bodies with a 24h TTL. */
    var verboseModeEnabled: Boolean
        get() = prefs.getBoolean(KEY_VERBOSE, false) // default OFF
        set(value) = prefs.edit().putBoolean(KEY_VERBOSE, value).apply()

    // ---- S3 mesh. EVERY default is OFF (owner directive: nothing dials, binds or serves until the owner turns it on).

    /** "Use my devices" master switch. Off: the node does not exist as far as the network is concerned. */
    var meshEnabled: Boolean
        get() = prefs.getBoolean(KEY_MESH, false)
        set(value) = prefs.edit().putBoolean(KEY_MESH, value).apply()

    /** Lend screen, "Lend now". */
    var lending: Boolean
        get() = prefs.getBoolean(KEY_LENDING, false)
        set(value) = prefs.edit().putBoolean(KEY_LENDING, value).apply()

    /** Lend screen, "Lend while charging" (opt-in; needs [serveWhileLocked] and [ackT9]). */
    var lendWhileCharging: Boolean
        get() = prefs.getBoolean(KEY_LEND_CHARGING, false)
        set(value) = prefs.edit().putBoolean(KEY_LEND_CHARGING, value).apply()

    /** T9: the mesh leaf key works with the screen locked. Default OFF (the key needs the phone unlocked). */
    var serveWhileLocked: Boolean
        get() = prefs.getBoolean(KEY_LOCKED, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCKED, value).apply()

    /** The owner read the T9 text next to the switch. */
    var ackT9: Boolean
        get() = prefs.getBoolean(KEY_ACK_T9, false)
        set(value) = prefs.edit().putBoolean(KEY_ACK_T9, value).apply()

    /** The owner picked the VPN as the mesh overlay (the only way a VPN can carry mesh traffic). */
    var overlaySelected: Boolean
        get() = prefs.getBoolean(KEY_OVERLAY, false)
        set(value) = prefs.edit().putBoolean(KEY_OVERLAY, value).apply()

    /** How the owner's other devices see this phone. */
    var deviceName: String
        get() = prefs.getString(KEY_DEVICE_NAME, null) ?: android.os.Build.MODEL.take(32)
        set(value) = prefs.edit().putString(KEY_DEVICE_NAME, value.take(32)).apply()

    /** The advisor toggle (AD-14). Only honoured when a second engine instance fits the RAM guard; see MeshController.advisorAvailable. */
    var advisorOn: Boolean
        get() = prefs.getBoolean(KEY_ADVISOR, false)
        set(value) = prefs.edit().putBoolean(KEY_ADVISOR, value).apply()

    /** Per-app "Use my devices". Default OFF for every app, including one that has not paired yet. */
    fun appUsesMesh(pkg: String): Boolean = pkg in (prefs.getStringSet(KEY_APPS_MESH, emptySet()) ?: emptySet())

    fun setAppUsesMesh(pkg: String, on: Boolean) = editSet(KEY_APPS_MESH, pkg, on)

    /** Per-app "Never use the cloud" (the pulled-forward v2.5 column, D4(b1)). Default OFF. */
    fun appNeverCloud(pkg: String): Boolean = pkg in (prefs.getStringSet(KEY_APPS_NO_CLOUD, emptySet()) ?: emptySet())

    fun setAppNeverCloud(pkg: String, on: Boolean) = editSet(KEY_APPS_NO_CLOUD, pkg, on)

    private fun editSet(key: String, pkg: String, on: Boolean) {
        val next = HashSet(prefs.getStringSet(key, emptySet()) ?: emptySet())
        if (on) next += pkg else next -= pkg
        prefs.edit().putStringSet(key, next).apply()
    }

    companion object {
        private const val KEY_BOOT_START = "boot_start_enabled"
        private const val KEY_VERBOSE = "verbose_mode_enabled"
        private const val KEY_MESH = "mesh_enabled"
        private const val KEY_LENDING = "mesh_lending"
        private const val KEY_LEND_CHARGING = "mesh_lend_while_charging"
        private const val KEY_LOCKED = "mesh_serve_while_locked"
        private const val KEY_ACK_T9 = "mesh_ack_t9"
        private const val KEY_OVERLAY = "mesh_overlay_selected"
        private const val KEY_DEVICE_NAME = "mesh_device_name"
        private const val KEY_ADVISOR = "mesh_advisor"
        private const val KEY_APPS_MESH = "mesh_apps_use"
        private const val KEY_APPS_NO_CLOUD = "mesh_apps_never_cloud"
    }
}
