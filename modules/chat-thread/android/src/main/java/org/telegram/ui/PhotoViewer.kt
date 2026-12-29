/*
 * Adapted from Telegram Android PhotoViewer.onDoubleTap / animateTo and
 * closePhoto. GPL v2, see third_party/telegram-ui/NOTICE.md.
 */
package org.telegram.ui

internal object PhotoViewer {
  data class Axis(val origin: Float, val offset: Float)

  // Capture the untransformed origin and compensate for moving the pivot.
  // A quick Back may interrupt the forward animation at any scale.
  fun axis(screen: Float, scale: Float, translation: Float, oldPivot: Float, pivot: Float): Axis {
    val origin = screen - translation - oldPivot * (1f - scale)
    return Axis(origin, translation + (oldPivot - pivot) * (1f - scale))
  }

  fun zoomOffset(pan: Float, focus: Float, ratio: Float, extent: Float, viewport: Float): Float {
    val limit = ((extent - viewport) * .5f).coerceAtLeast(0f)
    return (focus - (focus - pan) * ratio).coerceIn(-limit, limit)
  }

  fun returnScale(sourceWidth: Float, contentWidth: Float): Float =
    (sourceWidth / contentWidth.coerceAtLeast(1f)).coerceIn(.001f, 1f)
}
