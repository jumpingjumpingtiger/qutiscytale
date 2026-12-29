package expo.modules.chatthread

/** UI-only expansion state for reply threads in the native Plaza feed. */
internal class NativePlazaReplyExpansionState {
  private val expandedIds = linkedSetOf<String>()

  fun toggle(messageId: String): Boolean {
    val id = messageId.trim()
    if (id.isBlank()) return false
    return if (expandedIds.remove(id)) false else {
      expandedIds.add(id)
      true
    }
  }

  fun expand(messageId: String): Boolean = messageId.isNotBlank() && expandedIds.add(messageId)

  fun reset() = expandedIds.clear()

  fun snapshot(): List<String> = expandedIds.toList()
}
