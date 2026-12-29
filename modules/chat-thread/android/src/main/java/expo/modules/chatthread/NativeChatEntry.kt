package expo.modules.chatthread

import org.json.JSONObject

/** Native list taps create a page immediately; JS subsequently attaches compatibility services. */
internal object NativeChatEntry {
  private var launch: ((JSONObject) -> Double?)? = null
  private var owner: Any? = null
  private var profileLaunch: ((String, String, String, JSONObject?) -> Double?)? = null
  fun install(owner: Any, launch: (JSONObject) -> Double?) { this.owner = owner; this.launch = launch }
  fun release(owner: Any) { if (this.owner === owner) { this.owner = null; launch = null; profileLaunch = null } }
  fun installProfile(owner: Any, launch: (String, String, String, JSONObject?) -> Double?) {
    if (this.owner === owner) profileLaunch = launch
  }
  fun openProfile(kind: String, id: String, source: String, details: JSONObject? = null): Double? =
    profileLaunch?.invoke(kind, id, source, details)
  private var sequence = -1.0 // JS-created sessions use positive IDs.
  fun nextSessionId(): Double = sequence--
  fun open(conversation: String, title: String, unread: Int, targetMessageId: String? = null): Double? {
    val id = nextSessionId()
    return launch?.invoke(JSONObject().put("conversationId", conversation).put("title", title).put("sessionId", id).put("unreadCount", unread).put("targetMessageId", targetMessageId))
  }
}
