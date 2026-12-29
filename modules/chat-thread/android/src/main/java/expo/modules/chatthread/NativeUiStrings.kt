package expo.modules.chatthread

import org.json.JSONObject

/** Localized UI labels supplied by the app locale. Values never include user content. */
internal object NativeUiStrings {
  private var labels = JSONObject()
  var version = 0
    private set
  fun update(value: JSONObject?) {
    if (value != null && value.toString() != labels.toString()) { labels = value; version++ }
  }
  fun get(key: String, fallback: String): String = labels.optString(key, fallback)
  fun display(value: String): String = when (value) {
    "Online" -> get("online", value)
    "Offline" -> get("offline", value)
    "Scan" -> get("scan", value)
    "Open LAN group", "Bound LAN group", "Public plaza", "Contact", "Your profile", "You", "Nearby" ->
      labels.optString("ui.$value", value)
    else -> labels.optString("ui.$value", value)
  }
}
