package expo.modules.chatthread

import android.content.Context
import org.json.JSONObject

/** Build an identity card QR from the active local database/discovery snapshot. */
internal object NativeIdentityQrPayload {
  fun build(context: Context, requestedIdentityId: String): JSONObject {
    val app = context.applicationContext
    val owner = NativeAppRepository.activeIdentityId(app).orEmpty().trim().lowercase()
    require(owner.matches(Regex("[a-f0-9]{32}"))) { "No active identity" }
    val identityId = requestedIdentityId.trim().lowercase().ifBlank { owner }
    require(identityId.matches(Regex("[a-f0-9]{32}"))) { "Identity is unavailable" }
    val db = NativeChatSessionStore.readDatabase(app)
    var selfNickname = "Me"
    var selfAvatarId = 1
    db.rawQuery("SELECT nickname, avatar_id FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(owner)).use {
      require(it.moveToFirst()) { "Active identity is unavailable" }
      selfNickname = it.getString(0).orEmpty().ifBlank { "Me" }
      selfAvatarId = it.getInt(1).coerceIn(1, 3)
    }
    val profile = NativeProfileRepository.profile(
      app,
      JSONObject().put("selfIdentityId", owner).put("selfNickname", selfNickname).put("selfAvatarId", selfAvatarId),
      identityId,
    )
    val publicKey = profile.optString("publicKey").trim()
    require(publicKey.isNotBlank()) { "Identity is not available in contacts or local discovery" }
    val nickname = profile.optString("shareNickname").ifBlank { profile.optString("name") }.ifBlank { identityId.take(8) }
    val payload = JSONObject()
      .put("kind", "identity")
      .put("identityId", identityId)
      .put("publicKey", publicKey)
      .put("nickname", nickname)
    profile.optString("encPublicKey").takeIf { it.isNotBlank() }?.let { payload.put("encPublicKey", it) }
    return JSONObject()
      .put("identityId", identityId)
      .put("title", nickname)
      .put("avatarId", if (identityId == owner) selfAvatarId else 1)
      .put("payload", payload)
  }
}
