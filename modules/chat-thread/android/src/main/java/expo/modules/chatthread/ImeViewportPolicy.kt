package expo.modules.chatthread

/** All dimensions use the same local coordinate space, in pixels. */
internal object ImeViewportPolicy {
  fun restBottom(top: Int, height: Int, spacer: Int, translation: Float): Float =
    top + height + spacer - translation

  /** KC and native insets share window coordinates, even in a fitted child view. */
  fun windowHeightToLocalLift(composerRestBottom: Float, windowBottom: Int, imeHeight: Int): Int =
    if (imeHeight <= 0) 0
    else Math.round(composerRestBottom - windowBottom + imeHeight).coerceAtLeast(0)

  fun isShortThread(itemCount: Int, contentHeight: Int, closedViewportHeight: Int): Boolean =
    itemCount == 0 || (contentHeight > 0 && contentHeight <= closedViewportHeight)

  fun tailOverflow(contentHeight: Int, visibleHeight: Int, scrollOffset: Int): Int =
    (contentHeight - visibleHeight - scrollOffset.coerceAtLeast(0)).coerceAtLeast(0)

  /** Return only the existing list displacement, on the keyboard's own curve. */
  fun shortReturnTranslation(startTranslation: Float, startLift: Float, lift: Int): Float =
    if (startLift <= 0f) startTranslation
    else startTranslation * (lift.coerceAtLeast(0) / startLift).coerceIn(0f, 1f)

  /** Move a short thread only by the amount its tail overlaps the raised composer. */
  fun shortThreadOverlapTranslation(
    tailBottom: Float,
    composerTop: Float,
    currentListTranslation: Float,
    gap: Float,
  ): Float = minOf(0f, composerTop - gap - (tailBottom - currentListTranslation))
}
