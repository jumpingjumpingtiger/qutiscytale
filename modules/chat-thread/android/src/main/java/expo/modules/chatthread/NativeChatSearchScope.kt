package expo.modules.chatthread

/** Pure owner and conversation-scope gate for Android local message search. */
internal object NativeChatSearchScope {
  data class Scope(val column: String, val id: String)

  fun resolve(
    requestedOwner: String,
    activeOwner: String,
    identityExists: Boolean,
    conversationId: String,
    kind: String,
    groupId: String?,
    isGroupMember: Boolean,
  ): Scope? {
    if (requestedOwner.isBlank() || requestedOwner != activeOwner || !identityExists) return null
    if (kind == "group") {
      val id = groupId?.takeIf { it.isNotBlank() } ?: return null
      if (conversationId != "group:$id" || !isGroupMember) return null
      return Scope("group_id", id)
    }
    if (kind != "p2p") return null
    val parts = conversationId.split(":")
    if (parts.size != 3 || parts[0] != "p2p" || activeOwner !in parts.drop(1)) return null
    if (parts.drop(1).sorted().joinToString(":", prefix = "p2p:") != conversationId) return null
    return Scope("conversation_id", conversationId)
  }
}
