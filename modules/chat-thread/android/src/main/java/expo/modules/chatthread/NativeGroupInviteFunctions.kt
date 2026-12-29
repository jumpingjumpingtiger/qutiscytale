package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONObject

internal object NativeGroupDiscoverQrPayload {
  fun build(context: Context, groupIdRaw: String, ttlMsRaw: Double? = null): JSONObject {
    val groupId = groupIdRaw.trim().lowercase()
    require(groupId.matches(Regex("[a-f0-9]{32}"))) { "Group is invalid" }
    val owner = NativeAppRepository.setting(context, "activeIdentityId").orEmpty().trim().lowercase()
    require(owner.matches(Regex("[a-f0-9]{32}"))) { "Active identity unavailable" }
    require(NativeAppRepository.hasGroupMember(context, groupId, owner)) { "Active identity is not a member of this group" }
    val group = NativeAppRepository.group(context, groupId)?.let(::JSONObject)
      ?: throw IllegalStateException("Group is no longer available")
    val endpoint = NativeLanTransportDispatch.localEndpoint()
    val ttl = (ttlMsRaw?.toLong() ?: 86_400_000L).coerceIn(60_000L, 604_800_000L)
    val payload = JSONObject()
      .put("kind", "group_discover")
      .put("groupId", group.getString("group_id"))
      .put("groupName", group.getString("group_name"))
      .put("groupType", group.getString("group_type"))
      .put("groupEpoch", group.getLong("group_epoch"))
      .put("hostIdentityId", owner)
      .put("boundLanHint", if (group.isNull("bound_lan_hint")) JSONObject.NULL else group.optString("bound_lan_hint"))
      .put("expiredAt", System.currentTimeMillis() + ttl)
    val host = endpoint?.get("host") as? String
    val port = (endpoint?.get("port") as? Number)?.toInt() ?: 0
    if (!host.isNullOrBlank() && port in 1..65535) payload.put("host", host).put("port", port)
    return payload
  }
}

/** Build and send one discovery invite entirely from active native account state. */
internal object NativeGroupInviteSender {
  private val main = Handler(Looper.getMainLooper())

  fun send(context: Context, expectedOwnerIdentityId: String, sourceGroupId: String, targetType: String, targetId: String, complete: (Boolean, Throwable?) -> Unit) {
    val app = context.applicationContext
    NativeChatSessionStore.execute {
      val prepared = runCatching {
        val expectedOwner = expectedOwnerIdentityId.trim().lowercase()
        val owner = NativeAppRepository.activeIdentityId(app).orEmpty().trim().lowercase()
        require(expectedOwner.isNotBlank() && owner == expectedOwner) { "Active identity changed. Reopen the invite sheet and try again." }
        val invite = NativeGroupDiscoverQrPayload.build(app, sourceGroupId).toString()
        val text = "qc:group_invite_link:$invite"
        val target = targetId.trim().lowercase()
        require(owner.matches(Regex("[a-f0-9]{32}"))) { "Active identity unavailable" }
        when (targetType) {
          "peer" -> {
            require(target.matches(Regex("[a-f0-9]{32}")) && target != owner) { "Contact is invalid" }
            "p2p:${listOf(owner, target).sorted().joinToString(":")}"
          }
          "group" -> {
            require(target.matches(Regex("[a-f0-9]{32}"))) { "Target group is invalid" }
            require(NativeAppRepository.hasGroupMember(app, target, owner)) { "Active identity is not a member of the target group" }
            "group:$target"
          }
          else -> throw IllegalArgumentException("Invite target is invalid")
        }.let { conversationId -> Triple(owner, conversationId, text) }
      }
      val value = prepared.getOrNull()
      if (value == null) {
        main.post { complete(false, prepared.exceptionOrNull()) }
        return@execute
      }
      val (expectedOwner, conversationId, text) = value
      val done: (String?, Throwable?) -> Unit = { messageId, error -> complete(messageId != null, error) }
      if (conversationId.startsWith("group:")) {
        NativeChatMutations.sendGroupTextFromNativeSessionForOwner(app, expectedOwner, conversationId, text, null, done)
      } else {
        NativeChatMutations.sendP2pTextFromNativeSessionForOwner(app, expectedOwner, conversationId, text, null, done)
      }
    }
  }
}

/** Native transaction for the initial local state created by joining a group invite. */
internal fun ModuleDefinitionBuilder.registerNativeGroupInviteFunctions(contextForCall: () -> Context) {
  AsyncFunction("sendGroupDiscoverInvite") { expectedOwnerIdentityId: String, sourceGroupId: String, targetType: String, targetId: String, promise: Promise ->
    NativeGroupInviteSender.send(contextForCall(), expectedOwnerIdentityId, sourceGroupId, targetType, targetId) { sent, error ->
      if (error != null) promise.reject("E_GROUP_INVITE_SEND", error.message, error)
      else promise.resolve(sent)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("previewGroupDiscoverInvite") { raw: String, promise: Promise ->
    val context = contextForCall().applicationContext
    NativeChatSessionStore.execute {
      runCatching {
        val parsed = NativeQrPayloadParser.parse(raw)
        val payloadRaw = parsed.payloadJson ?: throw IllegalArgumentException(
          if (parsed.errorCode == "expired") "This invite has expired" else "Invalid invite link",
        )
        val payload = JSONObject(payloadRaw)
        require(payload.optString("kind") == "group_discover") { "This is not a group discovery invite" }
        val owner = NativeAppRepository.setting(context, "activeIdentityId").orEmpty().trim().lowercase()
        val alreadyMember = owner.matches(Regex("[a-f0-9]{32}")) &&
          NativeAppRepository.hasGroupMember(context, payload.getString("groupId"), owner)
        JSONObject().put("payload", payload).put("alreadyMember", alreadyMember).toString()
      }.onSuccess(promise::resolve).onFailure { promise.reject("E_GROUP_INVITE_PREVIEW", it.message, it) }
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("buildGroupDiscoverQrPayload") { groupIdRaw: String, ttlMsRaw: Double?, promise: Promise ->
    try {
      promise.resolve(NativeGroupDiscoverQrPayload.build(contextForCall().applicationContext, groupIdRaw, ttlMsRaw).toString())
    } catch (error: Throwable) {
      promise.reject("E_GROUP_DISCOVER_QR", error.message, error)
    }
  }.runOnQueue(Queues.DEFAULT)

  AsyncFunction("joinGroupFromInviteNative") { raw: String, promise: Promise ->
    NativeChatMutations.joinGroupFromInvite(contextForCall(), raw) { groupJson, error ->
      if (error != null) promise.reject("E_GROUP_INVITE_JOIN", error.message, error)
      else promise.resolve(groupJson)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("commitJoinedGroupSnapshot") { raw: String, promise: Promise ->
    NativeChatMutations.commitJoinedGroupSnapshot(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_GROUP_INVITE_COMMIT", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("completeJoinedGroupInviteNative") { raw: String, promise: Promise ->
    NativeChatMutations.completeJoinedGroupInvite(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_GROUP_INVITE_FINISH", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("resolveGroupJoinRequestNative") { groupId: String, requesterIdentityId: String, decision: String, promise: Promise ->
    NativeChatMutations.resolveGroupJoinRequest(contextForCall(), groupId, requesterIdentityId, decision) { error ->
      if (error != null) promise.reject("E_GROUP_JOIN_RESOLVE", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}
