package expo.modules.chatthread

import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Keeps SQLite access on one thread while letting interactive work pass queued warm-ups. */
internal class NativeChatWorkQueue {
  enum class Priority { INTERACTIVE, DIRECTORY, MAINTENANCE, WARM }

  private class Task(
    val priority: Priority,
    val sequence: Long,
    val block: () -> Unit,
  ) : Runnable {
    override fun run() = block()
  }

  private val sequence = AtomicLong()
  private val pending = PriorityBlockingQueue<Runnable>(11) { a, b ->
    val first = a as Task
    val second = b as Task
    val byPriority = first.priority.compareTo(second.priority)
    if (byPriority != 0) byPriority else first.sequence.compareTo(second.sequence)
  }
  private val executor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, pending) { task ->
    Thread(task, "NativeChatStorage")
  }

  fun execute(priority: Priority, block: () -> Unit) {
    executor.execute(Task(priority, sequence.getAndIncrement(), block))
  }

  internal fun shutdown() = executor.shutdown()
}
