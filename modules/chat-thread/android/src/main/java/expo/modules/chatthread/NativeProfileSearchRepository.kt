package expo.modules.chatthread

import android.content.Context
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

/** Search only the current peer/group and related directory scope on NativeChatStorage. */
internal object NativeProfileSearchRepository {
  fun search(context: Context, selfId: String, targetId: String, scope: String, term: String, category: String): List<JSONObject> {
    if (selfId.isBlank() || targetId.isBlank() || term.isBlank()) return emptyList()
    val db = NativeChatSessionStore.readDatabase(context)
    if (category == "members" && scope == "group") {
      val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(targetId, selfId)).use { it.moveToFirst() }
      if (!member) return emptyList()
      return db.rawQuery(
      "SELECT identity_id, nickname FROM group_members WHERE group_id = ? AND instr(lower(nickname || ' ' || identity_id), lower(?)) > 0 ORDER BY nickname LIMIT 100",
      arrayOf(targetId, term),
      ).use { cursor ->
      buildList {
        while (cursor.moveToNext()) {
          val id = cursor.getString(0)
          add(JSONObject().put("kind", "member").put("id", id).put("title", cursor.getString(1)).put("subtitle", id.take(12)))
        }
      }
      }
    }
    if (category == "groups" && scope == "peer") return db.rawQuery(
      "SELECT g.group_id, g.group_name FROM groups g " +
        "JOIN group_members mine ON mine.group_id = g.group_id AND mine.identity_id = ? " +
        "JOIN group_members peer ON peer.group_id = g.group_id AND peer.identity_id = ? " +
        "WHERE instr(lower(g.group_name || ' ' || g.group_id), lower(?)) > 0 ORDER BY g.group_name LIMIT 100",
      arrayOf(selfId, targetId, term),
    ).use { cursor ->
      buildList {
        while (cursor.moveToNext()) add(JSONObject().put("kind", "group").put("id", cursor.getString(0))
          .put("title", cursor.getString(1)).put("subtitle", "Shared group"))
      }
    }

    val groupScope = scope == "group"
    if (groupScope) {
      val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(targetId, selfId)).use { it.moveToFirst() }
      if (!member) return emptyList()
    }
    val scopeColumn = if (groupScope) "group_id" else "conversation_id"
    val scopeId = if (groupScope) targetId else {
      val pair = listOf(selfId, targetId).sorted()
      "p2p:${pair[0]}:${pair[1]}"
    }
    val rows = db.rawQuery(
      "SELECT message_id, created_at, plaintext, message_type FROM messages WHERE $scopeColumn = ? " +
        "AND message_type IN ('text', 'file') ORDER BY order_id DESC, message_id DESC",
      arrayOf(scopeId),
    ).use { cursor ->
      val result = ArrayList<JSONObject>()
      while (cursor.moveToNext()) {
        val plain = cursor.getString(2).orEmpty()
        val type = cursor.getString(3)
        val file = if (type == "file") NativeJsonText.objectOrNull(plain) else null
        val mime = file?.optString("mime").orEmpty().lowercase()
        val matchesCategory = when (category) {
          "messages" -> type == "text"
          "photos" -> type == "file" && mime.startsWith("image/")
          "media" -> type == "file" && (mime.startsWith("image/") || mime.startsWith("video/"))
          "files" -> type == "file" && !mime.startsWith("image/") && !mime.startsWith("video/")
          else -> true
        }
        val display = if (type == "file") file?.optString("fileName") ?: "Attachment" else NativeJsonText.chatText(plain, type)
        if (!matchesCategory || !display.contains(term, ignoreCase = true)) continue
        result.add(JSONObject().put("kind", "message").put("id", cursor.getString(0))
          .put("conversationId", scopeId).put("title", display)
          .put("timestamp", cursor.getLong(1)).put("mime", file?.optString("mime", "") ?: ""))
        if (result.size >= 100) break
      }
      result
    }
    return rows
  }
}
