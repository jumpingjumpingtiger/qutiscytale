package expo.modules.chatthread

/** The root's direct replies are visible; each branch opens independently. */
internal class PlazaThreadExpansion {
  private val open = mutableSetOf<String>()
  fun reset() = open.clear()
  fun contains(id: String) = id in open
  fun snapshot(): Set<String> = open.toSet()
  fun toggle(id: String, parents: Map<String, String>) {
    if (id.isBlank()) return
    if (open.add(id)) return
    open.remove(id)
    val pending = java.util.ArrayDeque<String>()
    pending.add(id)
    val seen = mutableSetOf(id)
    while (pending.isNotEmpty()) {
      val parent = pending.removeFirst()
      parents.forEach { (child, owner) ->
        if (owner == parent && seen.add(child)) {
          open.remove(child)
          pending.addLast(child)
        }
      }
    }
  }
}
