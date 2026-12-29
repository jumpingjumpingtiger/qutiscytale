package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

/** Keep native activity-notice writes out of the already large module definition. */
internal fun ModuleDefinitionBuilder.registerNativeActivityNoticeWriteFunctions(contextForCall: () -> Context) {
  AsyncFunction("recordGroupJoinedActivityNotice") { groupId: String, now: Double, promise: Promise ->
    NativeChatMutations.recordGroupJoinedActivityNotice(contextForCall(), groupId, now.toLong()) { joinedAt, error ->
      if (error != null) promise.reject("E_GROUP_JOINED_NOTICE_WRITE", error.message, error)
      else promise.resolve(joinedAt)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("syncFriendActivityNotice") { kind: String, peerIdentityId: String, now: Double, promise: Promise ->
    NativeChatMutations.syncFriendActivityNotice(contextForCall(), kind, peerIdentityId, now.toLong()) { error ->
      if (error != null) promise.reject("E_FRIEND_NOTICE_SYNC", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("syncGroupJoinIncomingNotices") { groupId: String, now: Double, promise: Promise ->
    NativeChatMutations.syncGroupJoinIncomingNotices(contextForCall(), groupId, now.toLong()) { count, error ->
      if (error != null) promise.reject("E_GROUP_JOIN_NOTICE_SYNC", error.message, error)
      else promise.resolve(count)
    }
  }.runOnQueue(Queues.MAIN)
}
