package expo.modules.chatthread

import android.os.Handler
import android.os.Looper
import java.util.UUID

/** Async business commands never participate in navigation completion. */
internal object NativeProfileRequests {
  private data class Pending(val owner: String, val callback: (String?, String?) -> Unit, val timeout: Runnable)
  private val pending = HashMap<String, Pending>()
  private val main = Handler(Looper.getMainLooper())
  fun register(owner: String, callback: (String?, String?) -> Unit): String {
    check(Looper.myLooper() == Looper.getMainLooper())
    val id = UUID.randomUUID().toString()
    val timeout = Runnable { resolve(id, null, "Action timed out. Try again.") }
    pending[id] = Pending(owner, callback, timeout)
    main.postDelayed(timeout, 30_000L)
    return id
  }
  fun resolve(id: String, value: String?, error: String?) {
    check(Looper.myLooper() == Looper.getMainLooper())
    val request = pending.remove(id) ?: return
    main.removeCallbacks(request.timeout)
    request.callback(value, error)
  }
  fun withActiveOwner(context: android.content.Context, id: String, expected: String, action: (String) -> Unit) {
    val app = context.applicationContext
    NativeChatSessionStore.execute {
      val owner = runCatching { NativeAppRepository.setting(app, "activeIdentityId") }.getOrNull().orEmpty().trim()
      main.post {
        if (!pending.containsKey(id)) return@post
        if (owner.isBlank() || owner != expected.trim()) {
          resolve(id, null, "Active identity changed. Reopen the profile and try again.")
        } else action(owner)
      }
    }
  }

  fun cancel(owner: String) {
    pending.filterValues { it.owner == owner }.keys.toList().forEach { id ->
      pending.remove(id)?.let { main.removeCallbacks(it.timeout) }
    }
  }
}
