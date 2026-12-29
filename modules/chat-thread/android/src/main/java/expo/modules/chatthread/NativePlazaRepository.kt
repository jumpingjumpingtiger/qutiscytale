package expo.modules.chatthread

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.lantransport.NativePlazaDirectory

/** Plaza read models on the serialized native SQLite storage lane. */
internal object NativePlazaRepository {
  private fun requireActiveOwner(db: android.database.sqlite.SQLiteDatabase, owner: String) {
    val active = db.rawQuery(
      "SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1",
      null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    require(active.isNotBlank() && active == owner) { "Plaza data is unavailable for a non-active identity" }
  }

  fun migrationSubscriptions(context: Context): String = NativeAppRepository.queryRows(context,
    "SELECT owner_id, plaza_id, name, nickname, joined_at, joined, unread, updated_at FROM plaza_subscriptions ORDER BY owner_id, plaza_id")

  fun migrationMessages(context: Context): String = NativeAppRepository.queryRows(context,
    "SELECT owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at FROM plaza_messages ORDER BY owner_id, plaza_id, received_at, message_id")

  fun migrationLikes(context: Context): String = NativeAppRepository.queryRows(context,
    "SELECT owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine FROM plaza_likes ORDER BY owner_id, plaza_id, created_at, like_id")

  /** Read Plaza export rows from one SQLite read snapshot and one bridge call. */
  fun migrationSnapshot(context: Context): String {
    return NativeChatSessionStore.withSnapshot(context) { db ->
    fun rows(sql: String): JSONArray {
      val result = JSONArray()
      db.rawQuery(sql, null).use { cursor ->
        while (cursor.moveToNext()) {
          val row = JSONObject()
          for (index in 0 until cursor.columnCount) {
            val value: Any? = when (cursor.getType(index)) {
              android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
              android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
              android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
              android.database.Cursor.FIELD_TYPE_BLOB -> android.util.Base64.encodeToString(cursor.getBlob(index), android.util.Base64.NO_WRAP)
              else -> cursor.getString(index)
            }
            row.put(cursor.getColumnName(index), value)
          }
          result.put(row)
        }
      }
      return result
    }
      val snapshot = JSONObject()
        .put("subscriptions", rows("SELECT owner_id, plaza_id, name, nickname, joined_at, joined, unread, updated_at FROM plaza_subscriptions ORDER BY owner_id, plaza_id"))
        .put("messages", rows("SELECT owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at FROM plaza_messages ORDER BY owner_id, plaza_id, received_at, message_id"))
        .put("likes", rows("SELECT owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine FROM plaza_likes ORDER BY owner_id, plaza_id, created_at, like_id"))
      val result = snapshot.toString()
      result
    }
  }

  fun migrationMediaUris(context: Context): String = NativeAppRepository.queryRows(context,
    "SELECT owner_id, plaza_id, message_id, local_uri FROM plaza_messages WHERE local_uri IS NOT NULL")

  fun migrationSummary(context: Context): String {
    val db = NativeChatSessionStore.readDatabase(context)
    val plazaCount = db.rawQuery("SELECT COUNT(DISTINCT plaza_id) FROM plaza_subscriptions", null).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
    var messageCount = 0
    var attachmentCount = 0
    db.rawQuery("SELECT envelope FROM plaza_messages", null).use { cursor ->
      while (cursor.moveToNext()) {
        messageCount++
        if (NativeJsonText.objectOrNull(cursor.getString(0))?.optJSONObject("file") != null) attachmentCount++
      }
    }
    return JSONObject().put("plazaCount", plazaCount).put("messageCount", messageCount).put("attachmentCount", attachmentCount).toString()
  }

  private fun messageRow(cursor: android.database.Cursor, start: Int = 0) = JSONObject()
    .put("envelope", cursor.getString(start))
    .put("local_uri", if (cursor.isNull(start + 1)) JSONObject.NULL else cursor.getString(start + 1))
    .put("mine", cursor.getInt(start + 2)).put("status", cursor.getString(start + 3))
    .put("received_at", cursor.getLong(start + 4)).put("reply_count", cursor.getInt(start + 5))

  fun subscriptionSnapshot(context: Context, owner: String, plazaId: String): String? {
    require(owner.isNotBlank() && plazaId.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    return db.rawQuery(
      "SELECT plaza_id, name, nickname, joined, unread, updated_at FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1",
      arrayOf(owner, plazaId),
    ).use { cursor ->
      if (!cursor.moveToFirst()) null else JSONObject()
        .put("plaza_id", cursor.getString(0)).put("name", cursor.getString(1))
        .put("nickname", cursor.getString(2)).put("joined", cursor.getInt(3))
        .put("unread", cursor.getInt(4)).put("updated_at", cursor.getLong(5)).toString()
    }
  }

  /** Native presentation state for the Android Plaza profile surface. */
  fun detailSnapshot(context: Context, owner: String, plazaId: String, fallbackName: String): String {
    require(plazaId.matches(Regex("[a-f0-9]{32}")))
    val db = NativeChatSessionStore.readDatabase(context)
    if (owner.isNotBlank()) requireActiveOwner(db, owner)
    val subscription = if (owner.isBlank()) null else db.rawQuery(
      "SELECT name, nickname, joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1",
      arrayOf(owner, plazaId),
    ).use { cursor ->
      if (!cursor.moveToFirst()) null else JSONObject()
        .put("name", cursor.getString(0)).put("nickname", cursor.getString(1))
        .put("joined", cursor.getInt(2) != 0)
    }
    val blocked = owner.isNotBlank() && db.rawQuery(
      "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1",
      arrayOf(owner, plazaId),
    ).use { it.moveToFirst() }
    val advert = JSONArray(NativePlazaDirectory.snapshot()).let { rows ->
      (0 until rows.length()).asSequence().map { rows.optJSONObject(it) }
        .firstOrNull { it?.optString("plazaId") == plazaId }
    }
    val name = subscription?.optString("name")?.takeIf(String::isNotBlank)
      ?: advert?.optString("name")?.takeIf(String::isNotBlank)
      ?: fallbackName
    return JSONObject()
      .put("name", name)
      .put("nickname", subscription?.optString("nickname")?.takeIf(String::isNotBlank) ?: "Anonymous")
      .put("joined", subscription?.optBoolean("joined") ?: false)
      .put("exists", subscription != null)
      .put("blocked", blocked)
      .put("announcementNickname", advert?.optString("nickname")?.takeIf(String::isNotBlank) ?: "—")
      .toString()
  }

  /** Compact row for native-owned feed summaries when the room itself is not open. */
  fun latestMessageSnapshot(context: Context, owner: String, plazaId: String): String? {
    require(owner.isNotBlank() && plazaId.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    return db.rawQuery(
      "SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? ORDER BY received_at DESC, message_id DESC LIMIT 1",
      arrayOf(owner, plazaId),
    ).use { cursor -> if (cursor.moveToFirst()) messageRow(cursor).toString() else null }
  }

  fun subscriptions(context: Context, owner: String): String {
    require(owner.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val rows = JSONArray()
    db.rawQuery(
      """SELECT s.plaza_id, s.name, s.nickname, s.joined, s.unread, s.updated_at,
        m.envelope, m.local_uri, m.mine, m.status, m.received_at, m.reply_count
        FROM plaza_subscriptions s
        LEFT JOIN plaza_messages m ON m.owner_id=s.owner_id AND m.plaza_id=s.plaza_id AND m.message_id=(
          SELECT m2.message_id FROM plaza_messages m2 WHERE m2.owner_id=s.owner_id AND m2.plaza_id=s.plaza_id
          ORDER BY m2.received_at DESC, m2.message_id DESC LIMIT 1
        )
        WHERE s.owner_id = ? ORDER BY s.updated_at DESC""",
      arrayOf(owner),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val row = JSONObject()
          .put("plaza_id", cursor.getString(0)).put("name", cursor.getString(1))
          .put("nickname", cursor.getString(2)).put("joined", cursor.getInt(3))
          .put("unread", cursor.getInt(4)).put("updated_at", cursor.getLong(5))
        if (!cursor.isNull(6)) row.put("latest_message", messageRow(cursor, 6))
        rows.put(row)
      }
    }
    return rows.toString()
  }

  /** Refresh only the changed room after an inbound packet or local send. */
  fun roomSnapshot(context: Context, owner: String, plazaId: String): String {
    require(owner.isNotBlank() && plazaId.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val subscription = db.rawQuery(
      "SELECT plaza_id, name, nickname, joined, unread, updated_at FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1",
      arrayOf(owner, plazaId),
    ).use { cursor ->
      if (!cursor.moveToFirst()) JSONObject.NULL else JSONObject()
        .put("plaza_id", cursor.getString(0)).put("name", cursor.getString(1))
        .put("nickname", cursor.getString(2)).put("joined", cursor.getInt(3))
        .put("unread", cursor.getInt(4)).put("updated_at", cursor.getLong(5))
    }
    val messages = JSONArray()
    val tail = ArrayList<JSONObject>()
    db.rawQuery(
      "SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? ORDER BY received_at DESC, message_id DESC LIMIT 60",
      arrayOf(owner, plazaId),
    ).use { cursor -> while (cursor.moveToNext()) tail.add(messageRow(cursor)) }
    tail.reverse()
    tail.forEach(messages::put)
    val counts = JSONObject()
    val mine = JSONArray()
    db.rawQuery("SELECT target_message_id, COUNT(*) FROM plaza_likes WHERE owner_id = ? AND plaza_id = ? GROUP BY target_message_id", arrayOf(owner, plazaId)).use { cursor ->
      while (cursor.moveToNext()) counts.put(cursor.getString(0), cursor.getInt(1))
    }
    db.rawQuery("SELECT target_message_id FROM plaza_likes WHERE owner_id = ? AND plaza_id = ? AND mine = 1", arrayOf(owner, plazaId)).use { cursor ->
      while (cursor.moveToNext()) mine.put(cursor.getString(0))
    }
    return JSONObject().put("subscription", subscription).put("messages", messages)
      .put("likes", JSONObject().put("counts", counts).put("mine", mine)).toString()
  }

  /** Older Plaza feed rows in the same display shape consumed by NativePlazaFeedView. */
  fun feedRowsBefore(context: Context, owner: String, plazaId: String, beforeTime: Long, beforeId: String, limit: Int = 60): String {
    require(owner.isNotBlank() && plazaId.isNotBlank() && beforeId.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val rows = JSONArray()
    db.rawQuery(
      "SELECT message_id, envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND (received_at < ? OR (received_at = ? AND message_id < ?)) ORDER BY received_at DESC, message_id DESC LIMIT ?",
      arrayOf(owner, plazaId, beforeTime.toString(), beforeTime.toString(), beforeId, limit.coerceIn(1, 120).toString()),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val packet = runCatching { JSONObject(cursor.getString(1)) }.getOrNull() ?: continue
        rows.put(JSONObject()
          .put("id", cursor.getString(0)).put("packet", packet)
          .put("uri", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2))
          .put("mine", cursor.getInt(3) != 0).put("status", cursor.getString(4))
          .put("receivedAt", cursor.getLong(5)).put("replyCount", cursor.getInt(6)))
      }
    }
    return rows.toString()
  }

  fun feedReplies(context: Context, owner: String, plazaId: String, parentId: String, limit: Int = 500, top: Boolean? = null): String {
    require(owner.isNotBlank() && plazaId.isNotBlank() && parentId.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val rows = JSONArray()
    val published = "COALESCE(NULLIF(json_extract(m.envelope, '$.timestamp'), 0), m.received_at)"
    val order = when (top) {
      true -> """((SELECT COUNT(*) FROM plaza_likes AS l WHERE l.owner_id = m.owner_id
        AND l.plaza_id = m.plaza_id AND l.target_message_id = m.message_id) * 3 + m.reply_count * 2) DESC,
        $published ASC, m.message_id ASC"""
      false -> "$published DESC, m.message_id DESC"
      null -> "m.received_at ASC, m.message_id ASC"
    }
    db.rawQuery(
      "SELECT m.message_id, m.envelope, m.local_uri, m.mine, m.status, m.received_at, m.reply_count FROM plaza_messages AS m WHERE m.owner_id = ? AND m.plaza_id = ? AND m.reply_to_message_id = ? ORDER BY $order LIMIT ?",
      arrayOf(owner, plazaId, parentId, limit.coerceIn(1, 500).toString()),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val packet = runCatching { JSONObject(cursor.getString(1)) }.getOrNull() ?: continue
        rows.put(JSONObject()
          .put("id", cursor.getString(0)).put("packet", packet)
          .put("uri", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2))
          .put("mine", cursor.getInt(3) != 0).put("status", cursor.getString(4))
          .put("receivedAt", cursor.getLong(5)).put("replyCount", cursor.getInt(6)))
      }
    }
    return rows.toString()
  }

  fun messages(context: Context, owner: String, plaza: String, beforeTime: Long, beforeId: String, limit: Int): String {
    require(owner.isNotBlank() && plaza.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val rows = ArrayList<JSONObject>()
    db.rawQuery("SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND (received_at < ? OR (received_at = ? AND message_id < ?)) ORDER BY received_at DESC, message_id DESC LIMIT ?", arrayOf(owner, plaza, beforeTime.toString(), beforeTime.toString(), beforeId, limit.coerceIn(1, 120).toString())).use { cursor ->
      while (cursor.moveToNext()) rows.add(messageRow(cursor))
    }
    rows.reverse()
    return JSONArray(rows).toString()
  }

  /** Local attachment index for the Plaza profile page; never materialize feed history in RN. */
  fun attachments(context: Context, owner: String, plaza: String): String {
    require(owner.isNotBlank() && plaza.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val rows = JSONArray()
    db.rawQuery(
      "SELECT message_id, envelope, local_uri, received_at FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? ORDER BY received_at DESC, message_id DESC",
      arrayOf(owner, plaza),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val packet = NativeJsonText.objectOrNull(cursor.getString(1)) ?: continue
        val file = packet.optJSONObject("file") ?: continue
        rows.put(JSONObject()
          .put("messageId", cursor.getString(0))
          .put("fileId", cursor.getString(0))
          .put("name", file.optString("name", "Attachment"))
          .put("mime", file.optString("mime", "application/octet-stream"))
          .put("uri", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2))
          .put("createdAt", cursor.getLong(3))
          .put("size", file.optLong("size", 0L))
          .put("width", if (file.has("width")) file.optInt("width") else JSONObject.NULL)
          .put("height", if (file.has("height")) file.optInt("height") else JSONObject.NULL))
        if (rows.length() >= 500) break
      }
    }
    return rows.toString()
  }

  fun around(context: Context, owner: String, plaza: String, targetId: String): String {
    require(owner.isNotBlank() && plaza.isNotBlank() && targetId.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val target = db.rawQuery("SELECT received_at FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND message_id = ? LIMIT 1", arrayOf(owner, plaza, targetId)).use { cursor ->
      if (cursor.moveToFirst()) cursor.getLong(0) else return "null"
    }
    val rows = ArrayList<JSONObject>()
    db.rawQuery("SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND (received_at < ? OR (received_at = ? AND message_id < ?)) ORDER BY received_at DESC, message_id DESC LIMIT 60", arrayOf(owner, plaza, target.toString(), target.toString(), targetId)).use { cursor -> while (cursor.moveToNext()) rows.add(messageRow(cursor)) }
    rows.reverse()
    db.rawQuery("SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND (received_at > ? OR (received_at = ? AND message_id >= ?)) ORDER BY received_at, message_id LIMIT 31", arrayOf(owner, plaza, target.toString(), target.toString(), targetId)).use { cursor -> while (cursor.moveToNext()) rows.add(messageRow(cursor)) }
    return JSONArray(rows).toString()
  }

  fun search(context: Context, owner: String, plaza: String, query: String, beforeTime: Long, beforeId: String, limit: Int): String {
    require(owner.isNotBlank() && plaza.isNotBlank())
    if (query.isBlank()) return "[]"
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val rows = JSONArray()
    db.rawQuery("SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND (received_at < ? OR (received_at = ? AND message_id < ?)) ORDER BY received_at DESC, message_id DESC", arrayOf(owner, plaza, beforeTime.toString(), beforeTime.toString(), beforeId)).use { cursor ->
      while (cursor.moveToNext()) {
        val packet = NativeJsonText.objectOrNull(cursor.getString(0)) ?: continue
        if (!NativeJsonText.matchesPlaza(packet, query)) continue
        rows.put(messageRow(cursor))
        if (rows.length() >= limit.coerceIn(1, 201)) break
      }
    }
    return rows.toString()
  }

  fun byIds(context: Context, owner: String, plaza: String, ids: JSONArray): String {
    require(owner.isNotBlank() && plaza.isNotBlank())
    val unique = (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotBlank) }.distinct().take(60)
    if (unique.isEmpty()) return "[]"
    val marks = unique.joinToString(",") { "?" }
    val rows = JSONArray()
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    db.rawQuery("SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND message_id IN ($marks)", arrayOf(owner, plaza, *unique.toTypedArray())).use { cursor -> while (cursor.moveToNext()) rows.put(messageRow(cursor)) }
    return rows.toString()
  }

  fun replies(context: Context, owner: String, plaza: String, parentId: String, limit: Int): String {
    require(owner.isNotBlank() && plaza.isNotBlank() && parentId.isNotBlank())
    val rows = JSONArray()
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    db.rawQuery("SELECT envelope, local_uri, mine, status, received_at, reply_count FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND reply_to_message_id = ? ORDER BY received_at, message_id LIMIT ?", arrayOf(owner, plaza, parentId, limit.coerceIn(1, 500).toString())).use { cursor -> while (cursor.moveToNext()) rows.put(messageRow(cursor)) }
    return rows.toString()
  }

  fun likeStats(context: Context, owner: String, plaza: String): String {
    require(owner.isNotBlank() && plaza.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    requireActiveOwner(db, owner)
    val counts = JSONObject()
    val mine = JSONArray()
    db.rawQuery("SELECT target_message_id, COUNT(*) FROM plaza_likes WHERE owner_id = ? AND plaza_id = ? GROUP BY target_message_id", arrayOf(owner, plaza)).use { cursor ->
      while (cursor.moveToNext()) counts.put(cursor.getString(0), cursor.getInt(1))
    }
    db.rawQuery("SELECT target_message_id FROM plaza_likes WHERE owner_id = ? AND plaza_id = ? AND mine = 1", arrayOf(owner, plaza)).use { cursor ->
      while (cursor.moveToNext()) mine.put(cursor.getString(0))
    }
    return JSONObject().put("counts", counts).put("mine", mine).toString()
  }
}
