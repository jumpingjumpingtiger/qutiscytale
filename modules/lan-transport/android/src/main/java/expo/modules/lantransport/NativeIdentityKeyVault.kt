package expo.modules.lantransport

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Android Keystore encrypted, atomic storage for identity and protocol secrets. */
class NativeIdentityKeyVault(context: android.content.Context) {
  companion object { private val KEY_LOCK = Any(); private val IO_LOCK = Any() }
  private val directory = File(context.noBackupFilesDir, "native-identity-secrets").apply { mkdirs() }
  private val keyAlias = "quti.native.identity.secrets.v1"

  private fun key(): SecretKey = synchronized(KEY_LOCK) {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(keyAlias, null) as? SecretKey)?.let { return@synchronized it }
    check(directory.listFiles().orEmpty().none { it.isFile }) { "Identity vault key unavailable" }
    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
      init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    }.generateKey()
  }

  private fun file(name: String) = AtomicFile(File(directory, NativeMessageCrypto.sha256(name)))

  private fun readWithKey(name: String, secretKey: SecretKey): String? {
    require(name.isNotBlank())
    val target = file(name)
    if (!target.baseFile.exists() && !File(target.baseFile.path + ".bak").exists()) return null
    val bytes = target.readFully()
    require(bytes.size >= 29 && bytes[0] == 1.toByte()) { "Invalid identity vault record" }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
    cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
    return String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8)
  }

  fun read(name: String): String? = synchronized(IO_LOCK) { readWithKey(name, key()) }

  /** Presence check for call sites that only need an availability decision. */
  fun contains(name: String): Boolean = synchronized(IO_LOCK) {
    require(name.isNotBlank())
    val target = file(name).baseFile
    val exists = target.isFile || File(target.path + ".bak").isFile
    if (exists) key() // Fail closed if the encrypted record's Keystore key has been lost.
    exists
  }

  /** Read a migration/export batch with a single AndroidKeyStore lookup. */
  fun readMany(names: List<String>): Map<String, String> = synchronized(IO_LOCK) {
    require(names.size <= 20_000) { "Too many vault keys" }
    if (names.isEmpty()) return@synchronized emptyMap()
    val secretKey = key()
    val result = LinkedHashMap<String, String>()
    names.forEach { name -> readWithKey(name, secretKey)?.let { result[name] = it } }
    result
  }

  private fun writeWithKey(name: String, value: String, secretKey: SecretKey) {
    require(name.isNotBlank() && value.isNotEmpty())
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, secretKey)
    cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
    val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
    val target = file(name)
    val stream = target.startWrite()
    try { stream.write(bytes); target.finishWrite(stream) }
    catch (error: Exception) { target.failWrite(stream); throw error }
  }

  fun write(name: String, value: String) = synchronized(IO_LOCK) { writeWithKey(name, value, key()) }

  /** Encrypt a batch under one shared IO lock and one AndroidKeyStore lookup. */
  fun writeMany(entries: Map<String, String>) = synchronized(IO_LOCK) {
    require(entries.size <= 20_000) { "Too many vault entries" }
    if (entries.isEmpty()) return@synchronized
    val secretKey = key()
    entries.forEach { (name, value) -> writeWithKey(name, value, secretKey) }
  }

  fun delete(name: String) = synchronized(IO_LOCK) { require(name.isNotBlank()); file(name).delete() }
}
