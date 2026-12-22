package xyz.mdhv.asom.mesh

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Source-level laws of the S3 core: pure JVM, and no locate code anywhere (OD-S3-3, T18). */
class SourceLawTest {
    private val root = File(System.getProperty("asom.repoRoot") ?: error("asom.repoRoot is not set"))

    private fun sources(vararg dirs: String): List<File> = dirs.flatMap { d ->
        File(root, d).walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
    }

    private val mainAndFixtures = arrayOf(
        "core/contract/src/main", "core/manifest/src/main", "core/manifest/src/testFixtures", "core/mesh/src/main", "core/mesh/src/testFixtures",
    )

    @Test
    fun `no android or native import exists in core contract, manifest or mesh`() {
        val files = sources(*mainAndFixtures, "core/mesh/src/test", "core/manifest/src/test", "core/contract/src/test")
        assertTrue(files.size > 100, "the scan read ${files.size} files")
        val bad = files.filter { it.name != "SourceLawTest.kt" }.filter { f -> f.readLines().any { it.trimStart().startsWith("import android.") || it.trimStart().startsWith("import com.android.") || it.contains("System.loadLibrary") } }
        assertEquals(emptyList(), bad.map { it.path })
    }

    @Test
    fun `no locate code exists - no locKey, MdnsLite, LOCATE kind or multicast socket`() {
        val files = sources(*mainAndFixtures)
        val identifiers = Regex("""\b(locKey|MdnsLite|LOCATE|MulticastSocket|JmDNS|NsdManager)\b""")
        val hits = ArrayList<String>()
        for (f in files) f.readLines().forEachIndexed { i, line ->
            val code = line.substringBefore("//").trim()
            val inComment = code.isEmpty() || code.startsWith("*") || code.startsWith("/*")
            if (!inComment && identifiers.containsMatchIn(code)) hits += "${f.name}:${i + 1}"
            // locSeed may be named only in a comment that says it is withdrawn
            // (the W04 fixture's negative law check names it inside a string literal: that is a check that it is ABSENT from the wire)
            if (!inComment && !f.path.contains("testFixtures") && code.contains("locSeed")) hits += "${f.name}:${i + 1} locSeed"
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun `no analytics, telemetry or crash-reporting dependency is declared`() {
        val build = listOf("core/contract/build.gradle.kts", "core/manifest/build.gradle.kts", "core/mesh/build.gradle.kts").joinToString("\n") { File(root, it).readText() }
        for (banned in listOf("firebase", "gms", "play-services", "crashlytics", "sentry", "analytics", "bugsnag")) {
            assertTrue(!build.lowercase().contains(banned), "banned dependency name '$banned'")
        }
    }
}
