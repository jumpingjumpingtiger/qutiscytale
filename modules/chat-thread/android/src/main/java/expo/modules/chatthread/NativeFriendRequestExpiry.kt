package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Foreground-scoped native owner for expiring unanswered incoming requests. */
internal class NativeFriendRequestExpiry(private val onExpired: (Int) -> Unit) {
  private val main = Handler(Looper.getMainLooper())
  private val running = AtomicBoolean(false)
  @Volatile private var context: Context? = null
  @Volatile private var active = false
  @Volatile private var foreground = true

  private val task = object : Runnable {
    override fun run() {
      val app = context ?: return
      if (!active || !foreground) return
      val now = System.currentTimeMillis()
      if (running.compareAndSet(false, true)) {
        NativeChatMutations.expireIncomingFriendRequests(app, now - REQUEST_TTL_MS, now) { count, error ->
          running.set(false)
          if (error != null) Log.w("ChatThread", "incoming request expiry failed", error)
          else if (count > 0) main.post { if (active) onExpired(count) }
        }
      }
      if (active && foreground) main.postDelayed(this, INTERVAL_MS)
    }
  }

  fun setActive(appContext: Context, enabled: Boolean) {
    context = appContext.applicationContext
    active = enabled
    main.removeCallbacks(task)
    if (enabled && foreground) main.post(task)
  }

  fun setForeground(value: Boolean) {
    foreground = value
    main.removeCallbacks(task)
    if (active && value) main.post(task)
  }

  fun close() {
    active = false
    context = null
    main.removeCallbacks(task)
  }

  private companion object {
    const val REQUEST_TTL_MS = 10 * 60 * 1000L
    const val INTERVAL_MS = 15_000L
  }
}
