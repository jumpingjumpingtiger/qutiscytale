package expo.modules.lantransport

import android.util.Log
import tech.kwik.core.QuicConnection

/**
 * agent.28 — read TLS client_random + server_random via Kwik/agent15 internals (reflection).
 * Both peers compute the same pair after handshake completes.
 */
object KwikTlsRandoms {
  private const val TAG = "KwikTlsRandoms"

  data class HelloRandoms(
    val clientRandom: ByteArray,
    val serverRandom: ByteArray,
  )

  fun extract(connection: QuicConnection): HelloRandoms? {
    return try {
      val engine =
        connection.javaClass.getDeclaredMethod("getTlsEngine").let { m ->
          m.isAccessible = true
          m.invoke(connection)
        } ?: return null
      val clientRandom = clientRandomFromEngine(engine) ?: return null
      val serverRandom = serverRandomFromEngine(engine) ?: return null
      HelloRandoms(clientRandom, serverRandom)
    } catch (e: Exception) {
      Log.w(TAG, "extract failed: ${e.message}")
      null
    }
  }

  private fun clientRandomFromEngine(engine: Any): ByteArray? {
    try {
      val clientHelloField = engine.javaClass.getDeclaredField("clientHello")
      clientHelloField.isAccessible = true
      val hello = clientHelloField.get(engine)
      if (hello != null) {
        val m = hello.javaClass.getMethod("getClientRandom")
        return m.invoke(hello) as? ByteArray
      }
    } catch (_: Exception) {
    }
    val bytes = transcriptMessageBytes(engine, "client_hello") ?: return null
    return randomFromHelloHandshake(bytes)
  }

  private fun serverRandomFromEngine(engine: Any): ByteArray? {
    val bytes = transcriptMessageBytes(engine, "server_hello") ?: return null
    return randomFromHelloHandshake(bytes)
  }

  /** TLS ClientHello/ServerHello: type(1) + len(3) + version(2) + random(32). */
  private fun randomFromHelloHandshake(bytes: ByteArray): ByteArray? {
    if (bytes.size < 38) return null
    return bytes.copyOfRange(6, 38)
  }

  @Suppress("UNCHECKED_CAST")
  private fun transcriptMessageBytes(engine: Any, handshakeKey: String): ByteArray? {
    return try {
      val thField = engine.javaClass.getDeclaredField("transcriptHash")
      thField.isAccessible = true
      val th = thField.get(engine) ?: return null
      val msgDataField = th.javaClass.getDeclaredField("msgData")
      msgDataField.isAccessible = true
      val msgData = msgDataField.get(th) as? Map<Any, ByteArray> ?: return null
      for ((key, value) in msgData) {
        if (key.toString().equals(handshakeKey, ignoreCase = true)) return value
      }
      null
    } catch (_: Exception) {
      null
    }
  }
}
