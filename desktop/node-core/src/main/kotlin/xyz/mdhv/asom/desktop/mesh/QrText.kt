package xyz.mdhv.asom.desktop.mesh

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** A QR code as UTF-8 half blocks: two module rows per text line, one quiet-zone module around it. Dark modules are drawn as filled blocks on any background colour scheme. */
object QrText {
    /** The dark modules of the code (one quiet-zone module around it), row by row: what the Compose Devices screen draws. */
    fun modules(text: String): List<BooleanArray> {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 1))
        return List(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
    }

    fun render(text: String): String {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 1))
        val sb = StringBuilder()
        var y = 0
        while (y < m.height) {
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
            sb.append('\n')
            y += 2
        }
        return sb.toString()
    }
}
