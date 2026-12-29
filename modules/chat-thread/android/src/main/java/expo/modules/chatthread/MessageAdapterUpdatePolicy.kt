package expo.modules.chatthread

/** Pure list policies used by MessageAdapter before dispatching RecyclerView updates. */
internal object MessageAdapterUpdatePolicy {
  enum class Insertion { NONE, APPEND, PREPEND }

  /** Only use the direct notification path when every existing ID stays in order. */
  fun insertion(old: List<String>, next: List<String>): Insertion {
    if (old.isEmpty() || next.size <= old.size) return Insertion.NONE
    if (old.indices.all { old[it] == next[it] }) return Insertion.APPEND
    val offset = next.size - old.size
    if (old.indices.all { old[it] == next[it + offset] }) return Insertion.PREPEND
    return Insertion.NONE
  }

  /** The inserted range and the new position of the old first row are different. */
  fun insertionStart(insertion: Insertion, oldSize: Int): Int = when (insertion) {
    Insertion.PREPEND -> 0
    Insertion.APPEND -> oldSize
    Insertion.NONE -> error("Not a contiguous insertion")
  }

  /** Keep the newest copy of an optimistic/persisted duplicate ID. */
  fun <T> uniqueNewest(items: List<T>, id: (T) -> String): List<T> =
    items.asReversed().distinctBy(id).asReversed()

  /**
   * Only explicitly live rows after the previous tail may animate. Inserts
   * before that boundary are paging/reconciliation and must stay still.
   */
  fun <T> liveTailIds(
    oldIds: List<String>,
    next: List<T>,
    id: (T) -> String,
    animate: (T) -> Boolean,
    eligible: (T) -> Boolean,
  ): Set<String> {
    val old = oldIds.toHashSet()
    val oldTail = oldIds.lastOrNull() ?: return emptySet()
    val tailPosition = next.indexOfFirst { id(it) == oldTail }
    if (tailPosition < 0) return emptySet()
    return next.drop(tailPosition + 1)
      .filter { id(it) !in old && animate(it) && eligible(it) }
      .mapTo(linkedSetOf(), id)
  }
}
