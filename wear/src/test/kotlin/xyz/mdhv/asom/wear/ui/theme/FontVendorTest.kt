package xyz.mdhv.asom.wear.ui.theme

import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Hashes every file listed in wear/HYLE_VENDOR.json from the source tree and compares with the
 * lock fragment (the fonts, LICENSE-NOTE.txt, HyleTokens.kt and Argb.kt). Pure JVM.
 */
class FontVendorTest {
    private val moduleDir: File = listOf(File("."), File("wear")).firstOrNull { File(it, "HYLE_VENDOR.json").isFile }
        ?: fail("cannot find HYLE_VENDOR.json from ${File(".").absoluteFile}")
    private val repoRoot: File = moduleDir.absoluteFile.normalize().parentFile

    private fun sha256(f: File): String =
        MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private val fragment: String = File(moduleDir, "HYLE_VENDOR.json").readText()

    private data class Entry(val dest: String, val sha256: String, val mode: String)

    private fun entries(): List<Entry> =
        Regex(""""dest":\s*"([^"]+)",\s*"source":\s*"([^"]+)",\s*"sha256":\s*"([0-9a-f]{64})",\s*"mode":\s*"([a-z]+)"""")
            .findAll(fragment).map { Entry(it.groupValues[1], it.groupValues[3], it.groupValues[4]) }.toList()

    @Test
    fun fragmentHasTheExpectedSchemaAndCommit() {
        assertTrue(fragment.contains(""""schema": "asom.hyle-vendor/1""""))
        assertTrue(fragment.contains(""""hyleCommit": "f2d9d474823500ae77378858d1786e1fa13b3df7""""))
    }

    @Test
    fun fragmentListsTokensArgbFourFontsAndLicenceNote() {
        val dests = entries().map { it.dest.substringAfterLast('/') }.toSet()
        val expected = setOf(
            "HyleTokens.kt", "Argb.kt", "LICENSE-NOTE.txt",
            "HyleGroteskClassic-Regular.ttf", "HyleGroteskClassic-Medium.ttf",
            "HyleGroteskClassic-Bold.ttf", "HyleGroteskClassic-Light.ttf",
        )
        assertEquals(expected, dests)
        assertEquals("extracted", entries().single { it.dest.endsWith("Argb.kt") }.mode)
    }

    @Test
    fun everyListedFileMatchesItsRecordedHash() {
        val list = entries()
        assertEquals(7, list.size)
        for (e in list) {
            val f = File(repoRoot, e.dest)
            assertTrue(f.isFile, "missing vendored file ${e.dest}")
            assertEquals(e.sha256, sha256(f), "hash drift in ${e.dest}")
        }
    }

    @Test
    fun fontsMatchTheHashesFixedByTheProgramBrief() {
        val want = mapOf(
            "HyleGroteskClassic-Regular.ttf" to "c66d10a76acbd0f50eee5be949ca777899dca616d95328d9e5d6cce42376f9b3",
            "HyleGroteskClassic-Medium.ttf" to "9e63eb144d84627bf2802a46622b46bf400a5140eb99b2a4b5e57d3bcd0b5416",
            "HyleGroteskClassic-Bold.ttf" to "04bbf3c8520be3fdb9ea5b49744d149fed14912ee0ffc76c4440b76e7e936957",
            "HyleGroteskClassic-Light.ttf" to "371c55a104fe4de1399b2cc9866fd4cbba0db46442380809985ef72a7de10c3c",
            "LICENSE-NOTE.txt" to "f95a480c7a2b3bba897e6885937c649719bc437e383def6ccdda1356edb99020",
        )
        for ((name, hash) in want) {
            assertEquals(hash, sha256(File(moduleDir, "src/main/assets/fonts/hyle/$name")), name)
        }
        assertEquals(
            "15c5b6d933ee7cba95887f369c811cf4e546deb1d81b38b42b82643669fea9f0",
            sha256(File(moduleDir, "src/main/kotlin/com/asystemofcells/hyle/tokens/HyleTokens.kt")),
        )
    }
}
