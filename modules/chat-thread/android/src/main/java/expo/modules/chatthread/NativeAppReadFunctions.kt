package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import org.json.JSONObject

/** Keep read API registrations out of ChatThreadModule.definition's JVM method. */
internal fun ModuleDefinitionBuilder.registerNativeAppContactFunctions(contextForCall: () -> Context) {
  AsyncFunction("completeMigrationTakeover") { raw: String, promise: Promise ->
    NativeChatMutations.completeMigrationTakeover(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_MIGRATION_TAKEOVER", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getAppProviderDirectorySnapshot") { expectedIdentityId: String?, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.appProviderDirectorySnapshot(context, expectedIdentityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_PROVIDER_SNAPSHOT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getAppProviderBootstrapSnapshotV4") { appVersion: String, includeStartupRecovery: Boolean?, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.getAppProviderBootstrapSnapshot(
      context,
      appVersion,
      includeStartupState = includeStartupRecovery ?: true,
      includeIdentityDirectory = false,
      includeAppDirectory = false,
    ) { raw, error ->
      if (error != null) promise.reject("E_APP_PROVIDER_BOOTSTRAP", error.message, error)
      else promise.resolve(raw)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("verifyAndCommitIncomingChatFile") { raw: String, promise: Promise ->
    NativeChatMutations.verifyAndCommitIncomingChatFile(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_CHAT_FILE_VERIFY", error.message, error) else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sendStoredMessageReceipt") { selfIdentityId: String, messageId: String, peerIdentityId: String, ackType: String, promise: Promise ->
    NativeChatMutations.sendStoredMessageReceipt(contextForCall(), selfIdentityId, messageId, peerIdentityId, ackType) { error ->
      if (error != null) promise.reject("E_CHAT_RECEIPT_SEND", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("importMigrationCoreBatch") { raw: String, promise: Promise ->
    NativeChatMutations.importMigrationCoreBatch(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_MIGRATION_IMPORT", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getMigrationMetaSummary") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.migrationMetaSummary(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_SUMMARY", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getMigrationBundleSnapshot") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.migrationBundleSnapshot(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_SNAPSHOT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("createMigrationExportDraft") { sourceInstallationId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeMigrationBundleExport.create(context, sourceInstallationId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_EXPORT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("createMigrationExportDraftForSession") { sourceInstallationId: String, sessionId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeMigrationBundleExport.create(context, sourceInstallationId, sessionId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_EXPORT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sendMigrationExport") { token: String, rawOptions: String, promise: Promise ->
    val context = contextForCall()
    val options = runCatching { JSONObject(rawOptions).let { value ->
      mapOf<String, Any?>(
        "sessionId" to value.optString("sessionId"),
        "selfIdentityId" to value.optString("selfIdentityId"),
        "peerIdentityId" to value.optString("peerIdentityId"),
        "host" to value.optString("host"),
        "port" to value.optInt("port", 0),
        "prefix" to value.optString("prefix"),
      )
    } }.getOrElse {
      promise.reject("E_MIGRATION_EXPORT", "Invalid migration send options", it)
      return@AsyncFunction
    }
    NativeMigrationBundleExport.send(context, token, options) { error ->
      if (error != null) promise.reject("E_MIGRATION_EXPORT_SEND", error.message, error) else promise.resolve(null)
    }
  }
  AsyncFunction("discardMigrationExportDraft") { token: String -> NativeMigrationBundleExport.discard(token) }
    .runOnQueue(Queues.MAIN)
  AsyncFunction("getInboundSenderContext") { ownerId: String, senderId: String, groupId: String?, digest: String, signature: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.inboundSenderContext(context, ownerId, senderId, groupId, digest, signature) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_INBOUND_SENDER_CONTEXT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("hasRelationStub") { stubHash: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.hasRelationStub(context, stubHash) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_RELATION_STUB_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertRelationStub") { raw: String, promise: Promise ->
    NativeChatMutations.upsertRelationStub(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_RELATION_STUB_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deleteRelationStub") { stubHash: String, promise: Promise ->
    NativeChatMutations.deleteRelationStub(contextForCall(), stubHash) { error ->
      if (error != null) promise.reject("E_RELATION_STUB_DELETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("operateRelationStub") { raw: String, promise: Promise ->
    NativeChatMutations.operateRelationStub(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_RELATION_STUB_OPERATION", error.message, error) else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("leaveGroupLocally") { raw: String, promise: Promise ->
    NativeChatMutations.leaveGroupLocally(contextForCall(), raw, compactResult = false) { result, error ->
      if (error != null) promise.reject("E_APP_GROUP_LEAVE", error.message, error) else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("leaveGroupLocallyV2") { raw: String, promise: Promise ->
    NativeChatMutations.leaveGroupLocally(contextForCall(), raw, compactResult = true) { result, error ->
      if (error != null) promise.reject("E_APP_GROUP_LEAVE", error.message, error) else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deleteP2pSessionMeta") { peerIdentityId: String, promise: Promise ->
    NativeChatMutations.deleteP2pSessionMeta(contextForCall(), peerIdentityId) { error ->
      if (error != null) promise.reject("E_P2P_SESSION_META_DELETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("clearPeerRelationshipMetadata") { peerIdentityId: String, actionKinds: List<String>, promise: Promise ->
    NativeChatMutations.clearPeerRelationshipMetadata(contextForCall(), peerIdentityId, actionKinds) { error ->
      if (error != null) promise.reject("E_PEER_RELATIONSHIP_CLEAR", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listContacts") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.contacts(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_CONTACT_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getContact") { identityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.contact(context, identityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_CONTACT_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getP2pSendTarget") { ownerId: String, peerId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.p2pSendTarget(context, ownerId, peerId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_P2P_SEND_TARGET", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertContact") { raw: String, promise: Promise ->
    NativeChatMutations.upsertContact(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_CONTACT_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("syncDiscoveredPeerMetadata") { raw: String, promise: Promise ->
    NativeChatMutations.syncDiscoveredPeerMetadata(contextForCall(), raw) { contact, error ->
      if (error != null) promise.reject("E_APP_PEER_DISCOVERY_SYNC", error.message, error)
      else promise.resolve(contact)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deleteContact") { identityId: String, promise: Promise ->
    NativeChatMutations.deleteContact(contextForCall(), identityId) { error ->
      if (error != null) promise.reject("E_APP_CONTACT_DELETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("demoteContactToStranger") { identityId: String, promise: Promise ->
    NativeChatMutations.demoteContactToStranger(contextForCall(), identityId) { error ->
      if (error != null) promise.reject("E_APP_CONTACT_DEMOTE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listGroupsForIdentity") { identityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupsForIdentity(context, identityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listGroups") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groups(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getGroup") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.group(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listGroupMembers") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupMembers(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getGroupMemberPublicKey") { groupId: String, identityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupMemberPublicKey(context, groupId, identityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getGroupMemberGrantPublicKey") { groupId: String, identityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupMemberGrantPublicKey(context, groupId, identityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listSharedGroupIds") { identityId: String, peerIdentityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.sharedGroupIds(context, identityId, peerIdentityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listGroupPeerIdentityIds") { groupId: String, identityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupPeerIdentityIds(context, groupId, identityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("hasGroupMember") { groupId: String, identityId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.hasGroupMember(context, groupId, identityId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("mergeSyncedGroupMembers") { raw: String, promise: Promise ->
    NativeChatMutations.mergeSyncedGroupMembers(contextForCall(), raw) { members, error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_SYNC", error.message, error) else promise.resolve(members)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("applyGroupSync") { raw: String, promise: Promise ->
    NativeChatMutations.applyGroupSync(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_APP_GROUP_SYNC", error.message, error) else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("broadcastGroupSyncFromDatabase") { ownerIdentityId: String, groupId: String, reason: String, leaveIdentityId: String?, promise: Promise ->
    NativeChatMutations.broadcastGroupSyncFromDatabase(contextForCall(), ownerIdentityId, groupId, reason, leaveIdentityId) { error ->
      if (error != null) promise.reject("E_GROUP_SYNC_BROADCAST", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("backfillOwnGroupMessagesToMembers") { ownerIdentityId: String, groupId: String, memberIdsJson: String, limit: Int, promise: Promise ->
    NativeChatMutations.backfillOwnGroupMessagesToMembers(contextForCall(), ownerIdentityId, groupId, memberIdsJson, limit) { count, error ->
      if (error != null) promise.reject("E_GROUP_BACKFILL", error.message, error) else promise.resolve(count)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listGroupJoinRequests") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupJoinRequests(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_JOIN_REQUEST_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listGroupViewRecords") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupViewRecords(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_VIEW_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getMemberGrantChain") { groupId: String, memberId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.memberGrantChain(context, groupId, memberId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_VIEW_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getGroupViewRecordStatus") { groupId: String, memberId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupViewRecordStatus(context, groupId, memberId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_VIEW_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getGroupViewBucketRoots") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupViewBucketRoots(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_VIEW_ROOT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getGroupViewRoot") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupViewRoot(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_VIEW_ROOT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("applyVerifiedGroupMemberLeave") { raw: String, promise: Promise ->
    NativeChatMutations.applyVerifiedGroupMemberLeave(contextForCall(), raw) { applied, error ->
      if (error is IllegalArgumentException && (error.message == "Invalid group leave signature" || error.message == "Group leave sender mismatch")) {
        promise.resolve(false)
      } else if (error != null) promise.reject("E_GROUP_VIEW_WRITE", error.message, error) else promise.resolve(applied)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertGroupViewRecord") { raw: String, promise: Promise ->
    NativeChatMutations.upsertGroupViewRecord(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_GROUP_VIEW_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertGroupCryptoMeta") { raw: String, promise: Promise ->
    NativeChatMutations.upsertGroupCryptoMeta(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_GROUP_CRYPTO_META_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertGroupJoinRequest") { raw: String, promise: Promise ->
    NativeChatMutations.upsertGroupJoinRequest(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_GROUP_JOIN_REQUEST_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deleteGroupJoinRequest") { groupId: String, requesterIdentityId: String, promise: Promise ->
    NativeChatMutations.deleteGroupJoinRequest(contextForCall(), groupId, requesterIdentityId) { error ->
      if (error != null) promise.reject("E_GROUP_JOIN_REQUEST_DELETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertGroup") { raw: String, promise: Promise ->
    NativeChatMutations.upsertGroup(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_GROUP_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertGroupMember") { raw: String, promise: Promise ->
    NativeChatMutations.upsertGroupMember(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("insertMessage") { raw: String, promise: Promise ->
    NativeChatMutations.insertMessage(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_CHAT_MESSAGE_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("importGroupCryptoMeta") { raw: String, promise: Promise ->
    NativeChatMutations.importGroupCryptoMeta(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_MIGRATION_IMPORT", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("importGroupViewRecord") { raw: String, promise: Promise ->
    NativeChatMutations.importGroupViewRecord(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_MIGRATION_IMPORT", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("importMessageDelivery") { raw: String, promise: Promise ->
    NativeChatMutations.importMessageDelivery(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_MIGRATION_IMPORT", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("importMigrationMessageBatch") { raw: String, promise: Promise ->
    NativeChatMutations.importMigrationMessageBatch(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_MIGRATION_IMPORT", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("insertGroupMemberIfMissing") { raw: String, promise: Promise ->
    NativeChatMutations.insertGroupMemberIfMissing(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("setGroupMemberNickname") { groupId: String, identityId: String, nickname: String, promise: Promise ->
    NativeChatMutations.setGroupMemberNickname(contextForCall(), groupId, identityId, nickname) { error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("setGroupMemberGrantPublicKey") { groupId: String, identityId: String, grantPublicKey: String, promise: Promise ->
    NativeChatMutations.setGroupMemberGrantPublicKey(contextForCall(), groupId, identityId, grantPublicKey) { error ->
      if (error != null) promise.reject("E_APP_GROUP_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deleteGroupMember") { groupId: String, identityId: String, promise: Promise ->
    NativeChatMutations.deleteGroupMember(contextForCall(), groupId, identityId) { error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_DELETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("replaceGroupMembers") { raw: String, promise: Promise ->
    NativeChatMutations.replaceGroupMembers(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deleteGroup") { groupId: String, promise: Promise ->
    NativeChatMutations.deleteGroup(contextForCall(), groupId) { error ->
      if (error != null) promise.reject("E_APP_GROUP_DELETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listOpenPendingLanActions") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.openPendingLanActions(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_PENDING_LAN_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listFlushablePendingLanActions") { now: Double, cooldown: Double, friendTtl: Double, joinTtl: Double, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.flushablePendingLanActions(context, now.toLong(), cooldown.toLong(), friendTtl.toLong(), joinTtl.toLong()) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_PENDING_LAN_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("claimRoutablePendingLanActions") { raw: String, promise: Promise ->
    val options = org.json.JSONObject(raw)
    NativeChatMutations.claimRoutablePendingLanActions(contextForCall(), options.getString("ownerIdentityId"),
      options.getLong("now"), options.getLong("cooldownMs"), options.getLong("friendTtlMs"), options.getLong("groupJoinTtlMs"),
      options.getLong("discoveryWindowMs"), options.getLong("inboundWindowMs"), options.getString("excludedIdsJson")) { claimed, error ->
      if (error != null) promise.reject("E_PENDING_LAN_CLAIM", error.message, error) else promise.resolve(claimed ?: "[]")
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getPendingLanActionCreatedAt") { kind: String, targetId: String, group: Boolean, newest: Boolean, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.pendingLanActionCreatedAt(context, kind, targetId, group, newest)?.toDouble() }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_PENDING_ACTION_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("hasAnyGroupJoinRequest") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.hasAnyGroupJoinRequest(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_PENDING_ACTION_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("expirePendingGroupJoinRequests") { groupId: String, promise: Promise ->
    NativeChatMutations.expirePendingGroupJoinRequests(contextForCall(), groupId) { error ->
      if (error != null) promise.reject("E_APP_PENDING_ACTION_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deletePendingGroupJoinRequestsExcept") { groupId: String, actionId: String, promise: Promise ->
    NativeChatMutations.deletePendingGroupJoinRequestsExcept(contextForCall(), groupId, actionId) { error ->
      if (error != null) promise.reject("E_APP_PENDING_ACTION_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("setDefaultGroupMemberNicknames") { identityId: String, nickname: String, promise: Promise ->
    NativeChatMutations.setDefaultGroupMemberNicknames(contextForCall(), identityId, nickname) { error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("refreshGroupMemberPeerMetadata") { identityId: String, nickname: String?, stubNickname: String, publicKey: String?, promise: Promise ->
    NativeChatMutations.refreshGroupMemberPeerMetadata(contextForCall(), identityId, nickname, stubNickname, publicKey) { error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("reconcileGroupMembersForPeer") { identityId: String, nickname: String?, stubNickname: String, publicKey: String?, promise: Promise ->
    NativeChatMutations.reconcileGroupMembersForPeer(contextForCall(), identityId, nickname, stubNickname, publicKey) { changed, error ->
      if (error != null) promise.reject("E_APP_GROUP_MEMBER_RECONCILE", error.message, error) else promise.resolve(changed)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("ackPendingGroupJoinRequests") { groupId: String, now: Double, promise: Promise ->
    NativeChatMutations.ackPendingGroupJoinRequests(contextForCall(), groupId, now.toLong()) { error ->
      if (error != null) promise.reject("E_APP_PENDING_ACTION_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listConversations") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.conversations(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_CONVERSATION_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getConversation") { conversationId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.conversation(context, conversationId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_CONVERSATION_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getMessage") { messageId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.message(context, messageId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getInboundDuplicateState") { messageId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.inboundDuplicateState(context, messageId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listPendingOutgoing") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.pendingOutgoingMessages(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listAllMessages") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.allMessages(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("migrationHistoryConflicts") { messageIds: String, groupIds: String, plazaSubscriptions: String, plazaMessages: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute {
      runCatching { NativeAppRepository.migrationHistoryConflicts(context, messageIds, groupIds, plazaSubscriptions, plazaMessages) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_HISTORY_CHECK", it.message, it) }
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMigrationGroupCryptoMeta") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.migrationGroupCryptoMeta(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getGroupCryptoMeta") { groupId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupCryptoMeta(context, groupId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_CRYPTO_META_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMigrationGroupViewRecords") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.migrationGroupViewRecords(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMigrationMessageDeliveries") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.migrationMessageDeliveries(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMessages") { scope: String, scopeId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.messages(context, scope, scopeId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listRecentMessages") { scope: String, scopeId: String, limit: Double, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.recentMessages(context, scope, scopeId, limit.toInt()) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getRecentMessageSyncToken") { scope: String, scopeId: String, limit: Double, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.recentMessageSyncToken(context, scope, scopeId, limit.toInt()) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMessagesBefore") { scope: String, scopeId: String, beforeOrderId: String, limit: Double, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.messagesBefore(context, scope, scopeId, beforeOrderId, limit.toInt()) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMessagesAfter") { scope: String, scopeId: String, afterOrderId: String, limit: Double, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.messagesAfter(context, scope, scopeId, afterOrderId, limit.toInt()) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("searchMessages") { query: String, limit: Double, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.searchMessages(context, query, limit.toInt()) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_SEARCH", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("searchConversationMessages") { conversationId: String, query: String, limit: Double, offset: Double, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.searchConversationMessages(context, conversationId, query, limit.toInt(), offset.toInt()) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_MESSAGE_SEARCH", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertConversation") { raw: String, promise: Promise ->
    NativeChatMutations.upsertConversation(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_CONVERSATION_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("clearConversationUnread") { conversationId: String, promise: Promise ->
    NativeChatMutations.clearConversationUnread(contextForCall(), conversationId) { error ->
      if (error != null) promise.reject("E_APP_CONVERSATION_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("bumpConversationUnread") { raw: String, promise: Promise ->
    NativeChatMutations.bumpConversationUnread(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_APP_CONVERSATION_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("deleteConversation") { conversationId: String, groupId: String?, promise: Promise ->
    NativeChatMutations.deleteConversation(contextForCall(), conversationId, groupId) { error ->
      if (error != null) promise.reject("E_APP_CONVERSATION_DELETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("clearConversationHistory") { conversationId: String, groupId: String?, promise: Promise ->
    NativeChatMutations.clearConversationHistory(contextForCall(), conversationId, groupId, null) { error ->
      if (error != null) promise.reject("E_APP_CONVERSATION_CLEAR", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getDraft") { key: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.draft(context, key) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_DRAFT_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("setDraft") { key: String, body: String, now: Double, promise: Promise ->
    NativeChatMutations.setDraft(contextForCall(), key, body, now.toLong()) { error ->
      if (error != null) promise.reject("E_APP_DRAFT_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("clearDraft") { key: String, promise: Promise ->
    NativeChatMutations.clearDraft(contextForCall(), key) { error ->
      if (error != null) promise.reject("E_APP_DRAFT_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("upsertPendingLanAction") { raw: String, promise: Promise ->
    NativeChatMutations.upsertPendingLanAction(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_PENDING_LAN_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("completePendingLanAction") { id: String, now: Double, acknowledge: Boolean, promise: Promise ->
    NativeChatMutations.completePendingLanAction(contextForCall(), id, now.toLong(), acknowledge) { error ->
      if (error != null) promise.reject("E_PENDING_LAN_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("claimPendingLanAction") { id: String, expectedLastAttemptAt: Double?, now: Double, cooldown: Double, promise: Promise ->
    NativeChatMutations.claimPendingLanAction(contextForCall(), id, expectedLastAttemptAt?.toLong(), now.toLong(), cooldown.toLong()) { claimed, error ->
      if (error != null) promise.reject("E_PENDING_LAN_CLAIM", error.message, error) else promise.resolve(claimed)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("ackPendingLanAction") { id: String, now: Double, promise: Promise ->
    NativeChatMutations.ackPendingLanAction(contextForCall(), id, now.toLong()) { error ->
      if (error != null) promise.reject("E_PENDING_LAN_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("ackPendingLanByKindPeer") { kind: String, peerIdentityId: String, now: Double, promise: Promise ->
    NativeChatMutations.ackPendingLanByKindPeer(contextForCall(), kind, peerIdentityId, now.toLong()) { error ->
      if (error != null) promise.reject("E_PENDING_LAN_WRITE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listAllGroupMembers") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.groupMembers(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_GROUP_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("loadVisibleConversations") { identityId: String, promise: Promise ->
    NativeChatMutations.visibleConversations(contextForCall(), identityId) { rows, error ->
      if (error != null) promise.reject("E_APP_CONVERSATION_READ", error.message, error) else promise.resolve(rows)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("totalUnreadConversations") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeAppRepository.totalUnreadConversations(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_APP_UNREAD_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("ensureAppInstance") { appVersion: String, promise: Promise ->
    NativeChatMutations.ensureAppInstance(contextForCall(), appVersion) { raw, error ->
      if (error != null) promise.reject("E_APP_INSTANCE_CREATE", error.message, error) else promise.resolve(raw)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("expireIncomingFriendRequests") { cutoff: Double, now: Double, promise: Promise ->
    NativeChatMutations.expireIncomingFriendRequests(contextForCall(), cutoff.toLong(), now.toLong()) { count, error ->
      if (error != null) promise.reject("E_APP_REQUEST_EXPIRY", error.message, error) else promise.resolve(count)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("mergeMessageLayoutMeta") { messageId: String, patch: String, promise: Promise ->
    NativeChatMutations.mergeMessageLayoutMeta(contextForCall(), messageId, patch) { error ->
      if (error != null) promise.reject("E_CHAT_LAYOUT_META", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}

internal fun ModuleDefinitionBuilder.registerNativeMigrationBundleImport(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit,
) {
  AsyncFunction("inspectMigrationBundleFromNativeFile") { fileUri: String, promise: Promise ->
    NativeMigrationBundleImport.inspectFile(contextForCall(), fileUri) { result, error ->
      if (error != null) promise.reject("E_MIGRATION_INSPECT", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("importMigrationBundleFromNativeFile") { fileUri: String, localUrisJson: String, sessionId: String, promise: Promise ->
    NativeMigrationBundleImport.importFile(
      contextForCall(), fileUri, localUrisJson,
      progress = { done, total ->
        NativeMigrationUiProgress.update(sessionId, "Importing verified snapshot…", done.toLong(), total.toLong(), .72f, 1f)
        emit("onMigrationImportProgress", mapOf("sessionId" to sessionId, "done" to done, "total" to total))
      },
      complete = { outcome, error ->
        if (error != null) promise.reject("E_MIGRATION_IMPORT", error.message, error)
        else promise.resolve(outcome)
      },
    )
  }.runOnQueue(Queues.MAIN)
}
