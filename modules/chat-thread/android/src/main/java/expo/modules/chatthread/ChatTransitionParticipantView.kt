package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.AppContext
import expo.modules.kotlin.views.ExpoView
import java.lang.ref.WeakReference

/**
 * A visual participant in the Chat push transition. Expo Router remains the
 * owner of both screens; this view only receives a small native parallax.
 */
class ChatTransitionParticipantView(context: Context, appContext: AppContext) : ExpoView(context, appContext) {
  override val shouldUseAndroidLayout = true

  private var scope = ""

  fun setScope(value: String?) {
    val next = value.orEmpty()
    if (next == scope) return
    ChatTransitionCoordinator.unregister(scope, this)
    scope = next
    if (isAttachedToWindow) ChatTransitionCoordinator.register(scope, this)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    ChatTransitionCoordinator.register(scope, this)
  }

  override fun onDetachedFromWindow() {
    ChatTransitionCoordinator.unregister(scope, this)
    resetTransition()
    super.onDetachedFromWindow()
  }

  internal fun setTransitionProgress(progress: Float) {
    val p = progress.coerceIn(0f, 1f)
    // Telegram's outgoing page shifts only slightly behind the incoming card.
    translationX = -dp(8f) * p
    alpha = 1f
  }

  internal fun resetTransition() {
    translationX = 0f
    alpha = 1f
  }

  private fun dp(value: Float): Float = value * resources.displayMetrics.density
}

internal object ChatTransitionCoordinator {
  private val participants = mutableMapOf<String, WeakReference<ChatTransitionParticipantView>>()

  fun register(scope: String, view: ChatTransitionParticipantView) {
    if (scope.isBlank()) return
    val previous = participants[scope]?.get()
    if (previous !== view) previous?.resetTransition()
    participants[scope] = WeakReference(view)
  }

  fun unregister(scope: String, view: ChatTransitionParticipantView) {
    if (scope.isBlank()) return
    if (participants[scope]?.get() === view) participants.remove(scope)
    view.resetTransition()
  }

  fun setProgress(scope: String, progress: Float) {
    participants[scope]?.get()?.setTransitionProgress(progress)
  }

  fun reset(scope: String) {
    participants[scope]?.get()?.resetTransition()
  }
}
