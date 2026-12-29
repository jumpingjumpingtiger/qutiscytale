package expo.modules.chatthread

/** Pure thresholds for the native window's left-edge back gesture. */
internal object NativeEdgeBackPolicy {
  // Standalone details sit above a transparent staging surface. That surface
  // must never become the destination of a back navigation.
  fun hasPreviousPage(depth: Int, profileOnly: Boolean, membersOnly: Boolean): Boolean =
    depth > (if (profileOnly || membersOnly) 2 else 1)

  const val VELOCITY_THRESHOLD_DP = 900f
  private const val DISTANCE_FRACTION = 0.12f
  private const val PROJECTED_FINISH_SECONDS = 0.22f
  private const val HORIZONTAL_VELOCITY_RATIO = 1.3f

  /** Map the same distance used to commit back to the short page travel.
   * The old ratio saturated after a few pixels, so most of the drag appeared
   * stationary before the exit started.
   */
  fun translation(distance: Float, travel: Float, width: Float): Float {
    if (travel <= 0f || distance <= 0f || width <= 0f) return 0f
    val progress = (distance / (width * DISTANCE_FRACTION)).coerceIn(0f, 1f)
    return travel * progress * (2f - progress)
  }

  fun shouldStart(
    startedAtLeftEdge: Boolean,
    deltaX: Float,
    deltaY: Float,
    touchSlop: Float,
  ): Boolean = startedAtLeftEdge && deltaX > touchSlop && deltaX > kotlin.math.abs(deltaY) * 1.3f

  fun shouldFinish(
    cancelled: Boolean,
    deltaX: Float,
    deltaY: Float,
    velocityX: Float,
    velocityY: Float,
    width: Float,
    density: Float,
  ): Boolean {
    if (cancelled || width <= 0f || density <= 0f || deltaX <= 0f || velocityX < 0f) return false
    val thresholdDistance = width * DISTANCE_FRACTION
    val remaining = (thresholdDistance - deltaX).coerceAtLeast(0f)
    val horizontalDisplacement = deltaX > kotlin.math.abs(deltaY) * HORIZONTAL_VELOCITY_RATIO
    val horizontalSwipe = horizontalDisplacement &&
      velocityX > kotlin.math.abs(velocityY) * HORIZONTAL_VELOCITY_RATIO
    val fastEnoughToFinish = horizontalSwipe && velocityX >= VELOCITY_THRESHOLD_DP * density &&
      remaining / velocityX <= PROJECTED_FINISH_SECONDS
    return horizontalDisplacement && (deltaX >= thresholdDistance || fastEnoughToFinish)
  }
}
