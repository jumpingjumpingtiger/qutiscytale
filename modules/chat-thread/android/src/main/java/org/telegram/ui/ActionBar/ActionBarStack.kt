/*
 * Local stack adaptation of Telegram Android ActionBarLayout.presentFragment,
 * onBackStarted and onSlideAnimationEnd. GPL v2, see third_party/telegram-ui.
 */
package org.telegram.ui.ActionBar

/** Retained views can be presented again in a different order from attachment. */
internal class ActionBarStack<P : Any>(private val interrupt: (P) -> Unit = {}) {
  private val presented = ArrayList<P>()
  private val order = ArrayList<P>()
  private var captured: P? = null
  private var capturedTarget: Any? = null
  private var invalid = false

  val front get() = presented.lastOrNull()
  val backOwner get() = order.lastOrNull()

  fun stage(page: P) {
    if (order.none { it === page }) order.add(page)
    checkOwner()
  }

  fun present(page: P, root: Boolean = false) {
    // A delayed first frame must not cover a later request. A restored
    // page already has a slot and keeps its position below pending pages.
    if (root && order.none { it === page }) {
      // A retained detail may be ready before the root's async data.
      // A root always belongs below both staged and already painted details.
      order.add(0, page)
    } else stage(page)
    val index = order.indexOfFirst { it === page }
    if (!contains(page)) {
      val position = order.take(index).count { contains(it) }
      presented.add(position, page)
    }
    checkOwner()
  }

  fun contains(page: P) = presented.any { it === page }

  fun previous(page: P): P? {
    val index = presented.indexOfLast { it === page }
    return presented.getOrNull(index - 1)
  }

  fun remove(page: P) {
    order.removeAll { it === page }
    presented.removeAll { it === page }
    checkOwner()
  }

  private fun checkOwner() {
    if (captured !== backOwner) invalidateGesture()
  }

  private fun invalidateGesture() {
    val page = captured ?: return
    if (invalid) return
    invalid = true
    interrupt(page)
  }

  // Bind one gesture to both the Activity entry and the nested chat/brief.
  // A changed stack consumes the stale completion without popping its new top.
  fun begin(target: Any) {
    captured = backOwner
    capturedTarget = target
    invalid = false
  }

  fun accepts(target: Any): Boolean {
    if (captured == null) return true // hardware Back, no preview
    if (capturedTarget !== target) invalidateGesture()
    return !invalid && captured === backOwner
  }

  fun end(target: Any): Boolean {
    val accepted = accepts(target)
    captured = null
    capturedTarget = null
    invalid = false
    return accepted
  }
}
