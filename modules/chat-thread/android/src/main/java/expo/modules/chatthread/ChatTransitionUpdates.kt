package expo.modules.chatthread

/** Freeze a complete grouped snapshot together, including its neighbor flags.
 * All requests are made on the main thread. First layout is always allowed. */
internal class ChatTransitionUpdates<P> {
  var frozen = false
    private set
  private var diff: (() -> Unit)? = null
  private var colors = false
  private val progress = mutableMapOf<String, P>()

  fun freeze() { frozen = true }

  fun submitDiff(apply: () -> Unit) {
    if (frozen) diff = apply else apply()
  }

  fun deferProgress(updates: Map<String, P>): Boolean {
    if (!frozen) return false
    progress.putAll(updates)
    return true
  }

  fun deferColors(): Boolean {
    if (frozen) colors = true
    return frozen
  }

  fun thaw(newSnapshot: Boolean, applyProgress: (Map<String, P>) -> Unit, refresh: () -> Unit) {
    if (!frozen) return
    val apply = diff
    val repaint = colors
    val updates = progress.toMap()
    reset()
    if (!newSnapshot) apply?.invoke()
    if (updates.isNotEmpty()) applyProgress(updates)
    if (repaint) refresh()
  }

  fun reset() {
    frozen = false
    diff = null
    colors = false
    progress.clear()
  }
}

/** A diff started before IME prepare may finish while the keyboard owns the list. */
internal class PendingViewportDiff {
  private var deferred: (() -> Unit)? = null
  val pending get() = deferred != null

  fun submit(moving: Boolean, apply: () -> Unit) {
    deferred = if (moving) apply else null
    if (!moving) apply()
  }

  fun drain(newSnapshot: Boolean) {
    val apply = deferred
    clear()
    if (!newSnapshot) apply?.invoke()
  }

  fun clear() { deferred = null }
}
