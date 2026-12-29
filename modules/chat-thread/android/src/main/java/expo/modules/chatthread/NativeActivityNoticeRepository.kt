package expo.modules.chatthread

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject

internal object NativeActivityNoticeRepository {
  data class ActiveOwnerMembership(val ownerId: String, val isMember: Boolean)

  /** Read owner and membership in one SQLite statement so a switch cannot pair different snapshots. */
  fun activeOwnerGroupMembership(context: Context, groupId: String): ActiveOwnerMembership? {
    require(groupId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT s.value, EXISTS(SELECT 1 FROM group_members gm WHERE gm.group_id = ? AND gm.identity_id = s.value) " +
        "FROM settings s WHERE s.key = 'activeIdentityId' LIMIT 1",
      arrayOf(groupId),
    ).use { cursor ->
      if (!cursor.moveToFirst()) null
      else ActiveOwnerMembership(cursor.getString(0).trim(), cursor.getInt(1) != 0)
    }
  }

  /** Resolve only the group names needed by the visible incoming-request aggregate. */
  fun groupNames(context: Context, groupIds: List<String>): JSONObject {
    val ids = groupIds.map { it.trim() }.filter { it.matches(Regex("[a-f0-9]{32}")) }.distinct().take(200)
    if (ids.isEmpty()) return JSONObject()
    val db = NativeChatSessionStore.readDatabase(context)
    val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
      if (it.moveToFirst()) it.getString(0).trim() else ""
    }
    if (owner.isBlank()) return JSONObject()
    val names = JSONObject()
    val placeholders = ids.joinToString(",") { "?" }
    db.rawQuery(
      "SELECT g.group_id, g.group_name FROM groups g WHERE g.group_id IN ($placeholders) " +
        "AND EXISTS (SELECT 1 FROM group_members m WHERE m.group_id = g.group_id AND m.identity_id = ?)",
      (ids + owner).toTypedArray(),
    ).use { cursor -> while (cursor.moveToNext()) names.put(cursor.getString(0), cursor.getString(1)) }
    return names
  }

  private fun row(cursor: android.database.Cursor) = JSONObject()
    .put("id", cursor.getString(0)).put("kind", cursor.getString(1)).put("tab", cursor.getString(2))
    .put("title", cursor.getString(3)).put("body", cursor.getString(4))
    .put("peer_identity_id", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
    .put("group_id", if (cursor.isNull(6)) JSONObject.NULL else cursor.getString(6))
    .put("created_at", cursor.getLong(7)).put("dismissed_at", if (cursor.isNull(8)) JSONObject.NULL else cursor.getLong(8))

  fun open(context: Context, tab: String?): String {
    require(tab == null || tab in listOf("contacts", "groups"))
    val rows = JSONArray()
    val sql = "SELECT id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at FROM activity_notices WHERE dismissed_at IS NULL" +
      (if (tab == null) "" else " AND tab = ?") + " ORDER BY created_at DESC"
    NativeChatSessionStore.readDatabase(context).rawQuery(sql, if (tab == null) null else arrayOf(tab)).use { cursor -> while (cursor.moveToNext()) rows.put(row(cursor)) }
    return rows.toString()
  }

  fun counts(context: Context): String {
    val counts = JSONObject().put("contacts", 0).put("groups", 0)
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT tab, COUNT(*) FROM activity_notices WHERE dismissed_at IS NULL GROUP BY tab", null).use { cursor ->
      while (cursor.moveToNext()) if (cursor.getString(0) in listOf("contacts", "groups")) counts.put(cursor.getString(0), cursor.getInt(1))
    }
    return counts.toString()
  }

  fun snapshot(context: Context): String {
    return snapshot(NativeChatSessionStore.readDatabase(context))
  }

  fun badgeSnapshot(context: Context): String {
    return snapshot(NativeChatSessionStore.readDatabase(context), includeNotices = false)
  }

  fun snapshot(db: SQLiteDatabase, includeNotices: Boolean = true): String {
    val notices = JSONArray()
    if (includeNotices) {
      db.rawQuery("SELECT id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at FROM activity_notices WHERE dismissed_at IS NULL ORDER BY created_at DESC", null).use { cursor ->
        while (cursor.moveToNext()) notices.put(row(cursor))
      }
    }
    val counts = JSONObject().put("contacts", 0).put("groups", 0)
    db.rawQuery("SELECT tab, COUNT(*) FROM activity_notices WHERE dismissed_at IS NULL GROUP BY tab", null).use { cursor ->
      while (cursor.moveToNext()) if (cursor.getString(0) in listOf("contacts", "groups")) counts.put(cursor.getString(0), cursor.getInt(1))
    }
    val unread = db.rawQuery("SELECT COALESCE(SUM(unread_count), 0) FROM conversations", null).use { cursor ->
      if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }
    val plazaUnread = db.rawQuery(
      "SELECT COALESCE(SUM(unread), 0) FROM plaza_subscriptions WHERE owner_id = (SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1) AND joined = 1",
      null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
    return JSONObject().put("notices", notices).put("counts", counts)
      .put("chatsUnread", unread).put("plazaUnread", plazaUnread).toString()
  }
}
