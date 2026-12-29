package expo.modules.chatthread

/** Counts complete emoji sequences for the large-emoji message layout. */
internal object EmojiOnlyText {
  fun count(text: String): Int {
    if (text.length > 128) return 0
    val points = text.codePoints().toArray()
    var i = 0
    var count = 0
    fun variation() { if (i < points.size && points[i] == 0xFE0F) i++ }
    fun modifier() { if (i < points.size && points[i] in 0x1F3FB..0x1F3FF) i++ }
    fun base(): Boolean {
      if (i >= points.size) return false
      val p = points[i]
      if (p in 0x1F3FB..0x1F3FF || p in 0x1F1E6..0x1F1FF) return false
      val hasVariation = i + 1 < points.size && points[i + 1] == 0xFE0F
      val defaultSymbol = p in 0x2614..0x2615 || p in 0x2648..0x2653 ||
        p in 0x26AA..0x26AB || p in 0x26BD..0x26BE || p in 0x26C4..0x26C5 ||
        p in 0x26F2..0x26F3 || p in 0x270A..0x270B || p in 0x2753..0x2755 ||
        p in 0x2795..0x2797 || p in setOf(0x267F, 0x2693, 0x26A1, 0x26CE, 0x26D4,
          0x26EA, 0x26F5, 0x26FA, 0x26FD, 0x2705, 0x2728, 0x274C, 0x274E, 0x2757, 0x27B0, 0x27BF)
      val variationSymbol = hasVariation && (p in 0x2600..0x27BF ||
        p in setOf(0x00A9, 0x00AE, 0x203C, 0x2049, 0x2122, 0x2139, 0x3030, 0x303D, 0x3297, 0x3299))
      if (p !in 0x1F300..0x1FAFF && p != 0x1F004 && p != 0x1F0CF &&
        !defaultSymbol && !variationSymbol) return false
      i++
      variation()
      modifier()
      return true
    }
    while (i < points.size) {
      if (points[i] == '\n'.code || points[i] == '\r'.code) return 0
      if (Character.isWhitespace(points[i])) { i++; continue }
      val p = points[i]
      when {
        p in 0x1F1E6..0x1F1FF -> {
          if (i + 1 >= points.size || points[i + 1] !in 0x1F1E6..0x1F1FF) return 0
          i += 2
        }
        p == '#'.code || p == '*'.code || p in '0'.code..'9'.code -> {
          i++
          variation()
          if (i >= points.size || points[i] != 0x20E3) return 0
          i++
        }
        else -> {
          if (!base()) return 0
          while (i < points.size && points[i] == 0x200D) {
            i++
            if (!base()) return 0
          }
          while (i < points.size && points[i] in 0xE0020..0xE007E) i++
          if (i < points.size && points[i] == 0xE007F) i++
        }
      }
      if (++count > 3) return 0
    }
    return count
  }

  fun textSize(count: Int): Float = when (count) {
    1 -> 52f
    2 -> 42f
    3 -> 34f
    else -> 16f
  }
}
