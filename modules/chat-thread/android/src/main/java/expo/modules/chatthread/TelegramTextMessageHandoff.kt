package expo.modules.chatthread

import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import org.telegram.ui.TextMessageEnterTransition

/**
 * Local adaptation of TextMessageEnterTransition. The source and destination
 * layouts remain separate when wrapping or text colors differ. The destination
 * cell owns hit testing and layout while this overlay paints the flight.
 */
internal class TelegramTextMessageHandoff(
  private val host: ViewGroup,
  private val cell: CanvasTextMessageCell,
  private val id: String,
  private val origin: Origin,
  private val list: View,
  private val finished: (TelegramTextMessageHandoff) -> Unit,
) : View(host.context) {
  data class Origin(
    val layout: StaticLayout,
    val textX: Float,
    val textY: Float,
    val bubble: RectF,
    val capturedAt: Long,
  )

  private val owner = Any()
  private val hostLocation = IntArray(2)
  private val cellLocation = IntArray(2)
  private val target = RectF()
  private val listLocation = IntArray(2)
  private val transition = TextMessageEnterTransition(resources.displayMetrics.density)
  private val renderer = TextMessageEnterTransition.Cell { canvas, bounds, destination, vertical, horizontal, alpha ->
    cell.drawTextHandoff(canvas, bounds, destination, origin, vertical, horizontal, alpha)
  }
  private var progress = 0f
  private var arrivalOffset = 0f
  private var ended = false
  private var cancelPosted = false

  fun start(): Boolean {
    if (host.width <= 0 || host.height <= 0 || !host.isAttachedToWindow || !cell.beginTextHandoff(id, owner, origin.layout.text.toString())) return false
    measure(MeasureSpec.makeMeasureSpec(host.width, MeasureSpec.EXACTLY),
      MeasureSpec.makeMeasureSpec(host.height, MeasureSpec.EXACTLY))
    layout(0, 0, host.width, host.height)
    host.overlay.add(this)
    return true
  }

  fun advance(fraction: Float, offset: Float) {
    if (ended) return
    progress = fraction
    arrivalOffset = offset
    if (fraction >= 1f) finish() else invalidate()
  }

  override fun onDraw(canvas: Canvas) {
    if (ended) return
    if (!cell.isAttachedToWindow || !cell.textHandoffOwnedBy(owner)) {
      if (!cancelPosted) { cancelPosted = true; post { cancel() } }
      return
    }
    host.getLocationInWindow(hostLocation)
    cell.getLocationInWindow(cellLocation)
    val dx = (cellLocation[0] - hostLocation[0]).toFloat()
    val dy = (cellLocation[1] - hostLocation[1]).toFloat()
    if (!cell.textHandoffBounds(target)) return
    // Exclude only our own displacement. A newer send can still move this destination.
    target.offset(dx, dy - arrivalOffset)
    list.getLocationInWindow(listLocation)
    val listY = (listLocation[1] - hostLocation[1]).toFloat()
    transition.onDraw(canvas, renderer, origin.bubble, target, progress, width, height,
      listY + list.paddingTop, listY + list.height - list.paddingBottom)
  }

  fun cancel() {
    finish()
  }

  private fun finish() {
    if (ended) return
    ended = true
    host.overlay.remove(this)
    cell.endTextHandoff(owner)
    finished(this)
  }

  companion object {
    fun capture(input: EditText, host: View, text: String): Origin? {
      if (!ChatMotion.animationsEnabled() || !input.isAttachedToWindow || input.width <= 0 ||
        input.text.toString() != text || (input.layout?.lineCount ?: 0) !in 1..10) return null
      val paint = TextPaint(input.paint).apply { color = input.currentTextColor }
      val width = (input.width - input.compoundPaddingLeft - input.compoundPaddingRight).coerceAtLeast(1)
      val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setIncludePad(false).setBreakStrategy(input.breakStrategy)
        .setHyphenationFrequency(input.hyphenationFrequency).build()
      if (layout.lineCount > 10) return null
      val a = IntArray(2); val b = IntArray(2)
      input.getLocationInWindow(a); host.getLocationInWindow(b)
      val x = (a[0] - b[0] + input.compoundPaddingLeft - input.scrollX).toFloat()
      val y = (a[1] - b[1] + input.totalPaddingTop - input.scrollY).toFloat()
      val density = host.resources.displayMetrics.density
      val hp = 12f * density
      val vp = 7f * density
      val right = (0 until layout.lineCount).maxOf { layout.getLineRight(it) }
      return Origin(layout, x, y, RectF(x - hp, y - vp, x + right + hp,
        y + layout.height + vp), SystemClock.uptimeMillis())
    }
  }
}
