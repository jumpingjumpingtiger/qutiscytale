package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONArray
import org.json.JSONObject

/** Coalesces native QUIC file progress directly into ChatThread's SQLite lane. */
internal object NativeChatFileProgressDispatch {
  private data class Progress(val bytes: Long, val total: Long)

  private val lock = Any()
  private val main = Handler(Looper.getMainLooper())
  private val pending = linkedMapOf<String, Progress>()
  @Volatile private var context: Context? = null
  private var scheduled = false

  private val flush = Runnable { flushBatch() }

  fun attach(context: Context) {
    this.context = context.applicationContext
    NativeLanTransportDispatch.attachChatFileProgressReceiver(::enqueue)
  }

  fun detach() {
    NativeLanTransportDispatch.attachChatFileProgressReceiver(null)
    synchronized(lock) {
      context = null
      pending.clear()
      scheduled = false
      main.removeCallbacks(flush)
    }
  }

  private fun enqueue(fileId: String, bytes: Long, total: Long) {
    val id = fileId.trim()
    if (id.isBlank()) return
    synchronized(lock) {
      if (context == null) return
      pending[id] = Progress(bytes.coerceAtLeast(0L), total.coerceAtLeast(0L))
      if (!scheduled) {
        scheduled = true
        main.postDelayed(flush, FLUSH_DELAY_MS)
      }
    }
  }

  private fun flushBatch() {
    val batch = synchronized(lock) {
      val app = context ?: run {
        pending.clear()
        scheduled = false
        return
      }
      val entries = pending.entries.take(MAX_BATCH)
      entries.forEach { pending.remove(it.key) }
      scheduled = false
      if (pending.isNotEmpty()) {
        scheduled = true
        main.postDelayed(flush, FLUSH_DELAY_MS)
      }
      app to entries
    }
    if (batch.second.isEmpty()) return

    val raw = JSONArray().apply {
      batch.second.forEach { (fileId, progress) ->
        put(JSONObject().put("fileId", fileId).put("bytes", progress.bytes).put("total", progress.total))
      }
    }.toString()
    NativeChatMutations.updateChatFileProgressBatch(batch.first, raw) { error ->
      if (error != null) Log.w(TAG, "Could not persist coalesced file progress", error)
    }
  }

  private const val FLUSH_DELAY_MS = 200L
  private const val MAX_BATCH = 64
  private const val TAG = "NativeChatFileProgress"
}
