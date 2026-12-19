package xyz.mdhv.asom.desktop.ui

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** E2: the S3 screens render offscreen over SYNTHETIC data into PNGs (the screens carry the banner). On a hosted runner this is VIRTUALIZED, not device evidence. */
class S3ScreenshotsTest {
    @Test fun theFiveS3ScreensRender() {
        val dir = File(System.getProperty("asom.s3.shots") ?: File(Support.moduleDir, "build/screens-s3").path)
        dir.deleteRecursively()
        val out = ByteArrayOutputStream(); val err = ByteArrayOutputStream()
        assertEquals(err.toString(), 0, renderS3Screens(dir, PrintStream(out), PrintStream(err)))
        val names = listOf("devices", "keys", "status", "devices-windows", "keys-macos")
        for (n in names) {
            val f = File(dir, "$n.png")
            assertTrue("$n.png missing", f.isFile)
            assertTrue("$n.png is ${f.length()} bytes", f.length() > 5_000)
        }
        assertEquals(names.sorted(), dir.listFiles()!!.map { it.nameWithoutExtension }.sorted())
    }
}
