package xyz.mdhv.asom.desktop.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HyleLiteralGuardTest {
    private val own = Support.kotlinMainFiles().filterNot { Support.isVendored(it) }

    @Test fun thereAreSourcesToScan() = assertTrue(own.size >= 5)

    @Test fun noColourLiteralOutsideTheVendoredTokens() {
        val literal = Regex("""0x[Ff][Ff][0-9A-Fa-f]{6}|Color\(\s*0x""")
        val bad = own.filter { literal.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(emptyList<String>(), bad)
    }

    @Test fun noDpOrSpLiteralOutsideTheSeam() {
        val lit = Regex("""\b\d+(\.\d+)?\.(dp|sp)\b""")
        val bad = own.filter { it.name != "HyleSeam.kt" && lit.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(emptyList<String>(), bad)
    }

    @Test fun violetAndCloudAreBoundOnlyInTheSeamAndUsedOnlyByTheBadge() {
        val tokenNames = Regex("""colorPaletteAccentViolet|colorPaletteProvenanceCloud""")
        val tokenUsers = own.filter { tokenNames.containsMatchIn(it.readText()) }.map { it.name }
        assertEquals(listOf("HyleSeam.kt"), tokenUsers)
        val seamNames = Regex("""provenanceViolet|provenanceCyan""")
        val seamUsers = own.filter { seamNames.containsMatchIn(it.readText()) }.map { it.name }.sorted()
        assertEquals(listOf("HyleSeam.kt", "ProvenanceBadge.kt"), seamUsers)
    }

    @Test fun noRedOrGreenTokenIsBound() {
        val forbidden = Regex("""(?i)signalDanger|signalSuccess|provenanceNative|materialSmog|feedbackDanger|feedbackSuccess""")
        val bad = own.filter { f ->
            f.readLines().any { l -> forbidden.containsMatchIn(l) && !l.trimStart().startsWith("//") && !l.trimStart().startsWith("*") }
        }.map { it.name }
        assertEquals(emptyList<String>(), bad)
    }
}
