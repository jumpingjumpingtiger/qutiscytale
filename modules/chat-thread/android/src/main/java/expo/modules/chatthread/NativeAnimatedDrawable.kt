package expo.modules.chatthread

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Movie
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.RequiresApi

/** Shared native GIF/WebP decoder. API 24–27 uses Movie for bounded GIFs. */
internal object NativeAnimatedDrawable {
  fun decode(context: Context, uri: String, fileName: String): Drawable? {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    if (extension !in setOf("gif", "webp")) return null
    if (android.os.Build.VERSION.SDK_INT >= 28) return decodeWithImageDecoder(context, uri)
    if (extension != "gif") return null
    return decodeGifMovie(context, uri)
  }

  @RequiresApi(28)
  private fun decodeWithImageDecoder(context: Context, rawUri: String): Drawable? = runCatching {
    val uri = Uri.parse(rawUri)
    val source = android.graphics.ImageDecoder.createSource(context.contentResolver, uri)
    android.graphics.ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
      require(info.isAnimated) { "Static image uses the bitmap cache" }
      val longest = maxOf(info.size.width, info.size.height)
      if (longest > 2048) decoder.setTargetSampleSize((longest + 2047) / 2048)
    }.takeIf { it is Animatable }
  }.getOrNull()

  private fun decodeGifMovie(context: Context, rawUri: String): Drawable? = runCatching {
    val uri = Uri.parse(rawUri)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val width = bounds.outWidth
    val height = bounds.outHeight
    // Android's legacy Movie API decodes full frames without sampling.
    if (width <= 0 || height <= 0 || width > 8192 || height > 8192 || width.toLong() * height > 16_777_216L) return null
    val movie = context.contentResolver.openInputStream(uri)?.use { Movie.decodeStream(it) } ?: return null
    if (movie.width() <= 0 || movie.height() <= 0) return null
    MovieDrawable(movie)
  }.getOrNull()

  private class MovieDrawable(private val movie: Movie) : Drawable(), Animatable, Runnable {
    private var started = false
    private var startedAt = 0L
    private val duration get() = movie.duration().coerceAtLeast(100)

    override fun draw(canvas: Canvas) {
      val frame = bounds
      if (frame.isEmpty || movie.width() <= 0 || movie.height() <= 0) return
      if (started) movie.setTime(((SystemClock.uptimeMillis() - startedAt) % duration).toInt())
      val save = canvas.save()
      canvas.translate(frame.left.toFloat(), frame.top.toFloat())
      canvas.scale(frame.width().toFloat() / movie.width(), frame.height().toFloat() / movie.height())
      movie.draw(canvas, 0f, 0f)
      canvas.restoreToCount(save)
      if (started) scheduleSelf(this, SystemClock.uptimeMillis() + FRAME_MS)
    }

    override fun start() {
      if (started) return
      started = true
      startedAt = SystemClock.uptimeMillis()
      invalidateSelf()
    }

    override fun stop() {
      if (!started) return
      started = false
      unscheduleSelf(this)
      invalidateSelf()
    }

    override fun isRunning() = started
    override fun run() { invalidateSelf() }
    override fun getIntrinsicWidth() = movie.width()
    override fun getIntrinsicHeight() = movie.height()
    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object { private const val FRAME_MS = 16L }
  }
}
