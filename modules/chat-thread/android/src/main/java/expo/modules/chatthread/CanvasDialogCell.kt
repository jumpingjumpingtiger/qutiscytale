package expo.modules.chatthread

import org.telegram.ui.Components.DialogCellMetrics
import org.telegram.ui.recyclerview.ChatListItemAnimator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import org.telegram.messenger.ImageReceiverRegion
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.ceil

/** DialogCell's measured single-line layouts and canvas draw order, with local rows. */
internal class CanvasDialogCell(context: Context) : ViewGroup(context), ChatListItemAnimator.Cell, org.telegram.ui.DialogsListController.Preview {
  private val density = resources.displayMetrics.density
  private fun dp(value: Int) = (value * density + .5f).toInt()
  private fun textPaint(size: Float) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, size, resources.displayMetrics)
  }
  private class Line(val paint: TextPaint) {
    private var value = ""
    private var width = -1
    private var layout: StaticLayout? = null
    fun set(text: String, available: Int) {
      if (text == value && width == available) return
      value = text
      width = available
      val single = dialogLineText(text)
      layout = if (available <= 0 || single.isEmpty()) null else
        StaticLayout.Builder.obtain(single, 0, single.length, paint, available)
          .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
          .setMaxLines(1).setEllipsize(TextUtils.TruncateAt.END).build()
    }
    fun copyLine() = Line(paint).also { it.width = width; it.layout = layout }
    fun draw(canvas: Canvas, left: Int, center: Float, rtl: Boolean, opacity: Float = 1f) {
      val line = layout ?: return
      val offset = if (rtl) width - line.getLineRight(0) else -line.getLineLeft(0)
      val save = canvas.save()
      canvas.clipRect(left, 0, left + width, canvas.height)
      canvas.translate(left + offset, center - line.height / 2f)
      val saved = paint.alpha
      paint.alpha = (saved * opacity).toInt()
      line.draw(canvas)
      paint.alpha = saved
      canvas.restoreToCount(save)
    }
  }

  private val title = Line(textPaint(16f).apply { typeface = Typeface.DEFAULT_BOLD })
  private val preview = Line(textPaint(14f))
  private var priorPreview: Line? = null
  private var previewProgress = 1f

  override fun captureChange() {
    priorPreview = preview.copyLine()
    previewProgress = 0f
  }

  override fun changeProgress(progress: Float) {
    previewProgress = progress
    if (progress >= 1f) priorPreview = null
    invalidate()
  }

  override fun freezePreview(value: Boolean) {
    if (thumbnail.freeze(value)) invalidate()
  }

  fun resetPreview() {
    thumbnail.detach()
    priorPreview = null
    previewProgress = 1f
  }

  override fun onDetachedFromWindow() {
    resetPreview()
    super.onDetachedFromWindow()
  }
  private val status = Line(textPaint(11f))
  private val time = Line(textPaint(12f))
  private val badge = textPaint(12f).apply { textAlign = Paint.Align.CENTER }
  private val initials = textPaint(17f).apply { textAlign = Paint.Align.CENTER }
  private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val avatarBox = RectF()
  private val entityBadge = NativeEntityBadge(density)
  private val mediaBox = RectF()
  private val badgeBox = RectF()
  private val region = ImageReceiverRegion()
  private val drawRegion = RectF()
  private val avatarClip = Path()
  private val mediaClip = Path()
  private var avatar: Bitmap? = null
  private var avatarLabel = ""
  private var badgeLabel = ""
  private var presence = ""
  private var tint = 0
  private var placeholder = 0
  private var row: DialogRow? = null
  private var geometry: DialogCellGeometry? = null
  private var layoutWidth = -1
  private var layoutHeight = -1
  private var layoutDirectionKey = -1
  private var layoutDirty = true
  private var headerY = 0f
  private var previewY = 0f
  private var timeY = 0f
  private val headerHeight = maxOf(dp(21), listOf(title, time, status).maxOf {
    it.paint.fontMetricsInt.run { bottom - top }
  })
  private val badgeHeight = maxOf(dp(22), badge.fontMetricsInt.run { bottom - top } + dp(2))
  private val previewHeight = maxOf(dp(26), preview.paint.fontMetricsInt.run { bottom - top }, badgeHeight)
  private val lines = DialogCellMetrics.twoLines(density, headerHeight, previewHeight)
  private val cellHeight = lines[2]
  private val rtl get() = layoutDirection == LAYOUT_DIRECTION_RTL
  val thumbnail = DialogThumbnail<Bitmap>()
  val addFriend = TextView(context).apply {
    gravity = Gravity.CENTER
    textSize = 13f
    maxLines = 1
    ellipsize = TextUtils.TruncateAt.END
    minWidth = dp(48)
    setPadding(dp(12), 0, dp(12), 0)
    visibility = GONE
  }

  init {
    setWillNotDraw(false)
    layoutParams = RecyclerView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
    addView(addFriend, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)))
  }

  fun bind(next: DialogRow, mask: Int, text: Int, muted: Int, accent: Int, surface: Int) {
    if (row?.id != next.id || row?.account != next.account || !next.previewVisual) thumbnail.detach()
    if (row?.id != next.id || row?.account != next.account) resetPreview()
    row = next
    if (mask == 0) return
    layoutDirty = true
    if (mask == DialogRowUpdate.ALL) {
      tint = accent
      placeholder = androidx.core.graphics.ColorUtils.blendARGB(surface, muted, .16f)
      background = actionSurface(Color.TRANSPARENT, accent, 0)
      title.paint.color = text
      preview.paint.color = muted
      time.paint.color = muted
      badge.color = NativeUiStyle.onFill(accent)
      initials.color = badge.color
      addFriend.setTextColor(accent)
      addFriend.text = NativeUiStrings.display("Add")
      addFriend.background = actionSurface(androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 24), accent, dp(8))
    }
    if (mask and DialogRowUpdate.IDENTITY != 0) {
      avatar = if (next.kind == "p2p") AvatarBitmapCache.get(resources, next.avatar) else null
      val name = next.title.trim()
      avatarLabel = name.substring(0, name.offsetByCodePoints(0, minOf(2, name.codePointCount(0, name.length))))
    }
    if (mask and DialogRowUpdate.PRESENCE != 0) {
      presence = ""
    }
    entityBadge.update(next.kind, next.online, placeholder)
    if (mask and DialogRowUpdate.UNREAD != 0) {
      badgeLabel = when {
        next.unread <= 0 -> ""
        next.unread > 99 -> "99+"
        else -> next.unread.toString()
      }
    }
    addFriend.visibility = if (next.addFriend) VISIBLE else GONE
    contentDescription = listOf(dialogLineText(next.title), NativeUiStrings.display(if (next.online) "Online" else "Offline"), next.time, dialogLineText(next.preview),
      if (next.unread > 0) "${next.unread} ${NativeUiStrings.get("unread", "unread")}" else "")
      .filter { it.isNotBlank() }.joinToString(", ")
    if (width > 0 && !isLayoutRequested) buildLayout(width, height)
    invalidate()
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    val w = MeasureSpec.getSize(widthMeasureSpec)
    if (addFriend.visibility != GONE) {
      addFriend.measure(MeasureSpec.makeMeasureSpec(minOf(w / 3, dp(96)), MeasureSpec.AT_MOST),
        MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY))
    }
    setMeasuredDimension(w, resolveSize(cellHeight, heightMeasureSpec))
    buildLayout(w, measuredHeight)
  }

  private fun buildLayout(w: Int, h: Int) {
    val current = row ?: return
    if (!layoutDirty && layoutWidth == w && layoutHeight == h && layoutDirectionKey == layoutDirection) return
    layoutDirty = false
    layoutWidth = w
    layoutHeight = h
    layoutDirectionKey = layoutDirection
    val g = DialogCellGeometry(w, density, if (current.addFriend) addFriend.measuredWidth else 0,
      ceil(time.paint.measureText(current.time)).toInt(), ceil(status.paint.measureText(presence)).toInt(),
      if (badgeLabel.isEmpty()) 0 else maxOf(badgeHeight, ceil(badge.measureText(badgeLabel)).toInt() + dp(12)),
      current.previewVisual, avatarDiameter = (h - dp(8)).coerceAtLeast(0), badgeGutter = dp(22))
    geometry = g
    // Match the upstream two-line offsets, allowing extra space for large fonts.
    headerY = lines[0].toFloat()
    timeY = headerY
    previewY = lines[1].toFloat()
    title.set(current.title, g.title.width)
    preview.set(current.preview, g.preview.width)
    time.set(current.time, g.time.width)
    status.set(presence, g.status.width)
    fun box(rect: RectF, slot: DialogSlot, y: Float, size: Int) {
      val x = slot.left(w, rtl).toFloat()
      rect.set(x, y - size / 2f, x + slot.width, y + size / 2f)
    }
    box(avatarBox, g.avatar, h / 2f, g.avatar.width)
    box(mediaBox, g.media, previewY, g.media.width)
    box(badgeBox, g.badge, previewY, badgeHeight)
    avatarClip.rewind()
    avatarClip.addOval(avatarBox, Path.Direction.CW)
    mediaClip.rewind()
    mediaClip.addRoundRect(mediaBox, dp(5).toFloat(), dp(5).toFloat(), Path.Direction.CW)
  }

  override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
    buildLayout(right - left, bottom - top)
    val g = geometry ?: return
    if (addFriend.visibility == VISIBLE) {
      val x = g.action.left(width, rtl)
      val y = (height - addFriend.measuredHeight) / 2
      addFriend.layout(x, y, x + g.action.width, y + addFriend.measuredHeight)
    }
  }

  private fun drawSquare(canvas: Canvas, pixels: Bitmap, rect: RectF, clip: Path, opacity: Int = 255) {
    if (!region.set(pixels.width, pixels.height, rect, false, drawRegion)) return
    val save = canvas.save()
    paint.alpha = opacity
    canvas.clipPath(clip)
    canvas.drawBitmap(pixels, null, drawRegion, paint)
    canvas.restoreToCount(save)
  }

  override fun onDraw(canvas: Canvas) {
    val g = geometry ?: return
    val faceBox = avatarBox
    val faceClip = avatarClip
    val pixels = avatar
    if (pixels != null && !pixels.isRecycled) drawSquare(canvas, pixels, faceBox, faceClip)
    else {
      paint.color = tint
      canvas.drawOval(faceBox, paint)
      canvas.drawText(avatarLabel, faceBox.centerX(), faceBox.centerY() - (initials.ascent() + initials.descent()) / 2, initials)
    }
    val badgeSize = dp(22)
    val badgeLeft = if (rtl) avatarBox.left.toInt() - badgeSize - dp(1) else avatarBox.right.toInt() + dp(1)
    val badgeBottom = avatarBox.bottom.toInt()
    entityBadge.setBounds(badgeLeft, badgeBottom - badgeSize, badgeLeft + badgeSize, badgeBottom)
    entityBadge.draw(canvas)
    title.draw(canvas, g.title.left(width, rtl), headerY, rtl)
    status.draw(canvas, g.status.left(width, rtl), headerY, rtl)
    time.draw(canvas, g.time.left(width, rtl), timeY, rtl)
    if (!mediaBox.isEmpty) {
      val frame = thumbnail.frame
      if (frame != null && !frame.isRecycled) {
        val opacity = thumbnail.drawAlpha(drawingTime, ChatMotion.animationsEnabled())
        thumbnail.underlay?.takeUnless { it.isRecycled }?.let {
          drawSquare(canvas, it, mediaBox, mediaClip)
          postInvalidateOnAnimation()
        }
        drawSquare(canvas, frame, mediaBox, mediaClip, opacity)
      } else {
        thumbnail.detach()
        paint.color = placeholder
        canvas.drawPath(mediaClip, paint)
      }
    }
    val left = g.preview.left(width, rtl)
    priorPreview?.draw(canvas, left, previewY - dp(5) * previewProgress, rtl, 1f - previewProgress)
    val fraction = if (priorPreview == null) 1f else previewProgress
    preview.draw(canvas, left, previewY + dp(5) * (1f - fraction), rtl, fraction)
    if (!badgeBox.isEmpty) {
      paint.color = tint
      val r = badgeBox.height() / 2
      canvas.drawRoundRect(badgeBox, r, r, paint)
      canvas.drawText(badgeLabel, badgeBox.centerX(), previewY - (badge.ascent() + badge.descent()) / 2, badge)
    }
  }
}
