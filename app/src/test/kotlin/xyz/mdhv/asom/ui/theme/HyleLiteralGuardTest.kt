package xyz.mdhv.asom.ui.theme

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Static guard for the Hyle token seam (owner directive: Hyle everywhere in the UI).
 *
 * Reads the UI source text only (no Compose, no Android, no classpath tricks), and
 * fails when a page file directly in `xyz/mdhv/asom/ui/` bypasses [AsomTokens]:
 *  - any `.dp` / `.sp` / `.em` unit use (numeric or not) or an import of those units;
 *  - `Color(`, `Color.<Name>`, `0x...` literals;
 *  - shapes, font weights/sizes/tracking and animation durations written inline;
 *  - a direct import of Hyle (pages go through the seam, never around it);
 *  - an inline state glyph (the §1.6 glyph set lives in [AsomTokens.StateGlyph]).
 * Comments are stripped before scanning, so prose may still mention "16dp".
 *
 * The theme directory itself must stay literal-free for colour: no hex literal at all
 * (colours only via HyleTokens).
 */
class HyleLiteralGuardTest {

    private val uiDir: File = listOf("src/main/kotlin/xyz/mdhv/asom/ui", "app/src/main/kotlin/xyz/mdhv/asom/ui")
        .map(::File).firstOrNull { it.isDirectory }
        ?: fail("cannot find the ui source directory from ${File(".").absoluteFile}")

    private val glyphs = "●○◐◑✕▲■⚠⦿✓✔✗◆◇★☆"

    private data class Rule(val name: String, val regex: Regex)

    private val pageRules = listOf(
        Rule("dp/sp/em unit", Regex("""\.(dp|sp|em)\b""")),
        Rule("unit import", Regex("""import\s+androidx\.compose\.ui\.unit\.(dp|sp|em)\b""")),
        Rule("Color( literal", Regex("""\bColor\s*\(""")),
        Rule("Color.<Named>", Regex("""\bColor\.[A-Z]\w*""")),
        Rule("hex literal", Regex("""\b0[xX][0-9A-Fa-f_]+""")),
        Rule("inline shape", Regex("""\b(RoundedCornerShape|CircleShape|CutCornerShape|RectangleShape)\b""")),
        Rule("inline font size/weight/tracking", Regex("""\b(fontSize|fontWeight|FontWeight|letterSpacing|lineHeight|fontFamily)\b""")),
        Rule("inline animation duration", Regex("""\b(durationMillis|tween\s*\(|delayMillis)\b""")),
        Rule("direct Hyle import", Regex("""import\s+com\.asystemofcells\.hyle""")),
        Rule("inline state glyph", Regex("[" + glyphs + "]")),
    )

    private fun stripComments(src: String): String {
        val noBlock = Regex("""/\*[\s\S]*?\*/""").replace(src) { m -> m.value.filter { it == '\n' } }
        return noBlock.lines().joinToString("\n") { line ->
            // Drop `// ...` tails that are not inside a string literal.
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

    /** Violations as `file:line: rule: text`, for the given source map. */
    private fun violations(files: Map<String, String>, rules: List<Rule>): List<String> =
        files.flatMap { (name, text) ->
            stripComments(text).lines().flatMapIndexed { idx, line ->
                rules.filter { it.regex.containsMatchIn(line) }
                    .map { "$name:${idx + 1}: ${it.name}: ${line.trim()}" }
            }
        }

    private fun pageSources(): Map<String, String> =
        uiDir.listFiles { f -> f.isFile && f.extension == "kt" }!!.sortedBy { it.name }
            .associate { it.name to it.readText() }

    @Test
    fun pagesFindTheirSources() {
        val names = pageSources().keys
        assertTrue(names.size >= 7, "expected the seven page files, found $names")
    }

    @Test
    fun pagesContainNoLiteralThatBypassesTheHyleSeam() {
        val found = violations(pageSources(), pageRules)
        assertTrue(found.isEmpty(), "UI pages must take every colour/size/shape/duration/glyph from AsomTokens (Hyle):\n" + found.joinToString("\n"))
    }

    @Test
    fun themeCarriesNoHexLiteral() {
        val theme = File(uiDir, "theme").listFiles { f -> f.isFile && f.extension == "kt" }!!
            .associate { "theme/${it.name}" to it.readText() }
        val hex = listOf(Rule("hex literal", Regex("""\b0[xX][0-9A-Fa-f_]+""")))
        val found = violations(theme, hex)
        assertTrue(found.isEmpty(), "theme/ must take colours from HyleTokens, never a hex literal:\n" + found.joinToString("\n"))
    }

    // ---- Provenance / meaning guards (S1) ----

    /** Root of the main Kotlin sources (.../src/main/kotlin). */
    private val kotlinRoot: File = uiDir.parentFile.parentFile.parentFile.parentFile

    private fun allMainSources(): Map<String, String> =
        kotlinRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && !it.invariantSeparatorsPath.contains("com/asystemofcells/hyle/tokens/") }
            .sortedBy { it.path }
            .associate { it.relativeTo(kotlinRoot).invariantSeparatorsPath to it.readText() }

    private val provenanceConstants = Rule("violet/cloud token", Regex("""colorPaletteAccentViolet|colorPaletteProvenanceCloud"""))
    private val provenanceHex = Rule("violet/cloud hex", Regex("""8E7BFF|35E0FF""", RegexOption.IGNORE_CASE))
    private val forbiddenMeaning = Rule(
        "danger/success/native/smog token",
        Regex("""colorFeedback(Danger|Success)|colorPaletteProvenanceNative|colorPaletteMaterialSmog"""),
    )

    /** Violations of [rule] in every file whose path does not end with one of [allowed]. */
    private fun outside(rule: Rule, allowed: Set<String>, files: Map<String, String>): List<String> =
        violations(files.filterKeys { k -> allowed.none { k.endsWith(it) } }, listOf(rule))

    @Test
    fun accentVioletAndProvenanceCloudAreReferencedOnlyByTheBadgeAndTheSeam() {
        // ProvenanceBadge.kt is the one composable that reads the two tokens. HyleSeam.kt is the
        // pre-existing seam binding (violet/cyan semantic pair for the whole app, guarded by
        // HyleSeamTest); no other file may name either constant or its hex value.
        val allowed = setOf("ui/theme/ProvenanceBadge.kt", "ui/theme/HyleSeam.kt")
        val sources = allMainSources()
        val found = outside(provenanceConstants, allowed, sources) + outside(provenanceHex, allowed, sources)
        assertTrue(found.isEmpty(), "only ProvenanceBadge (and the HyleSeam binding) may reference violet/cloud:\n" + found.joinToString("\n"))
        assertTrue(sources.getValue("xyz/mdhv/asom/ui/theme/ProvenanceBadge.kt").contains("colorPaletteProvenanceCloud"))
    }

    @Test
    fun dangerSuccessNativeAndSmogAreNeverBoundOutsideTheForbiddenList() {
        // HyleSeam.kt names them once, in ForbiddenRedGreen (the ban list HyleSeamTest enforces).
        val found = outside(forbiddenMeaning, setOf("ui/theme/HyleSeam.kt"), allMainSources())
        assertTrue(found.isEmpty(), "red/green/native/smog tokens must never be bound (1.6):\n" + found.joinToString("\n"))
    }

    @Test
    fun badgeAlwaysDrawsAGlyphAndALabel() {
        val src = stripComments(allMainSources().getValue("xyz/mdhv/asom/ui/theme/ProvenanceBadge.kt"))
        assertTrue(src.contains("kind.glyph") && src.contains("kind.label"))
        assertEquals(setOf("●", "◆", "■"), ProvenanceKind.values().map { it.glyph }.toSet())
        assertEquals(listOf("this device", "peer", "cloud"), ProvenanceKind.values().map { it.label })
    }

    @Test
    fun guardFlagsAStrayVioletOrCloudReference() {
        val bad = mapOf("ui/Other.kt" to "val c = HyleTokens.Color.colorPaletteAccentViolet", "ui/Two.kt" to "val h = 0xFF35E0FFL")
        assertTrue(outside(provenanceConstants, setOf("ProvenanceBadge.kt"), bad).isNotEmpty())
        assertTrue(outside(provenanceHex, setOf("ProvenanceBadge.kt"), bad).isNotEmpty())
        assertTrue(outside(forbiddenMeaning, setOf("HyleSeam.kt"), mapOf("ui/X.kt" to "x = colorFeedbackDanger")).isNotEmpty())
    }

    @Test
    fun newScreensAndTheShellAreCoveredByThePageScan() {
        val names = pageSources().keys
        for (n in listOf("AsomShell.kt", "DevicesScreen.kt", "BenchScreen.kt", "AboutScreen.kt")) {
            assertTrue(n in names, "page scan must cover $n, found $names")
        }
    }

    // ---- Self-tests: the scanner really does flag each kind of bypass ----

    @Test
    fun scannerFlagsEachBypassKind() {
        val bad = listOf(
            "Modifier.padding(16.dp)",
            "val gap = x.dp",
            "import androidx.compose.ui.unit.dp",
            "Text(\"a\", fontSize = 14.sp)",
            "Text(\"a\", color = Color(0xFF112233))",
            "Text(\"a\", color = Color.Red)",
            "val c = 0xFF8E7BFFL",
            "Card(shape = RoundedCornerShape(8.dp))",
            "animateFloatAsState(1f, tween(durationMillis = 300))",
            "import com.asystemofcells.hyle.tokens.HyleTokens",
            "Text(\"▲ cloud\")",
        )
        for (line in bad) {
            assertTrue(violations(mapOf("x.kt" to line), pageRules).isNotEmpty(), "scanner missed: $line")
        }
    }

    @Test
    fun scannerIgnoresCommentsAndSeamUse() {
        val ok = """
            // padding was 16.dp and ▲ before the seam
            /* Color(0xFF000000) in a block comment */
            Modifier.padding(AsomTokens.Space.S4)
            Text("${'$'}{AsomTokens.StateGlyph.CLOUD} cloud", color = AsomTokens.Cyan)
        """.trimIndent()
        assertTrue(violations(mapOf("x.kt" to ok), pageRules).isEmpty())
    }
}
