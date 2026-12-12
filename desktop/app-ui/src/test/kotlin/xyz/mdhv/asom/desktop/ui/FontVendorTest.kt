package xyz.mdhv.asom.desktop.ui

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FontVendorTest {
    private val json = File(Support.moduleDir, "HYLE_VENDOR.json").readText()
    private val entry = Regex(""""dest":\s*"([^"]+)"[^}]*?"sha256":\s*"([0-9a-f]{64})"""")

    @Test fun schemaAndCommitArePinned() {
        assertTrue(json.contains("\"schema\": \"asom.hyle-vendor/1\""))
        assertTrue(json.contains("f2d9d474823500ae77378858d1786e1fa13b3df7"))
    }

    @Test fun everyVendoredFileMatchesItsRecordedHash() {
        val entries = entry.findAll(json).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals(7, entries.size)
        val repo = Support.moduleDir.parentFile.parentFile
        for ((dest, sha) in entries) {
            val f = File(repo, dest)
            assertTrue("missing $dest", f.isFile)
            assertEquals(dest, sha, Support.sha256(f.readBytes()))
        }
    }

    @Test fun fontsAreLoadableFromTheClasspath() {
        for (w in listOf("Regular", "Medium", "Bold", "Light")) {
            val s = javaClass.classLoader.getResourceAsStream("hyle/fonts/HyleGroteskClassic-$w.ttf")
            assertTrue("$w not on classpath", s != null)
            s!!.close()
        }
    }
}
