package xyz.mdhv.asom.wear.ui.theme

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Static guard for the watch seam. Page files directly in `xyz/mdhv/asom/wear/ui/` must take
 * every colour/size/shape/glyph from the seam, and the violet / provenance-cloud tokens may be
 * named ONLY by ProvenanceBadge.kt (not even by the seam). Danger/success/native/smog tokens
 * may not be named anywhere in wear main sources outside the vendored HyleTokens.kt.
 */
class WearLiteralGuardTest {
    private val uiDir: File = listOf("src/main/kotlin/xyz/mdhv/asom/wear/ui", "wear/src/main/kotlin/xyz/mdhv/asom/wear/ui")
        .map(::File).firstOrNull { it.isDirectory }
        ?: fail("cannot find the wear ui source directory from ${File(".").absoluteFile}")

    private val glyphs = "●○◐◑✕▲■⚠⦿✓✔✗◆◇★☆"

    private data class Rule(val name: String, val regex: Regex)

    private val pageRules = listOf(
        Rule("dp/sp/em unit", Regex("""\.(dp|sp|em)\b""")),
        Rule("unit import", Regex("""import\s+androidx\.compose\.ui\.unit\.(dp|sp|em)\b""")),
        Rule("Color( literal", Regex("""\bColor\s*\(""")),
        Rule("Color.<Named>", Regex("""\bColor\.[A-Z]\w*""")),
        Rule("hex literal", Regex("""\b0[xX][0-9A-Fa-f_]+""")),
        Rule("inline shape", Regex("""\b(RoundedCornerShape|CircleShape|CutCornerShape|RectangleShape)\b""")),
        Rule("inline font size/weight", Regex("""\b(fontSize|fontWeight|FontWeight|letterSpacing|lineHeight|fontFamily)\b""")),
        Rule("direct Hyle import", Regex("""import\s+com\.asystemofcells\.hyle""")),
        Rule("inline state glyph", Regex("[" + glyphs + "]")),
    )

    private val provenanceTokens = Rule("violet/cloud token", Regex("""colorPaletteAccentViolet|colorPaletteProvenanceCloud|8E7BFF|35E0FF""", RegexOption.IGNORE_CASE))
    private val forbiddenTokens = Rule(
        "danger/success/native/smog token",
        Regex("""colorFeedback(Danger|Success)|colorPaletteProvenanceNative|colorPaletteMaterialSmog"""),
    )

    private fun stripComments(src: String): String {
        val noBlock = Regex("""/\*[\s\S]*?\*/""").replace(src) { m -> m.value.filter { it == '\n' } }
        return noBlock.lines().joinToString("\n") { line ->
            var inStr = false
            var i = 0
            var cut = line.length
            while (i < line.length) {
                val c = line[i]
                if (c == '\\' && inStr) { i += 2; continue }
                if (c == '"') inStr = !inStr
                if (!inStr && c == '/' && i + 1 < line.length && line[i + 1] == '/') { cut = i; break }
                i++
            }
            line.substring(0, cut)
        }
    }

    private fun violations(files: Map<String, String>, rules: List<Rule>): List<String> =
        files.flatMap { (name, text) ->
            stripComments(text).lines().flatMapIndexed { idx, line ->
                rules.filter { it.regex.containsMatchIn(line) }.map { "$name:${idx + 1}: ${it.name}: ${line.trim()}" }
            }
        }

    private fun kt(dir: File): Map<String, String> =
        dir.listFiles { f -> f.isFile && f.extension == "kt" }!!.sortedBy { it.name }.associate { it.name to it.readText() }

    private val kotlinRoot: File = uiDir.parentFile.parentFile.parentFile.parentFile.parentFile

    private fun allMainSources(): Map<String, String> =
        kotlinRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && !it.invariantSeparatorsPath.contains("com/asystemofcells/hyle/") }
            .sortedBy { it.path }
            .associate { it.relativeTo(kotlinRoot).invariantSeparatorsPath to it.readText() }

    @Test
    fun pagesFindTheirSources() {
        assertTrue(kt(uiDir).containsKey("WearApp.kt"), "expected WearApp.kt among ${kt(uiDir).keys}")
    }

    @Test
    fun pagesContainNoLiteralThatBypassesTheSeam() {
        val found = violations(kt(uiDir), pageRules)
        assertTrue(found.isEmpty(), "wear pages must take values from the seam:\n" + found.joinToString("\n"))
    }

    @Test
    fun themeCarriesNoHexLiteral() {
        val theme = kt(File(uiDir, "theme")).mapKeys { "theme/${it.key}" }
        val found = violations(theme, listOf(Rule("hex literal", Regex("""\b0[xX][0-9A-Fa-f_]+"""))))
        assertTrue(found.isEmpty(), "theme/ must take colours from HyleTokens:\n" + found.joinToString("\n"))
    }

    @Test
    fun violetAndProvenanceCloudAreNamedOnlyByTheBadge() {
        val others = allMainSources().filterKeys { !it.endsWith("ui/theme/ProvenanceBadge.kt") }
        val found = violations(others, listOf(provenanceTokens))
        assertTrue(found.isEmpty(), "only ProvenanceBadge may reference violet/cloud:\n" + found.joinToString("\n"))
        assertTrue(allMainSources().keys.any { it.endsWith("ui/theme/ProvenanceBadge.kt") })
    }

    @Test
    fun dangerSuccessNativeAndSmogAreNeverNamed() {
        val found = violations(allMainSources(), listOf(forbiddenTokens))
        assertTrue(found.isEmpty(), "red/green/native/smog tokens must never be bound:\n" + found.joinToString("\n"))
    }

    @Test
    fun scannerFlagsEachBypassKind() {
        val bad = listOf(
            "Modifier.padding(16.dp)",
            "Text(\"a\", color = Color(0xFF112233))",
            "val c = 0xFF8E7BFFL",
            "import com.asystemofcells.hyle.tokens.HyleTokens",
            "Text(\"■ cloud\")",
        )
        for (line in bad) assertTrue(violations(mapOf("x.kt" to line), pageRules).isNotEmpty(), "scanner missed: $line")
        assertTrue(violations(mapOf("x.kt" to "x = HyleTokens.Color.colorPaletteAccentViolet"), listOf(provenanceTokens)).isNotEmpty())
        assertTrue(violations(mapOf("x.kt" to "x = colorFeedbackSuccess"), listOf(forbiddenTokens)).isNotEmpty())
    }
}
