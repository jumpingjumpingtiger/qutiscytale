package expo.modules.lantransport

import org.json.JSONObject

/** Business messages must name the identity authenticated on their QUIC connection. */
internal fun isBoundMessageSender(boundSender: String?, payload: JSONObject): Boolean {
  if (boundSender.isNullOrBlank() || payload.optString("senderIdentityId") != boundSender) return false
  val from = payload.optString("messageFrom")
  return from.isBlank() || from == boundSender
}
