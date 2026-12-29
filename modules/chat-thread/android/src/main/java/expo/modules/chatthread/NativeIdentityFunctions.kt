package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONArray
import org.json.JSONObject

internal fun ModuleDefinitionBuilder.registerNativeIdentityFunctions(contextForCall: () -> Context) {
  AsyncFunction("listIdentities") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.identities(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_IDENTITY_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getIdentity") { identityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.identity(context, identityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_IDENTITY_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getActiveIdentityWithEncKey") { promise: Promise ->
    NativeChatMutations.getActiveIdentityWithEncKey(contextForCall()) { raw, error ->
      if (error != null) promise.reject("E_APP_ACTIVE_IDENTITY", error.message, error)
      else promise.resolve(raw)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getAppInstance") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.appInstance(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_INSTANCE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getAppSetting") { key: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.setting(context, key) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_SETTING_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("insertIdentity") { raw: String, promise: Promise ->
    NativeChatMutations.insertIdentity(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_IDENTITY_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("createAndActivateIdentity") { raw: String, promise: Promise ->
    NativeChatMutations.createAndActivateIdentity(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_IDENTITY_CREATE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("createIdentityAndActivateNative") { nickname: String, avatarId: Int, createdAt: Double, promise: Promise ->
    NativeChatMutations.createIdentityAndActivateNative(contextForCall(), nickname, avatarId, createdAt.toLong(), false) { raw, error ->
      if (error != null) promise.reject("E_APP_IDENTITY_CREATE", error.message, error)
      else promise.resolve(raw)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("createInactiveIdentityNative") { nickname: String, avatarId: Int, createdAt: Double, promise: Promise ->
    NativeChatMutations.createIdentityAndActivateNative(contextForCall(), nickname, avatarId, createdAt.toLong(), activate = false) { raw, error ->
      if (error != null) promise.reject("E_APP_IDENTITY_CREATE", error.message, error)
      else promise.resolve(raw)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("createMigrationBootstrapIdentityNative") { nickname: String, avatarId: Int, createdAt: Double, promise: Promise ->
    NativeChatMutations.createIdentityAndActivateNative(contextForCall(), nickname, avatarId, createdAt.toLong(), true) { raw, error ->
      if (error != null) promise.reject("E_APP_IDENTITY_CREATE", error.message, error)
      else promise.resolve(raw)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("activateIdentity") { identityId: String, promise: Promise ->
    NativeChatMutations.activateIdentity(contextForCall(), identityId) { result, error ->
      if (error != null) promise.reject("E_APP_IDENTITY_ACTIVATE", error.message, error) else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("updateIdentity") { identityId: String, field: String, value: String, promise: Promise ->
    NativeChatMutations.updateIdentity(contextForCall(), identityId, field, value) { error ->
      if (error != null) promise.reject("E_APP_IDENTITY_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("updateIdentityProfile") { identityId: String, field: String, value: String, promise: Promise ->
    NativeChatMutations.updateIdentityProfile(contextForCall(), identityId, field, value) { raw, error ->
      if (error != null) promise.reject("E_APP_IDENTITY_PROFILE", error.message, error)
      else {
        if (raw != null && field == "nickname") {
          runCatching {
            val profile = JSONObject(raw)
            val owner = profile.optString("identity_id").trim()
            val nickname = profile.optString("nickname").trim()
            if (!profile.optBoolean("is_active_owner")) return@runCatching
            NativeLanTransportDispatch.updateAdvertisedIdentity(owner, nickname, null)
            val now = System.currentTimeMillis()
            val peers = JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L))
            val body = JSONObject()
              .put("identityId", owner)
              .put("publicKey", profile.optString("public_key"))
              .put("nickname", nickname)
            for (index in 0 until peers.length()) {
              val peer = peers.optJSONObject(index) ?: continue
              val peerId = peer.optString("identityId").trim()
              if (peerId.isBlank() || peerId == owner) continue
              NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                .put("selfIdentityId", owner)
                .put("peerIdentityId", peerId)
                .put("prefix", "qc:nickname_update:")
                .put("body", body)
                .toString()) { }
            }
          }.onFailure { android.util.Log.w("ChatThread", "Could not publish profile nickname", it) }
        }
        promise.resolve(raw)
      }
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("renameIdentityAndGroupMembers") { identityId: String, nickname: String, promise: Promise ->
    NativeChatMutations.renameIdentityAndGroupMembers(contextForCall(), identityId, nickname) { error ->
      if (error != null) promise.reject("E_APP_IDENTITY_RENAME", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("archiveIdentity") { identityId: String, promise: Promise ->
    NativeChatMutations.archiveIdentity(contextForCall(), identityId) { activeIdentityId, error ->
      if (error != null) promise.reject("E_APP_IDENTITY_ARCHIVE", error.message, error)
      else promise.resolve(activeIdentityId)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("retireMigratedSource") { identityIdsJson: String, promise: Promise ->
    NativeChatMutations.retireMigratedSource(contextForCall(), identityIdsJson) { error ->
      if (error != null) promise.reject("E_MIGRATION_SOURCE_RETIRE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("setAppSetting") { key: String, value: String, promise: Promise ->
    NativeChatMutations.writeSetting(contextForCall(), key, value) { error ->
      if (error != null) promise.reject("E_APP_SETTING_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("setActiveIdentityAsMigrationBootstrap") { promise: Promise ->
    NativeChatMutations.setActiveIdentityAsMigrationBootstrap(contextForCall()) { identityId, error ->
      if (error != null) promise.reject("E_MIGRATION_BOOTSTRAP_IDENTITY", error.message, error)
      else promise.resolve(identityId)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertAppInstance") { raw: String, promise: Promise ->
    NativeChatMutations.upsertAppInstance(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_INSTANCE_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}
