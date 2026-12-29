package expo.modules.lantransport

/** Leave headroom below the receiver's shared 800-packet/s token budget. */
internal object PlazaSendPacing {
  const val PACKETS_PER_SECOND = 700L
  const val INTERVAL_NANOS = 1_000_000_000L / PACKETS_PER_SECOND

  fun nextDeadline(previous: Long, now: Long): Long = maxOf(previous + INTERVAL_NANOS, now)
}
