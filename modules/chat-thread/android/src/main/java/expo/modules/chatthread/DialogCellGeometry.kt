package expo.modules.chatthread

/** Horizontal slots use logical start coordinates, independent of text direction. */
internal data class DialogSlot(val start: Int, val width: Int) {
  val end get() = start + width
  fun left(total: Int, rtl: Boolean) = if (rtl) total - end else start
}

internal class DialogCellGeometry(
  width: Int, density: Float, actionWidth: Int, timeWidth: Int, statusWidth: Int,
  badgeWidth: Int, visual: Boolean, avatarDiameter: Int? = null, badgeGutter: Int = 0,
) {
  private fun dp(value: Int) = (value * scale + .5f).toInt()
  private val scale = density
  private val margin = minOf(dp(11), width / 4)
  private val end = width - minOf(dp(16), width / 4)
  val action = DialogSlot(end - actionWidth.coerceIn(0, end - margin), actionWidth.coerceIn(0, end - margin))
  private val bodyEnd = (action.start - if (action.width > 0) dp(6) else 0).coerceAtLeast(margin)
  val avatar = DialogSlot(margin, minOf(avatarDiameter ?: dp(52), bodyEnd - margin - badgeGutter).coerceAtLeast(0))
  private val start = minOf(bodyEnd, avatar.end + badgeGutter + dp(9))
  private val space = bodyEnd - start
  private fun before(slot: DialogSlot, gap: Int) =
    (slot.start - if (slot.width > 0) dp(gap) else 0).coerceAtLeast(start)
  private fun trailing(right: Int, wanted: Int) =
    wanted.coerceIn(0, right - start).let { DialogSlot(right - it, it) }

  val time = trailing(bodyEnd, minOf(timeWidth, dp(92), space * 2 / 5))
  private val statusEnd = before(time, 8)
  val status = trailing(statusEnd, statusWidth.takeIf { statusEnd - start >= it + dp(52) } ?: 0)
  val title = DialogSlot(start, before(status, 5) - start)
  val badge = trailing(bodyEnd, badgeWidth)
  private val previewEnd = before(badge, 6)
  val media = DialogSlot(start, if (visual && previewEnd - start >= dp(26)) dp(26) else 0)
  private val previewStart = minOf(previewEnd, media.end + if (media.width > 0) dp(7) else 0)
  val preview = DialogSlot(previewStart, previewEnd - previewStart)
}

/** Bound the work needed for a single visible line, even for a pasted document. */
internal fun dialogLineText(text: String, limit: Int = 512): String {
  var end = minOf(limit, text.length)
  if (end in 1 until text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
  val line = text.substring(0, end).replace('\n', ' ').replace('\r', ' ')
  return if (end < text.length) line + "…" else line
}
