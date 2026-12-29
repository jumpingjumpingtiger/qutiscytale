package expo.modules.chatthread

import org.json.JSONObject

/** Save a local routing hint with a queued action; QUIC still verifies the peer identity. */
internal fun withFriendRoutingHint(payload: JSONObject, peer: JSONObject?): JSONObject {
  val host = peer?.optString("host")?.trim().orEmpty()
  val port = peer?.optInt("port", 0) ?: 0
  if (host.isNotBlank() && host != "0.0.0.0" && port in 1..65535) {
    payload.put("peerHost", host).put("peerPort", port)
  }
  return payload
}

internal fun friendRoutingPeer(peerId: String): JSONObject? =
  expo.modules.lantransport.NativeDiscoverySnapshot.peerJson(peerId)
    ?.let { runCatching { JSONObject(it) }.getOrNull() }
