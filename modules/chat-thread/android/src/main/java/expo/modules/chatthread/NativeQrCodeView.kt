package expo.modules.chatthread

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.FrameLayout
import android.view.Gravity
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView

/** QR rasterization runs off the UI thread; only the current payload is retained in memory. */
class NativeQrCodeView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true
  private val image = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.WHITE); contentDescription = "QR code" }
  private var avatar = 0
  private val logo = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = GONE; setBackgroundColor(Color.WHITE); setPadding(5, 5, 5, 5) }
  private var value = ""
  private var generation = 0
  private var cachedValue = ""
  private var cachedAvatar = 0
  private var cachedBitmap: Bitmap? = null
  init { addView(FrameLayout(context).apply { addView(image, FrameLayout.LayoutParams(-1, -1)); addView(logo, FrameLayout.LayoutParams(1, 1, Gravity.CENTER)) }, ViewGroup.LayoutParams(-1, -1)) }
  fun setAvatar(next: Int?) {
    val id = next?.takeIf { it in 1..3 } ?: 0
    if (id == avatar) return
    avatar = id; logo.visibility = if (id == 0) GONE else VISIBLE
    if (id != 0) logo.setImageBitmap(AvatarBitmapCache.get(resources, id)) else logo.setImageDrawable(null)
    val current = value; value = ""; setValue(current)
  }
  override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
    super.onSizeChanged(w, h, oldw, oldh)
    val size = (minOf(w, h) * .22f).toInt()
    logo.layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
  }
  fun setValue(next: String?) {
    val payload = next.orEmpty()
    if (payload == value) return
    value = payload; val token = ++generation; image.setImageDrawable(null)
    if (payload.isBlank()) { cachedValue = ""; cachedBitmap = null; return }
    if (cachedValue == payload && cachedAvatar == avatar && cachedBitmap != null) { image.setImageBitmap(cachedBitmap); return }
    val requestedAvatar = avatar
    val correction = if (avatar > 0) ErrorCorrectionLevel.H else ErrorCorrectionLevel.M
    NativeChatExecutors.media.execute {
      val bitmap = runCatching {
        NativeQrEncoder.bitmap(payload, correction == ErrorCorrectionLevel.H)
      }.getOrNull()
      post { if (token == generation) { cachedValue = payload; cachedAvatar = requestedAvatar; cachedBitmap = bitmap; image.setImageBitmap(bitmap); image.contentDescription = if (bitmap == null) "Could not display QR code" else "QR code" } else bitmap?.recycle() }
    }
  }
  override fun onDetachedFromWindow() { generation++; image.setImageDrawable(null); super.onDetachedFromWindow() }
  override fun onAttachedToWindow() { super.onAttachedToWindow(); val current = value; value = ""; setValue(current) }
}
