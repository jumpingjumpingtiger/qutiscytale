package expo.modules.chatthread

import android.content.Context
import android.util.Log
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import expo.modules.lantransport.NativeScannedQrPayloads
import org.json.JSONObject

private const val QR_ACTION_RETRY_COOLDOWN_MS = 15_000L
private const val QR_FRIEND_REQUEST_TTL_MS = 600_000L
private const val QR_GROUP_JOIN_REQUEST_TTL_MS = 300_000L
private const val QR_PEER_DISCOVERY_WINDOW_MS = 5_000L
private const val QR_PEER_INBOUND_WINDOW_MS = 8_000L

/** Commit a profile friend transition and flush its durable LAN action natively. */
internal fun dispatchNativeProfileFriendDecision(
  context: Context,
  peerIdentityId: String,
  decision: String,
  complete: (Boolean, Throwable?) -> Unit,
) {
  val app = context.applicationContext
  NativeChatMutations.updateFriendRelationshipFromProfile(app, peerIdentityId, decision) { owner, error ->
    if (error != null) {
      complete(false, error)
    } else if (owner == null) {
      complete(false, null)
    } else {
      if (decision == "accept") NativeLanTransportDispatch.clearP2pSession(owner, peerIdentityId)
      // The relationship and retry action are committed. Return that result
      // immediately; network delivery is background work and must not hold a
      // confirmation surface open while peers are unavailable.
      complete(true, null)
      runCatching {
        NativePendingLanActionDispatcher.flush(
          app,
          owner,
          System.currentTimeMillis(),
          QR_ACTION_RETRY_COOLDOWN_MS,
          QR_FRIEND_REQUEST_TTL_MS,
          QR_GROUP_JOIN_REQUEST_TTL_MS,
          QR_PEER_DISCOVERY_WINDOW_MS,
          QR_PEER_INBOUND_WINDOW_MS,
        ) { _, flushError ->
          if (flushError != null) {
            // The relationship and retry action are already committed. A
            // transient transport failure must not turn that durable success
            // into a failed UI action; the foreground dispatcher will retry.
            Log.w("NativeFriend", "Friend decision committed; pending LAN action remains queued", flushError)
          }
        }
      }.onFailure { error ->
        Log.w("NativeFriend", "Could not start immediate friend action flush; action remains queued", error)
      }
    }
  }
}

/** Create a profile-originated request from native discovery/profile data and flush its durable action. */
internal fun dispatchNativeProfileFriendRequest(
  context: Context,
  expectedOwnerIdentityId: String,
  peerIdentityId: String,
  publicKey: String,
  encPublicKey: String,
  nickname: String,
  complete: (Boolean, Throwable?) -> Unit,
) {
  val app = context.applicationContext
  val peer = peerIdentityId.trim()
  val request = JSONObject()
    .put("selfIdentityId", expectedOwnerIdentityId.trim())
    .put("peerIdentityId", peer)
    .put("publicKey", publicKey.trim())
    .put("encPublicKey", encPublicKey.trim())
    .put("nickname", nickname.trim().ifBlank { peer.take(8) })
    .toString()
  NativeChatMutations.beginFriendRequestFromLocalIdentity(app, request) { changed, owner, error ->
    if (error != null) {
      complete(false, error)
    } else if (!changed || owner.isNullOrBlank()) {
      complete(false, null)
    } else {
      NativePendingLanActionDispatcher.flush(
        app,
        owner,
        System.currentTimeMillis(),
        QR_ACTION_RETRY_COOLDOWN_MS,
        QR_FRIEND_REQUEST_TTL_MS,
        QR_GROUP_JOIN_REQUEST_TTL_MS,
        QR_PEER_DISCOVERY_WINDOW_MS,
        QR_PEER_INBOUND_WINDOW_MS,
      ) { _, flushError -> complete(flushError == null, flushError) }
    }
  }
}

/** Resolve local peer context, persist the request and flush it without JS-owned profile fields. */
internal fun dispatchNativeLocalPeerFriendRequest(
  context: Context,
  peerIdentityId: String,
  sourceGroupId: String? = null,
  complete: (Boolean, Throwable?) -> Unit,
) {
  val app = context.applicationContext
  val request = JSONObject().put("peerIdentityId", peerIdentityId.trim())
    .put("sourceGroupId", sourceGroupId?.trim().orEmpty()).toString()
  NativeChatMutations.beginFriendRequestFromLocalIdentity(app, request) { changed, owner, error ->
    if (error != null) {
      complete(false, error)
    } else if (!changed || owner.isNullOrBlank()) {
      complete(false, null)
    } else {
      NativePendingLanActionDispatcher.flush(
        app,
        owner,
        System.currentTimeMillis(),
        QR_ACTION_RETRY_COOLDOWN_MS,
        QR_FRIEND_REQUEST_TTL_MS,
        QR_GROUP_JOIN_REQUEST_TTL_MS,
        QR_PEER_DISCOVERY_WINDOW_MS,
        QR_PEER_INBOUND_WINDOW_MS,
      ) { _, flushError -> complete(flushError == null, flushError) }
    }
  }
}

/** Register friendship transition writes outside ChatThreadModule.definition. */
internal fun ModuleDefinitionBuilder.registerNativeFriendRequestFunctions(contextForCall: () -> Context) {
  AsyncFunction("updateFriendRelationshipFromProfileNative") { peerIdentityId: String, decision: String, promise: Promise ->
    dispatchNativeProfileFriendDecision(contextForCall(), peerIdentityId, decision) { changed, error ->
      if (error != null) promise.reject("E_FRIEND_PROFILE_ACTION_SEND", error.message, error)
      else if (!changed) promise.resolve(false)
      else promise.resolve(true)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("deleteContactAndNotifyNative") { peerIdentityId: String, promise: Promise ->
    NativeChatMutations.deleteContactAndQueueFriendDelete(contextForCall(), peerIdentityId) { owner, error ->
      if (error != null) promise.reject("E_CONTACT_DELETE_NATIVE", error.message, error)
      else promise.resolve(owner != null)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("deleteContactAndNotifyWithOwnerNative") { peerIdentityId: String, expectedOwnerIdentityId: String?, promise: Promise ->
    NativeChatMutations.deleteContactAndQueueFriendDelete(contextForCall(), peerIdentityId, expectedOwnerIdentityId) { owner, error ->
      if (error != null) promise.reject("E_CONTACT_DELETE_NATIVE", error.message, error)
      else promise.resolve(owner)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("processIncomingFriendRequestNative") { raw: String, promise: Promise ->
    NativeChatMutations.processIncomingFriendRequest(contextForCall(), raw) { state, error ->
      if (error != null) promise.reject("E_FRIEND_REQUEST_INBOUND", error.message, error)
      else promise.resolve(state)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("processInboundFriendAcceptNative") { raw: String, promise: Promise ->
    NativeChatMutations.processInboundFriendAccept(contextForCall(), raw) { state, error ->
      if (error != null) promise.reject("E_FRIEND_ACCEPT_INBOUND", error.message, error)
      else promise.resolve(state)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("processInboundFriendRejectNative") { raw: String, promise: Promise ->
    NativeChatMutations.processInboundFriendReject(contextForCall(), raw) { processed, error ->
      if (error != null) promise.reject("E_FRIEND_REJECT_INBOUND", error.message, error)
      else promise.resolve(processed)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("requestGroupJoinFromQrNative") { raw: String, promise: Promise ->
    NativeChatMutations.requestGroupJoinFromQr(contextForCall(), raw) { accepted, error ->
      if (error != null) promise.reject("E_GROUP_JOIN_QR", error.message, error)
      else promise.resolve(accepted)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("requestGroupJoinFromDiscoveryNative") { groupId: String, promise: Promise ->
    NativeChatMutations.requestGroupJoinFromDiscovery(contextForCall(), groupId) { accepted, error ->
      if (error != null) promise.reject("E_GROUP_JOIN_DISCOVERY", error.message, error)
      else promise.resolve(accepted)
    }
  }.runOnQueue(Queues.MAIN)
  Function("discardScannedGroupInvite") { token: String -> NativeScannedQrPayloads.discardGroupInvitePayload(token) }

  AsyncFunction("sendFriendRequestFromQrNative") { raw: String, promise: Promise ->
    val context = contextForCall()
    val request = runCatching { org.json.JSONObject(raw) }.getOrElse {
      promise.reject("E_FRIEND_REQUEST_QR", it.message, it)
      return@AsyncFunction
    }
    val owner = request.optString("selfIdentityId").trim()
    val peer = request.optString("peerIdentityId").trim()
    if (peer.isBlank()) {
      promise.reject("E_FRIEND_REQUEST_QR", "Scanned identity is incomplete", null)
      return@AsyncFunction
    }
    val mutation = org.json.JSONObject()
      .put("selfIdentityId", owner)
      .put("peerIdentityId", peer)
      .put("publicKey", request.optString("publicKey"))
      .put("encPublicKey", request.optString("encPublicKey"))
      .put("nickname", request.optString("nickname"))
      .put("installationId", "qr")
      .toString()
    NativeChatMutations.beginFriendRequestFromLocalIdentity(context, mutation) { changed, committedOwner, error ->
      if (error != null) {
        promise.reject("E_FRIEND_REQUEST_QR", error.message, error)
      } else if (!changed) {
        promise.resolve(false)
      } else {
        val dispatchOwner = committedOwner ?: owner
        if (dispatchOwner.isBlank()) {
          promise.reject("E_FRIEND_REQUEST_QR", "Active identity unavailable", null)
          return@beginFriendRequestFromLocalIdentity
        }
        val now = System.currentTimeMillis()
        NativePendingLanActionDispatcher.flush(
          context,
          dispatchOwner,
          now,
          QR_ACTION_RETRY_COOLDOWN_MS,
          QR_FRIEND_REQUEST_TTL_MS,
          QR_GROUP_JOIN_REQUEST_TTL_MS,
          QR_PEER_DISCOVERY_WINDOW_MS,
          QR_PEER_INBOUND_WINDOW_MS,
        ) { _, flushError ->
          if (flushError != null) promise.reject("E_FRIEND_REQUEST_QR_SEND", flushError.message, flushError)
          else promise.resolve(true)
        }
      }
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("sendFriendRequestFromProfileNative") { raw: String, promise: Promise ->
    val context = contextForCall()
    val request = runCatching { org.json.JSONObject(raw) }.getOrElse {
      promise.reject("E_FRIEND_REQUEST_PROFILE", it.message, it)
      return@AsyncFunction
    }
    val owner = request.optString("selfIdentityId").trim()
    val peer = request.optString("peerIdentityId").trim()
    val mutation = org.json.JSONObject()
      .put("selfIdentityId", owner)
      .put("peerIdentityId", peer)
      .put("publicKey", request.optString("publicKey"))
      .put("encPublicKey", request.optString("encPublicKey"))
      .put("nickname", request.optString("nickname"))
      .put("installationId", request.optString("installationId"))
      .toString()
    NativeChatMutations.beginFriendRequestFromLocalIdentity(context, mutation) { changed, committedOwner, error ->
      if (error != null) {
        promise.reject("E_FRIEND_REQUEST_PROFILE", error.message, error)
      } else if (!changed) {
        promise.resolve(false)
      } else {
        NativePendingLanActionDispatcher.flush(
          context,
          committedOwner ?: owner,
          System.currentTimeMillis(),
          QR_ACTION_RETRY_COOLDOWN_MS,
          QR_FRIEND_REQUEST_TTL_MS,
          QR_GROUP_JOIN_REQUEST_TTL_MS,
          QR_PEER_DISCOVERY_WINDOW_MS,
          QR_PEER_INBOUND_WINDOW_MS,
        ) { _, flushError ->
          if (flushError != null) promise.reject("E_FRIEND_REQUEST_PROFILE_SEND", flushError.message, flushError)
          else promise.resolve(true)
        }
      }
    }
  }.runOnQueue(Queues.MAIN)

  /** Current Android profile/chat entries send only a peer ID; resolve owner and peer data natively. */
  AsyncFunction("sendFriendRequestFromLocalPeerNative") { peerIdentityId: String, promise: Promise ->
    dispatchNativeLocalPeerFriendRequest(contextForCall(), peerIdentityId) { requested, error ->
      if (error != null) promise.reject("E_FRIEND_REQUEST_LOCAL_PEER", error.message, error)
      else promise.resolve(requested)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("sendFriendRequestFromGroupMemberNative") { groupId: String, peerIdentityId: String, promise: Promise ->
    dispatchNativeLocalPeerFriendRequest(contextForCall(), peerIdentityId, groupId) { requested, error ->
      if (error != null) promise.reject("E_FRIEND_REQUEST_GROUP_MEMBER", error.message, error)
      else promise.resolve(requested)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("beginFriendRequestFromLocalIdentity") { raw: String, promise: Promise ->
    NativeChatMutations.beginFriendRequestFromLocalIdentity(contextForCall(), raw) { changed, _, error ->
      if (error != null) promise.reject("E_FRIEND_REQUEST_NATIVE_BEGIN", error.message, error)
      else promise.resolve(changed)
    }
  }.runOnQueue(Queues.MAIN)

  /** Create the request and schedule its durable action without returning to RN between steps. */
  AsyncFunction("sendFriendRequestFromLocalIdentityAndFlush") { raw: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.beginFriendRequestFromLocalIdentity(context, raw) { changed, owner, error ->
      if (error != null) {
        promise.reject("E_FRIEND_REQUEST_NATIVE_SEND", error.message, error)
      } else if (!changed) {
        promise.resolve(false)
      } else if (owner.isNullOrBlank()) {
        promise.reject("E_FRIEND_REQUEST_NATIVE_SEND", "Active identity unavailable", null)
      } else {
        NativePendingLanActionDispatcher.flush(
          context.applicationContext,
          owner,
          System.currentTimeMillis(),
          QR_ACTION_RETRY_COOLDOWN_MS,
          QR_FRIEND_REQUEST_TTL_MS,
          QR_GROUP_JOIN_REQUEST_TTL_MS,
          QR_PEER_DISCOVERY_WINDOW_MS,
          QR_PEER_INBOUND_WINDOW_MS,
        ) { _, flushError ->
          if (flushError != null) promise.reject("E_FRIEND_REQUEST_NATIVE_SEND", flushError.message, flushError)
          else promise.resolve(true)
        }
      }
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("beginFriendRequest") { raw: String, promise: Promise ->
    NativeChatMutations.beginFriendRequest(contextForCall(), raw) { changed, error ->
      if (error != null) promise.reject("E_FRIEND_REQUEST_BEGIN", error.message, error)
      else promise.resolve(changed)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("claimPendingLanActions") { raw: String, now: Double, cooldown: Double, promise: Promise ->
    NativeChatMutations.claimPendingLanActions(contextForCall(), raw, now.toLong(), cooldown.toLong()) { claimed, error ->
      if (error != null) promise.reject("E_PENDING_LAN_CLAIM", error.message, error)
      else promise.resolve(org.json.JSONArray(claimed).toString())
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("completePendingLanActions") { raw: String, now: Double, promise: Promise ->
    NativeChatMutations.completePendingLanActions(contextForCall(), raw, now.toLong()) { error ->
      if (error != null) promise.reject("E_PENDING_LAN_COMPLETE", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("queueGroupJoinRequest") { raw: String, promise: Promise ->
    NativeChatMutations.queueGroupJoinRequest(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_GROUP_JOIN_REQUEST_QUEUE", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("rejectFriendRequest") { raw: String, promise: Promise ->
    NativeChatMutations.rejectFriendRequest(contextForCall(), raw) { changed, error ->
      if (error != null) promise.reject("E_FRIEND_REQUEST_REJECT", error.message, error)
      else promise.resolve(changed)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("acceptFriendRequest") { raw: String, promise: Promise ->
    NativeChatMutations.acceptFriendRequest(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_FRIEND_REQUEST_ACCEPT", error.message, error)
      else {
        val accepted = runCatching { result?.let { JSONObject(it).opt("contact") != JSONObject.NULL } ?: false }.getOrDefault(false)
        promise.resolve(accepted)
      }
    }
  }.runOnQueue(Queues.MAIN)

  /** Snapshot-returning API; acceptance and durable-action scheduling stay on the native side. */
  AsyncFunction("acceptFriendRequestWithSnapshot") { raw: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.acceptFriendRequest(context, raw) { result, error ->
      if (error != null) {
        promise.reject("E_FRIEND_REQUEST_ACCEPT", error.message, error)
      } else if (result == null) {
        promise.resolve(null)
      } else {
        val response = JSONObject(result)
        val owner = response.optString("ownerIdentityId").trim()
        val accepted = response.opt("contact") != JSONObject.NULL
        val queueAction = runCatching { JSONObject(raw).optJSONObject("queueAction") }.getOrNull()
        if (!accepted || queueAction == null || owner.isBlank()) {
          promise.resolve(result)
        } else {
          NativePendingLanActionDispatcher.flush(
            context.applicationContext,
            owner,
            System.currentTimeMillis(),
            QR_ACTION_RETRY_COOLDOWN_MS,
            QR_FRIEND_REQUEST_TTL_MS,
            QR_GROUP_JOIN_REQUEST_TTL_MS,
            QR_PEER_DISCOVERY_WINDOW_MS,
            QR_PEER_INBOUND_WINDOW_MS,
          ) { _, flushError ->
            if (flushError != null) Log.w("ChatThread", "Friend-accept action remains queued for retry", flushError)
            promise.resolve(result)
          }
        }
      }
    }
  }.runOnQueue(Queues.MAIN)
}
