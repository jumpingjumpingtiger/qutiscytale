package expo.modules.chatthread

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap

/** One instance per analysis thread. QR finder patterns handle orientation.
 * PlanarYUVLuminanceSource cannot rotate, but accepts padded CameraX rows. */
internal class QrFrameDecoder {
  private val reader = MultiFormatReader().apply {
    val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
    hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
    hints[DecodeHintType.TRY_HARDER] = true
    setHints(hints)
  }

  fun decode(bytes: ByteArray, stride: Int, width: Int, height: Int): String? {
    val source = PlanarYUVLuminanceSource(bytes, stride, height, 0, 0, width, height, false)
    return try {
      reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text?.takeIf { it.isNotBlank() }
    } catch (_: com.google.zxing.ReaderException) {
      null
    } finally {
      reader.reset()
    }
  }
}
