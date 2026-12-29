package expo.modules.lantransport

import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONArray
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Wire-compatible primitives shared by native message state machines. */
object NativeMessageCrypto {
  private val random = SecureRandom()
  fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
  fun unhex(value: String): ByteArray {
    require(value.length % 2 == 0 && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) { "Invalid hex" }
    return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
  }
  fun hkdf(key: ByteArray, info: String): ByteArray = ByteArray(32).also {
    HKDFBytesGenerator(SHA256Digest()).apply {
      init(HKDFParameters(key, null, info.toByteArray(Charsets.UTF_8)))
      generateBytes(it, 0, it.size)
    }
  }
  fun x25519Pair(): Pair<String, String> {
    val private = X25519PrivateKeyParameters(random)
    return hex(private.encoded) to hex(private.generatePublicKey().encoded)
  }
  fun x25519PublicFromPrivate(privateHex: String): String {
    val private = unhex(privateHex)
    require(private.size == 32) { "Invalid X25519 private key" }
    return hex(X25519PrivateKeyParameters(private, 0).generatePublicKey().encoded)
  }
  fun ed25519Pair(): Pair<String, String> {
    val private = Ed25519PrivateKeyParameters(random)
    return hex(private.encoded) to hex(private.generatePublicKey().encoded)
  }
  fun ed25519PublicFromPrivate(privateHex: String): String {
    val seed = unhex(privateHex)
    require(seed.size == 32) { "Invalid Ed25519 private key" }
    return hex(Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded)
  }
  fun shared(privateHex: String, publicHex: String): ByteArray {
    val private = unhex(privateHex); val public = unhex(publicHex)
    require(private.size == 32 && public.size == 32)
    return ByteArray(32).also {
      X25519PrivateKeyParameters(private, 0).generateSecret(X25519PublicKeyParameters(public, 0), it, 0)
    }
  }
  fun sealPrekey(public: String, plain: String, aad: String): Map<String, String> {
    val pair = x25519Pair()
    val key = hkdf(shared(pair.first, public), "qc-p2p-prekey-v1")
    return mapOf("ephPublicKey" to pair.second, "sealed" to seal(key, plain, aad))
  }
  fun openPrekey(private: String, ephemeral: String, sealed: String, aad: String): String =
    open(hkdf(shared(private, ephemeral), "qc-p2p-prekey-v1"), sealed, aad)
  fun sign(message: String, private: String): String {
    val seed = unhex(private); require(seed.size == 32)
    val bytes = message.toByteArray(Charsets.UTF_8)
    return hex(Ed25519Signer().apply {
      init(true, Ed25519PrivateKeyParameters(seed, 0)); update(bytes, 0, bytes.size)
    }.generateSignature())
  }
  fun verify(message: String, signature: String, public: String): Boolean = runCatching {
    val key = unhex(public); val sig = unhex(signature)
    require(key.size == 32 && sig.size == 64)
    val bytes = message.toByteArray(Charsets.UTF_8)
    Ed25519Signer().apply {
      init(false, Ed25519PublicKeyParameters(key, 0)); update(bytes, 0, bytes.size)
    }.verifySignature(sig)
  }.getOrDefault(false)
  fun verifyGrantChain(raw: String, groupRootPublicKey: String, groupId: String): Boolean = runCatching {
    if (groupRootPublicKey.isBlank() || groupId.isBlank()) return false
    val source = JSONArray(raw)
    if (source.length() == 0) return false
    data class Link(val group: String, val sequence: Int, val grantor: String, val grantee: String, val signature: String)
    val links = (0 until source.length()).map { index ->
      val item = source.getJSONObject(index)
      val sequenceValue = item.opt("sequence") as? Number ?: return false
      val sequence = sequenceValue.toDouble()
      require(sequence.isFinite() && sequence % 1.0 == 0.0 && sequence in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble())
      val grantor = (item.opt("grantorPub") as? String).orEmpty().ifEmpty { (item.opt("grantorIdentityPub") as? String).orEmpty() }
      val grantee = (item.opt("granteePub") as? String).orEmpty().ifEmpty { (item.opt("granteeIdentityPub") as? String).orEmpty() }
      Link(item.opt("groupId") as? String ?: return false, sequence.toInt(), grantor, grantee, item.opt("signature") as? String ?: return false)
    }.sortedBy { it.sequence }
    val root = links.first()
    if (root.sequence != 0 || root.grantor.isNotEmpty() || root.group != groupId || root.grantee.isEmpty()) return false
    fun payload(link: Link) = listOf(link.group, link.sequence.toString(), link.grantor, link.grantee).joinToString("|")
    if (!verify(payload(root), root.signature, groupRootPublicKey)) return false
    val granted = mutableSetOf(root.grantee)
    for (index in 1 until links.size) {
      val link = links[index]
      if (link.group != groupId || link.sequence != index || link.grantor.isEmpty() || link.grantee.isEmpty() || !granted.contains(link.grantor)) return false
      if (!verify(payload(link), link.signature, link.grantor)) return false
      granted.add(link.grantee)
    }
    true
  }.getOrDefault(false)
  fun sha256(text: String): String = hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))
  fun seal(key: ByteArray, text: String, aad: String, nonce: ByteArray = ByteArray(12).also(random::nextBytes)): String {
    require(key.size == 32 && nonce.size == 12)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
    return hex(nonce + cipher.doFinal(text.toByteArray(Charsets.UTF_8)))
  }
  fun open(key: ByteArray, wire: String, aad: String): String {
    val sealed = unhex(wire)
    require(key.size == 32 && sealed.size >= 28) { "Invalid AEAD ciphertext" }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, sealed.copyOfRange(0, 12)))
    cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
    return String(cipher.doFinal(sealed.copyOfRange(12, sealed.size)), Charsets.UTF_8)
  }
}
