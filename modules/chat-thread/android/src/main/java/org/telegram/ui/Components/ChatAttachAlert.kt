/*
 * Activity-window adaptation of Telegram Android ChatAttachAlert's show,
 * dismiss and dismissInternal lifecycle. GPL v2. See third_party/telegram-ui.
 */
package org.telegram.ui.Components

import android.animation.ValueAnimator
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import expo.modules.chatthread.ChatMotion
import kotlin.math.roundToLong

/** Only the current close can release the gallery or restore composer focus. */
internal class AttachPresentation {
  var visible = false
    private set
  var closing = false
    private set
  private var generation = 0L

  fun show(): Boolean {
    if (visible) return false
    generation++
    closing = false
    visible = true
    return true
  }

  fun dismiss(immediate: Boolean): Long? {
    if (!visible && !(immediate && closing)) return null
    visible = false
    closing = true
    return ++generation
  }

  fun finish(token: Long): Boolean {
    if (!closing || token != generation) return false
    closing = false
    return true
  }
}

/** Use one Activity surface so MIUI doesn't switch IME windows for the picker. */
internal class ChatAttachAlert(
  private val host: ViewGroup,
  private val panel: View,
  private val onDismiss: (Boolean) -> Unit,
) {
  private val state = AttachPresentation()
  val visible get() = state.visible
  val closing get() = state.closing
  private var motion: ValueAnimator? = null
  private var progress = 0f
  private val backdrop = View(host.context).apply {
    setBackgroundColor(0x66000000)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
  }
  private val overlay = FrameLayout(host.context).apply {
    isFocusableInTouchMode = true
    setOnClickListener { dismiss() }
    addView(backdrop, FrameLayout.LayoutParams(-1, -1))
    panel.isClickable = true
    addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
  }

  private fun drawAt(fraction: Float) {
    progress = fraction
    panel.translationY = panel.layoutParams.height * (1f - fraction)
    backdrop.alpha = fraction
  }

  private fun animateTo(target: Float, durationMs: Long, done: () -> Unit) {
    motion?.removeAllListeners()
    motion?.cancel()
    motion = null
    val time = (durationMs * kotlin.math.abs(target - progress)).roundToLong()
    if (time == 0L || !ChatMotion.animationsEnabled() || !overlay.isAttachedToWindow) {
      drawAt(target)
      done()
      return
    }
    motion = ValueAnimator.ofFloat(progress, target).apply {
      duration = time
      interpolator = ChatMotion.pageEasing
      addUpdateListener { drawAt(it.animatedValue as Float) }
      addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: android.animation.Animator) {
          motion = null
          done()
        }
      })
    }
    motion?.start()
  }

  fun show(beforeFocus: () -> Unit): Boolean {
    if (!state.show()) return false
    beforeFocus()
    if (overlay.parent == null) {
      val available = host.height.takeIf { it > 0 } ?: host.resources.displayMetrics.heightPixels
      val min = (320 * host.resources.displayMetrics.density).toInt()
      panel.layoutParams = FrameLayout.LayoutParams(-1,
        (available * .52f).toInt().coerceIn(min.coerceAtMost(available), available), Gravity.BOTTOM)
      drawAt(0f)
      host.addView(overlay, FrameLayout.LayoutParams(-1, -1))
    }
    overlay.requestFocus()
    animateTo(1f, 220L) {}
    return true
  }

  fun dismiss(animated: Boolean = true, restoreComposer: Boolean = true, after: () -> Unit = {}) {
    val token = state.dismiss(!animated) ?: return
    animateTo(0f, if (animated) 180L else 0L) {
      if (state.finish(token)) {
        host.removeView(overlay)
        onDismiss(restoreComposer)
        after()
      }
    }
  }
}
