package expo.modules.lantransport

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Per-chunk AES-GCM for LAN file blobs (key from QR / announce, not on wire). */
object FileChunkAead {
  private const val NONCE_LEN = 12
  private const val TAG_BITS = 128
  private val random = SecureRandom()
  private val loggedSealProvider = java.util.concurrent.atomic.AtomicBoolean(false)
  private val loggedOpenProvider = java.util.concurrent.atomic.AtomicBoolean(false)

  fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim().replace(" ", "")
    require(clean.length % 2 == 0 && clean.isNotEmpty()) { "bad content key hex" }
    return ByteArray(clean.length / 2) { i ->
      clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }

  fun seal(key: ByteArray, plaintext: ByteArray): ByteArray {
    val nonce = ByteArray(NONCE_LEN)
    random.nextBytes(nonce)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
    val out = nonce + cipher.doFinal(plaintext)
    if (loggedSealProvider.compareAndSet(false, true)) {
      android.util.Log.i(
        "LLCHAT_DIAG",
        "[crypto/file-chunk] seal provider=${cipher.provider?.name} (software JCE; not AndroidKeyStore)",
      )
    }
    return out
  }

  fun open(key: ByteArray, sealed: ByteArray): ByteArray {
    require(sealed.size > NONCE_LEN + 16) { "sealed chunk too short" }
    val nonce = sealed.copyOfRange(0, NONCE_LEN)
    val body = sealed.copyOfRange(NONCE_LEN, sealed.size)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
    val out = cipher.doFinal(body)
    if (loggedOpenProvider.compareAndSet(false, true)) {
      android.util.Log.i(
        "LLCHAT_DIAG",
        "[crypto/file-chunk] open provider=${cipher.provider?.name} (software JCE; not AndroidKeyStore)",
      )
    }
    return out
  }
}
