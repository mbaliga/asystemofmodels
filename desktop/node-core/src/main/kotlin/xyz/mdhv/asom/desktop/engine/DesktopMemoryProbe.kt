package xyz.mdhv.asom.desktop.engine

import java.io.File
import java.lang.management.ManagementFactory
import xyz.mdhv.asom.engine.MemoryProbe

/**
 * Free RAM the engine may use right now, from `com.sun.management.OperatingSystemMXBean`.
 *
 * Linux: the JDK's "free" is MemFree (page cache excluded), which understates what is usable, so `MemAvailable` from
 * `/proc/meminfo` is used when readable. macOS: the JDK reports only truly free pages (the file cache is excluded), so half
 * of physical memory is taken as the floor (a heuristic, NDV on a Mac). Windows: the JDK reports available physical memory.
 * When nothing can be read, total physical memory is the honest upper bound (neither 0, which would refuse every model,
 * nor Long.MAX_VALUE).
 */
object DesktopMemoryProbe : MemoryProbe {
    override fun availableBytes(): Long = probe(
        osName = System.getProperty("os.name").orEmpty(),
        meminfo = File("/proc/meminfo").takeIf { it.isFile }?.let { runCatching { it.readText() }.getOrNull() },
        free = bean()?.freeMemorySize,
        total = bean()?.totalMemorySize,
    )

    internal fun probe(osName: String, meminfo: String?, free: Long?, total: Long?): Long {
        val avail = meminfo?.lineSequence()?.firstOrNull { it.startsWith("MemAvailable:") }
            ?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()?.times(1024)
        if (avail != null) return avail
        val t = total ?: Long.MAX_VALUE
        val f = free ?: return t
        return if (osName.lowercase().startsWith("mac")) maxOf(f, t / 2) else f
    }

    private fun bean(): com.sun.management.OperatingSystemMXBean? =
        ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean

    /** Total physical RAM, for the device profile. */
    fun totalBytes(): Long = bean()?.totalMemorySize ?: 0L
}
