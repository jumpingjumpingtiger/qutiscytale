package expo.modules.lantransport

import android.content.Context
import org.json.JSONObject

/** Opens the legacy BD group layer directly from the native key vault. */
internal fun openNativeGroupContent(
  context: Context,
  groupId: String,
  senderIdentityId: String,
  messageId: String,
  generationId: String,
  sequence: Long,
  wire: String,
): Map<String, String> {
  require(groupId.isNotBlank() && senderIdentityId.isNotBlank() && messageId.isNotBlank() && generationId.isNotBlank() && sequence >= 0 && wire.isNotBlank())
  val app = context.applicationContext
  val secretName = "group.init.$groupId"
  val vault = NativeIdentityKeyVault(app)
  val stored = vault.read(secretName) ?: NativeLegacySecureStoreSecret.read(app, secretName)?.also { legacy ->
    vault.write(secretName, legacy)
    runCatching { NativeLegacySecureStoreSecret.delete(app, secretName) }
  } ?: return mapOf("status" to "missing")
  val init = runCatching { JSONObject(stored) }.getOrNull() ?: return mapOf("status" to "missing")
  if (init.optString("generationId") != generationId) return mapOf("status" to "generation_mismatch")
  val initKey = NativeMessageCrypto.unhex(init.optString("initKeyHex"))
  require(initKey.size == 32)
  var chain = NativeMessageCrypto.hkdf(initKey, "qc-group-sender0-v1|$senderIdentityId|$generationId")
  var counter = 0L
  while (counter < sequence) {
    chain = NativeMessageCrypto.hkdf(chain, "qc-group-chain-v1")
    counter++
  }
  val messageKey = NativeMessageCrypto.hkdf(chain, "qc-group-mk-v1|$sequence")
  return mapOf("status" to "opened", "plaintext" to NativeMessageCrypto.open(messageKey, wire, "$generationId|$messageId|$sequence"))
}
