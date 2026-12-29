package expo.modules.chatthread

import java.util.concurrent.Executor

/** Local counterpart of ImageLoader's keyed jobs and priority dispatch.
 * A cell joining a queued list request promotes the existing job in place. */
internal class MediaDecodeQueue<T>(
  private val executor: Executor,
  private val deliver: (() -> Unit) -> Unit,
  private val parallelism: Int = 2,
) {
  private class Listener<T>(val urgent: Boolean, @Volatile var callback: ((T?, Boolean) -> Unit)?)
  private class Job<T>(
    val key: String,
    val decode: ((T) -> Unit) -> T?,
    val callbacks: MutableList<Listener<T>>,
  )
  private val jobs = mutableMapOf<String, Job<T>>()
  private val visible = linkedSetOf<Job<T>>()
  private val regular = linkedSetOf<Job<T>>()
  private var workers = 0
  private var consecutiveVisible = 0

  /** Unsubscribe only this consumer. Running decoders may still fill the cache. */
  fun request(key: String, urgent: Boolean, callback: (T?, Boolean) -> Unit, decode: ((T) -> Unit) -> T?): () -> Unit {
    val listener = Listener<T>(urgent, callback)
    val launch = synchronized(this) {
      val job = jobs.getOrPut(key) {
        Job(key, decode, mutableListOf()).also { if (urgent) visible.add(it) else regular.add(it) }
      }
      job.callbacks.add(listener)
      if (urgent && regular.remove(job)) visible.add(job)
      if (workers < parallelism && (visible.isNotEmpty() || regular.isNotEmpty())) {
        workers++
        true
      } else false
    }
    if (launch) executor.execute { drain() }
    return {
      listener.callback = null
      synchronized(this) {
        val job = jobs[key]
        if (job != null && job.callbacks.remove(listener)) {
          if (job.callbacks.isEmpty()) {
            if (visible.remove(job) || regular.remove(job)) jobs.remove(key)
          } else if (job.callbacks.none { it.urgent } && visible.remove(job)) {
            regular.add(job)
          }
        }
      }
    }
  }

  private fun drain() {
    while (true) {
      val job = synchronized(this) {
        if (visible.isEmpty() && regular.isEmpty()) {
          workers--
          return
        }
        // Keep a long rapid scroll from starving other attached consumers.
        val queue = if (visible.isNotEmpty() && (regular.isEmpty() || consecutiveVisible < 8)) {
          consecutiveVisible++
          visible
        } else {
          consecutiveVisible = 0
          regular
        }
        queue.first().also { queue.remove(it) }
      }
      val result = try {
        job.decode { preview ->
          val listeners = synchronized(this) { job.callbacks.toList() }
          deliver { listeners.forEach { runCatching { it.callback?.invoke(preview, false) } } }
        }
      } catch (_: Exception) { null }
      val listeners = synchronized(this) {
        jobs.remove(job.key)
        job.callbacks
      }
      deliver { listeners.forEach { runCatching { it.callback?.invoke(result, true) } } }
    }
  }
}
