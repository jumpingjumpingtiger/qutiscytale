package expo.modules.chatthread

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Drawable
import androidx.core.graphics.ColorUtils

/** Quiet blue-gray chat wallpaper with a low-contrast repeating line motif. */
internal class ChatWallpaperDrawable(
  private val baseColor: Int,
  accentColor: Int,
  density: Float,
) : Drawable() {
  private val unit = density.coerceAtLeast(1f)
  private val motifColor = ColorUtils.setAlphaComponent(accentColor, 11)
  private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = baseColor }
  private val motif = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    color = motifColor
    style = Paint.Style.STROKE
    strokeWidth = unit
  }
  private val path = Path()

  override fun draw(canvas: Canvas) {
    val bounds = bounds
    canvas.drawRect(bounds, fill)
    val save = canvas.save()
    canvas.clipRect(bounds)
    val stepX = 118f * unit
    val stepY = 104f * unit
    var row = 0
    var y = bounds.top.toFloat() - stepY
    while (y < bounds.bottom + stepY) {
      var x = bounds.left.toFloat() - stepX + if (row % 2 == 0) 0f else stepX / 2f
      while (x < bounds.right + stepX) {
        val cx = x + stepX * 0.42f
        val cy = y + stepY * 0.43f
        path.reset()
        path.moveTo(cx - 12f * unit, cy)
        path.cubicTo(cx - 8f * unit, cy - 10f * unit, cx + 8f * unit, cy - 10f * unit, cx + 12f * unit, cy)
        path.cubicTo(cx + 8f * unit, cy + 10f * unit, cx - 8f * unit, cy + 10f * unit, cx - 12f * unit, cy)
        canvas.drawPath(path, motif)
        motif.style = Paint.Style.FILL
        canvas.drawCircle(cx + 29f * unit, cy + 22f * unit, 1.4f * unit, motif)
        motif.style = Paint.Style.STROKE
        x += stepX
      }
      row += 1
      y += stepY
    }
    canvas.restoreToCount(save)
  }

  override fun setAlpha(alpha: Int) { fill.alpha = alpha; motif.alpha = (11 * alpha / 255).coerceIn(0, 11); invalidateSelf() }
  override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { fill.colorFilter = colorFilter; motif.colorFilter = colorFilter; invalidateSelf() }
  @Deprecated("Deprecated in Android")
  override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
}
