package expo.modules.chatthread

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.style.ReplacementSpan
import androidx.core.graphics.ColorUtils

/** Keep footer text and receipt icons subdued while preserving readable contrast. */
internal fun messageMetadataColor(bubble: Int, foreground: Int): Int {
  val background = ColorUtils.setAlphaComponent(bubble, 255)
  val ink = ColorUtils.setAlphaComponent(foreground, 255)
  var weight = .64f
  var color = ColorUtils.blendARGB(background, ink, weight)
  while (weight < 1f && ColorUtils.calculateContrast(color, background) < 4.5) {
    weight = (weight + .08f).coerceAtMost(1f)
    color = ColorUtils.blendARGB(background, ink, weight)
  }
  return color
}

/** Private markers are drawn by the same renderer used for measuring the footer. */
internal object ChatMessageMetadata {
  private const val CLOCK = '\uE100'
  private const val SENT = '\uE101'
  private const val DELIVERED = '\uE102'
  private const val PEOPLE = '\uE103'
  private const val FAILED = '\uE104'
  private const val EXPIRED = '\uE105'
  const val PEOPLE_MARKER = PEOPLE

  fun receiptCount(count: Long): String = if (count > 99) "99+" else count.coerceAtLeast(0).toString()

  fun label(message: ChatThreadMessage): String {
    if (!message.messageMetaVisible) return ""
    val time = message.time?.trim().orEmpty()
    val status = message.status?.trim().orEmpty()
    if (!message.mine || status.isEmpty()) return time
    val state = when {
      status.contains("queued", true) || status.contains("sending", true) -> CLOCK
      status.contains("expired", true) -> EXPIRED
      status.contains("failed", true) || status.contains("rejected", true) -> FAILED
      status.contains("delivered", true) -> DELIVERED
      else -> SENT
    }
    // Group receipts arrive independently. Keep showing the count while the
    // overall message is still delivering to other members.
    val count = RECEIPTS.find(status)?.groupValues?.get(1)
    return buildString {
      if (time.isNotEmpty()) { append(time); append('\u2009') }
      append(state)
      if (count != null) {
        append('\u2009'); append(PEOPLE); append('\u2009')
        append(receiptCount(count.toLongOrNull() ?: Long.MAX_VALUE))
      }
    }
  }

  /** Reserve the same outgoing footer width while receipts and delivery state change. */
  fun reserved(message: ChatThreadMessage, group: Boolean): String {
    if (!message.mine || !message.messageMetaVisible || message.status.isNullOrBlank()) return label(message)
    val time = message.time?.trim().orEmpty()
    return buildString {
      if (time.isNotEmpty()) { append(time); append('\u2009') }
      append(DELIVERED)
      if (group) { append('\u2009'); append(PEOPLE); append('\u2009'); append("99+") }
    }
  }

  fun accessibilityLabel(message: ChatThreadMessage): String = buildList {
    message.sender?.takeIf { it.isNotBlank() }?.let(::add)
    message.text.takeIf { it.isNotBlank() }?.let(::add)
      ?: message.fileName?.takeIf { it.isNotBlank() }?.let(::add)
    message.time?.takeIf { it.isNotBlank() }?.let(::add)
    if (message.mine) message.status?.takeIf { it.isNotBlank() }?.let { status ->
      add(if (status.contains("delivered", true)) status else status.substringBefore(" · "))
    }
  }.joinToString(", ")

  private val RECEIPTS = Regex("Received\\s+(\\d+)", RegexOption.IGNORE_CASE)

  fun iconSpan(char: Char): ReplacementSpan? = if (char in CLOCK..EXPIRED) Icon(char) else null

  private class Icon(private val icon: Char) : ReplacementSpan() {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private fun size(paint: Paint) = (paint.textSize * 1.5f + .5f).toInt().coerceAtLeast(1)
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?) = size(paint)
    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
                      top: Int, y: Int, bottom: Int, paint: Paint) {
      val side = size(paint).toFloat()
      val save = canvas.save()
      canvas.translate(x, y + paint.ascent() / 2f + paint.descent() / 2f - side / 2f)
      canvas.scale(side / 16f, side / 16f)
      val p = ink.apply {
        color = paint.color
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
      }
      when (icon) {
        CLOCK -> {
          canvas.drawCircle(8f, 8f, 5.7f, p)
          canvas.drawLine(8f, 4.5f, 8f, 8f, p)
          canvas.drawLine(8f, 8f, 10.5f, 9.5f, p)
        }
        SENT, DELIVERED -> {
          fun check(dx: Float) {
            path.rewind()
            path.apply {
              moveTo(2f + dx, 8f)
              lineTo(5f + dx, 11f)
              lineTo(10f + dx, 5f)
            }
            canvas.drawPath(path, p)
          }
          if (icon == DELIVERED) { check(-.5f); check(4f) }
          else check(2f)
        }
        PEOPLE -> {
          p.style = Paint.Style.FILL
          canvas.drawCircle(6f, 5.1f, 2.4f, p)
          canvas.drawCircle(12f, 5.8f, 2f, p)
          path.rewind()
          path.apply {
            moveTo(1f, 13.5f)
            cubicTo(1f, 7.5f, 11f, 7.5f, 11f, 13.5f)
            close()
            moveTo(11.5f, 9f)
            cubicTo(14.3f, 8.9f, 15.5f, 10.8f, 15.5f, 13.5f)
            lineTo(12.3f, 13.5f)
            cubicTo(12.3f, 11.8f, 12f, 10.4f, 11.5f, 9f)
            close()
          }
          canvas.drawPath(path, p)
        }
        FAILED -> {
          canvas.drawCircle(8f, 8f, 5.7f, p)
          canvas.drawLine(8f, 4.8f, 8f, 8.5f, p)
          canvas.drawPoint(8f, 11f, p)
        }
        EXPIRED -> {
          p.color = 0xffd64b45.toInt()
          canvas.drawCircle(8f, 8f, 5.7f, p)
          canvas.drawLine(8f, 4.5f, 8f, 8f, p)
          canvas.drawLine(8f, 8f, 10.5f, 9.5f, p)
          canvas.drawLine(3f, 13f, 13f, 3f, p)
        }
      }
      canvas.restoreToCount(save)
    }
  }
}
