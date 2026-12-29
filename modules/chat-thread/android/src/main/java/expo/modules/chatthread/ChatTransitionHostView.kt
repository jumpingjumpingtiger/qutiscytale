package expo.modules.chatthread

import android.content.Context
import android.animation.ValueAnimator
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import expo.modules.kotlin.viewevent.EventDispatcher
import kotlin.math.abs
import kotlin.math.max

/** Persistent native card host for the Android Chat surface. */
class ChatTransitionHostView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  // The host stays in the native layout tree while hidden so its React children
  // can measure at full size before the first Chat frame. GONE here produced a
  // partially laid out hosted thread (header/composer without the message area).
  override val shouldUseAndroidLayout = true

  private val onTransitionStart by EventDispatcher()
  private val onTransitionEnd by EventDispatcher()
  private val onCloseRequested by EventDispatcher()

  private var mode = "hidden"
  private var coordinateChats = false
  private var startOnListReady = false
  private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
  private val edgeWidth = dp(28f)
  private var downX = 0f
  private var downY = 0f
  private var trackingEdge = false
  private var dragging = false
  private var openingAnimationPending = false
  private var animationTraceStartMs = 0L
  private var animationFrameLastMs = 0L
  private var animationFrameCount = 0
  private var animationFrameFirstDelayMs = 0L
  private var animationFrameMaxGapMs = 0L
  private var animationFrameGapsOver24Ms = 0

  init {
    clipChildren = true
    clipToPadding = true
    isClickable = false
    visibility = View.INVISIBLE
    setBackgroundColor(android.graphics.Color.TRANSPARENT)
    Log.i("LLCHAT_HOST", "created view=${System.identityHashCode(this)} parent=${parent?.javaClass?.simpleName ?: "none"} mode=$mode visible=$visibility")
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    Log.i("LLCHAT_HOST", "attached view=${System.identityHashCode(this)} parent=${parent?.javaClass?.simpleName ?: "none"} mode=$mode visible=$visibility children=$childCount size=${width}x${height}")
    startPendingOpeningAnimation()
  }

  override fun onViewAdded(child: View) {
    super.onViewAdded(child)
    Log.i("LLCHAT_HOST", "child-added host=${System.identityHashCode(this)} child=${child.javaClass.simpleName} childId=${System.identityHashCode(child)} mode=$mode visible=$visibility children=$childCount")
  }

  override fun onViewRemoved(child: View) {
    Log.i("LLCHAT_HOST", "child-removed host=${System.identityHashCode(this)} child=${child.javaClass.simpleName} childId=${System.identityHashCode(child)} mode=$mode visible=$visibility children=$childCount")
    super.onViewRemoved(child)
  }

  fun setHostMode(next: String?) {
    val requested = next ?: "hidden"
    if (requested == mode) {
      Log.i("LLCHAT_HOST", "mode-unchanged view=${System.identityHashCode(this)} mode=$mode visible=$visibility children=$childCount size=${width}x${height}")
      return
    }
    val previous = mode
    mode = requested
    Log.i("LLCHAT_HOST", "mode $previous->$requested size=${width}x${height} visible=$visibility children=$childCount phaseAlpha=$alpha tx=$translationX")
    animate().cancel()
    if (requested != "opening") openingAnimationPending = false

    when (requested) {
      "prepared" -> {
        ChatTransitionCoordinator.reset("chats")
        visibility = View.VISIBLE
        alpha = 0f
        translationX = entryOffset()
        isClickable = false
        refreshHostLayout()
      }
      "opening" -> {
        visibility = View.VISIBLE
        isClickable = true
        alpha = 1f
        if (previous == "covered" || previous == "open") {
          translationX = 0f
          refreshHostLayout()
          return
        }
        translationX = entryOffset()
        if (isAttachedToWindow) {
          startOpeningAnimation()
        } else {
          // Do not spend the first part of the animation while the host is
          // detached. Expo can deliver the mode update before attaching the
          // native view to ScreenContentWrapper.
          openingAnimationPending = true
        }
      }
      "open" -> {
        visibility = View.VISIBLE
        isClickable = true
        alpha = 1f
        translationX = 0f
        refreshHostLayout()
      }
      "covered" -> {
        clearComposerFocusAndHideIme()
        visibility = View.INVISIBLE
        isClickable = false
        // Preserve the settled card state so uncovering it does not replay entry.
        if (previous == "open" || previous == "covered") translationX = 0f
      }
      "closing" -> {
        visibility = View.VISIBLE
        isClickable = true
        alpha = 1f
        onTransitionStart(mapOf("closing" to true))
        beginAnimationFrameTrace("close")
        animate()
          // Telegram-style close reads as a short retreat that fades away;
          // sending the whole page across the screen made it feel dragged.
          .translationX(closeOffset())
          .alpha(0f)
          .setDuration(165L)
          .setInterpolator(AccelerateInterpolator(1.4f))
          .withEndAction {
            if (mode != "closing") return@withEndAction
            finishAnimationFrameTrace("close")
            clearComposerFocusAndHideIme()
            visibility = View.INVISIBLE
            isClickable = false
            Log.i("LLCHAT_HOST", "transition-end closing size=${width}x${height} visible=$visibility children=$childCount alpha=$alpha tx=$translationX")
            onTransitionEnd(mapOf("closing" to true))
          }
          .start()
      }
      else -> {
        if (coordinateChats) ChatTransitionCoordinator.reset("chats")
        clearComposerFocusAndHideIme()
        visibility = View.INVISIBLE
        isClickable = false
        alpha = 0f
        translationX = entryOffset()
        refreshHostLayout()
      }
    }
  }

  /** A hidden host must not leave its native composer as the system IME target. */
  private fun clearComposerFocusAndHideIme() {
    val focused = findFocus()
    if (focused is EditText) {
      context.getSystemService(InputMethodManager::class.java)
        ?.hideSoftInputFromWindow(focused.windowToken, 0)
      focused.clearFocus()
    }
    clearFocus()
  }

  fun setCoordinateChats(enabled: Boolean) {
    coordinateChats = enabled
    if (!enabled) ChatTransitionCoordinator.reset("chats")
  }

  fun setStartOnListReady(enabled: Boolean) {
    startOnListReady = enabled
  }

  fun startOpeningFromListReady() {
    if (!startOnListReady || mode != "prepared") return
    setHostMode("opening")
  }

  override fun onDetachedFromWindow() {
    clearComposerFocusAndHideIme()
    if (coordinateChats) ChatTransitionCoordinator.reset("chats")
    super.onDetachedFromWindow()
  }

  override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
    if (mode != "open") return super.onInterceptTouchEvent(event)
    when (event.actionMasked) {
      MotionEvent.ACTION_DOWN -> {
        downX = event.x
        downY = event.y
        trackingEdge = downX <= edgeWidth
        dragging = false
      }
      MotionEvent.ACTION_MOVE -> {
        if (trackingEdge) {
          val dx = event.x - downX
          val dy = event.y - downY
          if (dx > touchSlop && abs(dx) > abs(dy) * 1.15f) {
            dragging = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
          }
        }
      }
      MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
        trackingEdge = false
        dragging = false
      }
    }
    return false
  }

  override fun onTouchEvent(event: MotionEvent): Boolean {
    if (mode != "open" && !dragging) return super.onTouchEvent(event)
    when (event.actionMasked) {
      MotionEvent.ACTION_MOVE -> {
        if (dragging) {
          translationX = max(0f, event.x - downX)
          return true
        }
      }
      MotionEvent.ACTION_UP -> {
        if (dragging) {
          val dx = event.x - downX
          trackingEdge = false
          dragging = false
          if (dx >= dp(72f)) {
            onCloseRequested(mapOf<String, Any>())
          } else {
            animate().translationX(0f).setDuration(125L)
              .setInterpolator(DecelerateInterpolator()).start()
          }
          return true
        }
      }
      MotionEvent.ACTION_CANCEL -> {
        trackingEdge = false
        if (dragging) animate().translationX(0f).setDuration(125L).start()
        dragging = false
        return true
      }
    }
    return dragging
  }

  private fun startPendingOpeningAnimation() {
    if (!openingAnimationPending || mode != "opening") return
    startOpeningAnimation()
  }

  private fun startOpeningAnimation() {
    if (mode != "opening" || !isAttachedToWindow) return
    openingAnimationPending = false
    Log.i("LLCHAT_HOST", "opening-animation-start attached=$isAttachedToWindow size=${width}x${height} tx=$translationX")
    onTransitionStart(mapOf("closing" to false))
    beginAnimationFrameTrace("open")
    animate()
      .translationX(0f)
      .setDuration(145L)
      .setInterpolator(DecelerateInterpolator())
      // Composite the fully laid-out Chat surface as a single hardware layer
      // while it slides in; redrawing the full RN/native child tree per frame
      // caused a one-off long frame on the first cold entry.
      .withLayer()
      .withEndAction {
        if (mode != "opening") return@withEndAction
        finishAnimationFrameTrace("open")
        mode = "open"
        Log.i("LLCHAT_HOST", "transition-end open size=${width}x${height} visible=$visibility children=$childCount alpha=$alpha tx=$translationX")
        onTransitionEnd(mapOf("closing" to false))
      }
      .start()
  }

  private fun beginAnimationFrameTrace(phase: String) {
    animationTraceStartMs = SystemClock.uptimeMillis()
    animationFrameLastMs = 0L
    animationFrameCount = 0
    animationFrameFirstDelayMs = 0L
    animationFrameMaxGapMs = 0L
    animationFrameGapsOver24Ms = 0
    animate().setUpdateListener(ValueAnimator.AnimatorUpdateListener {
      val now = SystemClock.uptimeMillis()
      if (coordinateChats) {
        val fraction = it.animatedFraction.coerceIn(0f, 1f)
        ChatTransitionCoordinator.setProgress("chats", if (phase == "open") fraction else 1f - fraction)
      }
      if (animationFrameCount == 0) {
        animationFrameFirstDelayMs = now - animationTraceStartMs
      } else {
        val gap = now - animationFrameLastMs
        if (gap > animationFrameMaxGapMs) animationFrameMaxGapMs = gap
        if (gap > 24L) animationFrameGapsOver24Ms += 1
      }
      animationFrameLastMs = now
      animationFrameCount += 1
    })
  }

  private fun finishAnimationFrameTrace(phase: String) {
    val elapsedMs = SystemClock.uptimeMillis() - animationTraceStartMs
    animate().setUpdateListener(null)
    if (phase == "open" && coordinateChats) ChatTransitionCoordinator.setProgress("chats", 1f)
    Log.i(
      "LLCHAT_HOST",
      "animation-frames phase=$phase elapsedMs=$elapsedMs frames=$animationFrameCount " +
        "firstFrameDelayMs=$animationFrameFirstDelayMs maxFrameGapMs=$animationFrameMaxGapMs " +
        "gapsOver24Ms=$animationFrameGapsOver24Ms"
    )
  }

  private fun entryOffset(): Float = max(dp(36f), width * 0.08f)

  private fun closeOffset(): Float = max(translationX, minOf(width * 0.26f, dp(112f)).coerceAtLeast(dp(72f)))
    .coerceAtMost(width.toFloat().coerceAtLeast(dp(72f)))

  private fun refreshHostLayout() {
    requestLayout()
    for (index in 0 until childCount) getChildAt(index)?.requestLayout()
    parent?.requestLayout()
    invalidate()
  }

  private fun dp(value: Float): Float = value * resources.displayMetrics.density
}
