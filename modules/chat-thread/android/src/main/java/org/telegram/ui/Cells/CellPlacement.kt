package org.telegram.ui.Cells

/** Forward rows reserve the sender gutter even when a joined avatar is hidden. */
internal object CellPlacement {
  fun available(width: Int, side: Int, gutter: Int, tile: Boolean) =
    if (tile) width else (width - 2 * side - gutter).coerceAtLeast(1)

  fun left(width: Int, body: Int, side: Int, gutter: Int, mine: Boolean, tile: Boolean) = when {
    tile -> 0
    mine -> width - side - gutter - body
    else -> side + gutter
  }

  fun height(bottom: Int, padding: Int, avatar: Int, footer: Int) =
    maxOf(padding + avatar, bottom + footer) + padding
}
