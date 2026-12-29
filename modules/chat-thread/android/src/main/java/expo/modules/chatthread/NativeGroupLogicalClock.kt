package expo.modules.chatthread

import java.util.concurrent.atomic.AtomicLong

/** A wall-time-assisted logical clock. Observed values must come from the
 * persisted conversation so causality survives process restarts.
 */
internal class NativeGroupLogicalClock {
  private val last = AtomicLong(0)

  fun next(now: Long, observed: Long): Long {
    require(observed in 0..9_999_999_999_998L) { "Group logical clock is out of range" }
    return last.updateAndGet { previous -> maxOf(now, previous + 1L, observed + 1L) }
  }
}
