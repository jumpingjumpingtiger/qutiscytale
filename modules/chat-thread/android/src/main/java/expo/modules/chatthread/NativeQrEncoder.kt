package expo.modules.chatthread

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

internal object NativeQrEncoder {
  fun bitmap(payload: String, withLogo: Boolean = false): Bitmap {
    val correction = if (withLogo) ErrorCorrectionLevel.H else ErrorCorrectionLevel.M
    val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 768, 768, mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to correction))
    val pixels = IntArray(matrix.width * matrix.height) { i -> if (matrix[i % matrix.width, i / matrix.width]) Color.BLACK else Color.WHITE }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
  }
}
