package xyz.mdhv.asom.ut

import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * The pairing QR as a PNG (zxing-core builds the module matrix; the PNG is written here, so no image library and no AWT is needed on the phone). The text is the exact
 * `asom-pair` URI the core produced; the PNG goes to the UI as base64 inside `pair.window{png}`. Light modules are white, dark modules black, with a 4-module quiet zone,
 * each module [SCALE] pixels. Colour carries no meaning here (a QR is read by a camera).
 */
object QrPng {
    private const val SCALE = 6
    private const val QUIET = 4

    fun matrix(text: String): Array<BooleanArray> {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0))
        return Array(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
    }

    fun png(text: String): ByteArray {
        val modules = matrix(text)
        val n = modules.size
        val size = (n + 2 * QUIET) * SCALE
        val raw = ByteArrayOutputStream()
        for (py in 0 until size) {
            raw.write(0) // filter: none
            val my = py / SCALE - QUIET
            for (px in 0 until size) {
                val mx = px / SCALE - QUIET
                val dark = my in 0 until n && mx in 0 until n && modules[my][mx]
                raw.write(if (dark) 0 else 255)
            }
        }
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
        val ihdr = ByteArrayOutputStream().apply {
            writeInt(size); writeInt(size); write(8); write(0); write(0); write(0); write(0) // 8-bit greyscale
        }.toByteArray()
        chunk(out, "IHDR", ihdr)
        val deflater = Deflater(9)
        val z = ByteArrayOutputStream()
        deflater.setInput(raw.toByteArray())
        deflater.finish()
        val buf = ByteArray(8192)
        while (!deflater.finished()) z.write(buf, 0, deflater.deflate(buf))
        deflater.end()
        chunk(out, "IDAT", z.toByteArray())
        chunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    fun base64(text: String): String = Base64.getEncoder().encodeToString(png(text))

    private fun ByteArrayOutputStream.writeInt(v: Int) {
        write(v ushr 24); write(v ushr 16); write(v ushr 8); write(v)
    }

    private fun chunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        out.writeInt(data.size)
        val body = type.toByteArray(Charsets.US_ASCII) + data
        out.write(body)
        out.writeInt(CRC32().also { it.update(body) }.value.toInt())
    }
}
