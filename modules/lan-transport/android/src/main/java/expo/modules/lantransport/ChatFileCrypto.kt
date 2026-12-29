package expo.modules.lantransport

import at.favre.lib.hkdf.HKDF
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.SecureRandom

/** Ephemeral X25519 + HKDF for per-session chat file bulk keys (agent.31). */
object ChatFileCrypto {
  private val random = SecureRandom()

  data class EphKeyPair(val privateKey: ByteArray, val publicKey: ByteArray)

  fun generateEphKeyPair(): EphKeyPair {
    val priv = X25519PrivateKeyParameters(random)
    val pub = priv.generatePublicKey()
    return EphKeyPair(priv.getEncoded(), pub.getEncoded())
  }

  fun sharedSecret(privateKey: ByteArray, peerPublicKey: ByteArray): ByteArray {
    val priv = X25519PrivateKeyParameters(privateKey)
    val pub = X25519PublicKeyParameters(peerPublicKey)
    val out = ByteArray(X25519PrivateKeyParameters.SECRET_SIZE)
    priv.generateSecret(pub, out, 0)
    return out
  }

  fun deriveFk(
    shared: ByteArray,
    fileId: String,
    messageId: String,
    offset: Long,
    clientPub: ByteArray,
    serverPub: ByteArray,
  ): ByteArray {
    val info =
      (
        "llchat-file-bulk-v1|" +
          fileId +
          "|" +
          messageId +
          "|" +
          offset +
          "|" +
          ChatFileTransfer.hex(clientPub) +
          "|" +
          ChatFileTransfer.hex(serverPub)
      ).toByteArray(Charsets.UTF_8)
    return HKDF.fromHmacSha256().expand(shared, info, 32)
  }

  fun hexToBytes(hex: String): ByteArray {
    val clean = hex.trim().lowercase().replace(" ", "")
    require(clean.length % 2 == 0 && clean.isNotEmpty()) { "bad hex" }
    return ByteArray(clean.length / 2) { i ->
      clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
  }

  fun zeroize(key: ByteArray?) {
    key?.fill(0)
  }
}
