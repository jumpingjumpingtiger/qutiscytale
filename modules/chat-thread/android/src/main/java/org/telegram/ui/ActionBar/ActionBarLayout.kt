/*
 * Adapted from Telegram Android ActionBarLayout touch dispatch and
 * prepareForMoving/onSlideAnimationEnd. GPL v2, see third_party/telegram-ui.
 * The Activity supplies the AndroidX back dispatcher and the window insets.
 */
package org.telegram.ui.ActionBar

import android.content.Context
import android.view.MotionEvent
import android.widget.FrameLayout
import expo.modules.chatthread.TelegramBackSlide

/** Shared container for Chat and the other native Activity pages. */
open class ActionBarLayout(context: Context) : FrameLayout(context) {
  internal var slide: TelegramBackSlide? = null
  internal var foregroundPage = false
  internal var retiring = false
  internal open val transitionRunning get() = false
  internal open val backTarget: Any get() = this

  // The previous surface remains painted during a slide. It must not react
  // to a second touch in the exposed strip until the stack actually pops.
  override fun dispatchTouchEvent(event: MotionEvent): Boolean {
    if ((!foregroundPage || retiring) && event.actionMasked != MotionEvent.ACTION_CANCEL) return true
    return super.dispatchTouchEvent(event)
  }

  override fun onInterceptTouchEvent(event: MotionEvent): Boolean =
    transitionRunning || slide?.intercept(event) == true || super.onInterceptTouchEvent(event)

  override fun onTouchEvent(event: MotionEvent): Boolean =
    transitionRunning || slide?.touch(event) == true || super.onTouchEvent(event)

  override fun onDetachedFromWindow() {
    slide?.reset()
    super.onDetachedFromWindow()
  }
}
