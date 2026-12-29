package expo.modules.chatthread

import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import org.telegram.ui.Components.CubicBezierInterpolator

/** ActionBarLayout-style prepare, track, then settle one captured pair of pages. */
internal class TelegramBackSlide(
  private val container: View,
  private val prepare: () -> Pair<View, (Boolean) -> Unit>?,
  private val close: () -> Unit,
) {
  private var target: View? = null
  private var underlay: ((Boolean) -> Unit)? = null
  private var rebound: TelegramPageMotion? = null
  private val config = ViewConfiguration.get(container.context)
  private var tracker: VelocityTracker? = null
  private var pointer = -1
  private var x = 0f
  private var y = 0f
  private var tracking = false
  val busy get() = target != null

  private fun begin(): View? {
    if (rebound != null) {
      rebound?.cancel()
      rebound = null
    }
    target?.let { return it }
    val pair = prepare() ?: return null
    target = pair.first
    underlay = pair.second
    pair.second(true)
    return pair.first
  }

  fun progress(fraction: Float) {
    val page = begin() ?: return
    page.translationX = ChatMotion.travel(page) * fraction.coerceIn(0f, 1f)
  }

  /** Keep the current offset and underlay until the owner's exit takes over. */
  fun commit(): Boolean {
    val active = busy
    releasePointer()
    rebound?.cancel()
    rebound = null
    target = null
    underlay = null
    return active
  }

  fun reset() {
    val page = target
    val hide = underlay
    commit()
    page?.translationX = 0f
    hide?.invoke(false)
  }

  fun cancel() {
    releasePointer()
    val page = target ?: return
    if (rebound != null) return
    if (!ChatMotion.animationsEnabled() || page.translationX <= 0f) {
      reset()
      return
    }
    val motion = TelegramPageMotion(page, 0f, 1f, 120L, CubicBezierInterpolator.EASE_OUT_QUINT) {
      rebound = null
      reset()
    }
    rebound = motion
    motion.start()
  }

  private fun releasePointer() {
    tracker?.recycle()
    tracker = null
    pointer = -1
    tracking = false
  }

  fun intercept(event: MotionEvent): Boolean {
    // System back owns the gesture on modern Android.
    if (android.os.Build.VERSION.SDK_INT >= 29) return false
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        releasePointer()
        x = event.x
        y = event.y
        if (x <= maxOf(config.scaledEdgeSlop.toFloat(), 24f * container.resources.displayMetrics.density)) {
          pointer = event.getPointerId(0)
          tracker = VelocityTracker.obtain().also { it.addMovement(event) }
        }
      }
      MotionEvent.ACTION_MOVE -> {
        val velocity = tracker ?: return false
        val i = event.findPointerIndex(pointer)
        if (i < 0) { releasePointer(); return false }
        velocity.addMovement(event)
        val dx = event.getX(i) - x
        val dy = event.getY(i) - y
        val slop = config.scaledTouchSlop.toFloat()
        if (kotlin.math.abs(dy) > slop && kotlin.math.abs(dy) > dx) releasePointer()
        else if (NativeEdgeBackPolicy.shouldStart(true, dx, dy, slop) && begin() != null) {
          tracking = true
          move(dx)
          return true
        }
      }
      MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == pointer) releasePointer()
      MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> releasePointer()
    }
    return false
  }

  private fun move(dx: Float) {
    val page = target ?: return
    page.translationX = NativeEdgeBackPolicy.translation(dx, ChatMotion.travel(page), container.width.toFloat())
  }

  fun touch(event: MotionEvent): Boolean {
    if (!tracking) return false
    val i = event.findPointerIndex(pointer)
    if (i < 0 || event.actionMasked == MotionEvent.ACTION_CANCEL ||
      (event.actionMasked == MotionEvent.ACTION_POINTER_UP && event.actionIndex == i)) {
      cancel()
      return true
    }
    tracker?.addMovement(event)
    val dx = event.getX(i) - x
    when (event.actionMasked) {
      MotionEvent.ACTION_MOVE -> move(dx)
      MotionEvent.ACTION_UP -> {
        tracker?.computeCurrentVelocity(1000)
        if (NativeEdgeBackPolicy.shouldFinish(false, dx, event.getY(i) - y,
            tracker?.getXVelocity(pointer) ?: 0f, tracker?.getYVelocity(pointer) ?: 0f,
            container.width.toFloat(), container.resources.displayMetrics.density)) close()
        else cancel()
      }
    }
    return true
  }
}
