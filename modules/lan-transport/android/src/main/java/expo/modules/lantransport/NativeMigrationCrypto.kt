package expo.modules.lantransport

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Ephemeral, process-only key state for one encrypted device migration. */
object NativeMigrationCrypto {
  private data class Session(@Volatile var privateKey: ByteArray?, @Volatile var aesKey: ByteArray? = null)
  private val sessions = ConcurrentHashMap<String, Session>()

  fun begin(sessionId: String): String {
    require(sessionId.isNotBlank())
    require(sessions.size < 4 || sessions.containsKey(sessionId)) { "Too many active migration sessions" }
    val pair = NativeMessageCrypto.x25519Pair()
    sessions.put(sessionId, Session(NativeMessageCrypto.unhex(pair.first)))?.let(::wipe)
    return pair.second
  }

  fun derive(sessionId: String, peerPublicKey: String) {
    val session = sessions[sessionId] ?: error("Migration crypto session missing")
    synchronized(session) {
      val privateKey = session.privateKey ?: error("Migration private key already consumed")
      val shared = NativeMessageCrypto.shared(NativeMessageCrypto.hex(privateKey), peerPublicKey)
      session.aesKey?.fill(0)
      session.aesKey = NativeMessageCrypto.hkdf(shared, "lanlocalchat-migration-v2|$sessionId")
      shared.fill(0)
      privateKey.fill(0)
      session.privateKey = null
    }
  }

  fun seal(sessionId: String, aad: String, plaintext: String): String {
    val session = sessions[sessionId] ?: error("Migration crypto session missing")
    return synchronized(session) {
      val key = session.aesKey ?: error("Migration crypto key unavailable")
      NativeMessageCrypto.seal(key, plaintext, aad)
    }
  }

  fun open(sessionId: String, aad: String, ciphertext: String): String {
    val session = sessions[sessionId] ?: error("Migration crypto session missing")
    return synchronized(session) {
      val key = session.aesKey ?: error("Migration crypto key unavailable")
      NativeMessageCrypto.open(key, ciphertext, aad)
    }
  }

  fun sealFile(sessionId: String, aad: String, inputUri: String, outputUri: String, cacheDir: File): Map<String, Any> {
    val input = cacheFile(inputUri, cacheDir)
    val output = cacheFile(outputUri, cacheDir)
    require(input.isFile && input.canonicalPath != output.canonicalPath) { "Migration input file is invalid" }
    try {
      val session = sessions[sessionId] ?: error("Migration crypto session missing")
      synchronized(session) {
        val key = session.aesKey ?: error("Migration crypto key unavailable")
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
        FileOutputStream(output, false).buffered().use { sink ->
          writeHex(sink, nonce)
          FileInputStream(input).buffered().use { source ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
              val count = source.read(buffer)
              if (count < 0) break
              cipher.update(buffer, 0, count)?.let { writeHex(sink, it) }
            }
            cipher.doFinal().let { writeHex(sink, it) }
          }
        }
      }
      return fileDigest(output)
    } finally {
      input.delete()
    }
  }

  fun openFile(sessionId: String, aad: String, inputUri: String, outputUri: String, cacheDir: File): Map<String, Any> {
    val input = cacheFile(inputUri, cacheDir)
    val output = cacheFile(outputUri, cacheDir)
    require(input.isFile && input.canonicalPath != output.canonicalPath) { "Migration input file is invalid" }
    val session = sessions[sessionId] ?: error("Migration crypto session missing")
    synchronized(session) {
      val key = session.aesKey ?: error("Migration crypto key unavailable")
      try {
        InputStreamReader(FileInputStream(input), Charsets.US_ASCII).buffered().use { reader ->
          val nonce = readHexBytes(reader, 12)
          val cipher = Cipher.getInstance("AES/GCM/NoPadding")
          cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
          cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
          FileOutputStream(output, false).buffered().use { sink ->
            val chars = CharArray(64 * 1024)
            var carry: Char? = null
            while (true) {
              val count = reader.read(chars)
              if (count < 0) break
              var start = 0
              if (carry != null) {
                cipher.update(byteArrayOf(decodeHexByte(carry!!, chars[0])))?.let(sink::write)
                carry = null
                start = 1
              }
              val pairedEnd = start + ((count - start) / 2) * 2
              val decoded = ByteArray((pairedEnd - start) / 2)
              var index = start
              var decodedIndex = 0
              while (index < pairedEnd) {
                decoded[decodedIndex++] = decodeHexByte(chars[index], chars[index + 1])
                index += 2
              }
              if (decoded.isNotEmpty()) cipher.update(decoded)?.let(sink::write)
              if (index < count) carry = chars[index]
            }
            require(carry == null) { "Migration ciphertext has invalid hex length" }
            cipher.doFinal().let(sink::write)
          }
        }
      } catch (error: Exception) {
        output.delete()
        throw error
      }
    }
    return fileDigest(input)
  }

  fun clear(sessionId: String) { sessions.remove(sessionId)?.let(::wipe) }

  private fun wipe(session: Session) = synchronized(session) {
    session.privateKey?.fill(0)
    session.privateKey = null
    session.aesKey?.fill(0)
    session.aesKey = null
  }

  private fun cacheFile(rawUri: String, cacheDir: File): File {
    val uri = java.net.URI(rawUri)
    require(uri.scheme == "file" && !uri.path.isNullOrBlank()) { "Migration files must use app cache storage" }
    val root = cacheDir.canonicalFile
    val file = File(uri.path!!).canonicalFile
    require(file.path.startsWith(root.path + File.separator)) { "Migration file is outside app cache" }
    return file
  }

  private fun writeHex(output: java.io.OutputStream, bytes: ByteArray) {
    val digits = "0123456789abcdef".toByteArray(Charsets.US_ASCII)
    val encoded = ByteArray(bytes.size * 2)
    bytes.forEachIndexed { index, byte ->
      val value = byte.toInt() and 0xff
      encoded[index * 2] = digits[value ushr 4]
      encoded[index * 2 + 1] = digits[value and 15]
    }
    output.write(encoded)
  }

  private fun readHexBytes(reader: java.io.Reader, count: Int): ByteArray {
    val chars = CharArray(count * 2)
    var offset = 0
    while (offset < chars.size) {
      val read = reader.read(chars, offset, chars.size - offset)
      require(read > 0) { "Migration ciphertext is truncated" }
      offset += read
    }
    return ByteArray(count) { index -> decodeHexByte(chars[index * 2], chars[index * 2 + 1]) }
  }

  private fun decodeHexByte(high: Char, low: Char): Byte {
    fun nibble(value: Char): Int = when (value) {
      in '0'..'9' -> value - '0'
      in 'a'..'f' -> value - 'a' + 10
      in 'A'..'F' -> value - 'A' + 10
      else -> error("Migration ciphertext is not hex")
    }
    return ((nibble(high) shl 4) or nibble(low)).toByte()
  }

  private fun fileDigest(file: File): Map<String, Any> {
    val digest = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).buffered().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    return mapOf("fileSize" to file.length().toDouble(), "fileHash" to NativeMessageCrypto.hex(digest.digest()))
  }
}
