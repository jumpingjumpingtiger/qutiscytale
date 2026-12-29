package expo.modules.chatthread

import android.content.Context
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Read only on NativeChatStorage, with owner and plaza bound on every page. */
internal object NativePlazaSearchRepository {
  fun search(context: Context, owner: String, plaza: String, query: String, before: JSONObject?, filter: String = "all"): List<JSONObject> {
    if (owner.isBlank() || plaza.isBlank() || query.isBlank()) return emptyList()
    val db = NativeChatSessionStore.readDatabase(context)
    val time = before?.optLong("timestamp") ?: Long.MAX_VALUE
    return db.rawQuery("""
      SELECT message_id, received_at, envelope FROM plaza_messages
      WHERE owner_id = ? AND plaza_id = ?
      AND (received_at < ? OR (received_at = ? AND message_id < ?))
      ORDER BY received_at DESC, message_id DESC
    """.trimIndent(), arrayOf(owner, plaza, time.toString(), time.toString(), before?.optString("id") ?: "")).use { cursor ->
      val rows = ArrayList<JSONObject>()
      val formatter = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT)
      while (cursor.moveToNext()) {
        val packet = NativeJsonText.objectOrNull(cursor.getString(2)) ?: continue
        if (!NativeJsonText.matchesPlaza(packet, query, filter)) continue
        rows.add(JSONObject().put("id", cursor.getString(0)).put("timestamp", cursor.getLong(1))
          .put("nickname", packet.optString("nickname"))
          .put("preview", packet.optString("text").ifBlank { packet.optJSONObject("file")?.optString("name") ?: "" })
          .put("time", formatter.format(Date(cursor.getLong(1)))))
        if (rows.size >= 41) break
      }
      rows
    }
  }
}
