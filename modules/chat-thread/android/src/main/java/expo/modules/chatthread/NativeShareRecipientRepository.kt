package expo.modules.chatthread

import android.content.Context
import expo.modules.lantransport.NativeChannelAvailability
import expo.modules.lantransport.NativeDiscoverySnapshot
import org.json.JSONObject
import java.util.Locale

/** Resolve eligible share targets from the active owner's native directory. */
internal object NativeShareRecipientRepository {
  private const val DISCOVERY_WINDOW_MS = 5_000L
  private const val INBOUND_WINDOW_MS = 8_000L

  fun recipients(context: Context, requestedOwner: String): List<JSONObject> {
    if (requestedOwner.isBlank()) return emptyList()
    val db = NativeChatSessionStore.readDatabase(context)
    val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
    if (activeOwner != requestedOwner) return emptyList()
    val identityExists = db.rawQuery(
      "SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(activeOwner),
    ).use { it.moveToFirst() }
    if (!identityExists) return emptyList()

    val now = System.currentTimeMillis()
    val recipients = ArrayList<JSONObject>()
    db.rawQuery(
      "SELECT c.identity_id, c.nickname, c.remark, c.public_key FROM contacts c " +
        "WHERE c.status = 'accepted' AND NOT EXISTS (SELECT 1 FROM blocked_chats b " +
        "WHERE b.owner_id = ? AND b.target_type = 'peer' AND b.target_id = c.identity_id) " +
        "ORDER BY COALESCE(c.remark, c.nickname) COLLATE NOCASE",
      arrayOf(activeOwner),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val id = cursor.getString(0).orEmpty()
        if (id.isNotBlank() && id != activeOwner) {
          val online = NativeDiscoverySnapshot.isPeerOrPublicKeyRecentlyLive(
            id, cursor.getString(3).orEmpty(), now, DISCOVERY_WINDOW_MS, INBOUND_WINDOW_MS)
          val title = cursor.getString(2).orEmpty().ifBlank { cursor.getString(1).orEmpty() }.ifBlank { id.take(10) }
          recipients.add(JSONObject().put("key", "peer:$id").put("kind", "peer").put("id", id)
            .put("title", title).put("avatarId", 1).put("subtitle", if (online) "Online" else "Offline"))
        }
      }
    }
    db.rawQuery(
      "SELECT g.group_id, g.group_name, g.group_type, g.bound_lan_hint FROM groups g " +
        "JOIN group_members mine ON mine.group_id = g.group_id AND mine.identity_id = ? " +
        "WHERE NOT EXISTS (SELECT 1 FROM blocked_chats b WHERE b.owner_id = ? " +
        "AND b.target_type = 'group' AND b.target_id = g.group_id) ORDER BY g.group_name COLLATE NOCASE",
      arrayOf(activeOwner, activeOwner),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val id = cursor.getString(0).orEmpty()
        val name = cursor.getString(1).orEmpty()
        val type = cursor.getString(2).orEmpty()
        val hint = if (cursor.isNull(3)) null else cursor.getString(3)
        if (id.isNotBlank()) {
          val online = NativeChannelAvailability.groupOnline(context, type, hint)
          recipients.add(JSONObject().put("key", "group:$id").put("kind", "group").put("id", id)
            .put("title", name.ifBlank { id.take(10) }).put("subtitle", if (online) "Online group" else "Offline group"))
        }
      }
    }
    return recipients.sortedBy { it.optString("title").lowercase(Locale.ROOT) }
  }
}
