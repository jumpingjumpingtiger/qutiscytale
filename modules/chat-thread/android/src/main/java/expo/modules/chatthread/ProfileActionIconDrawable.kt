package expo.modules.chatthread

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable

/** Centers the icon against the text line while TextView centers the whole caption. */
internal fun centeredIconCaption(icon: Drawable, title: String, gapPx: Int): CharSequence {
  val caption = android.text.SpannableString("\uFFFC$title")
  caption.setSpan(object : android.text.style.ReplacementSpan() {
    override fun getSize(paint: android.graphics.Paint, text: CharSequence, start: Int, end: Int, fm: android.graphics.Paint.FontMetricsInt?) = icon.bounds.width() + gapPx
    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: android.graphics.Paint) {
      val saved = canvas.save()
      canvas.translate(x, (top + bottom - icon.bounds.height()) / 2f)
      icon.draw(canvas)
      canvas.restoreToCount(saved)
    }
  }, 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
  return caption
}

internal fun actionSurface(fill: Int, ink: Int, radiusPx: Int) = android.graphics.drawable.RippleDrawable(
  android.content.res.ColorStateList.valueOf(androidx.core.graphics.ColorUtils.setAlphaComponent(ink, 36)),
  android.graphics.drawable.GradientDrawable().apply {
    cornerRadius = radiusPx.toFloat()
    setColor(fill)
  }, android.graphics.drawable.GradientDrawable().apply {
    // Transparent actions need an opaque ripple mask as well.
    cornerRadius = radiusPx.toFloat()
    setColor(android.graphics.Color.WHITE)
  },
)

/** Small consistent outline icons for native profile and plaza actions. */
internal class ProfileActionIconDrawable(
  private val icon: String,
  private val color: Int,
  private val sizePx: Int,
) : Drawable() {
  init {
    // TextView#setCompoundDrawables does not assign intrinsic bounds. Most
    // native action buttons install this drawable directly, so without bounds
    // the colored button appears but its icon is silently omitted.
    setBounds(0, 0, sizePx, sizePx)
  }
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    this.color = this@ProfileActionIconDrawable.color
    style = Paint.Style.STROKE
    strokeWidth = 1.8f
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
  }
  private val path = Path()

  override fun draw(canvas: Canvas) {
    val save = canvas.save()
    val scale = minOf(bounds.width(), bounds.height()) / 24f
    canvas.translate(bounds.left + (bounds.width() - 24f * scale) / 2f, bounds.top + (bounds.height() - 24f * scale) / 2f)
    canvas.scale(scale, scale)
    when (icon) {
      "repository" -> {
        canvas.drawRoundRect(5f, 3f, 19f, 21f, 2f, 2f, paint)
        canvas.drawLine(5f, 17f, 19f, 17f, paint)
        canvas.drawLine(9f, 6f, 9f, 14f, paint)
      }
      "queue" -> {
        for (i in 0..2) {
          val y = 6f + i * 6f
          canvas.drawCircle(4f, y, 1.1f, paint)
          canvas.drawLine(8f, y, 20f - i * 2f, y, paint)
        }
      }
      "plus" -> {
        canvas.drawLine(12f, 4f, 12f, 20f, paint)
        canvas.drawLine(4f, 12f, 20f, 12f, paint)
      }
      "scan" -> {
        path.reset()
        path.moveTo(9f, 3f); path.lineTo(5f, 3f); path.lineTo(3f, 5f); path.lineTo(3f, 9f)
        path.moveTo(15f, 3f); path.lineTo(19f, 3f); path.lineTo(21f, 5f); path.lineTo(21f, 9f)
        path.moveTo(3f, 15f); path.lineTo(3f, 19f); path.lineTo(5f, 21f); path.lineTo(9f, 21f)
        path.moveTo(15f, 21f); path.lineTo(19f, 21f); path.lineTo(21f, 19f); path.lineTo(21f, 15f)
        path.moveTo(6f, 12f); path.lineTo(18f, 12f)
        canvas.drawPath(path, paint)
      }
      "info" -> {
        canvas.drawCircle(12f, 12f, 8.5f, paint)
        canvas.drawLine(12f, 11f, 12f, 17f, paint)
        canvas.drawPoint(12f, 7f, paint)
      }
      "help" -> {
        canvas.drawCircle(12f, 12f, 9f, paint)
        path.reset(); path.moveTo(9f, 9f); path.cubicTo(9f, 5f, 16f, 5f, 16f, 9f)
        path.cubicTo(16f, 12f, 12f, 12f, 12f, 15f); canvas.drawPath(path, paint)
        canvas.drawPoint(12f, 18f, paint)
      }
      "device" -> {
        canvas.drawRoundRect(RectF(6f, 2f, 18f, 22f), 2f, 2f, paint)
        canvas.drawLine(10f, 18f, 14f, 18f, paint)
      }
      "theme" -> {
        canvas.drawCircle(12f, 12f, 9f, paint)
        path.reset(); path.arcTo(RectF(3f, 3f, 21f, 21f), -90f, 180f)
        path.close()
        paint.style = Paint.Style.FILL; canvas.drawPath(path, paint); paint.style = Paint.Style.STROKE
      }
      "language" -> {
        canvas.drawCircle(12f, 12f, 9f, paint)
        canvas.drawOval(RectF(8f, 3f, 16f, 21f), paint)
        canvas.drawLine(3f, 12f, 21f, 12f, paint)
      }
      "location" -> {
        path.reset(); path.moveTo(12f, 21f)
        path.cubicTo(9f, 17f, 5f, 13f, 5f, 9f)
        path.cubicTo(5f, 1f, 19f, 1f, 19f, 9f)
        path.cubicTo(19f, 13f, 15f, 17f, 12f, 21f); path.close()
        canvas.drawPath(path, paint); canvas.drawCircle(12f, 9f, 2.5f, paint)
      }
      "broadcast" -> {
        canvas.drawCircle(12f, 12f, 2f, paint)
        for (radius in listOf(6f, 10f)) {
          val arc = RectF(12f - radius, 12f - radius, 12f + radius, 12f + radius)
          canvas.drawArc(arc, -45f, 90f, false, paint)
          canvas.drawArc(arc, 135f, 90f, false, paint)
        }
      }
      "privacy" -> {
        path.reset(); path.moveTo(12f, 3f); path.lineTo(20f, 6f); path.lineTo(19f, 14f)
        path.quadTo(17f, 19f, 12f, 21f); path.quadTo(7f, 19f, 5f, 14f)
        path.lineTo(4f, 6f); path.close(); canvas.drawPath(path, paint)
      }
      "home" -> {
        path.reset(); path.moveTo(3f, 11f); path.lineTo(12f, 3f); path.lineTo(21f, 11f)
        path.moveTo(6f, 10f); path.lineTo(6f, 21f); path.lineTo(10f, 21f)
        path.lineTo(10f, 15f); path.lineTo(14f, 15f); path.lineTo(14f, 21f)
        path.lineTo(18f, 21f); path.lineTo(18f, 10f); canvas.drawPath(path, paint)
      }
      "groups" -> {
        canvas.drawCircle(9f, 8f, 3f, paint)
        canvas.drawCircle(17f, 9f, 2.5f, paint)
        path.reset(); path.moveTo(2f, 20f); path.cubicTo(2f, 12f, 16f, 12f, 16f, 20f)
        path.moveTo(16f, 14f); path.cubicTo(20f, 14f, 22f, 16f, 22f, 20f); canvas.drawPath(path, paint)
      }
      "groupBound", "groupOpen", "groupPlaza" -> {
        val group = canvas.save()
        canvas.scale(.78f, .78f)
        canvas.drawCircle(9f, 8f, 3f, paint)
        canvas.drawCircle(17f, 9f, 2.5f, paint)
        path.reset(); path.moveTo(2f, 20f); path.cubicTo(2f, 12f, 16f, 12f, 16f, 20f)
        path.moveTo(16f, 14f); path.cubicTo(20f, 14f, 22f, 16f, 22f, 20f); canvas.drawPath(path, paint)
        canvas.restoreToCount(group)
        val width = paint.strokeWidth
        paint.strokeWidth = 1.35f
        when (icon) {
          "groupBound" -> {
            canvas.drawCircle(17.5f, 19f, 2.5f, paint); canvas.drawCircle(21f, 19f, 2.5f, paint)
          }
          "groupOpen" -> {
            canvas.drawRoundRect(RectF(16f, 18f, 23f, 23f), 1f, 1f, paint)
            path.reset(); path.moveTo(17f, 18f); path.lineTo(17f, 16f)
            path.cubicTo(17f, 13f, 22f, 13f, 22f, 16f); canvas.drawPath(path, paint)
          }
          else -> {
            canvas.drawCircle(19.5f, 19.5f, 4f, paint)
            canvas.drawOval(RectF(18f, 15.5f, 21f, 23.5f), paint)
            canvas.drawLine(15.5f, 19.5f, 23.5f, 19.5f, paint)
          }
        }
        paint.strokeWidth = width
      }
      "settings" -> {
        canvas.drawCircle(12f, 12f, 3.2f, paint)
        path.reset()
        for (i in 0 until 8) {
          val center = i * 45.0 - 90.0
          for (point in 0..3) {
            val offset = when (point) { 0 -> -18.0; 1 -> -10.0; 2 -> 10.0; else -> 18.0 }
            val radius = if (point == 0 || point == 3) 7.3 else 9.5
            val angle = Math.toRadians(center + offset)
            val x = 12f + radius.toFloat() * kotlin.math.cos(angle).toFloat()
            val y = 12f + radius.toFloat() * kotlin.math.sin(angle).toFloat()
            if (i == 0 && offset == -18.0) path.moveTo(x, y) else path.lineTo(x, y)
          }
        }
        path.close(); canvas.drawPath(path, paint)
      }
      "chevron-down", "chevron-up" -> {
        path.reset()
        val a = if (icon == "chevron-down") 9f else 15f
        val b = if (icon == "chevron-down") 15f else 9f
        path.moveTo(6f, a); path.lineTo(12f, b); path.lineTo(18f, a)
        canvas.drawPath(path, paint)
      }
      "save", "down" -> {
        val tip = if (icon == "save") 15f else 19f
        canvas.drawLine(12f, 4f, 12f, tip, paint)
        path.reset(); path.moveTo(6f, tip - 6f); path.lineTo(12f, tip); path.lineTo(18f, tip - 6f)
        canvas.drawPath(path, paint)
        if (icon == "save") canvas.drawLine(5f, 20f, 19f, 20f, paint)
      }
      "back" -> {
        canvas.drawLine(4f, 12f, 20f, 12f, paint)
        path.reset(); path.moveTo(11f, 5f); path.lineTo(4f, 12f); path.lineTo(11f, 19f)
        canvas.drawPath(path, paint)
      }
      "more" -> {
        paint.style = Paint.Style.FILL
        for (i in 0..2) canvas.drawCircle(12f, 5f + 7f * i, 1.8f, paint)
        paint.style = Paint.Style.STROKE
      }
      "message" -> { canvas.drawRoundRect(RectF(3.5f, 4.5f, 20.5f, 17f), 2.5f, 2.5f, paint); path.reset(); path.moveTo(7f, 17f); path.lineTo(5f, 20f); path.lineTo(5f, 17f); canvas.drawPath(path, paint) }
      "comment" -> {
        path.reset(); path.moveTo(5f, 17f); path.lineTo(4f, 21f); path.lineTo(9f, 19f)
        path.cubicTo(16f, 21f, 21f, 16f, 21f, 11f)
        path.cubicTo(21f, 6f, 17f, 3f, 12f, 3f)
        path.cubicTo(7f, 3f, 3f, 7f, 3f, 12f)
        path.cubicTo(3f, 14f, 4f, 16f, 5f, 17f)
        canvas.drawPath(path, paint)
      }
      "search" -> { canvas.drawCircle(10.5f, 10.5f, 6.3f, paint); path.reset(); path.moveTo(15f, 15f); path.lineTo(20f, 20f); canvas.drawPath(path, paint) }
      "discover" -> {
        canvas.drawCircle(12f, 12f, 9f, paint)
        path.reset(); path.moveTo(16.5f, 7.5f); path.lineTo(13.5f, 13.5f)
        path.lineTo(7.5f, 16.5f); path.lineTo(10.5f, 10.5f); path.close()
        canvas.drawPath(path, paint)
      }
      "wifi" -> {
        path.reset(); path.moveTo(3f, 8f); path.quadTo(12f, 1f, 21f, 8f)
        path.moveTo(6.5f, 12f); path.quadTo(12f, 7.5f, 17.5f, 12f)
        path.moveTo(10f, 15.5f); path.quadTo(12f, 14f, 14f, 15.5f)
        canvas.drawPath(path, paint)
        paint.style = Paint.Style.FILL; canvas.drawCircle(12f, 19f, 1.3f, paint); paint.style = Paint.Style.STROKE
      }
      "share" -> { path.reset(); path.moveTo(12f, 15f); path.lineTo(12f, 4f); path.moveTo(8f, 8f); path.lineTo(12f, 4f); path.lineTo(16f, 8f); path.moveTo(5f, 13f); path.lineTo(5f, 19f); path.lineTo(19f, 19f); path.lineTo(19f, 13f); canvas.drawPath(path, paint) }
      "block" -> { canvas.drawCircle(12f, 12f, 8.5f, paint); path.reset(); path.moveTo(6f, 6f); path.lineTo(18f, 18f); canvas.drawPath(path, paint) }
      "copy" -> { canvas.drawRoundRect(RectF(7f, 7f, 19f, 21f), 2f, 2f, paint); canvas.drawRoundRect(RectF(4f, 3f, 16f, 17f), 2f, 2f, paint) }
      "select" -> {
        path.reset()
        path.moveTo(8f, 4f); path.lineTo(4f, 4f); path.lineTo(4f, 9f)
        path.moveTo(16f, 4f); path.lineTo(20f, 4f); path.lineTo(20f, 9f)
        path.moveTo(4f, 15f); path.lineTo(4f, 20f); path.lineTo(8f, 20f)
        path.moveTo(20f, 15f); path.lineTo(20f, 20f); path.lineTo(16f, 20f)
        path.moveTo(8f, 10f); path.lineTo(16f, 10f)
        path.moveTo(8f, 14f); path.lineTo(14f, 14f)
        canvas.drawPath(path, paint)
      }
      "members" -> { canvas.drawCircle(12f, 7f, 3f, paint); path.reset(); path.moveTo(5f, 20f); path.cubicTo(5f, 12f, 19f, 12f, 19f, 20f); canvas.drawPath(path, paint) }
      "profile" -> {
        canvas.drawCircle(12f, 12f, 9f, paint)
        canvas.drawCircle(12f, 9f, 2.6f, paint)
        path.reset(); path.moveTo(6.5f, 18.5f); path.cubicTo(7f, 13f, 17f, 13f, 17.5f, 18.5f)
        canvas.drawPath(path, paint)
      }
      "contacts" -> {
        canvas.drawRoundRect(RectF(5f, 3f, 20f, 21f), 2f, 2f, paint)
        canvas.drawLine(3f, 7f, 7f, 7f, paint); canvas.drawLine(3f, 12f, 7f, 12f, paint)
        canvas.drawLine(3f, 17f, 7f, 17f, paint); canvas.drawCircle(13f, 9f, 2.2f, paint)
        path.reset(); path.moveTo(9f, 17f); path.cubicTo(9f, 12f, 17f, 12f, 17f, 17f); canvas.drawPath(path, paint)
      }
      "leave" -> { path.reset(); path.moveTo(13f, 4f); path.lineTo(19f, 4f); path.lineTo(19f, 20f); path.lineTo(13f, 20f); path.moveTo(12f, 8f); path.lineTo(16f, 12f); path.lineTo(12f, 16f); path.moveTo(16f, 12f); path.lineTo(4f, 12f); canvas.drawPath(path, paint) }
      "edit" -> { path.reset(); path.moveTo(4f, 17f); path.lineTo(3f, 21f); path.lineTo(7f, 20f); path.lineTo(19f, 8f); path.lineTo(16f, 5f); path.close(); canvas.drawPath(path, paint) }
      "invite" -> { canvas.drawCircle(9f, 8f, 3f, paint); path.reset(); path.moveTo(3.5f, 20f); path.cubicTo(4f, 14f, 14f, 13f, 15f, 18f); path.moveTo(19f, 11f); path.lineTo(19f, 19f); path.moveTo(15f, 15f); path.lineTo(23f, 15f); canvas.drawPath(path, paint) }
      "photo" -> { canvas.drawRoundRect(RectF(3f, 4f, 21f, 20f), 2f, 2f, paint); canvas.drawCircle(8f, 9f, 1.2f, paint); path.reset(); path.moveTo(4f, 17f); path.lineTo(9f, 12f); path.lineTo(13f, 16f); path.lineTo(16f, 12f); path.lineTo(20f, 16f); canvas.drawPath(path, paint) }
      "camera" -> {
        path.reset()
        path.moveTo(3f, 8f); path.lineTo(7f, 8f); path.lineTo(9f, 5f)
        path.lineTo(15f, 5f); path.lineTo(17f, 8f); path.lineTo(21f, 8f)
        path.lineTo(21f, 20f); path.lineTo(3f, 20f); path.close()
        canvas.drawPath(path, paint); canvas.drawCircle(12f, 14f, 3.5f, paint)
      }
      "media" -> { canvas.drawRoundRect(RectF(3f, 5f, 21f, 19f), 2f, 2f, paint); path.reset(); path.moveTo(10f, 8f); path.lineTo(16f, 12f); path.lineTo(10f, 16f); path.close(); paint.style = Paint.Style.FILL; canvas.drawPath(path, paint); paint.style = Paint.Style.STROKE }
      "files" -> { path.reset(); path.moveTo(6f, 3f); path.lineTo(14f, 3f); path.lineTo(19f, 8f); path.lineTo(19f, 21f); path.lineTo(6f, 21f); path.close(); path.moveTo(14f, 3f); path.lineTo(14f, 8f); path.lineTo(19f, 8f); path.moveTo(9f, 13f); path.lineTo(16f, 13f); path.moveTo(9f, 17f); path.lineTo(16f, 17f); canvas.drawPath(path, paint) }
      "delete" -> { path.reset(); path.moveTo(5f, 7f); path.lineTo(19f, 7f); path.moveTo(9f, 7f); path.lineTo(9f, 4f); path.lineTo(15f, 4f); path.lineTo(15f, 7f); path.moveTo(7f, 7f); path.lineTo(8f, 20f); path.lineTo(16f, 20f); path.lineTo(17f, 7f); path.moveTo(10f, 10f); path.lineTo(10f, 17f); path.moveTo(14f, 10f); path.lineTo(14f, 17f); canvas.drawPath(path, paint) }
      "qr" -> { canvas.drawRect(RectF(3f, 3f, 10f, 10f), paint); canvas.drawRect(RectF(14f, 3f, 21f, 10f), paint); canvas.drawRect(RectF(3f, 14f, 10f, 21f), paint); paint.style = Paint.Style.FILL; canvas.drawRect(RectF(5f, 5f, 8f, 8f), paint); canvas.drawRect(RectF(16f, 5f, 19f, 8f), paint); canvas.drawRect(RectF(5f, 16f, 8f, 19f), paint); paint.style = Paint.Style.STROKE; canvas.drawRect(RectF(14f, 14f, 17f, 17f), paint); canvas.drawRect(RectF(18f, 18f, 21f, 21f), paint) }
      "migrate" -> { path.reset(); path.moveTo(4f, 8f); path.lineTo(18f, 8f); path.moveTo(14f, 4f); path.lineTo(18f, 8f); path.lineTo(14f, 12f); path.moveTo(20f, 16f); path.lineTo(6f, 16f); path.moveTo(10f, 12f); path.lineTo(6f, 16f); path.lineTo(10f, 20f); canvas.drawPath(path, paint) }
      "forward" -> { path.reset(); path.moveTo(5f, 12f); path.lineTo(19f, 12f); path.moveTo(13f, 6f); path.lineTo(19f, 12f); path.lineTo(13f, 18f); canvas.drawPath(path, paint) }
      "eye" -> { path.reset(); path.moveTo(2f, 12f); path.cubicTo(6f, 5f, 18f, 5f, 22f, 12f); path.cubicTo(18f, 19f, 6f, 19f, 2f, 12f); path.close(); canvas.drawPath(path, paint); canvas.drawCircle(12f, 12f, 3f, paint) }
      "eyeoff" -> { path.reset(); path.moveTo(3f, 12f); path.cubicTo(7f, 6f, 17f, 6f, 21f, 12f); path.moveTo(4f, 4f); path.lineTo(20f, 20f); path.moveTo(10f, 10f); path.cubicTo(8f, 13f, 11f, 16f, 14f, 14f); canvas.drawPath(path, paint) }
      "heart" -> { path.reset(); path.moveTo(12f, 20f); path.cubicTo(10f, 18f, 3f, 13f, 3f, 8.5f); path.cubicTo(3f, 4f, 8.5f, 3f, 12f, 7.5f); path.cubicTo(15.5f, 3f, 21f, 4f, 21f, 8.5f); path.cubicTo(21f, 13f, 14f, 18f, 12f, 20f); path.close(); canvas.drawPath(path, paint) }
      "sort" -> { path.reset(); path.moveTo(4f, 6f); path.lineTo(20f, 6f); path.moveTo(4f, 12f); path.lineTo(15f, 12f); path.moveTo(4f, 18f); path.lineTo(10f, 18f); canvas.drawPath(path, paint) }
      "reply" -> { path.reset(); path.moveTo(10f, 6f); path.lineTo(4f, 11f); path.lineTo(10f, 16f); path.moveTo(4f, 11f); path.cubicTo(13f, 10f, 18f, 13f, 20f, 19f); canvas.drawPath(path, paint) }
      "check" -> { path.reset(); path.moveTo(4f, 12f); path.lineTo(9f, 17f); path.lineTo(20f, 6f); canvas.drawPath(path, paint) }
      "close" -> { path.reset(); path.moveTo(6f, 6f); path.lineTo(18f, 18f); path.moveTo(18f, 6f); path.lineTo(6f, 18f); canvas.drawPath(path, paint) }
      "stop" -> { paint.style = Paint.Style.FILL; canvas.drawRoundRect(RectF(6f, 6f, 18f, 18f), 2f, 2f, paint); paint.style = Paint.Style.STROKE }
      "refresh" -> { path.reset(); path.arcTo(RectF(4f, 4f, 20f, 20f), 35f, 270f); path.moveTo(18f, 4f); path.lineTo(20f, 4f); path.lineTo(20f, 9f); canvas.drawPath(path, paint) }
      "radar" -> { canvas.drawCircle(12f, 12f, 8.5f, paint); canvas.drawCircle(12f, 12f, 4.5f, paint); path.reset(); path.moveTo(12f, 12f); path.lineTo(19f, 5f); canvas.drawPath(path, paint); paint.style = Paint.Style.FILL; canvas.drawCircle(12f, 12f, 1.8f, paint); paint.style = Paint.Style.STROKE }
      "all" -> { canvas.drawRoundRect(RectF(3f, 3f, 10f, 10f), 1.5f, 1.5f, paint); canvas.drawRoundRect(RectF(14f, 3f, 21f, 10f), 1.5f, 1.5f, paint); canvas.drawRoundRect(RectF(3f, 14f, 10f, 21f), 1.5f, 1.5f, paint); canvas.drawRoundRect(RectF(14f, 14f, 21f, 21f), 1.5f, 1.5f, paint) }
      "bound" -> { canvas.drawCircle(8f, 12f, 4.5f, paint); canvas.drawCircle(16f, 12f, 4.5f, paint); path.reset(); path.moveTo(10f, 12f); path.lineTo(14f, 12f); canvas.drawPath(path, paint) }
      "open" -> { path.reset(); path.moveTo(12f, 4f); path.lineTo(20f, 12f); path.lineTo(12f, 20f); path.moveTo(20f, 12f); path.lineTo(4f, 12f); canvas.drawPath(path, paint) }
      "plaza" -> { canvas.drawCircle(12f, 12f, 8.5f, paint); path.reset(); path.moveTo(3.5f, 12f); path.lineTo(20.5f, 12f); path.moveTo(12f, 3.5f); path.cubicTo(7f, 8f, 7f, 16f, 12f, 20.5f); path.moveTo(12f, 3.5f); path.cubicTo(17f, 8f, 17f, 16f, 12f, 20.5f); canvas.drawPath(path, paint) }
      "room" -> { path.reset(); path.moveTo(4f, 10f); path.lineTo(12f, 4f); path.lineTo(20f, 10f); path.lineTo(20f, 20f); path.lineTo(4f, 20f); path.close(); path.moveTo(9f, 20f); path.lineTo(9f, 13f); path.lineTo(15f, 13f); path.lineTo(15f, 20f); canvas.drawPath(path, paint) }
    }
    canvas.restoreToCount(save)
  }

  override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
  override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
  @Deprecated("Deprecated in Android")
  override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
  override fun getIntrinsicWidth() = sizePx
  override fun getIntrinsicHeight() = sizePx
}


internal fun android.widget.EditText.styleSearchField(ink: Int, muted: Int, fill: Int) {
  fun px(dp: Int) = (dp * resources.displayMetrics.density).toInt()
  setTextColor(ink)
  setHintTextColor(muted)
  setCompoundDrawablesRelative(ProfileActionIconDrawable("search", muted, px(19)), null, null, null)
  compoundDrawablePadding = px(9)
  background = android.graphics.drawable.GradientDrawable().apply {
    cornerRadius = px(16).toFloat()
    setColor(fill)
  }
  setPaddingRelative(px(14), 0, px(14), 0)
}
