package expo.modules.chatthread

/** Native navigation ownership; removing a covered session cannot pop its successor. */
internal class NativeSessionStack<K, T> {
  private val entries = LinkedHashMap<K, T>()
  val top: T? get() = entries.values.lastOrNull()
  fun get(key: K): T? = entries[key]
  fun valuesReversed(): List<T> = entries.values.toList().asReversed()
  fun push(key: K, value: T) { require(!entries.containsKey(key)); entries[key] = value }
  fun remove(key: K): T? = entries.remove(key)
  fun removeMatching(predicate: (T) -> Boolean): List<T> {
    val keys = entries.filterValues(predicate).keys.toList().asReversed()
    return keys.mapNotNull { entries.remove(it) }
  }
  fun clear(): List<T> = entries.values.toList().asReversed().also { entries.clear() }
}
