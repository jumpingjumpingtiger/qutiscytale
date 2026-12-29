package expo.modules.lantransport

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Device-bound ratchet state. A corrupt/unavailable vault fails closed, never resets counters. */
internal class NativeSessionVault(context: Context) {
  companion object { private val KEY_LOCK = Any() }
  private val directory = File(context.noBackupFilesDir, "native-message-sessions").apply { mkdirs() }
  private val keyAlias = "quti.native.message.sessions.v1"
  private fun key(): SecretKey = synchronized(KEY_LOCK) {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (store.getKey(keyAlias, null) as? SecretKey)?.let { return@synchronized it }
    check(directory.listFiles().orEmpty().none { it.isFile }) { "Native session vault key unavailable" }
    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
      init(KeyGenParameterSpec.Builder(keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
    }.generateKey()
  }
  private fun file(id: String) = AtomicFile(File(directory, NativeMessageCrypto.sha256(id)))
  @Synchronized fun read(id: String): String? {
    val file = file(id)
    if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return null
    val bytes = file.readFully()
    require(bytes.size >= 29 && bytes[0] == 1.toByte()) { "Invalid native session vault" }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(1, 13)))
    cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
    return String(cipher.doFinal(bytes.copyOfRange(13, bytes.size)), Charsets.UTF_8)
  }
  @Synchronized fun write(id: String, json: String) {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, key())
    cipher.updateAAD(id.toByteArray(Charsets.UTF_8))
    val bytes = byteArrayOf(1) + cipher.iv + cipher.doFinal(json.toByteArray(Charsets.UTF_8))
    val target = file(id)
    val stream = target.startWrite()
    try { stream.write(bytes); target.finishWrite(stream) }
    catch (error: Exception) { target.failWrite(stream); throw error }
  }
  @Synchronized fun delete(id: String) { file(id).delete() }
}
