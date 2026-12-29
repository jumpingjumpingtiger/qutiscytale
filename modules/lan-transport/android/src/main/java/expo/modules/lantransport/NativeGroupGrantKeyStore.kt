package expo.modules.lantransport

import android.content.Context

/** Ensures a valid native-only Ed25519 grant keypair, adopting older SecureStore data once. */
object NativeGroupGrantKeyStore {
  private val lock = Any()

  /** Load/adopt an existing keypair without creating a replacement for legacy memberships. */
  fun existingKeyPair(context: Context, groupId: String): Pair<String, String>? = synchronized(lock) {
    val group = groupId.trim().lowercase()
    require(Regex("[a-f0-9]{32}").matches(group)) { "Group ID is invalid" }
    val privateName = "group.grant.private.$group"
    val publicName = "group.grant.public.$group"
    val appContext = context.applicationContext
    val vault = NativeIdentityKeyVault(appContext)
    val existing = vault.readMany(listOf(privateName, publicName))
    val privateKey = existing[privateName] ?: NativeLegacySecureStoreSecret.read(appContext, privateName)
    val publicKey = existing[publicName] ?: NativeLegacySecureStoreSecret.read(appContext, publicName)
    if (privateKey == null && publicKey == null) return@synchronized null
    require(privateKey != null && publicKey != null) { "Stored group grant keypair is incomplete; repair this group's key before joining" }
    require(privateKey.matches(Regex("[0-9a-f]{64}")) && publicKey.matches(Regex("[0-9a-f]{64}"))) { "Stored group grant key is invalid" }
    val missingVaultEntries = buildMap {
      if (existing[privateName] == null) put(privateName, privateKey)
      if (existing[publicName] == null) put(publicName, publicKey)
    }
    if (missingVaultEntries.isNotEmpty()) {
      vault.writeMany(missingVaultEntries)
      missingVaultEntries.keys.forEach { key ->
        check(NativeLegacySecureStoreSecret.delete(appContext, key)) { "Could not remove the adopted legacy group grant key" }
      }
    }
    val challenge = "group-grant-self-check|$group"
    require(NativeMessageCrypto.verify(challenge, NativeMessageCrypto.sign(challenge, privateKey), publicKey)) {
      "Stored group grant keys do not form a valid pair"
    }
    privateKey to publicKey
  }

  fun ensurePublicKey(context: Context, groupId: String): String = synchronized(lock) {
    val group = groupId.trim().lowercase()
    require(Regex("[a-f0-9]{32}").matches(group)) { "Group ID is invalid" }
    val privateName = "group.grant.private.$group"
    val publicName = "group.grant.public.$group"
    val vault = NativeIdentityKeyVault(context.applicationContext)
    val existing = vault.readMany(listOf(privateName, publicName))
    val privateKey = existing[privateName] ?: NativeLegacySecureStoreSecret.read(context.applicationContext, privateName)
    val publicKey = existing[publicName] ?: NativeLegacySecureStoreSecret.read(context.applicationContext, publicName)
    val pair = when {
      privateKey == null && publicKey == null -> NativeMessageCrypto.ed25519Pair().also { (privateValue, publicValue) ->
        val challenge = "group-grant-self-check|$group"
        check(NativeMessageCrypto.verify(challenge, NativeMessageCrypto.sign(challenge, privateValue), publicValue)) {
          "Generated group grant keys do not form a valid pair"
        }
        vault.writeMany(mapOf(privateName to privateValue, publicName to publicValue))
      }
      privateKey != null && publicKey != null -> {
        require(privateKey.matches(Regex("[0-9a-f]{64}")) && publicKey.matches(Regex("[0-9a-f]{64}"))) { "Stored group grant key is invalid" }
        val missingVaultEntries = buildMap {
          if (existing[privateName] == null) put(privateName, privateKey)
          if (existing[publicName] == null) put(publicName, publicKey)
        }
        if (missingVaultEntries.isNotEmpty()) {
          vault.writeMany(missingVaultEntries)
          missingVaultEntries.keys.forEach { key ->
            check(NativeLegacySecureStoreSecret.delete(context.applicationContext, key)) { "Could not remove the adopted legacy group grant key" }
          }
        }
        val challenge = "group-grant-self-check|$group"
        require(NativeMessageCrypto.verify(challenge, NativeMessageCrypto.sign(challenge, privateKey), publicKey)) {
          "Stored group grant keys do not form a valid pair"
        }
        privateKey to publicKey
      }
      else -> error("Stored group grant keypair is incomplete; repair this group's key before joining")
    }
    pair.second
  }
}
