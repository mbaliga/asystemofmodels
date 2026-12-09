package xyz.mdhv.asom.ut

import java.io.File
import java.io.IOException
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.engine.MemoryProbe

/** `/proc/meminfo` as bytes. Pure, so every decision is testable with a fixture. */
object Meminfo {
    fun parse(text: String): Map<String, Long> = buildMap {
        for (line in text.lineSequence()) {
            val parts = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.size >= 2 && parts[0].endsWith(":")) {
                val n = parts[1].toLongOrNull() ?: continue
                put(parts[0].removeSuffix(":"), if (parts.getOrNull(2) == "kB") n * 1024 else n)
            }
        }
    }

    fun read(path: String = "/proc/meminfo"): Map<String, Long> =
        try {
            parse(File(path).readText())
        } catch (e: IOException) {
            emptyMap()
        }
}

/**
 * Free RAM the engine may use right now: `MemAvailable` from `/proc/meminfo`. It reads nothing else (the minimal Java runtime has no
 * java.management). When the file cannot be read it answers 0, so the engine's RAM guard refuses every load rather than guess (fail closed).
 */
class UtMemoryProbe(private val meminfo: () -> Map<String, Long> = { Meminfo.read() }) : MemoryProbe {
    override fun availableBytes(): Long = meminfo()["MemAvailable"] ?: 0L
}

/** The catalogue [DeviceProfile] of this phone: class phone, os ubuntu-touch, arch from `os.arch`, RAM from `/proc/meminfo`, storage from statvfs. */
object UtDeviceProfile {
    fun detect(meminfo: Map<String, Long>, osArch: String, freeStorageBytes: Long): DeviceProfile = DeviceProfile(
        deviceClass = "phone",
        os = "ubuntu-touch",
        arch = if (osArch.lowercase() in setOf("aarch64", "arm64")) "aarch64" else "x86_64",
        totalRamBytes = meminfo["MemTotal"] ?: 0L,
        freeStorageBytes = freeStorageBytes,
        availableAppBytes = meminfo["MemAvailable"],
    )

    /** Usable bytes of the volume holding [dir] (the nearest existing parent when it does not exist yet). */
    fun freeStorage(dir: File): Long {
        var d: File? = dir.absoluteFile
        while (d != null && !d.exists()) d = d.parentFile
        return d?.usableSpace ?: 0L
    }
}
