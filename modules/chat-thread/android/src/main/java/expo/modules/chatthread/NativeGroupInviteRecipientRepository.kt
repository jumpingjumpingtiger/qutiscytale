package expo.modules.chatthread

import android.content.Context
import org.json.JSONObject

/** Local, owner-scoped candidates for forwarding a group invite; offline peers remain eligible. */
internal object NativeGroupInviteRecipientRepository {
  fun rows(context: Context, ownerIdentityId: String, sourceGroupId: String, targetType: String): List<JSONObject> {
    val owner = ownerIdentityId.trim()
    val source = sourceGroupId.trim()
    val kind = targetType.trim()
    if (owner.isBlank() || source.isBlank() || kind !in setOf("peer", "group")) return emptyList()
    val db = NativeChatSessionStore.readDatabase(context)
    val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    if (activeOwner != owner) return emptyList()
    val sourceIsMember = db.rawQuery(
      "SELECT 1 FROM groups g INNER JOIN group_members m ON m.group_id = g.group_id " +
        "WHERE g.group_id = ? AND m.identity_id = ? LIMIT 1",
      arrayOf(source, owner),
    ).use { it.moveToFirst() }
    if (!sourceIsMember) return emptyList()

    val sql: String
    val args: Array<String>
    if (kind == "peer") {
      sql = "SELECT identity_id, COALESCE(NULLIF(remark, ''), nickname), nickname FROM contacts " +
        "WHERE status = 'accepted' ORDER BY COALESCE(NULLIF(remark, ''), nickname), identity_id"
      args = emptyArray()
    } else {
      sql = "SELECT g.group_id, g.group_name FROM groups g INNER JOIN group_members m ON m.group_id = g.group_id " +
        "WHERE m.identity_id = ? AND g.group_id <> ? ORDER BY g.joined_at DESC, g.group_name"
      args = arrayOf(owner, source)
    }
    val rows = mutableListOf<JSONObject>()
    db.rawQuery(sql, args).use { cursor ->
      while (cursor.moveToNext()) {
        val id = cursor.getString(0).orEmpty().trim()
        if (id.isBlank()) continue
        val title = cursor.getString(1).orEmpty().trim().ifBlank { id.take(8) }
        val subtitle = if (kind == "peer") "Send invite link" else "Post invite in group"
        rows.add(JSONObject()
          .put("key", "$kind:$id")
          .put("kind", kind)
          .put("id", id)
          .put("title", title)
          .put("subtitle", subtitle))
      }
    }
    return rows
  }
}
