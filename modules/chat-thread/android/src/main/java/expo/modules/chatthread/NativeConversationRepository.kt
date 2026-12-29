package expo.modules.chatthread

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.NativeLanTransportDispatch
import expo.modules.lantransport.LanWifiNetwork
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** SQLite owns conversation metadata; online reachability is a separate transient signal. */
internal data class DialogPresence(
  val peer: String, val publicKey: String, val groupType: String?, val lanHint: String?,
  val plazaEnabled: Boolean? = null, val owner: String = "", val self: Boolean = false,
) {
  fun online(now: Long, context: Context): Boolean = if (plazaEnabled != null)
    plazaEnabled && NativeLanTransportDispatch.isPlazaOnline(owner)
  else if (groupType != null)
    NativeLanTransportDispatch.isGroupChannelOnline(groupType, lanHint)
  else LanWifiNetwork.isLanWifiAvailable(context) && (self || NativeDiscoverySnapshot.isPeerRecentlyLive(peer, now, 5_000L, 8_000L) ||
    (publicKey.isNotBlank() && NativeDiscoverySnapshot.isPublicKeyRecentlyLive(publicKey, now, 5_000L, 8_000L)))
}

internal object NativeConversationRepository {
  fun headerPresence(context: Context, conversationId: String): Pair<DialogPresence, Boolean>? {
    val db = NativeChatSessionStore.readDatabase(context)
    return db.rawQuery(
      "SELECT c.peer_identity_id, p.public_key, g.group_type, g.bound_lan_hint, " +
        "(SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1) " +
        "FROM conversations c LEFT JOIN contacts p ON p.identity_id = c.peer_identity_id " +
        "LEFT JOIN groups g ON g.group_id = c.group_id WHERE c.conversation_id = ? LIMIT 1",
      arrayOf(conversationId),
    ).use { cursor ->
      if (!cursor.moveToFirst()) null else {
        val peer = cursor.getString(0).orEmpty()
        val groupType = cursor.getString(2).orEmpty().takeIf { conversationId.startsWith("group:") }
        DialogPresence(peer, cursor.getString(1).orEmpty(), groupType, cursor.getString(3)) to
          (peer.isNotBlank() && peer == cursor.getString(4))
      }
    }
  }
  fun rows(context: Context, config: JSONObject, conversationId: String? = null,
    presence: MutableMap<String, DialogPresence>): JSONArray {
    val self = config.optString("selfIdentityId")
    if (self.isBlank()) return JSONArray()
    val db = NativeChatSessionStore.readDatabase(context)
    val rows = JSONArray()
    // Plaza rows are part of the native Chats list too. Read their latest
    // preview directly from the same SQLite owner instead of receiving a
    // second RN projection of message text and provider URIs.
    if (conversationId == null) db.rawQuery(
      "SELECT s.plaza_id, s.name, s.joined, s.unread, m.envelope, m.local_uri, m.received_at, m.message_id " +
        "FROM plaza_subscriptions s LEFT JOIN plaza_messages m ON m.owner_id = s.owner_id AND m.plaza_id = s.plaza_id " +
        "AND m.message_id = (SELECT latest.message_id FROM plaza_messages latest WHERE latest.owner_id = s.owner_id " +
        "AND latest.plaza_id = s.plaza_id ORDER BY latest.received_at DESC, latest.message_id DESC LIMIT 1) " +
        "WHERE s.owner_id = ? ORDER BY s.updated_at DESC",
      arrayOf(self),
    ).use { cursor ->
      val format = SimpleDateFormat("HH:mm", Locale.getDefault())
      while (cursor.moveToNext()) {
        val plazaId = cursor.getString(0)
        val name = cursor.getString(1).orEmpty().trim().replace(Regex("^#+\\s*"), "").ifBlank { "Plaza" }
        val joined = cursor.getInt(2) != 0
        val hasMessage = !cursor.isNull(4)
        val packet = if (hasMessage) runCatching { JSONObject(cursor.getString(4)) }.getOrNull() else null
        val file = packet?.optJSONObject("file")
        val text = packet?.optString("text").orEmpty()
        val content = text.ifBlank { file?.optString("name").orEmpty() }
        val preview = if (packet != null) "${packet.optString("nickname")}: $content"
          else if (joined) "Anonymous · UDP · No retries" else "Left plaza · Local history only"
        val updatedAt = if (hasMessage) cursor.getLong(6) else 0L
        val reachability = DialogPresence("", "", null, null, joined, self)
        presence["plaza:$plazaId"] = reachability
        rows.put(JSONObject()
          .put("id", "plaza:$plazaId").put("kind", "plaza").put("title", "#$name")
          .put("preview", preview).put("unread", cursor.getInt(3))
          .put("online", reachability.online(System.currentTimeMillis(), context)).put("queryPreview", false)
          .put("previewMessageId", cursor.getString(7) ?: JSONObject.NULL)
          .put("previewVisual", file?.optString("mime")?.let { it.startsWith("image/") || it.startsWith("video/") } == true)
          .put("previewUri", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
          .put("video", file?.optString("mime").orEmpty().startsWith("video/"))
          .put("time", if (updatedAt > 0L) format.format(Date(updatedAt)) else ""))
      }
    }
    db.rawQuery("SELECT c.conversation_id, c.kind, c.group_id, c.peer_identity_id, c.updated_at, " +
      "c.last_message_preview, c.unread_count, g.group_name, COALESCE(NULLIF(p.remark, ''), p.nickname), p.status, p.public_key, g.group_type, g.bound_lan_hint " +
      "FROM conversations c LEFT JOIN groups g ON g.group_id = c.group_id " +
      "LEFT JOIN contacts p ON p.identity_id = c.peer_identity_id " +
      "WHERE ((c.kind = 'group' AND g.group_id IS NOT NULL AND EXISTS (SELECT 1 FROM group_members mine WHERE mine.group_id = c.group_id AND mine.identity_id = ?)) OR " +
      "(c.kind = 'p2p' AND instr(':' || c.conversation_id || ':', ':' || ? || ':') > 0)) " +
      (if (conversationId != null) "AND c.conversation_id = ? " else "") +
      "ORDER BY c.updated_at DESC",
      if (conversationId == null) arrayOf(self, self) else arrayOf(self, self, conversationId)).use { cursor ->
      val format = SimpleDateFormat("HH:mm", Locale.getDefault())
      while (cursor.moveToNext()) {
        val group = cursor.getString(1) == "group"
        val groupId = cursor.getString(2)
        val peerId = cursor.getString(3).orEmpty()
        val status = cursor.getString(9)
        val peerPublicKey = cursor.getString(10).orEmpty()
        val groupType = cursor.getString(11).orEmpty()
        val boundLanHint = cursor.getString(12)
        val now = System.currentTimeMillis()
        val reachability = DialogPresence(peerId, peerPublicKey, groupType.takeIf { group }, boundLanHint, self = !group && peerId == self)
        presence[cursor.getString(0)] = reachability
        val title = if (group) cursor.getString(7).orEmpty().ifBlank { "Group" }
          else if (peerId == self) config.optString("selfNickname", "Saved messages")
          else cursor.getString(8).orEmpty().ifBlank { peerId.take(8).ifBlank { "Chat" } }
        rows.put(JSONObject().put("id", cursor.getString(0)).put("kind", cursor.getString(1))
          .put("groupId", groupId ?: JSONObject.NULL).put("title", title)
          .put("preview", cursor.getString(5) ?: "No messages").put("unread", cursor.getInt(6))
          .put("sortAt", cursor.getLong(4))
          .put("time", format.format(Date(cursor.getLong(4)))).put("warmRevision", "${cursor.getLong(4)}:${cursor.getInt(6)}")
          .put("online", reachability.online(now, context))
          .put("avatarId", if (peerId == self) config.optInt("selfAvatarId", 1) else 1)
          .put("addFriend", !group && peerId != self && status != null && status != "accepted" && status != "incoming")
          .put("selfNickname", config.optString("selfNickname", "You")).put("queryPreview", false))
      }
    }
    // Publish text, timestamp and media identity together. A row must not
    // replace its preview later merely because the Chats tab regained focus.
    val scopes = (0 until rows.length()).mapNotNull { index ->
      val row = rows.getJSONObject(index)
      if (row.optString("kind") == "plaza") null else row.getString("id") to
        row.optString("groupId").takeIf { it.isNotBlank() && it != "null" }
    }
    val previews = NativeChatSessionStore.latestPreviews(context, scopes, config.optString("selfNickname", "You"))
    val previewTime = SimpleDateFormat("HH:mm", Locale.getDefault())
    for (index in 0 until rows.length()) {
      val row = rows.getJSONObject(index)
      val preview = previews[row.optString("id")] ?: continue
      row.put("preview", preview.text)
        .put("previewMessageId", preview.messageId)
        .put("time", previewTime.format(Date(preview.createdAt)))
        .put("previewUri", preview.uri ?: JSONObject.NULL)
        .put("video", preview.video)
        .put("previewVisual", preview.visual)
    }
    return rows
  }
}
