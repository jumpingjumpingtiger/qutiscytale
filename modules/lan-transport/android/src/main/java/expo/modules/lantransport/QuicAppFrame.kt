package expo.modules.lantransport

/**
 * agent.27 — QUIC stream application framing (replaces TCP length-prefix path).
 *
 * Wire on one bidirectional stream:
 *   SYSTEMP|<payload-utf8>     — control / signed hb (no app AEAD)
 *   <keyIdHex>|<ciphertext-b64-or-raw> — session AEAD body
 *
 * Length-prefix (4-byte BE) wraps each frame so streams can multiplex messages.
 * Shell is NOT applied here (UDP discovery only); QUIC TLS provides transport secrecy.
 */
object QuicAppFrame {
  const val SYSTEM_PREFIX = "SYSTEMP"
  const val MAX_FRAME_BYTES = 512 * 1024

  fun encodeSystem(payloadUtf8: String): ByteArray {
    val body = "$SYSTEM_PREFIX|$payloadUtf8".toByteArray(Charsets.UTF_8)
    return lengthPrefix(body)
  }

  fun encodeCipher(keyIdHex: String, ciphertext: ByteArray): ByteArray {
    val head = "$keyIdHex|".toByteArray(Charsets.UTF_8)
    val body = ByteArray(head.size + ciphertext.size)
    System.arraycopy(head, 0, body, 0, head.size)
    System.arraycopy(ciphertext, 0, body, head.size, ciphertext.size)
    return lengthPrefix(body)
  }

  fun lengthPrefix(body: ByteArray): ByteArray {
    if (body.size > MAX_FRAME_BYTES) {
      throw IllegalArgumentException("QUIC app frame too large: ${body.size}")
    }
    val out = ByteArray(4 + body.size)
    out[0] = ((body.size ushr 24) and 0xff).toByte()
    out[1] = ((body.size ushr 16) and 0xff).toByte()
    out[2] = ((body.size ushr 8) and 0xff).toByte()
    out[3] = (body.size and 0xff).toByte()
    System.arraycopy(body, 0, out, 4, body.size)
    return out
  }

  sealed class Decoded {
    data class System(val payloadUtf8: String) : Decoded()
    data class Cipher(val keyIdHex: String, val ciphertext: ByteArray) : Decoded()
  }

  /** Decode one length-prefixed frame starting at offset 0; returns pair(decoded, totalBytesConsumed). */
  fun tryDecode(buffer: ByteArray, offset: Int = 0): Pair<Decoded, Int>? {
    if (buffer.size - offset < 4) return null
    val len =
      ((buffer[offset].toInt() and 0xff) shl 24) or
        ((buffer[offset + 1].toInt() and 0xff) shl 16) or
        ((buffer[offset + 2].toInt() and 0xff) shl 8) or
        (buffer[offset + 3].toInt() and 0xff)
    if (len <= 0 || len > MAX_FRAME_BYTES) return null
    if (buffer.size - offset < 4 + len) return null
    val body = buffer.copyOfRange(offset + 4, offset + 4 + len)
    val sep = body.indexOf('|'.code.toByte())
    if (sep <= 0) return null
    val prefix = body.copyOfRange(0, sep).toString(Charsets.UTF_8)
    val rest = body.copyOfRange(sep + 1, body.size)
    val decoded =
      if (prefix == SYSTEM_PREFIX) {
        Decoded.System(rest.toString(Charsets.UTF_8))
      } else {
        Decoded.Cipher(prefix, rest)
      }
    return decoded to (4 + len)
  }
}
