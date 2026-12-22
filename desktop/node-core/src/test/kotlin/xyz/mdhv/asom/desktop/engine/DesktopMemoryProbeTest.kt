package xyz.mdhv.asom.desktop.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopMemoryProbeTest {
    @Test
    fun `Linux uses MemAvailable from proc meminfo`() {
        val meminfo = "MemTotal: 16000000 kB\nMemFree: 100 kB\nMemAvailable: 8000000 kB\n"
        assertEquals(8_000_000L * 1024, DesktopMemoryProbe.probe("Linux", meminfo, free = 1, total = 16L shl 30))
    }

    @Test
    fun `macOS takes half of physical memory as the floor because the JDK excludes the file cache`() {
        assertEquals(8L shl 30, DesktopMemoryProbe.probe("Mac OS X", null, free = 1L shl 30, total = 16L shl 30))
        assertEquals(12L shl 30, DesktopMemoryProbe.probe("Mac OS X", null, free = 12L shl 30, total = 16L shl 30))
    }

    @Test
    fun `Windows uses the available physical memory the JDK reports, and unreadable falls back to total`() {
        assertEquals(5L shl 30, DesktopMemoryProbe.probe("Windows 11", null, free = 5L shl 30, total = 16L shl 30))
        assertEquals(16L shl 30, DesktopMemoryProbe.probe("Windows 11", null, free = null, total = 16L shl 30))
    }

    @Test
    fun `the real probe returns something positive on this host`() {
        assertTrue(DesktopMemoryProbe.availableBytes() > 0)
        assertTrue(DesktopMemoryProbe.totalBytes() > 0)
    }
}
