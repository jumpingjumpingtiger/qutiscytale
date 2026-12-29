package expo.modules.chatthread

/** Bounds the opening work while allowing the reader to extend either edge. */
internal object NativeUnreadWindowPolicy {
  const val LARGE_UNREAD = 48
  const val BEFORE = 16
  const val AFTER = 48
  const val PAGE = 50
  const val MAX_WINDOW = 100_000

  fun needsAnchor(unread: Int, explicitTarget: String?, forceTail: Boolean, warmOnly: Boolean): Boolean =
    unread > 0 && explicitTarget == null && !forceTail && !warmOnly

  fun extend(current: Int): Int = (current.coerceIn(1, MAX_WINDOW) + PAGE).coerceAtMost(MAX_WINDOW)
}
