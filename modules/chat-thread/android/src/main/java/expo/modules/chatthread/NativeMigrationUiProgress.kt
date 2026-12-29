package expo.modules.chatthread

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/** Process-local, non-secret migration progress shared directly by the native session and native view. */
internal object NativeMigrationUiProgress {
  data class Snapshot(val sessionId: String, val label: String, val fraction: Float, val footer: String)

  private val main = Handler(Looper.getMainLooper())
  private val listeners = CopyOnWriteArraySet<(Snapshot?) -> Unit>()
  @Volatile private var snapshot: Snapshot? = null
  private val dispatch = Runnable { val value = snapshot; listeners.forEach { listener -> runCatching { listener(value) } } }

  fun current(sessionId: String): Snapshot? = snapshot?.takeIf { it.sessionId == sessionId }

  fun observe(listener: (Snapshot?) -> Unit): () -> Unit {
    listeners.add(listener)
    main.post { listener(snapshot) }
    return { listeners.remove(listener) }
  }

  fun update(sessionIdRaw: String, label: String, done: Long, total: Long, rangeStart: Float = 0f, rangeEnd: Float = 1f, bytes: Boolean = false) {
    val id = sessionIdRaw.trim().lowercase()
    if (id.isBlank()) return
    val source = if (total > 0L) (done.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat() else 0f
    val fraction = rangeStart + (rangeEnd - rangeStart) * source
    val detail = if (total > 0L && bytes) " · ${done / 1024} / ${total / 1024} KB" else if (total > 0L) " · $done / $total" else ""
    val footer = "${(fraction * 100).toInt()}%$detail"
    publish(Snapshot(id, label, fraction.coerceIn(0f, 1f), footer))
  }

  fun clear(sessionIdRaw: String?) {
    val existing = snapshot ?: return
    val id = sessionIdRaw?.trim()?.lowercase()
    if (!id.isNullOrBlank() && existing.sessionId != id) return
    publish(null)
  }

  private fun publish(next: Snapshot?) {
    snapshot = next
    // Coalesce QUIC chunk callbacks to at most one native UI update per frame.
    main.removeCallbacks(dispatch)
    main.postDelayed(dispatch, 16L)
  }
}
