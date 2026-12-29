package expo.modules.chatthread

/** Only the fully presented top page of a visible host receives resume. */
internal class PageVisibility<T : Any>(
  private val shown: (T) -> Unit,
  private val covered: (T) -> Unit,
) {
  private var hostVisible = false
  private var settled: T? = null
  private var active: T? = null

  fun host(visible: Boolean) {
    hostVisible = visible
    reconcile()
  }

  fun settle(page: T?) {
    settled = page
    reconcile()
  }

  private fun reconcile() {
    val next = if (hostVisible) settled else null
    if (next === active) return
    val old = active
    active = null
    if (old != null) covered(old)
    // The cover callback can synchronously trigger another navigation.
    if (next != null && hostVisible && next === settled && active == null) {
      active = next
      shown(next)
    }
  }
}
