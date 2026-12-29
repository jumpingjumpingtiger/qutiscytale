/*
 * Local adaptation of Telegram Android ChatMessageCell.onMeasure, onDraw,
 * transitionParams and drawTime. GPL v2, see third_party/telegram-ui/NOTICE.md.
 * The local model supplies receipts and media instead of Telegram controllers.
 */
package org.telegram.ui.Cells

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.StaticLayout
import android.text.TextPaint
import android.widget.FrameLayout
import expo.modules.chatthread.AvatarBitmapCache
import expo.modules.chatthread.ChatThreadMessage
import expo.modules.chatthread.ChatMessageMetadata
import expo.modules.chatthread.ColorUtils
import expo.modules.chatthread.MessageCellChange
import expo.modules.chatthread.StableMetaRenderer
import expo.modules.chatthread.ThreadColors
import expo.modules.chatthread.chatTextPx
import org.telegram.ui.ActionBar.TelegramBubblePath
import org.telegram.ui.recyclerview.ChatListItemAnimator

internal abstract class ChatMessageCell(context: Context) : FrameLayout(context), ChatListItemAnimator.Cell {
  protected val change = MessageCellChange()
  protected val bubbleRect = RectF()
  protected val avatarRect = RectF()
  protected val metaRenderer = StableMetaRenderer()
  protected val metaPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
  protected var metaLabel = ""
  protected var insideTime = false
  protected var groupMode = false
  protected var message: ChatThreadMessage? = null
    set(value) {
      if (field?.id != value?.id) {
        change.advance(1f)
        recorded = false
      }
      field = value
      val description = value?.let(ChatMessageMetadata::accessibilityLabel)
      if (contentDescription != description) contentDescription = description
    }
  protected abstract val palette: ThreadColors
  protected abstract val contentLayout: StaticLayout?
  protected abstract val hasSender: Boolean
  protected open val imageBounds: RectF? get() = null
  protected open val mediaFooterOverlay: Boolean get() = false
  protected open val albumTile: Boolean get() = false
  protected open val sendingOverlay: Boolean get() = false
  protected val side = px(12)
  protected val vertical = px(4)
  protected val bubblePadH = px(12)
  protected val bubblePadV = px(7)
  private val avatarSize = px(36)
  private val avatarGap = px(8)
  private val oldMetaRenderer = StableMetaRenderer()
  private val avatarPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
  private val mediaFooterPaint = Paint(Paint.ANTI_ALIAS_FLAG)
  private val avatarTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
    textAlign = Paint.Align.CENTER
    isFakeBoldText = true
  }
  private val avatarPath = Path()
  private val shape = TelegramBubblePath(resources.displayMetrics.density)
  private val measuredPath = Path()
  private val movingPath = Path()
  protected var drawnPath = measuredPath
    private set
  protected open val tileCorners: Int get() = 0
  private val cornerRadii = FloatArray(8)
  private val paintedBody = RectF()
  private val paintedImage = RectF()
  private var paintedTop = 0f
  private var paintedBottom = 0f
  private var recorded = false
  private fun px(value: Int) = (resources.displayMetrics.density * value).toInt()

  internal fun displayedMessage() = message
  fun avatarBounds() = RectF(avatarRect)

  final override fun captureChange() {
    val current = message ?: return
    change.capture(current, if (recorded) paintedBody else bubbleRect,
      if (recorded && imageBounds != null) paintedImage else imageBounds,
      contentLayout, metaLabel, insideTime, hasSender)
    if (recorded) {
      change.top = paintedTop
      change.bottom = paintedBottom
    }
  }

  final override fun changeProgress(progress: Float) {
    change.advance(progress)
    invalidate()
  }

  protected fun availableBodyWidth(width: Int): Int {
    val current = message ?: return width
    return CellPlacement.available(width, side, gutter(current), albumTile)
  }

  private fun gutter(current: ChatThreadMessage) =
    if (!albumTile && !current.mine) avatarSize + avatarGap else 0

  protected fun placeBody(width: Int, bodyWidth: Int, bodyHeight: Int, header: Int = 0) {
    val current = message ?: return
    val left = CellPlacement.left(width, bodyWidth, side, gutter(current), current.mine, albumTile)
    val top = rowPadding(current) + header
    bubbleRect.set(left.toFloat(), top.toFloat(), (left + bodyWidth).toFloat(), (top + bodyHeight).toFloat())
    if (!albumTile && !current.mine && current.showAvatar) {
      val x = side
      val y = maxOf(bubbleRect.top, (bubbleRect.top + bubbleRect.bottom - avatarSize) / 2f)
      avatarRect.set(x.toFloat(), y, (x + avatarSize).toFloat(), y + avatarSize)
    } else avatarRect.setEmpty()
  }

  private fun rowPadding(current: ChatThreadMessage) = when {
    albumTile -> 0
    current.continuesPreviousSenderRun -> px(1)
    else -> vertical
  }

  final override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    val width = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
    val current = message ?: run { setMeasuredDimension(width, 0); return }
    measureContent(width)
    val image = imageBounds
    if (albumTile && image != null) {
      for (i in 0..3) {
        val radius = if ((tileCorners and (1 shl i)) != 0) px(12).toFloat() else 0f
        cornerRadii[i * 2] = radius
        cornerRadii[i * 2 + 1] = radius
      }
      measuredPath.rewind()
      measuredPath.addRoundRect(image, cornerRadii, Path.Direction.CW)
    } else {
      shape.build(measuredPath, image ?: bubbleRect, current.mine, image != null,
        current.continuesPreviousSenderRun, current.continuesNextSenderRun)
    }
    val footer = if (metaLabel.isEmpty() || insideTime) 0 else
      px(3) + metaPaint.fontMetrics.run { kotlin.math.ceil((bottom - top).toDouble()).toInt() }
    val height = CellPlacement.height(bubbleRect.bottom.toInt(), rowPadding(current),
      if (avatarRect.isEmpty) 0 else avatarSize, footer)
    setMeasuredDimension(width, resolveSize(height, heightMeasureSpec))
  }

  protected abstract fun measureContent(width: Int)
  protected abstract fun drawContent(canvas: Canvas, current: ChatThreadMessage, box: RectF, changing: Boolean)

  final override fun onDraw(canvas: Canvas) {
    super.onDraw(canvas)
    val current = message ?: return
    val changing = change.fraction < 1f && !albumTile
    if (changing) change.interpolate(change.body, bubbleRect, paintedBody) else paintedBody.set(bubbleRect)
    imageBounds?.let { if (changing) change.interpolate(change.media, it, paintedImage) else paintedImage.set(it) }
    paintedTop = change.join(change.top, current.continuesPreviousSenderRun)
    paintedBottom = change.join(change.bottom, current.continuesNextSenderRun)
    drawnPath = if (changing) {
      val media = imageBounds != null
      shape.morph(movingPath, if (media) paintedImage else paintedBody, current.mine, media,
        paintedTop, paintedBottom)
      movingPath
    } else measuredPath
    recorded = !sendingOverlay
    drawContent(canvas, current, paintedBody, changing)
    drawAvatar(canvas, current)
    if (!sendingOverlay && !albumTile) {
      val blend = changing && (change.meta != metaLabel || change.inside != insideTime)
      if (blend) drawFooter(canvas, current, paintedBody, change.meta, change.inside,
        oldMetaRenderer, 1f - change.fraction)
      drawFooter(canvas, current, paintedBody, metaLabel,
        insideTime, metaRenderer, if (blend) change.fraction else 1f)
    }
  }

  protected fun drawnImageBounds() = paintedImage

  private fun drawAvatar(canvas: Canvas, current: ChatThreadMessage) {
    if (avatarRect.isEmpty) return
    val image = AvatarBitmapCache.get(resources, current.avatarId)
    if (image != null) {
      val save = canvas.save()
      avatarPath.reset()
      avatarPath.addCircle(avatarRect.centerX(), avatarRect.centerY(), avatarRect.width() / 2f, Path.Direction.CW)
      canvas.clipPath(avatarPath)
      avatarPaint.alpha = 255
      canvas.drawBitmap(image, null, avatarRect, avatarPaint)
      canvas.restoreToCount(save)
    } else {
      avatarPaint.color = ColorUtils.withAlpha(palette.tint, .20f)
      canvas.drawCircle(avatarRect.centerX(), avatarRect.centerY(), avatarRect.width() / 2f, avatarPaint)
      avatarTextPaint.textSize = chatTextPx(resources, 13f)
      avatarTextPaint.color = palette.bubbleTheirsText
      val label = (current.avatarLabel ?: current.sender ?: "?").trim().firstOrNull()?.uppercase() ?: "?"
      val baseline = avatarRect.centerY() - (avatarTextPaint.ascent() + avatarTextPaint.descent()) / 2f
      canvas.drawText(label, avatarRect.centerX(), baseline, avatarTextPaint)
    }
  }

  protected fun drawFooter(canvas: Canvas, current: ChatThreadMessage, box: RectF, meta: String,
                         insideTime: Boolean, renderer: StableMetaRenderer, opacity: Float) {
    if (meta.isNotEmpty() && opacity > 0f) {
      val savedColor = metaPaint.color
      val saved = metaPaint.alpha
      metaPaint.alpha = (saved * opacity).toInt()
      val image = imageBounds
      if (mediaFooterOverlay && image != null && !image.isEmpty) {
        val width = renderer.width(meta, metaPaint)
        val right = image.right + box.left - bubbleRect.left - px(6)
        val bottom = image.bottom + box.top - bubbleRect.top - px(6)
        val height = metaPaint.descent() - metaPaint.ascent()
        mediaFooterPaint.color = Color.BLACK
        mediaFooterPaint.alpha = (150 * opacity).toInt()
        canvas.drawRoundRect(right - width - px(10), bottom - height - px(4),
          right, bottom, px(8).toFloat(), px(8).toFloat(), mediaFooterPaint)
        metaPaint.color = Color.WHITE
        metaPaint.alpha = (255 * opacity).toInt()
        renderer.draw(canvas, meta, metaPaint, right - width - px(5),
          bottom - px(2) - metaPaint.descent())
        metaPaint.color = savedColor
        return
      }
      val baseline = if (insideTime) box.bottom - bubblePadV - metaPaint.descent()
        else box.bottom + px(3) - metaPaint.fontMetrics.top
      val width = renderer.width(meta, metaPaint)
      val x = if (insideTime) box.right - bubblePadH - width
        else if (current.mine) box.right - width else box.left
      renderer.draw(canvas, meta, metaPaint, x, baseline)
      metaPaint.color = savedColor
    }
  }

}
