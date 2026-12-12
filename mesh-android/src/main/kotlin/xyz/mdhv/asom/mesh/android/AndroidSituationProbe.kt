package xyz.mdhv.asom.mesh.android

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import xyz.mdhv.asom.mesh.node.SituationProbe
import xyz.mdhv.asom.mesh.policy.BatteryBand
import xyz.mdhv.asom.mesh.policy.Fsm
import xyz.mdhv.asom.mesh.policy.Governor
import xyz.mdhv.asom.mesh.policy.LenderLocalView
import xyz.mdhv.asom.mesh.policy.PresenceSignals

/** Raw OS readings, as plain data so that the banding is a pure function (and unit-tested). */
data class AndroidReadings(
    val batteryPercent: Int?,
    val charging: Boolean,
    /** `PowerManager.THERMAL_STATUS_*`: 0 none .. 6 shutdown; -1 when the OS does not say. */
    val thermalStatus: Int,
    val powerSave: Boolean,
    val screenInteractive: Boolean,
    val keyguardLocked: Boolean,
    val availMemBytes: Long,
)

/** What the app knows about the engine and the lending state; supplied by :app (the module has no engine dependency). */
data class EngineFacts(
    val backend: String = "cpu",
    val commit: String = "0000000",
    val loadedModels: List<String> = emptyList(),
    val held: List<String> = emptyList(),
    val localQueued: Int = 0,
    val peerQueued: Int = 0,
    val manifestSeq: Long? = null,
    val manifestDigest: String? = null,
)

/**
 * The lender's own situation as the OS reports it, banded for the wire (LP-1: the exact battery percentage, presence and memory stay local; only bands leave).
 * [lending] says whether the Lend screen lets the node serve right now ([fsm] is `SERVING` then, `OFF` otherwise: the phone never advertises itself as armed).
 */
class AndroidSituationProbe(
    private val context: Context,
    private val lending: () -> Boolean,
    private val engine: () -> EngineFacts = { EngineFacts() },
    private val confVersion: String = "0.2.0",
) : SituationProbe {

    override fun view(): LenderLocalView = map(read(), lending(), engine(), confVersion)

    fun read(): AndroidReadings {
        val app = context.applicationContext
        val bat: Intent? = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bat?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else null
        val plugged = (bat?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pm = app.getSystemService(PowerManager::class.java)
        val thermal = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else -1
        val km = app.getSystemService(KeyguardManager::class.java)
        val mem = android.app.ActivityManager.MemoryInfo().also { app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }
        return AndroidReadings(pct, plugged, thermal, pm.isPowerSaveMode, pm.isInteractive, km.isKeyguardLocked, mem.availMem)
    }

    companion object {
        fun band(percent: Int?): BatteryBand? = when {
            percent == null -> null
            percent >= 80 -> BatteryBand.GE80
            percent >= 50 -> BatteryBand.B50_79
            percent >= 20 -> BatteryBand.B20_49
            else -> BatteryBand.LT20
        }

        /** `asom.state/1` allows bands 0..2: none/light, moderate, severe or worse. */
        fun thermalBand(status: Int): Int = when {
            status <= 1 -> 0
            status == 2 -> 1
            else -> 2
        }

        fun governor(r: AndroidReadings): Governor = when {
            r.thermalStatus >= 4 -> Governor.HOLD // CRITICAL, EMERGENCY, SHUTDOWN
            r.thermalStatus == 3 || r.powerSave -> Governor.QUEUE // SEVERE or battery saver
            else -> Governor.RUN
        }

        fun map(r: AndroidReadings, lending: Boolean, e: EngineFacts, confVersion: String = "0.2.0"): LenderLocalView = LenderLocalView(
            fsm = if (lending) Fsm.SERVING else Fsm.OFF,
            powerSource = if (r.charging) "ac" else "battery",
            charging = r.charging,
            batteryBand = band(r.batteryPercent),
            batteryPercentExact = r.batteryPercent,
            thermalBand = thermalBand(r.thermalStatus),
            governor = governor(r),
            backend = e.backend,
            commit = e.commit,
            confVersion = confVersion,
            held = e.held,
            localQueued = e.localQueued,
            peerQueued = e.peerQueued,
            loadedModels = e.loadedModels,
            freeMemoryBytes = r.availMemBytes,
            manifestSeq = e.manifestSeq,
            manifestDigest = e.manifestDigest,
            presence = PresenceSignals(
                screenInteractive = r.screenInteractive, inputIdleMs = if (r.screenInteractive) 0 else 600_000, keyguardDismissed = !r.keyguardLocked,
                foregroundApp = null, heavyForegroundProcess = false, consoleUser = null, loginState = null, otherProcessContentionPermille = 0,
            ),
        )
    }
}
