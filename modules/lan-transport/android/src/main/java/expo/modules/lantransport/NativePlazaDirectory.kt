package expo.modules.lantransport

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Process-local public Plaza advert directory; adverts expire after twelve seconds. */
object NativePlazaDirectory {
  private const val TTL_MS = 12_000L
  private val entries = linkedMapOf<String, JSONObject>()
  private val listeners = CopyOnWriteArraySet<() -> Unit>()

  fun subscribe(listener: () -> Unit) { listeners.add(listener) }
  fun unsubscribe(listener: () -> Unit) { listeners.remove(listener) }

  private fun signal() { listeners.forEach { runCatching(it) } }

  @Synchronized fun receive(raw: String, now: Long = System.currentTimeMillis()) {
    if (!NativePlazaPacketValidator.isValid(raw, now)) return
    val packet = runCatching { JSONObject(raw) }.getOrNull() ?: return
    if (packet.optString("type") != "advert" || packet.optInt("v") != 1) return
    val id = packet.optString("plazaId").trim()
    val name = packet.optString("name").trim()
    val nickname = packet.optString("nickname").trim()
    val seen = packet.optLong("timestamp", now)
    if (id.isBlank() || name.isBlank() || nickname.isBlank()) return
    val changed = synchronized(this) {
      pruneLocked(now)
      val previous = entries[id]
      val changed = previous == null || previous.optString("name") != name || previous.optString("nickname") != nickname
      entries[id] = JSONObject().put("plazaId", id).put("name", name)
        .put("nickname", nickname).put("seenAt", now).put("timestamp", seen)
      while (entries.size > 128) entries.remove(entries.keys.first())
      changed
    }
    if (changed) signal()
  }

  fun snapshot(now: Long = System.currentTimeMillis()): String {
    var changed = false
    val result = synchronized(this) {
      changed = pruneLocked(now)
      JSONArray(entries.values.map { JSONObject(it.toString()) }).toString()
    }
    if (changed) signal()
    return result
  }

  fun clear() {
    val changed = synchronized(this) {
      val hadEntries = entries.isNotEmpty()
      entries.clear()
      hadEntries
    }
    if (changed) signal()
  }

  private fun pruneLocked(now: Long): Boolean {
    return entries.entries.removeAll { now - it.value.optLong("seenAt") > TTL_MS }
  }
}
