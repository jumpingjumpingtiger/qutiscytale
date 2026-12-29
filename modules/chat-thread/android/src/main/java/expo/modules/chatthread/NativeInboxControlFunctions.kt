package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

/** Native transactions for authenticated inbound system-control messages. */
internal fun ModuleDefinitionBuilder.registerNativeInboxControlFunctions(contextForCall: () -> Context) {
  AsyncFunction("evaluateInboundGroupInviteNative") { raw: String, promise: Promise ->
    NativeChatMutations.evaluateInboundGroupInvite(contextForCall(), raw) { status, error ->
      if (error != null) promise.reject("E_INBOX_GROUP_INVITE", error.message, error)
      else promise.resolve(status)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("processInboundGroupInviteNative") { raw: String, promise: Promise ->
    NativeChatMutations.processInboundGroupInvite(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_INBOX_GROUP_INVITE_PROCESS", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("recoverDuplicateInboundMessage") { ownerId: String, messageId: String, senderId: String, messageType: String, promise: Promise ->
    NativeChatMutations.recoverDuplicateInboundMessage(contextForCall(), ownerId, messageId, senderId, messageType) { status, error ->
      if (error != null) promise.reject("E_INBOX_DUPLICATE_RECOVERY", error.message, error)
      else promise.resolve(status)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("respondToInboundAckProbe") { ownerId: String, messageId: String, senderId: String, promise: Promise ->
    NativeChatMutations.respondToInboundAckProbe(contextForCall(), ownerId, messageId, senderId) { handled, error ->
      if (error != null) promise.reject("E_INBOX_ACK_PROBE", error.message, error)
      else promise.resolve(handled)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("processInboundNicknameUpdateNative") { raw: String, promise: Promise ->
    NativeChatMutations.processInboundNicknameUpdate(contextForCall(), raw) { processed, error ->
      if (error != null) promise.reject("E_INBOX_NICKNAME_UPDATE", error.message, error)
      else promise.resolve(processed)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("processInboundGroupJoinPendingNative") { raw: String, promise: Promise ->
    NativeChatMutations.processInboundGroupJoinPending(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_INBOX_GROUP_JOIN_PENDING", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("processInboundGroupJoinResolvedNative") { raw: String, promise: Promise ->
    NativeChatMutations.processInboundGroupJoinResolved(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_INBOX_GROUP_JOIN_RESOLVED", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("processInboundGroupSyncRequestNative") { raw: String, promise: Promise ->
    NativeChatMutations.processInboundGroupSyncRequest(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_INBOX_GROUP_SYNC_REQUEST", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("processVerifiedFriendDeleteNative") { raw: String, promise: Promise ->
    NativeChatMutations.processVerifiedFriendDelete(contextForCall(), raw) { sessionCleared, error ->
      if (error != null) promise.reject("E_INBOX_FRIEND_DELETE", error.message, error)
      else promise.resolve(sessionCleared)
    }
  }.runOnQueue(Queues.MAIN)
}
