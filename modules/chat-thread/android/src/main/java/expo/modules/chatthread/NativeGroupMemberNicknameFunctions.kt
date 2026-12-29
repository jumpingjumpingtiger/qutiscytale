package expo.modules.chatthread

import android.content.Context
import android.util.Log
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONArray
import org.json.JSONObject

/** Persist the self nickname under the active native owner, then fan it out over encrypted LAN messages. */
internal fun dispatchOwnGroupMemberNickname(
  context: Context,
  groupId: String,
  nickname: String,
  complete: (Throwable?) -> Unit,
) {
  val app = context.applicationContext
  val normalized = nickname.trim().take(40)
  NativeChatMutations.setOwnGroupMemberNickname(app, groupId, normalized) { snapshotJson, error ->
    if (error != null || snapshotJson == null) {
      complete(error ?: IllegalStateException("Could not read group roster"))
      return@setOwnGroupMemberNickname
    }
    runCatching {
      val snapshot = JSONObject(snapshotJson)
      val owner = snapshot.optString("ownerId").trim()
      require(owner.isNotBlank() && NativeAppRepository.setting(app, "activeIdentityId") == owner) { "Active identity changed" }
      val members = snapshot.optJSONArray("members") ?: JSONArray()
      for (index in 0 until members.length()) {
        val member = members.optJSONObject(index) ?: continue
        val peer = member.optString("identity_id").trim()
        if (peer.isBlank() || peer == owner) continue
        val memberKey = member.optString("enc_public_key").trim()
        val contactKey = if (memberKey.isBlank()) {
          runCatching { JSONObject(NativeAppRepository.contact(app, peer).orEmpty()).optString("enc_public_key") }.getOrDefault("")
        } else ""
        val encPublicKey = memberKey.ifBlank { contactKey.trim() }
        if (encPublicKey.isBlank()) continue
        val body = JSONObject().put("groupId", groupId).put("identityId", owner).put("nickname", normalized)
        val raw = JSONObject()
          .put("selfIdentityId", owner)
          .put("peerIdentityId", peer)
          .put("recipientEncPublicKey", encPublicKey)
          .put("requireEncrypted", true)
          .put("prefix", "qc:group_member_nickname_update:")
          .put("body", body)
          .toString()
        NativeLanTransportDispatch.sendSystemMessage(raw) { sendError ->
          if (sendError != null) Log.w("ChatThread", "Group nickname notice send failed", sendError)
        }
      }
    }.onFailure { Log.w("ChatThread", "Could not fan out group nickname update", it) }
    complete(null)
  }
}

/** Owns a self-nickname edit and its best-effort encrypted group fanout on Android. */
internal fun ModuleDefinitionBuilder.registerNativeGroupMemberNicknameFunctions(contextForCall: () -> Context) {
  AsyncFunction("renameOwnGroupMemberAndBroadcast") { groupId: String, nickname: String, promise: Promise ->
    dispatchOwnGroupMemberNickname(contextForCall(), groupId, nickname) { error ->
      if (error != null) promise.reject("E_GROUP_MEMBER_NICKNAME", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}
