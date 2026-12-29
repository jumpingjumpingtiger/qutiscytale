package expo.modules.chatthread

import android.graphics.RectF
import android.view.View

internal object ProfileAvatarMotion {
  fun enter(target: View, source: RectF, onEnd: () -> Unit = {}) {
    if (target.width <= 0 || target.height <= 0 || source.width() <= 0) {
      onEnd()
      return
    }
    val position = IntArray(2)
    target.getLocationOnScreen(position)
    val scale = (source.width() / target.width).coerceIn(.1f, 1f)
    target.pivotX = 0f
    target.pivotY = 0f
    target.translationX = source.left - position[0].toFloat()
    target.translationY = source.top - position[1].toFloat()
    target.scaleX = scale
    target.scaleY = scale
    target.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
      .setDuration(ChatMotion.ENTER).setInterpolator(ChatMotion.easing).withEndAction(onEnd).start()
  }
}
