package expo.modules.chatthread

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.view.animation.DecelerateInterpolator
import androidx.recyclerview.widget.SimpleItemAnimator
import androidx.recyclerview.widget.RecyclerView

/** Pre-layout positions are retained by RecyclerView until all rows can move together. */
internal class ThreadItemAnimator : SimpleItemAnimator() {
  private val pending = linkedMapOf<RecyclerView.ViewHolder, Boolean>()
  private val running = linkedMapOf<RecyclerView.ViewHolder, Boolean>()
  var animateInsertions = true
  private val insertionIds = hashSetOf<Long>()
  fun expectInsertions(ids: Collection<Long>) { insertionIds.addAll(ids) }
  init { supportsChangeAnimations = false }

  override fun animateAdd(holder: RecyclerView.ViewHolder): Boolean {
    val inserted = insertionIds.remove(holder.itemId)
    if (!animateInsertions || !inserted) { dispatchAddFinished(holder); return false }
    endAnimation(holder)
    val view = holder.itemView
    view.alpha = 1f
    val mine = view.tag == true
    val bounds = when (view) {
      is CanvasTextMessageCell -> view.bubbleBounds()
      is CanvasMediaMessageCell -> view.bubbleBounds()
      else -> null
    }
    val travel = 24f * view.resources.displayMetrics.density
    view.translationX = if (bounds != null) {
      if (mine) travel else -travel
    } else 0f
    view.translationY = minOf(view.height.toFloat(), travel)
    pending[holder] = true
    return true
  }

  override fun animateMove(holder: RecyclerView.ViewHolder, fromX: Int, fromY: Int, toX: Int, toY: Int): Boolean {
    val x = fromX + holder.itemView.translationX
    val y = fromY + holder.itemView.translationY
    endAnimation(holder)
    holder.itemView.translationX = x - toX
    holder.itemView.translationY = y - toY
    if (x == toX.toFloat() && y == toY.toFloat()) { dispatchMoveFinished(holder); return false }
    pending[holder] = false
    return true
  }

  override fun runPendingAnimations() {
    val batch = pending.toMap()
    pending.clear()
    batch.forEach { (holder, added) ->
      running[holder] = added
      if (added) dispatchAddStarting(holder) else dispatchMoveStarting(holder)
      holder.itemView.animate().translationX(0f).translationY(0f).setDuration(240)
        .setInterpolator(DecelerateInterpolator(1.4f))
        .setListener(object : AnimatorListenerAdapter() {
          override fun onAnimationEnd(animation: Animator) {
            holder.itemView.animate().setListener(null)
            running.remove(holder)
            reset(holder)
            finish(holder, added)
            if (!isRunning) dispatchAnimationsFinished()
          }
        }).start()
    }
  }
  override fun animateRemove(holder: RecyclerView.ViewHolder): Boolean {
    endAnimation(holder); dispatchRemoveFinished(holder); return false
  }
  override fun animateChange(oldHolder: RecyclerView.ViewHolder, newHolder: RecyclerView.ViewHolder?, fromX: Int, fromY: Int, toX: Int, toY: Int): Boolean {
    dispatchChangeFinished(oldHolder, true)
    if (newHolder != null && oldHolder !== newHolder) dispatchChangeFinished(newHolder, false)
    return false
  }

  override fun endAnimation(holder: RecyclerView.ViewHolder) {
    pending.remove(holder)?.let { finish(holder, it) }
    holder.itemView.animate().cancel()
    reset(holder)
  }
  override fun endAnimations() {
    (pending.keys + running.keys).toList().forEach(::endAnimation)
    insertionIds.clear()
    dispatchAnimationsFinished()
  }
  override fun isRunning(): Boolean = pending.isNotEmpty() || running.isNotEmpty()
  private fun finish(holder: RecyclerView.ViewHolder, added: Boolean) {
    if (added) dispatchAddFinished(holder) else dispatchMoveFinished(holder)
  }
  private fun reset(holder: RecyclerView.ViewHolder) {
    holder.itemView.translationX = 0f
    holder.itemView.translationY = 0f
    holder.itemView.alpha = 1f
  }
}
