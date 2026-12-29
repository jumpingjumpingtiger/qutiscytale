package expo.modules.chatthread

/** Emits the Plaza transition-ready signal once both native snapshots exist. */
internal class NativePlazaPageReadiness {
  private var feedReady = false
  private var sessionReady = false
  private var emitted = false

  fun markFeedReady(): Boolean {
    feedReady = true
    return consumeIfReady()
  }

  fun markSessionReady(): Boolean {
    sessionReady = true
    return consumeIfReady()
  }

  fun reset() {
    feedReady = false
    sessionReady = false
    emitted = false
  }

  private fun consumeIfReady(): Boolean {
    if (emitted || !feedReady || !sessionReady) return false
    emitted = true
    return true
  }
}
