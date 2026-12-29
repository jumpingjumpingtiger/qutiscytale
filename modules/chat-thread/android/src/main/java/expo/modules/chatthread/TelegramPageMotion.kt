package expo.modules.chatthread

import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.os.Build
import android.view.Choreographer
import android.view.View
import org.telegram.ui.ActionBar.ActionBarLayoutClock

/** ActionBarLayout's ordinary page motion, with a caller-owned stack and cancellation. */
internal class TelegramPageMotion(
  private val page: View,
  private val targetX: Float,
  private val targetAlpha: Float,
  private val durationMs: Long,
  private val curve: TimeInterpolator = ChatMotion.pageEasing,
  private val complete: () -> Unit,
) : Choreographer.FrameCallback {
  private val scheduler = Choreographer.getInstance()
  private var clock: ActionBarLayoutClock? = null
  private var startX = 0f
  private var startAlpha = 1f

  fun start() {
    cancel()
    startX = page.translationX
    startAlpha = page.alpha
    val scale = if (Build.VERSION.SDK_INT >= 26) ValueAnimator.getDurationScale() else 1f
    val now = System.nanoTime()
    clock = ActionBarLayoutClock(now / 1_000_000L, durationMs * scale)
    scheduler.postFrameCallback(this)
  }

  override fun doFrame(frameTimeNanos: Long) {
    val active = clock ?: return
    val progress = if (page.isAttachedToWindow && ChatMotion.animationsEnabled())
      active.advance(frameTimeNanos / 1_000_000L) else 1f
    val interpolated = curve.getInterpolation(progress)
    page.translationX = startX + (targetX - startX) * interpolated
    page.alpha = (startAlpha + (targetAlpha - startAlpha) * interpolated).coerceIn(0f, 1f)
    if (progress < 1f) {
      scheduler.postFrameCallback(this)
    } else {
      clock = null
      page.translationX = targetX
      page.alpha = targetAlpha
      complete()
    }
  }

  fun cancel() {
    scheduler.removeFrameCallback(this)
    clock = null
  }
}
