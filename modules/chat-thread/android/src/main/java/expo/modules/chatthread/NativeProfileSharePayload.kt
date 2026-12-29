package expo.modules.chatthread

import android.content.Context
import org.json.JSONObject

/** Builds profile-share text on the Android UI/data side without a React Native round-trip. */
internal object NativeProfileSharePayload {
  fun build(context: Context, profile: JSONObject): String {
    if (profile.optBoolean("group")) {
      val invite = NativeGroupDiscoverQrPayload.build(context.applicationContext, profile.optString("id"))
      return "qc:group_invite_link:$invite"
    }
    val id = profile.optString("id").trim().lowercase()
    val publicKey = profile.optString("publicKey").trim().lowercase()
    require(id.matches(Regex("^[a-f0-9]{32}$"))) { "Identity is invalid" }
    require(publicKey.matches(Regex("^[a-f0-9]{64}$"))) { "Identity public key is unavailable" }
    return "qc:profile_share_link:" + JSONObject()
      .put("kind", "identity")
      .put("identityId", id)
      .put("publicKey", publicKey)
      .put("encPublicKey", profile.optString("encPublicKey"))
      .put("nickname", profile.optString("shareNickname", profile.optString("name")))
  }
}
