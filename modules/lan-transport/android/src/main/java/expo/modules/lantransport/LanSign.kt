package expo.modules.lantransport

import android.util.Log
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * Ed25519 signature verification for signed UDP presence (agent.14 §3.3/§4.4).
 *
 * JS pre-signs identity/group heartbeat materials with the identity private key
 * (see `src/services/lan-heartbeat.ts` + `signMessage` in `src/utils/crypto.ts`);
 * native only ever verifies here — it never has access to any private key.
 */
object LanSign {
  private const val TAG = "LanSign"
  const val PUBLIC_KEY_BYTES = 32
  const val SIGNATURE_BYTES = 64

  /** Matches JS `deriveIdentityId`: sha256(publicKeyHex).slice(0, 32). */
  fun deriveIdentityId(publicKeyHex: String): String {
    val clean = publicKeyHex.trim().lowercase()
    if (clean.isEmpty()) return ""
    return try {
      val dig =
        java.security.MessageDigest.getInstance("SHA-256").digest(clean.toByteArray(Charsets.UTF_8))
      dig.joinToString("") { b -> "%02x".format(b) }.take(32)
    } catch (_: Exception) {
      ""
    }
  }

  fun verify(publicKeyHex: String, message: ByteArray, signatureHex: String): Boolean {
    if (publicKeyHex.isBlank() || signatureHex.isBlank()) return false
    return try {
      val pub = hexToBytes(publicKeyHex)
      if (pub.size != PUBLIC_KEY_BYTES) return false
      val sig = hexToBytes(signatureHex)
      if (sig.size != SIGNATURE_BYTES) return false
      val verifier = Ed25519Signer()
      verifier.init(false, Ed25519PublicKeyParameters(pub, 0))
      verifier.update(message, 0, message.size)
      verifier.verifySignature(sig)
    } catch (e: Exception) {
      Log.d(TAG, "verify failed: ${e.message}")
      false
    }
  }

  fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim()
    if (clean.isEmpty() || clean.length % 2 != 0) return ByteArray(0)
    return try {
      val out = ByteArray(clean.length / 2)
      for (i in out.indices) {
        val hi = hexDigit(clean[i * 2])
        val lo = hexDigit(clean[i * 2 + 1])
        out[i] = ((hi shl 4) or lo).toByte()
      }
      out
    } catch (_: Exception) {
      ByteArray(0)
    }
  }

  private fun hexDigit(c: Char): Int =
    when (c) {
      in '0'..'9' -> c - '0'
      in 'a'..'f' -> c - 'a' + 10
      in 'A'..'F' -> c - 'A' + 10
      else -> throw IllegalArgumentException("invalid hex digit: $c")
    }
}
