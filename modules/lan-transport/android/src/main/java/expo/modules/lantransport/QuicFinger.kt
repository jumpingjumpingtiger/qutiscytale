package expo.modules.lantransport

import android.util.Log
import tech.kwik.core.QuicConnection
import java.security.MessageDigest

/** agent.28 — session bind fingerprint for QUIC link heartbeats. */
object QuicFinger {
  private const val TAG = "QuicFinger"
  private const val LABEL = "llchat-quic-bind-v1"

  fun computeOrNull(connection: QuicConnection, streamId: Int): String? {
    val randoms = KwikTlsRandoms.extract(connection) ?: return null
    return digest(randoms, streamId)
  }

  fun compute(connection: QuicConnection, streamId: Int): String {
    return computeOrNull(connection, streamId)
      ?: throw IllegalArgumentException("TLS hello randoms unavailable — handshake incomplete?")
  }

  /**
   * Inbound streams may arrive before the TLS handshake finishes; poll briefly
   * instead of crashing the process.
   */
  fun computeWithRetry(
    connection: QuicConnection,
    streamId: Int,
    maxWaitMs: Long = 5000L,
    stepMs: Long = 50L,
  ): String? {
    val deadline = System.currentTimeMillis() + maxWaitMs
    while (System.currentTimeMillis() < deadline) {
      computeOrNull(connection, streamId)?.let { return it }
      try {
        Thread.sleep(stepMs)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        break
      }
    }
    val last = computeOrNull(connection, streamId)
    if (last == null) {
      Log.w(TAG, "quic_finger unavailable after ${maxWaitMs}ms (stream=$streamId)")
    }
    return last
  }

  private fun digest(randoms: KwikTlsRandoms.HelloRandoms, streamId: Int): String {
    val md = MessageDigest.getInstance("SHA-256")
    md.update(LABEL.toByteArray(Charsets.UTF_8))
    md.update(0)
    md.update(randoms.clientRandom)
    md.update(0)
    md.update(randoms.serverRandom)
    md.update(0)
    md.update(streamId.toString().toByteArray(Charsets.UTF_8))
    return md.digest().joinToString("") { b -> "%02x".format(b.toInt() and 0xff) }
  }
}
