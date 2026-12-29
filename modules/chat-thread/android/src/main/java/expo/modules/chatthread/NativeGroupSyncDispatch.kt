package expo.modules.chatthread

import android.content.Context
import android.util.Log
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Applies incoming group anti-entropy packets in ChatThread before they cross the RN bridge. */
internal fun ModuleDefinitionBuilder.registerNativeGroupSyncDispatch(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit,
) {
  val rosterReplyAt = ConcurrentHashMap<String, Long>()
  ChatOnCreate {
    val context = contextForCall().applicationContext
    NativeLanTransportDispatch.attachGroupSyncReceiver { raw ->
      val owner = runCatching { NativeAppRepository.setting(context, "activeIdentityId") }.getOrNull().orEmpty()
      // Native ownership includes dropping traffic during the brief interval
      // when no identity is active. Returning false would hand the same
      // protocol packet to the legacy RN handler, which could act on a stale
      // provider identity during an identity switch.
      if (owner.isBlank()) return@attachGroupSyncReceiver true
      val request = runCatching { JSONObject().put("selfIdentityId", owner).put("sync", JSONObject(raw)).toString() }
        .getOrElse {
          emit("onNativeGroupSyncError", mapOf("ownerIdentityId" to owner, "message" to "Malformed group sync"))
          return@attachGroupSyncReceiver true
        }
      NativeChatMutations.applyGroupSync(context, request) { result, error ->
        if (error != null || result == null) {
          Log.w("NativeGroupSync", "Group sync commit failed", error)
          emit("onNativeGroupSyncError", mapOf("ownerIdentityId" to owner, "message" to (error?.message ?: "Group sync commit failed")))
          return@applyGroupSync
        }
        val committed = runCatching { JSONObject(result) }.getOrNull() ?: return@applyGroupSync
        if (committed.optString("action") == "ignored") return@applyGroupSync
        val sync = JSONObject(raw)
        val groupId = sync.optString("groupId")
        NativeGroupPeerHelloDispatch.rosterChanged(groupId)
        val reason = sync.optString("reason")
        val peerId = sync.optString("initiatedBy")
        val action = committed.optString("action")
        val localExisted = committed.optBoolean("localExisted")
        val hasExtras = committed.optBoolean("rosterHasExtras")
        val selfInMembers = committed.optBoolean("selfInMembers")
        val rosterReplyKey = "$groupId:$peerId"
        val isRosterReplyDue = hasExtras && peerId != owner &&
          (System.currentTimeMillis() - (rosterReplyAt[rosterReplyKey] ?: 0L) >= 12_000L)
        val shouldBroadcast = when {
          reason == "join" && localExisted -> true
          !localExisted && reason != "join" -> isRosterReplyDue
          action == "adopt" && localExisted -> !selfInMembers
          reason == "bootstrap" || reason == "rotate" -> isRosterReplyDue
          else -> false
        }
        if (shouldBroadcast && isRosterReplyDue) rosterReplyAt[rosterReplyKey] = System.currentTimeMillis()
        val notifyUi = { emit("onNativeGroupSyncCommitted", mapOf("ownerIdentityId" to owner)) }
        if (!shouldBroadcast) {
          notifyUi()
        } else {
          NativeChatMutations.broadcastGroupSyncFromDatabase(context, owner, groupId, "bootstrap", null) { broadcastError ->
            if (broadcastError != null) Log.w("NativeGroupSync", "Group roster follow-up failed", broadcastError)
            notifyUi()
          }
        }
      }
      true
    }
  }
  ChatOnDestroy { NativeLanTransportDispatch.attachGroupSyncReceiver(null) }
}
