package expo.modules.chatthread

import android.content.Context
import org.json.JSONObject

/** Scoped local search on the same native storage queue as history snapshots. */
internal object NativeConversationSearch {
  data class Scope(val conversation: String, val group: String?)
  data class Hit(val id: String, val conversation: String, val text: String, val createdAt: Long)
  fun search(context: Context, scopes: List<Scope>, term: String): List<Hit> {
    if (term.isBlank() || scopes.isEmpty()) return emptyList()
    val db = NativeChatSessionStore.readDatabase(context)
    val pattern = "%" + term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
    val result = ArrayList<Hit>()
    scopes.chunked(150).forEach { batch ->
      val conversations = batch.map { it.conversation }
      val groups = batch.mapNotNull { it.group }
      val where = "conversation_id IN (${conversations.joinToString(",") { "?" }})" +
        if (groups.isEmpty()) "" else " OR group_id IN (${groups.joinToString(",") { "?" }})"
      db.rawQuery("SELECT message_id, conversation_id, group_id, plaintext, created_at FROM messages " +
        "WHERE ($where) AND plaintext LIKE ? ESCAPE '\\' ORDER BY created_at DESC LIMIT 100",
        (conversations + groups + pattern).toTypedArray()).use { cursor ->
        while (cursor.moveToNext()) {
          val group = cursor.getString(2)?.takeIf { it.isNotBlank() }
          val conversation = if (group != null) "group:$group" else cursor.getString(1).orEmpty()
          val plain = cursor.getString(3).orEmpty()
          val parsed = runCatching { JSONObject(plain.removePrefix("qc:chat_reply:")) }.getOrNull()
          val text = when {
            parsed?.has("fileId") == true -> parsed.optString("fileName", "Attachment")
            plain.startsWith("qc:chat_reply:") -> parsed?.optString("text") ?: plain
            else -> plain
          }
          result.add(Hit(cursor.getString(0), conversation, text, cursor.getLong(4)))
        }
      }
    }
    return result.distinctBy { it.id }.sortedByDescending { it.createdAt }.take(100)
  }
}
