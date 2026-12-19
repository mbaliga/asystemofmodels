package xyz.mdhv.asom.desktop.mesh

import com.google.zxing.BinaryBitmap
import com.google.zxing.LuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The terminal QR is scannable: the printed text is turned back into pixels and decoded by zxing (a second reader of our own output; a phone camera was not used). */
class QrTextTest {
    /** Reads the art as a terminal draws it with INK on (dark = black ink, a space = the white background) and returns a luminance image, 2x2 pixels per module (zxing's own detector mis-aligns some perfectly crisp synthetic images at larger scales; a camera never sees one). */
    private fun raster(art: String, scale: Int = 2): LuminanceSource {
        val lines = art.lines().filter { it.isNotEmpty() }.map { it.removePrefix(QrText.INK).removeSuffix(QrText.RESET) }
        val w = lines.maxOf { it.length }
        val rows = ArrayList<BooleanArray>()   // true = dark module
        for (l in lines) {
            val top = BooleanArray(w); val bottom = BooleanArray(w)
            l.forEachIndexed { x, c -> when (c) { '█' -> { top[x] = true; bottom[x] = true }; '▀' -> top[x] = true; '▄' -> bottom[x] = true; else -> {} } }
            rows += top; rows += bottom
        }
        val pw = w * scale; val ph = rows.size * scale
        val px = ByteArray(pw * ph) { i -> if (rows[(i / pw) / scale][(i % pw) / scale]) 0 else 0xFF.toByte() }
        return object : LuminanceSource(pw, ph) {
            override fun getRow(y: Int, row: ByteArray?): ByteArray = (row ?: ByteArray(pw)).also { System.arraycopy(px, y * pw, it, 0, pw) }
            override fun getMatrix(): ByteArray = px
            override fun isCropSupported() = false
        }
    }

    @Test
    fun `the printed art decodes back to the link, for short and long links`() {
        for (n in listOf(20, 120, 300)) {
            val link = "asom-pair:" + (0 until n).joinToString("") { ((it * 7) % 36).toString(36) }
            val art = QrText.render(link)
            val mods = QrText.modules(link)
            val lines = art.lines().filter { it.isNotEmpty() }.map { it.removePrefix(QrText.INK).removeSuffix(QrText.RESET) }
            assertEquals((mods.size + 1) / 2, lines.size, "text lines")
            assertEquals(mods[0].size, lines[0].length, "text width")
            for (y in mods.indices) for (x in mods[0].indices) {
                val c = lines[y / 2][x]
                val dark = if (y % 2 == 0) c == '█' || c == '▀' else c == '█' || c == '▄'
                assertEquals(mods[y][x], dark, "module $x,$y")
            }
            val decoded = try { QRCodeReader().decode(BinaryBitmap(HybridBinarizer(raster(art)))).text } catch (e: Exception) { error("n=$n: $e") }
            assertEquals(link, decoded, "link of $n characters")
        }
    }

    @Test
    fun `every line carries its own colours so a dark theme cannot invert the code`() {
        val art = QrText.render("asom-pair:ABC")
        val lines = art.lines().filter { it.isNotEmpty() }
        assertTrue(lines.size >= 10)
        assertTrue(lines.all { it.startsWith(QrText.INK) && it.endsWith(QrText.RESET) })
    }
}
