/*
 * Adapted from Telegram Android ChatActivity's initial scroll, updateRowsSafe
 * and scrollToLastMessage branches for chronological AndroidX rows.
 * GPL v2. See third_party/telegram-ui/NOTICE.md and COPYING.
 */
package org.telegram.ui

import androidx.recyclerview.widget.RecyclerView
import expo.modules.chatthread.ChatThreadMessage
import expo.modules.chatthread.MessageAdapter

internal class ChatActivityViewport(
  private val list: RecyclerView,
  private val adapter: MessageAdapter,
  private val controller: ChatListController
) {
  private var pending: Runnable? = null
  val position = ChatPosition()

  fun cancel() {
    pending?.let(list::removeCallbacks)
    pending = null
  }

  private var opening: android.view.ViewTreeObserver.OnPreDrawListener? = null
  val resolving get() = opening != null

  fun cancelOpening() {
    val listener = opening ?: return
    opening = null
    val observer = list.viewTreeObserver
    if (observer.isAlive) observer.removeOnPreDrawListener(listener)
  }

  // LinearLayoutManager fills the gap above a short unread suffix itself.
  // Never visit the tail first for a long unread range.
  fun resolveOpening(index: Int?, id: String?, topIfShort: Boolean, finish: () -> Unit) {
    cancelOpening()
    if (adapter.itemCount == 0) return finish()
    val layout = controller.layout
    fun aligned(at: Int?): Boolean {
      if (list.isLayoutRequested || list.hasPendingAdapterUpdates()) return false
      val row = layout.findViewByPosition(at ?: (adapter.itemCount - 1)) ?: return false
      val top = layout.getDecoratedTop(row) - list.paddingTop
      return ChatPosition.placed(at != null, top, list.canScrollVertically(1))
    }
    fun seek(at: Int?) {
      layout.stackFromEnd = at == null
      if (at == null) layout.scrollToPosition(adapter.itemCount - 1)
      else layout.scrollToPositionWithOffset(at, 0)
    }
    var target = index
    var corrected = false
    fun resolve(): Boolean {
      // A pre-draw callback can precede the layout requested by seek(), or
      // arrive after an adapter diff moved the target. Do not release the
      // opening fence until the measured row is actually in place.
      if (!aligned(target)) return false
      if (!corrected && target == null && topIfShort && adapter.itemCount > 0 &&
        !list.canScrollVertically(-1) && !list.canScrollVertically(1) &&
        layout.getDecoratedTop(layout.findViewByPosition(0) ?: return true) > list.paddingTop) {
        corrected = true
        seek(0)
        return false
      }
      return true
    }
    if (!aligned(index)) seek(index)
    else if (resolve()) return finish()
    val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        if (opening !== this) return true
        if (!list.isAttachedToWindow) { cancelOpening(); return true }
        if (id != null && !corrected && adapter.itemCount > 0) {
          val actual = adapter.indexOfSourceMessageId(id).takeIf { it >= 0 }
          if (actual != target) {
            target = actual
            seek(actual)
            return true
          }
        }
        if (resolve()) {
          cancelOpening()
          finish()
        } else if (!list.isLayoutRequested && !list.hasPendingAdapterUpdates()) {
          seek(target)
          list.requestLayout()
        }
        return true
      }
    }
    opening = listener
    list.viewTreeObserver.addOnPreDrawListener(listener)
    list.requestLayout()
  }

  /** Keep the final read row directly above the composer during unread opens. */
  fun resolveOpeningBottom(index: Int, id: String, finish: () -> Unit) {
    cancelOpening()
    if (adapter.itemCount == 0) return finish()
    val layout = controller.layout
    var target = index
    var attempts = 0
    fun align(): Boolean {
      if (list.isLayoutRequested || list.hasPendingAdapterUpdates()) return false
      val row = layout.findViewByPosition(target) ?: return false
      val desiredBottom = list.height - list.paddingBottom
      val actualBottom = layout.getDecoratedBottom(row)
      if (kotlin.math.abs(desiredBottom - actualBottom) <= 1) return true
      val rowHeight = layout.getDecoratedMeasuredHeight(row)
      val topOffset = desiredBottom - list.paddingTop - rowHeight
      layout.stackFromEnd = false
      layout.scrollToPositionWithOffset(target, topOffset)
      return false
    }
    layout.stackFromEnd = false
    layout.scrollToPosition(target)
    val listener = object : android.view.ViewTreeObserver.OnPreDrawListener {
      override fun onPreDraw(): Boolean {
        if (opening !== this) return true
        if (!list.isAttachedToWindow) { cancelOpening(); return true }
        val actual = adapter.indexOfSourceMessageId(id).takeIf { it >= 0 }
        if (actual != null && actual != target) {
          target = actual
          layout.scrollToPosition(target)
          return true
        }
        if (align()) {
          cancelOpening()
          finish()
        } else {
          // A short list or a changing IME inset can make an exact bottom
          // alignment unreachable. Never leave the native page staged forever.
          attempts++
          if (attempts >= 12) {
            android.util.Log.w("LLCHAT_UNREAD", "bottom-anchor bounded fallback target=$target")
            cancelOpening()
            finish()
          } else {
            if (!list.isLayoutRequested && !list.hasPendingAdapterUpdates()) list.requestLayout()
            list.rootView.postInvalidateOnAnimation()
          }
        }
        return true
      }
    }
    opening = listener
    list.viewTreeObserver.addOnPreDrawListener(listener)
    list.requestLayout()
  }

  fun reset() {
    cancelOpening()
    cancel()
    position.reset()
  }

  fun prime(align: String, index: Int, last: Int, quoteOffset: () -> Int): Boolean {
    val anchor = ChatPosition.open(align, index, last)
    if (anchor.index < 0) return anchor.tail
    val layout = controller.layout
    layout.stackFromEnd = anchor.tail
    when {
      anchor.tail || align == "bottom" -> layout.scrollToPosition(anchor.index)
      else -> layout.scrollToPositionWithOffset(anchor.index, if (align == "quote") quoteOffset() else 0)
    }
    return anchor.tail
  }

  // A new snapshot invalidates the previous posted scroll. Never position an
  // old adapter while a diff, an IME resize or a live insertion owns layout.
  fun submit(
    rows: List<ChatThreadMessage>, allowAsyncDiff: Boolean,
    whenStable: (() -> Unit) -> Unit, movingIme: () -> Boolean,
    onCommitted: () -> Unit, animate: (positioned: () -> Unit) -> Unit,
    settle: (positioned: Boolean, forced: Boolean) -> Unit
  ) {
    cancel()
    var positioned = false
    val task = object : Runnable {
      override fun run() {
        if (pending !== this) return
        if (controller.measuring || list.isComputingLayout || list.hasPendingAdapterUpdates() || movingIme()) {
          list.postOnAnimation(this)
          return
        }
        pending = null
        val forced = position.consume(rows.lastOrNull()?.id) { adapter.indexOfId(it) >= 0 }
        settle(positioned, forced)
      }
    }
    pending = task
    adapter.submit(rows, allowAsyncDiff, whenStable) {
      onCommitted()
      if (pending === task) {
        animate { positioned = true }
        list.postOnAnimation(task)
      }
    }
  }
}

internal class ChatPosition {
  data class Anchor(val index: Int, val tail: Boolean)
  enum class Destination { TARGET, TAIL, KEEP, ALIGN }

  var requestedId: String? = null
  var pinnedId: String? = null
    private set
  private var requested = false
  private val recentSends = linkedSetOf<String>()

  // A database notification, completion callback and attachment event can
  // refer to one insert. Replaying them must not override a subsequent drag.
  fun acceptNativeSend(id: String): Boolean {
    if (id.isBlank() || !recentSends.add(id)) return false
    if (recentSends.size > 32) recentSends.remove(recentSends.first())
    return true
  }

  fun request() { requested = true }

  // A cold open can also contain only outgoing history. Require a pending
  // local insert and proof that each row belongs to this burst of sends.
  fun firstBatch(rows: List<ChatThreadMessage>): Boolean {
    val target = requestedId ?: return false
    if (!requested || rows.none { it.containsMessageId(target) }) return false
    return rows.all { row ->
      row.mine && (row.containsMessageId(target) || row.id in recentSends ||
        row.sourceMessageId?.let { it in recentSends } == true)
    }
  }

  fun interrupt() {
    requested = false
    requestedId = null
    pinnedId = null
  }

  fun consume(lastId: String?, contains: (String) -> Boolean): Boolean {
    if (!requested || lastId == null) return false
    val target = requestedId
    if (target != null && !contains(target)) return false
    pinnedId = target ?: lastId
    requested = false
    requestedId = null
    return true
  }

  fun reset() {
    interrupt()
    recentSends.clear()
  }

  companion object {
    fun placed(unread: Boolean, top: Int, hasBelow: Boolean) =
      if (unread) top == 0 || (top > 0 && !hasBelow) else !hasBelow

    fun index(rows: List<ChatThreadMessage>, id: String) = rows.indexOfFirst { it.containsMessageId(id) }

    fun open(align: String, index: Int, last: Int): Anchor = when {
      last < 0 -> Anchor(-1, true)
      align == "top" -> Anchor(index.coerceIn(0, last), false)
      index in 0..last && (align == "quote" || align == "bottom" || align == "auto-unread") -> Anchor(index, false)
      else -> Anchor(last, true)
    }

    fun destination(forced: Boolean, target: Boolean, grew: Boolean, following: Boolean, gesture: Boolean): Destination = when {
      gesture -> Destination.KEEP
      forced -> Destination.TAIL
      target -> Destination.TARGET
      grew && following -> Destination.TAIL
      grew -> Destination.KEEP
      else -> Destination.ALIGN
    }
  }
}
