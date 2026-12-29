/*
 * Adapted from Telegram Android DialogsActivity's frozen dialogs and list
 * updates for immutable local snapshots. GPL v2, see third_party/telegram-ui.
 */
package org.telegram.ui

import android.content.Context
import android.view.View
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.telegram.ui.recyclerview.ChatListItemAnimator

internal class DialogsListController<R>(context: Context, private val adapter: RecyclerView.Adapter<*>) {
  private val freeze = DialogsListFreeze()
  private val animator = ChatListItemAnimator().apply { moveDuration = 200L }
  private var animationEpoch = 0L
  var rows: List<R> = emptyList()
    private set
  val list = RecyclerView(context).also {
    it.layoutManager = LinearLayoutManager(context)
    it.adapter = adapter
    it.itemAnimator = animator
    it.overScrollMode = View.OVER_SCROLL_NEVER
  }

  fun stopAnimations() {
    animationEpoch++
    animator.endAnimations()
  }

  interface Preview {
    fun freezePreview(value: Boolean)
  }
  val frozen get() = freeze.isFrozen
  private fun updatePreviews() {
    for (index in 0 until list.childCount) {
      (list.getChildAt(index) as? Preview)?.freezePreview(frozen)
    }
  }

  fun setFrozen(owner: Any, frozen: Boolean) {
    if (frozen) stopAnimations()
    val before = this.frozen
    freeze.setDialogsListFrozen(owner, frozen)
    if (before != this.frozen) updatePreviews()
  }

  fun reset() {
    freeze.clear()
    updatePreviews()
    stopAnimations()
  }

  fun submit(publish: () -> Unit) {
    freeze.submitWhenReady({ list.isComputingLayout }, { list.post(it) }, publish)
  }

  fun replace(next: List<R>, diff: DiffUtil.DiffResult?, animate: Boolean, key: (R) -> String, changed: (R, R) -> Boolean) {
    if (animate) {
      animator.beginUpdate()
      val byId = next.associateBy(key)
      for (i in 0 until list.childCount) {
        val cell = list.getChildAt(i)
        val old = rows.getOrNull(list.getChildAdapterPosition(cell)) ?: continue
        val replacement = byId[key(old)] ?: continue
        if (changed(old, replacement)) animator.captureChange(cell)
      }
      val epoch = ++animationEpoch
      list.doOnPreDraw { if (epoch == animationEpoch) animator.runPendingAnimations() }
    }
    rows = next
    diff?.dispatchUpdatesTo(adapter)
  }
}
