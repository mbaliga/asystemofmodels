package xyz.mdhv.asom.device

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.engine.MemoryProbe

/**
 * The Android glue the engine and the catalogue need and `:engine:android` deliberately does not carry (it has no Kotlin):
 * what this device is ([DeviceProfile]), how much RAM the engine may use right now ([MemoryProbe]) and whether this is an
 * emulator (so a result is labelled EMULATOR EVIDENCE and never passes for a device row).
 */
object AndroidDevice {
    /** A phone below 600 dp smallest width, a tablet from 600 dp up (OD-S2: the platform's own sw600dp split). */
    fun deviceClass(smallestScreenWidthDp: Int): String = if (smallestScreenWidthDp >= 600) "tablet" else "phone"

    /** `Build.SUPPORTED_ABIS[0]` mapped onto the catalogue's arch ids. */
    fun arch(abi: String?): String = when (abi) {
        "arm64-v8a" -> "aarch64"
        "x86_64" -> "x86_64"
        "armeabi-v7a", "armeabi" -> "armv7"
        "x86" -> "x86"
        else -> abi ?: "unknown"
    }

    fun profile(context: Context): DeviceProfile {
        val mem = memoryInfo(context)
        return DeviceProfile(
            deviceClass = deviceClass(context.resources.configuration.smallestScreenWidthDp),
            os = "android",
            arch = arch(Build.SUPPORTED_ABIS.firstOrNull()),
            totalRamBytes = mem.totalMem,
            freeStorageBytes = StatFs(context.filesDir.absolutePath).availableBytes,
            availableAppBytes = mem.availMem,
        )
    }

    /** `MemoryInfo.availMem` re-read on every call: the RAM guard runs before every model load. */
    fun memoryProbe(context: Context): MemoryProbe {
        val app = context.applicationContext
        return MemoryProbe { memoryInfo(app).availMem }
    }

    fun memoryInfo(context: Context): ActivityManager.MemoryInfo {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    }

    /** Pure so it is unit-tested: the emulator's build properties (goldfish / ranchu hardware, sdk_gphone products). */
    fun looksLikeEmulator(hardware: String?, fingerprint: String?, product: String?, model: String?): Boolean {
        val hw = hardware.orEmpty().lowercase()
        val fp = fingerprint.orEmpty().lowercase()
        val pr = product.orEmpty().lowercase()
        val md = model.orEmpty().lowercase()
        return hw == "goldfish" || hw == "ranchu" || fp.startsWith("generic") || fp.contains("emulator") ||
            pr.contains("sdk_gphone") || pr.contains("emulator") || md.contains("android sdk built for") || md.contains("emulator")
    }

    fun isEmulator(): Boolean = looksLikeEmulator(Build.HARDWARE, Build.FINGERPRINT, Build.PRODUCT, Build.MODEL)
}
