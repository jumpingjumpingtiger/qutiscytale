package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper

/** One native invalidation source while legacy and native writers share SQLite.
 * data_version is compared on the same retained read connection, on its owner worker.
 * Polling stops when no visible native consumer is subscribed.
 */
internal object NativeChatChanges {
  private data class Listener(val callback: (String?, String?) -> Unit, val includeFileProgress: Boolean)
  private val main = Handler(Looper.getMainLooper())
  private val listeners = linkedMapOf<Any, Listener>()
  private var context: Context? = null
  private var running = false
  private var version: String? = null
  private var epoch = 0
  // Main-thread revision also advances while no page is subscribed. A covered
  // page can retain its snapshot and cheaply decide whether it needs a query.
  var revision = 0L
    private set
  private var progressPending = false
  data class FileProgress(val bytes: Long, val total: Long)
  private val pendingProgress = linkedMapOf<String, FileProgress>()
  private val progressListeners = linkedMapOf<Any, (Map<String, FileProgress>) -> Unit>()
  private val progressTick = Runnable {
    progressPending = false
    val updates = pendingProgress.toMap()
    pendingProgress.clear()
    progressListeners.values.toList().forEach { it(updates) }
    listeners.values.filter { it.includeFileProgress }.toList().forEach { it.callback(null, null) }
  }
  fun signal(conversationId: String? = null, outgoingMessageId: String? = null) {
    main.post {
      revision++
      if (running) listeners.values.toList().forEach { it.callback(conversationId, outgoingMessageId) }
    }
  }
  /** Progress bytes refresh the open chat only; coalesce chunk writes to 10 fps. */
  fun signalFileProgress(updates: Map<String, FileProgress>) {
    main.post {
      if (!running || (progressListeners.isEmpty() && listeners.values.none { it.includeFileProgress })) return@post
      pendingProgress.putAll(updates)
      if (progressPending) return@post
      progressPending = true
      main.postDelayed(progressTick, 100L)
    }
  }
  fun subscribeFileProgress(owner: Any, callback: (Map<String, FileProgress>) -> Unit) {
    check(Looper.myLooper() == Looper.getMainLooper())
    progressListeners[owner] = callback
  }
  fun subscribe(owner: Any, context: Context, changed: () -> Unit) {
    subscribeWithMessage(owner, context) { _, _ -> changed() }
  }
  fun subscribeWithMessage(owner: Any, context: Context, includeFileProgress: Boolean = false, changed: (String?, String?) -> Unit) {
    check(Looper.myLooper() == Looper.getMainLooper())
    this.context = context.applicationContext
    listeners[owner] = Listener(changed, includeFileProgress)
    if (!running) { running = true; poll() }
  }
  fun unsubscribe(owner: Any) {
    check(Looper.myLooper() == Looper.getMainLooper())
    listeners.remove(owner)
    progressListeners.remove(owner)
    if (progressListeners.isEmpty() && listeners.values.none { it.includeFileProgress }) {
      progressPending = false; pendingProgress.clear(); main.removeCallbacks(progressTick)
    }
    if (listeners.isEmpty()) { running = false; epoch++; main.removeCallbacks(tick) }
  }
  private val tick = Runnable { poll() }
  private fun poll() {
    if (!running) return
    val ctx = context ?: return
    val token = epoch
    NativeChatSessionStore.executeMaintenance {
      val next = runCatching { NativeChatSessionStore.dataVersion(ctx) }.getOrNull()
      main.post {
        if (token != epoch || !running) return@post
        val previous = version
        if (next != null) version = next
        // Establishing the first baseline also invalidates snapshots loaded
        // before the read connection was opened.
        if (next != null && previous != next) {
          revision++
          listeners.values.toList().forEach { it.callback(null, null) }
        }
        main.postDelayed(tick, 750L)
      }
    }
  }
}
