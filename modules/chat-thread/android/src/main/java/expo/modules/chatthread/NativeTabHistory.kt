package expo.modules.chatthread

/** Selection history for a single Activity. All calls are on the UI thread. */
internal class NativeTabHistory {
  private val tabs = mutableListOf("chats")
  private var requested: String? = null
  fun request(tab: String) { requested = tab }
  fun acknowledge(tab: String) {
    if (requested == tab) requested = null
  }
  fun allows(tab: String, focused: Boolean): Boolean =
    requested?.let { it == tab } ?: focused
  val canGoBack get() = tabs.size > 1
  fun select(tab: String) {
    if (tabs.last() == tab) return
    tabs.remove(tab)
    tabs.add(tab)
  }
  fun back(): String? {
    if (!canGoBack) return null
    tabs.removeAt(tabs.lastIndex)
    return tabs.last()
  }
}
