package xyz.mdhv.asom.mesh.android

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/**
 * QR encode and decode on zxing-core alone (no ML Kit, no GMS). The pairing QR text is the exact string of `MeshNode.openPairingWindow().qr`; nothing here
 * invents or alters it. Decoding reads an 8-bit luminance (Y) plane, which is what CameraX's `ImageAnalysis` YUV_420_888 hands over.
 */
object QrCodes {
    /** The module grid of [text] (true = dark). Error correction L keeps the code small and scannable; the quiet zone is added by the drawer. */
    fun encode(text: String): Array<BooleanArray> {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 0, EncodeHintType.CHARACTER_SET to "UTF-8"))
        return Array(m.height) { y -> BooleanArray(m.width) { x -> m.get(x, y) } }
    }

    /** The text of a QR code in the Y plane, or null when there is none in this frame. [rowStride] is the plane's row stride in bytes. */
    fun decode(y: ByteArray, width: Int, height: Int, rowStride: Int = width): String? {
        val data = if (rowStride == width) y else ByteArray(width * height).also { out -> for (r in 0 until height) System.arraycopy(y, r * rowStride, out, r * width, width) }
        val src = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
        return try {
            MultiFormatReader().decode(BinaryBitmap(HybridBinarizer(src)), mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE), DecodeHintType.TRY_HARDER to true)).text
        } catch (_: NotFoundException) {
            null
        } catch (_: com.google.zxing.ReaderException) {
            null
        }
    }
}
