package expo.modules.lantransport

import java.security.SecureRandom
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * UDP `t=ep` admission tickets for QUIC (TLS-after / pre-verified gate).
 *
 * - Local ring: last [RING] tokens **we** broadcast (accepter validates inbound).
 * - Peer cache: last token heard per remote quicCertFp (dialer presents it).
 */
object QuicAdmitTokens {
  const val RING = 3
  private val random = SecureRandom()
  private val issuedLock = Any()
  private val issued = ArrayDeque<String>(RING)
  private val peerTokenByFp = ConcurrentHashMap<String, String>()
  private val peerTokenByHost = ConcurrentHashMap<String, String>()

  /** Mint next token for outbound UDP ep (keeps a 3-wide ring). */
  fun issueNext(): String {
    val token = randomHex(16)
    synchronized(issuedLock) {
      issued.addLast(token)
      while (issued.size > RING) {
        issued.removeFirst()
      }
    }
    return token
  }

  fun accepts(token: String): Boolean {
    val t = token.trim()
    if (t.isEmpty()) return false
    synchronized(issuedLock) {
      return issued.contains(t)
    }
  }

  fun notePeerToken(quicCertFp: String, host: String, token: String) {
    val t = token.trim()
    if (t.isEmpty()) return
    val fp = quicCertFp.trim().lowercase()
    if (fp.isNotBlank()) {
      peerTokenByFp[fp] = t
    }
    val h = host.trim()
    if (h.isNotBlank()) {
      peerTokenByHost[h] = t
    }
  }

  fun peerTokenForFp(quicCertFp: String): String? =
    peerTokenByFp[quicCertFp.trim().lowercase()]

  fun peerTokenForHost(host: String): String? = peerTokenByHost[host.trim()]

  fun clearPeer(quicCertFp: String, host: String? = null) {
    val fp = quicCertFp.trim().lowercase()
    if (fp.isNotBlank()) peerTokenByFp.remove(fp)
    val h = host?.trim().orEmpty()
    if (h.isNotBlank()) peerTokenByHost.remove(h)
  }

  fun clearAll() {
    synchronized(issuedLock) { issued.clear() }
    peerTokenByFp.clear()
    peerTokenByHost.clear()
  }

  private fun randomHex(byteLen: Int): String {
    val bytes = ByteArray(byteLen)
    random.nextBytes(bytes)
    return bytes.joinToString("") { b -> "%02x".format(b) }
  }
}
