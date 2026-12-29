package expo.modules.lantransport

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Reads/deletes legacy Expo SecureStore values for native vault adoption. */
object NativeLegacySecureStoreSecret {
  private const val PREFS = "SecureStore"
  private const val DEFAULT_SERVICE = "key_v1"
  private const val CIPHER = "AES/GCM/NoPadding"
  private const val UNAUTHENTICATED_SUFFIX = "keystoreUnauthenticated"

  fun read(context: Context, key: String): String? {
    require(key.isNotBlank())
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val encryptedRaw = prefs.getString("$DEFAULT_SERVICE-$key", null) ?: prefs.getString(key, null) ?: return null
    val encrypted = JSONObject(encryptedRaw)
    require(encrypted.optString("scheme") == "aes") { "Unsupported legacy SecureStore encoding" }
    require(!encrypted.optBoolean("requireAuthentication", false)) { "Legacy SecureStore item requires authentication" }
    val service = encrypted.optString("keystoreAlias", DEFAULT_SERVICE).ifBlank { DEFAULT_SERVICE }
    val suffix = if (encrypted.optBoolean("usesKeystoreSuffix", false)) ":$UNAUTHENTICATED_SUFFIX" else ""
    val alias = "$CIPHER:$service$suffix"
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val secret = store.getKey(alias, null) as? SecretKey ?: throw IllegalStateException("Legacy SecureStore key is unavailable")
    val tagBits = encrypted.optInt("tlen", 128)
    require(tagBits in 96..128) { "Invalid legacy SecureStore authentication tag length" }
    val iv = Base64.decode(encrypted.getString("iv"), Base64.DEFAULT)
    require(iv.size == 12) { "Invalid legacy SecureStore IV" }
    val ciphertext = Base64.decode(encrypted.getString("ct"), Base64.DEFAULT)
    val cipher = Cipher.getInstance(CIPHER)
    cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(tagBits, iv))
    return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
  }

  /** Remove both current and pre-keychain-aware preference keys after vault adoption. */
  fun delete(context: Context, key: String): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    .edit().remove("$DEFAULT_SERVICE-$key").remove(key).commit()
}
