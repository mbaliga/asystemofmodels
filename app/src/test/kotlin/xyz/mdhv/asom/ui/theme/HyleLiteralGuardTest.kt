package xyz.mdhv.asom.ui.theme

import java.io.File
import kotlin.test.Test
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
