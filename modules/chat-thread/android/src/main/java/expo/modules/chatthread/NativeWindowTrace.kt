package expo.modules.chatthread

import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import kotlin.math.ceil

/** Bounded frame diagnostics for the native window, independent of JS timestamps. */
internal class NativeWindowTrace(private val window: Window) {
  companion object {
    private val worker = HandlerThread("NativeChatMetrics").apply { start() }
    private val handler = Handler(worker.looper)
  }
  private val lock = Any()
  private var phase: String? = null
  private var started = 0L
  private val durations = ArrayList<Long>(64)
  private var missed = 0
  private var slowFrames = 0
  private var dropped = 0
  private val fallbackBudget = (1_000_000_000.0 / (window.decorView.display?.refreshRate?.toDouble() ?: 60.0)).toLong()
  private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
    val total = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
    val deadline = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE).takeIf { it > 0 } ?: fallbackBudget else fallbackBudget
    synchronized(lock) {
      if (phase != null && total >= 0) {
        if (durations.size < 256) durations.add(total)
        if (total > deadline) missed++
        if (total > fallbackBudget) slowFrames++
        dropped += lost
      }
    }
  }
  init { window.addOnFrameMetricsAvailableListener(listener, handler) }
  fun begin(name: String) = synchronized(lock) {
    phase = name; started = SystemClock.elapsedRealtime(); durations.clear(); missed = 0; slowFrames = 0; dropped = 0
  }
  fun end() {
    val sample = synchronized(lock) {
      val name = phase ?: return
      phase = null
      TraceSample(name, SystemClock.elapsedRealtime() - started, durations.toList(), missed, slowFrames, dropped)
    }
    // Keep sorting and log formatting off the UI thread.
    handler.post {
      val sorted = sample.durations.sorted()
      val p95 = if (sorted.isEmpty()) 0L else sorted[(ceil(sorted.size * .95).toInt() - 1).coerceIn(sorted.indices)]
      Log.i("LLCHAT_NAV", "native-window phase=${sample.phase} wallMs=${sample.wallMs} frames=${sorted.size} slowFrames=${sample.slowFrames} missedDeadlines=${sample.missed} droppedReports=${sample.dropped} p95Ms=${p95 / 1_000_000.0} maxMs=${(sorted.lastOrNull() ?: 0) / 1_000_000.0}")
    }
  }
  fun dispose() {
    end()
    window.removeOnFrameMetricsAvailableListener(listener)
  }

  private data class TraceSample(
    val phase: String,
    val wallMs: Long,
    val durations: List<Long>,
    val missed: Int,
    val slowFrames: Int,
    val dropped: Int,
  )
}
