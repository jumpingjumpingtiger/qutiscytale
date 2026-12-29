/*
 * Local adaptation of ChatActivity's delayed message updates while the
 * navigation or keyboard animation owns the viewport. GPL v2, see
 * third_party/telegram-ui/NOTICE.md.
 */
package org.telegram.ui

import expo.modules.chatthread.PendingViewportDiff

/** Main thread only. A complete local snapshot supersedes a pending diff.
 * Transitions wake us at completion. Only RecyclerView layout needs a retry. */
internal class ChatActivityUpdates<T>(
  private val transitioning: () -> Boolean,
  private val movingIme: () -> Boolean,
  private val busy: () -> Boolean,
  private val postFrame: (Runnable) -> Unit,
  private val remove: (Runnable) -> Unit,
  private val apply: (List<T>) -> Unit
) {
  private val diff = PendingViewportDiff()
  var snapshot: List<T>? = null
    private set
  private var scheduled: Runnable? = null
  private var applying = false

  fun submit(rows: List<T>) {
    snapshot = rows.toList()
    drain()
  }

  fun submitDiff(commit: () -> Unit) {
    // An older async diff must not briefly replace the screen when a newer
    // full snapshot is already waiting for the same RecyclerView layout.
    if (snapshot == null) diff.submit(movingIme(), commit)
  }

  fun resume() {
    if (scheduled != null || (snapshot == null && !diff.pending)) return
    val task = object : Runnable {
      override fun run() {
        if (scheduled !== this) return
        scheduled = null
        drain()
      }
    }
    scheduled = task
    postFrame(task)
  }

  private fun drain() {
    if (transitioning() || movingIme()) return
    if (applying || busy()) { resume(); return }
    applying = true
    try {
      val rows = snapshot
      snapshot = null
      diff.drain(newSnapshot = rows != null)
      if (rows != null) apply(rows)
    } finally {
      applying = false
    }
  }

  fun reset() {
    scheduled?.let(remove)
    scheduled = null
    snapshot = null
    diff.clear()
  }
}
