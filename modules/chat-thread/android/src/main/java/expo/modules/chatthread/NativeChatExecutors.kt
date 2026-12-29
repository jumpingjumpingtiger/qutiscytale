package expo.modules.chatthread

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One bounded process-wide media pool, rather than two new threads per Chat. */
internal object NativeChatExecutors {
  private val sequence = AtomicInteger()
  val media = ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, LinkedBlockingQueue(),
    { task -> Thread(task, "NativeChatMedia-${sequence.incrementAndGet()}") }).apply {
    allowCoreThreadTimeOut(true)
  }
}
