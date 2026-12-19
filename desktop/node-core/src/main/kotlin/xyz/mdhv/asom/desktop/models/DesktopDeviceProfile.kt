package xyz.mdhv.asom.desktop.models

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import xyz.mdhv.asom.catalogue.DeviceProfile
import xyz.mdhv.asom.desktop.engine.DesktopMemoryProbe

/** Everything [DesktopDeviceProfile] reads from the host, so every decision is testable with fixtures. */
interface ProfileEnv {
    fun property(name: String): String?
    fun readFile(path: String): String?
    fun listDir(path: String): List<String>

    /** Runs a short read-only command; null when it is missing, fails or times out. */
    fun run(vararg cmd: String): String?
    fun totalRamBytes(): Long
    fun usableBytes(dir: Path): Long
}

object SystemProfileEnv : ProfileEnv {
    override fun property(name: String): String? = System.getProperty(name)
    override fun readFile(path: String): String? = runCatching { File(path).takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
    override fun listDir(path: String): List<String> = runCatching { File(path).list()?.toList() }.getOrNull().orEmpty()
    override fun run(vararg cmd: String): String? = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = p.inputStream.readBytes().toString(Charsets.UTF_8)
        if (!p.waitFor(10, TimeUnit.SECONDS)) {
            p.destroyForcibly()
            null
        } else if (p.exitValue() == 0) out else null
    }.getOrNull()

    override fun totalRamBytes(): Long = DesktopMemoryProbe.totalBytes()
    override fun usableBytes(dir: Path): Long {
        var d: Path? = dir.toAbsolutePath()
        while (d != null && !Files.exists(d)) d = d.parent
        return d?.toFile()?.usableSpace ?: 0L
    }
}

/**
 * The catalogue [DeviceProfile] of this desktop host (S2). `os` comes from `os.name` (macos|windows|linux), `arch` from `os.arch`
 * normalised to x86_64|aarch64. The class is `handheld` on a Steam Deck (DMI product Jupiter or Galileo), `laptop` when a battery
 * exists (Linux `/sys/class/power_supply/BAT*`, macOS `pmset -g batt`, Windows `Win32_Battery`), else `desktop`. Nothing here is
 * sent anywhere.
 */
object DesktopDeviceProfile {
    fun detect(dataDir: Path, env: ProfileEnv = SystemProfileEnv): DeviceProfile {
        val os = os(env.property("os.name").orEmpty())
        return DeviceProfile(
            deviceClass = deviceClass(os, env),
            os = os,
            arch = arch(env.property("os.arch").orEmpty()),
            totalRamBytes = env.totalRamBytes(),
            freeStorageBytes = env.usableBytes(dataDir),
        )
    }

    fun os(name: String): String {
        val n = name.lowercase()
        return when {
            n.startsWith("mac") || n.startsWith("darwin") -> "macos"
            n.startsWith("windows") -> "windows"
            else -> "linux"
        }
    }

    fun arch(name: String): String = when (name.lowercase()) {
        "aarch64", "arm64" -> "aarch64"
        else -> "x86_64"
    }

    fun deviceClass(os: String, env: ProfileEnv): String {
        if (os == "linux") {
            val product = env.readFile("/sys/class/dmi/id/product_name")
            if (product == "Jupiter" || product == "Galileo") return "handheld"
        }
        return if (hasBattery(os, env)) "laptop" else "desktop"
    }

    fun hasBattery(os: String, env: ProfileEnv): Boolean = when (os) {
        "linux" -> env.listDir("/sys/class/power_supply").any { it.startsWith("BAT") }
        "macos" -> env.run("pmset", "-g", "batt")?.contains("InternalBattery") ?: false
        "windows" -> env.run(
            "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
            "(Get-CimInstance -ClassName Win32_Battery -ErrorAction SilentlyContinue | Measure-Object).Count",
        )?.trim()?.toIntOrNull()?.let { it > 0 } ?: false
        else -> false
    }
}
