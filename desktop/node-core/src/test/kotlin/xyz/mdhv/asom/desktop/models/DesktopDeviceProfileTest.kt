package xyz.mdhv.asom.desktop.models

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopDeviceProfileTest {
    private class Env(
        val props: Map<String, String> = emptyMap(),
        val files: Map<String, String> = emptyMap(),
        val dirs: Map<String, List<String>> = emptyMap(),
        val commands: Map<String, String> = emptyMap(),
    ) : ProfileEnv {
        override fun property(name: String) = props[name]
        override fun readFile(path: String) = files[path]
        override fun listDir(path: String) = dirs[path].orEmpty()
        override fun run(vararg cmd: String) = commands[cmd[0]]
        override fun totalRamBytes() = 16L shl 30
        override fun usableBytes(dir: Path) = 100L shl 30
    }

    @Test
    fun `os comes from os name and arch is normalised to x86_64 or aarch64`() {
        assertEquals("macos", DesktopDeviceProfile.os("Mac OS X"))
        assertEquals("windows", DesktopDeviceProfile.os("Windows 11"))
        assertEquals("linux", DesktopDeviceProfile.os("Linux"))
        assertEquals("x86_64", DesktopDeviceProfile.arch("amd64"))
        assertEquals("x86_64", DesktopDeviceProfile.arch("x86_64"))
        assertEquals("aarch64", DesktopDeviceProfile.arch("aarch64"))
        assertEquals("aarch64", DesktopDeviceProfile.arch("arm64"))
    }

    @Test
    fun `a Steam Deck (Jupiter or Galileo) is a handheld even though it has a battery`() {
        for (product in listOf("Jupiter", "Galileo")) {
            val env = Env(files = mapOf("/sys/class/dmi/id/product_name" to product), dirs = mapOf("/sys/class/power_supply" to listOf("BAT1", "ACAD")))
            assertEquals("handheld", DesktopDeviceProfile.deviceClass("linux", env), product)
        }
    }

    @Test
    fun `Linux with a BAT battery is a laptop and without one a desktop`() {
        assertEquals("laptop", DesktopDeviceProfile.deviceClass("linux", Env(dirs = mapOf("/sys/class/power_supply" to listOf("AC", "BAT0")))))
        assertEquals("desktop", DesktopDeviceProfile.deviceClass("linux", Env(dirs = mapOf("/sys/class/power_supply" to listOf("AC")))))
        assertEquals("desktop", DesktopDeviceProfile.deviceClass("linux", Env(files = mapOf("/sys/class/dmi/id/product_name" to "OptiPlex 7090"))))
    }

    @Test
    fun `macOS pmset and Windows battery probes decide laptop versus desktop`() {
        assertEquals("laptop", DesktopDeviceProfile.deviceClass("macos", Env(commands = mapOf("pmset" to "Now drawing from 'AC Power'\n -InternalBattery-0 (id=1) 100%; charged"))))
        assertEquals("desktop", DesktopDeviceProfile.deviceClass("macos", Env(commands = mapOf("pmset" to "Now drawing from 'AC Power'\n"))))
        assertEquals("desktop", DesktopDeviceProfile.deviceClass("macos", Env()))
        assertEquals("laptop", DesktopDeviceProfile.deviceClass("windows", Env(commands = mapOf("powershell.exe" to "1\r\n"))))
        assertEquals("desktop", DesktopDeviceProfile.deviceClass("windows", Env(commands = mapOf("powershell.exe" to "0\r\n"))))
        assertEquals("desktop", DesktopDeviceProfile.deviceClass("windows", Env()))
    }

    @Test
    fun `detect assembles the profile from the env`() {
        val p = DesktopDeviceProfile.detect(
            Path.of("/data"),
            Env(props = mapOf("os.name" to "Linux", "os.arch" to "aarch64"), dirs = mapOf("/sys/class/power_supply" to listOf("BAT0"))),
        )
        assertEquals("laptop", p.deviceClass)
        assertEquals("linux", p.os)
        assertEquals("aarch64", p.arch)
        assertEquals(16L shl 30, p.totalRamBytes)
        assertEquals(100L shl 30, p.freeStorageBytes)
    }

    @Test
    fun `the system env resolves free storage from the nearest existing parent`() {
        val tmp = Files.createTempDirectory("asom-profile")
        assertTrue(SystemProfileEnv.usableBytes(tmp.resolve("not/yet/created")) > 0)
        Files.delete(tmp)
    }
}
