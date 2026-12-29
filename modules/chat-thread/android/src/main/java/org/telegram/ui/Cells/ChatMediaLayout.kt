/* Local ChatMessageCell media geometry. GPL v2, see third_party/telegram-ui/NOTICE.md. */
package org.telegram.ui.Cells

internal object ChatMediaLayout {
  data class Size(val width: Int, val height: Int)

  // No bitmap or poster dimensions here. A decode cannot resize the row.
  fun measure(kind: String?, sourceWidth: Int, sourceHeight: Int, limit: Int, heightLimit: Int,
              tileHeight: Int, density: Float): Size {
    fun dp(value: Int) = (value * density + .5f).toInt().coerceAtLeast(1)
    val w = limit.coerceAtLeast(1)
    if (tileHeight > 0) return Size(w, tileHeight)
    if (kind != "image" && kind != "video") return Size(w, dp(76))
    val h = heightLimit.coerceAtLeast(1)
    val legacy = sourceWidth <= 0 || sourceHeight <= 0
    if (legacy && kind == "image") return Size(w, minOf(h, dp(180)))
    val x = if (legacy) 9 else sourceWidth
    val y = if (legacy) 16 else sourceHeight
    val scale = minOf(w.toFloat() / x, h.toFloat() / y)
    // FIT_CENTER keeps extreme panoramas intact. Leave space for play and
    // progress controls even for tiny or very narrow attachment descriptors.
    return Size((x * scale).toInt().coerceIn(minOf(w, dp(96)), w),
      (y * scale).toInt().coerceIn(minOf(h, dp(72)), h))
  }
}
