/*
 * Local integration of Telegram Android ChatActivity list layout and
 * ChatListItemAnimator.runMessageEnterTransition, with forward row order.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 */
package org.telegram.ui

import android.content.Context
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.ui.recyclerview.ChatListItemAnimator

internal class ChatListController(context: Context) {
  val animator = ChatListItemAnimator()
  private val frame = ChatLayoutFrame()
  var measuring = false
    private set
  val layout: LinearLayoutManager = object : LinearLayoutManager(context) {
    override fun supportsPredictiveItemAnimations() = false
    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
      super.calculateExtraLayoutSpace(state, extraLayoutSpace)
      if (measuring || animator.isRunning) extraLayoutSpace[0] = maxOf(extraLayoutSpace[0], height)
      if (measuring) extraLayoutSpace[1] = maxOf(extraLayoutSpace[1], height)
    }
  }

  fun cancel() {
    frame.cancel()
    measuring = false
    animator.endAnimations()
  }

  // Capture before RecyclerView lays out the notified rows. One pre-draw owns
  // both changed cells and additions, including two sends in the same frame.
  fun update(
    list: RecyclerView, changes: Boolean, reshape: Boolean, arrivals: Collection<Long>,
    capture: () -> Unit, finishLayout: () -> Unit, allowed: () -> Boolean,
    seekEnd: () -> Unit, begin: () -> ChatListItemAnimator.Frame, positioned: () -> Unit
  ) {
    if (!changes && !reshape && arrivals.isEmpty()) return
    if (changes) {
      animator.beginUpdate()
      capture()
    }
    if (reshape) animator.prepareAnchor(list)
    for (id in arrivals) animator.prepare(list, id)
    measuring = animator.hasBatch()
    frame.submit({ draw -> list.doOnPreDraw { draw() } }) {
      fun finishArrival(retry: Boolean) {
        finishLayout()
        if (!allowed() || list.hasPendingAdapterUpdates()) {
          measuring = false
          animator.endAnimations()
          return
        }
        if (!animator.hasBatch()) {
          measuring = false
          animator.runPendingAnimations()
          return
        }
        val last = layout.findViewByPosition(layout.itemCount - 1)
        if (last == null && retry) {
          // An empty list may need a second layout to materialize its first
          // outgoing row. Keep the arrival animation until that layout.
          seekEnd()
          list.doOnPreDraw { finishArrival(false) }
          return
        }
        measuring = false
        if (last == null) {
          animator.endAnimations()
          return
        }
        val overflow = layout.getDecoratedBottom(last) - (list.height - list.paddingBottom)
        if (overflow > 0) list.scrollBy(0, overflow)
        animator.runMessageEnterTransition(list, begin())
        positioned()
      }
      finishArrival(true)
    }
  }
}

// Multiple adapter commits can precede a single layout. The animator keeps
// the first coordinates and all arrivals. Only the last commit may position.
internal class ChatLayoutFrame {
  private var pending: (() -> Unit)? = null
  private var generation = 0L

  fun submit(schedule: (() -> Unit) -> Unit, commit: () -> Unit) {
    val scheduled = pending != null
    pending = commit
    if (scheduled) return
    val token = generation
    schedule {
      if (token == generation) {
        val action = pending
        pending = null
        action?.invoke()
      }
    }
  }

  fun cancel() {
    generation++
    pending = null
  }
}
