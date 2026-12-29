package expo.modules.chatthread

/** Delivery deadlines apply to each message, including while discovery is offline. */
internal object NativeDeliveryRetention {
  const val DAY = 86_400_000L
  const val TEXT_TTL = 30 * DAY
  const val FILE_TTL = 7 * DAY
  const val FILE_MAX_TTL = 30 * DAY

  fun backoff(attempt: Int): Long = when {
    attempt < 10 -> minOf(300_000L, 2_000L * (1L shl attempt.coerceAtLeast(0)))
    attempt < 16 -> 3_600_000L
    else -> 6 * 3_600_000L
  }
}
