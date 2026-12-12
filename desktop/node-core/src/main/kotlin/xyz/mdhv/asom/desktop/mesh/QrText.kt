package xyz.mdhv.asom.desktop.mesh

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * A QR code as UTF-8 half blocks: two module rows per text line, a two-module quiet zone around it. The art is drawn BLACK ON WHITE with explicit ANSI colours (`ESC[30;47m ... ESC[0m`
 * on every line), so a dark terminal theme does not turn it into a light-on-dark (inverted) code that some scanners refuse. `QrTextTest` rasterises this very text and decodes it with zxing.
 * The pairing link is printed beside it as the text alternative for a terminal that ignores colours.
 */
object QrText {
    const val INK = "\u001b[30;47m"
    const val RESET = "\u001b[0m"

    /** The dark modules of the code (one quiet-zone module around it), row by row: what the Compose Devices screen draws. */
    fun modules(text: String): List<BooleanArray> {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 2))
        return List(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
    }

    fun render(text: String): String {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 2))
        val sb = StringBuilder()
        var y = 0
        while (y < m.height) {
            sb.append(INK)
            for (x in 0 until m.width) {
                val top = m.get(x, y)
                val bottom = y + 1 < m.height && m.get(x, y + 1)
                sb.append(
                    when {
                        top && bottom -> '█'
                        top -> '▀'
                        bottom -> '▄'
                        else -> ' '
                    },
                )
            }
            sb.append(RESET).append('\n')
            y += 2
        }
        return sb.toString()
    }
}
