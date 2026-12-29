package expo.modules.chatthread

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject

/** Android's system SQLite may lack JSON1. Keep JSON decoding in the application. */
internal object NativeJsonText {
  private const val REPLY_PREFIX = "qc:chat_reply:"

  fun objectOrNull(raw: String?): JSONObject? =
    if (raw.isNullOrBlank()) null else runCatching { JSONObject(raw) }.getOrNull()

  fun chatText(raw: String?, type: String): String {
    val value = raw.orEmpty()
    if (type == "file") return objectOrNull(value)?.optString("fileName").orEmpty()
    if (value.startsWith(REPLY_PREFIX)) {
      val reply = objectOrNull(value.removePrefix(REPLY_PREFIX))
      if (reply != null) return reply.optString("text").takeUnless { it == "null" }.orEmpty()
    }
    return value
  }

  fun matchesPlaza(packet: JSONObject, query: String, category: String = "all"): Boolean {
    val file = packet.optJSONObject("file")
    val mime = file?.optString("mime").orEmpty().lowercase()
    val matchesCategory = when (category) {
      "messages" -> file == null
      "photos" -> mime.startsWith("image/")
      "media" -> mime.startsWith("image/") || mime.startsWith("video/")
      "files" -> file != null && !mime.startsWith("image/") && !mime.startsWith("video/")
      else -> true
    }
    return matchesCategory && (packet.optString("text").contains(query, ignoreCase = true) ||
      file?.optString("name").orEmpty().contains(query, ignoreCase = true))
  }

  /** Run inside the caller's transaction. Preserve existing parent links. */
  fun backfillPlazaReplies(db: SQLiteDatabase) {
    val update = db.compileStatement("UPDATE plaza_messages SET reply_to_message_id = ? WHERE rowid = ? AND reply_to_message_id IS NULL")
    try {
      var after = Long.MIN_VALUE
      while (true) {
        val batch = ArrayList<Pair<Long, String>>()
        var last = after
        var count = 0
        db.rawQuery("SELECT rowid, envelope FROM plaza_messages WHERE rowid > ? AND reply_to_message_id IS NULL ORDER BY rowid LIMIT 500", arrayOf(after.toString())).use { cursor ->
          while (cursor.moveToNext()) {
            last = cursor.getLong(0); count++
            val id = objectOrNull(cursor.getString(1))?.optJSONObject("quote")?.optString("messageId")
            if (!id.isNullOrBlank() && id != "null") batch.add(last to id)
          }
        }
        batch.forEach { (rowId, id) ->
          update.clearBindings(); update.bindString(1, id); update.bindLong(2, rowId); update.executeUpdateDelete()
        }
        if (count < 500) break
        after = last
      }
    } finally { update.close() }
  }
}
