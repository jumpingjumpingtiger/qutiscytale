package expo.modules.lantransport

import org.json.JSONObject

/** Encodes the system-message body exactly once for both bridge and native callers. */
internal object SystemMessageBody {
  fun sealedInner(text: String, messageId: String): String = JSONObject()
    .put("innerType", "system")
    .put("body", text)
    .put("messageId", messageId)
    .toString()

  fun encode(value: JSONObject): String = when {
    !value.has("body") && value.has("bodyJson") -> JSONObject(value.getString("bodyJson")).toString()
    !value.has("body") -> throw IllegalArgumentException("Missing system message body")
    value.isNull("body") -> "null"
    value.get("body") is String -> JSONObject.quote(value.getString("body"))
    else -> value.get("body").toString()
  }
}
