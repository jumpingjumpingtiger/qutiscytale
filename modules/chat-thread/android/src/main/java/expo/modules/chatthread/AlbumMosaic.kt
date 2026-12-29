package expo.modules.chatthread

import kotlin.math.abs

internal data class AlbumTileLayout(
  val span: Int,
  val rowHeight: Float,
  val firstInRow: Boolean,
  val lastInRow: Boolean,
  val firstRow: Boolean,
  val lastRow: Boolean,
)

internal data class AlbumRect(val left: Float, val top: Float, val right: Float, val bottom: Float)
internal data class VerticalAlbum(val height: Float, val tiles: List<AlbumRect>)

/**
 * Row-based adaptation of Telegram MessageObject.GroupedMessages.calculate.
 * Ratios determine widths. Candidate rows are scored against a compact total
 * height, with a penalty for decreasing row counts and very short rows.
 */
internal object AlbumMosaic {
  const val SPANS = 60

  fun horizontal(ratios: List<Float>): VerticalAlbum {
    val tiles = calculate(ratios)
    if (tiles.isEmpty()) return VerticalAlbum(1f, emptyList())
    val total = tiles.filter { it.firstInRow }.sumOf { it.rowHeight.toDouble() }.toFloat()
    var x = 0f
    var y = 0f
    val rects = tiles.map { tile ->
      if (tile.firstInRow) x = 0f
      val right = if (tile.lastInRow) 1f else x + tile.span.toFloat() / SPANS
      val bottom = if (tile.lastRow) 1f else (y + tile.rowHeight / total).coerceAtMost(1f)
      val rect = AlbumRect(x, y, right, bottom)
      x = right
      if (tile.lastInRow) y = bottom
      rect
    }
    return VerticalAlbum(total, rects)
  }

  private const val MAX_HEIGHT = 814f / 800f
  private fun ratio(value: Float) = if (value.isFinite() && value > 0f) value.coerceIn(.1f, 10f) else 1f

  fun vertical(ratios: List<Float>): VerticalAlbum? {
    if (ratios.size !in 3..4) return null
    val r = ratios.map(::ratio)
    if (r.any { it > 2f } || (r.size == 3 && r[0] >= .8f) || (r.size == 4 && r[0] > 1.2f)) return null
    val rightWidth: Float
    val breaks: List<Float>
    if (r.size == 3) {
      val lower = minOf(MAX_HEIGHT / 2, r[1] / (r[1] + r[2]))
      val upper = MAX_HEIGHT - lower
      rightWidth = minOf(lower * r[2], upper * r[1]).coerceIn(.3f, .5f)
      breaks = listOf(0f, (upper / MAX_HEIGHT).coerceAtMost(.78f), 1f)
    } else {
      rightWidth = (MAX_HEIGHT / (1f / r[1] + 1f / r[2] + 1f / r[3])).coerceIn(.3f, .64f)
      val upper = (rightWidth / r[1] / MAX_HEIGHT).coerceIn(.22f, .33f)
      val middle = (rightWidth / r[2] / MAX_HEIGHT).coerceIn(.22f, .33f)
      breaks = listOf(0f, upper, upper + middle, 1f)
    }
    val split = 1f - rightWidth
    return VerticalAlbum(MAX_HEIGHT, listOf(AlbumRect(0f, 0f, split, 1f)) +
      breaks.zipWithNext { top, bottom -> AlbumRect(split, top, 1f, bottom) })
  }

  private fun small(r: List<Float>, average: Float): List<AlbumTileLayout> {
    fun row(spans: List<Int>, height: Float, first: Boolean, last: Boolean) =
      spans.mapIndexed { i, span -> AlbumTileLayout(span, height, i == 0, i == spans.lastIndex, first, last) }
    if (r.size == 2) {
      val wide = r.all { it > 1.2f }
      if (wide && average > 1.4f / MAX_HEIGHT && r[0] - r[1] < .2f) {
        val h = minOf(1f / r[0], 1f / r[1], MAX_HEIGHT / 2)
        return row(listOf(SPANS), h, true, false) + row(listOf(SPANS), h, false, true)
      }
      val left = if (wide || r.all { it in .8f..1.2f }) SPANS / 2 else
        (SPANS * r[0] / (r[0] + r[1])).toInt().coerceIn(18, 36)
      val h = minOf(left / (SPANS * r[0]), (SPANS - left) / (SPANS * r[1]), MAX_HEIGHT)
      return row(listOf(left, SPANS - left), h, true, true)
    }
    val top = minOf(1f / r[0], MAX_HEIGHT * .66f)
    val lead = row(listOf(SPANS), top, true, false)
    if (r.size == 3) return lead + row(listOf(30, 30),
      minOf(MAX_HEIGHT - top, .5f / r[1], .5f / r[2]).coerceAtLeast(.24f), false, true)
    val h = 1f / (r[1] + r[2] + r[3])
    val left = (SPANS * h * r[1]).toInt().coerceIn(18, 24)
    val right = (SPANS * h * r[3]).toInt().coerceIn(20, SPANS - left - 10)
    return lead + row(listOf(left, SPANS - left - right, right),
      minOf(MAX_HEIGHT - top, h).coerceAtLeast(.24f), false, true)
  }

  fun calculate(input: List<Float>): List<AlbumTileLayout> {
    if (input.size !in 2..10) return emptyList()
    val ratios = input.map(::ratio)
    val average = (1f + ratios.sum()) / ratios.size
    if (ratios.size <= 4 && ratios.none { it > 2f }) return small(ratios, average)
    val cropped = ratios.map {
      (if (average > 1.1) maxOf(1f, it) else minOf(1f, it)).coerceIn(2f / 3f, 1.7f)
    }
    val rows = run {
        var best = emptyList<Int>()
        var bestScore = Float.MAX_VALUE
        fun visit(start: Int, counts: List<Int>, heights: List<Float>) {
          if (start == cropped.size) {
            if (counts.size < 2 || (4 in counts && counts.size != 3)) return
            val decreasing = counts.zipWithNext().any { (a, b) -> a > b }
            var score = abs(heights.sum() - 4f / 3f)
            if (decreasing) score *= 1.2f
            if ((heights.minOrNull() ?: 0f) < .28f) score *= 1.5f
            if (score < bestScore) { bestScore = score; best = counts }
            return
          }
          if (counts.size == 4) return
          var sum = 0f
          val limit = if (counts.size == 1 && average < .85f) 4 else 3
          for (n in 1..minOf(limit, cropped.size - start)) {
            sum += cropped[start + n - 1]
            visit(start + n, counts + n, heights + 1f / sum)
          }
        }
        visit(0, emptyList(), emptyList())
        best
    }
    if (rows.isEmpty()) return emptyList()
    val result = ArrayList<AlbumTileLayout>(ratios.size)
    var offset = 0
    rows.forEachIndexed { row, count ->
      val sum = (offset until offset + count).sumOf { cropped[it].toDouble() }.toFloat()
      val height = (1f / sum).coerceIn(.28f, .95f)
      var remaining = SPANS
      for (column in 0 until count) {
        val left = count - column - 1
        val span = if (left == 0) remaining else
          (SPANS * cropped[offset + column] / sum).toInt().coerceIn(1, remaining - left)
        result += AlbumTileLayout(span, height, column == 0, left == 0, row == 0, row == rows.lastIndex)
        remaining -= span
      }
      offset += count
    }
    return result
  }
}
