package expo.modules.chatthread

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.lantransport.NativeDiscoverySnapshot

/** Public profile data and scoped message queries, read only on NativeChatStorage. */
internal object NativeProfileRepository {
  fun profile(context: Context, config: JSONObject, peerOverride: String?): JSONObject {
    val db = NativeChatSessionStore.readDatabase(context)
    val groupId = config.optString("groupId").takeIf { it.isNotBlank() && it != "null" }
    val group = config.optBoolean("groupMode") && groupId != null && peerOverride == null
    val peerId = peerOverride ?: if (!group) db.rawQuery(
      "SELECT peer_identity_id FROM conversations WHERE conversation_id = ? LIMIT 1",
      arrayOf(config.optString("conversationId")),
    ).use { if (it.moveToFirst()) it.getString(0) else "" } else ""
    val parsedPeer = config.optString("conversationId").removePrefix("p2p:").split(":")
      .firstOrNull { it.isNotBlank() && it != config.optString("selfIdentityId") }.orEmpty()
    val id = if (group) groupId!! else peerId?.takeIf { it.isNotBlank() } ?: parsedPeer
    val result = JSONObject().put("id", id).put("group", group)
      .put("selfId", config.optString("selfIdentityId"))
      .put("name", config.optString("title", if (group) "Group" else id.take(8)))
      .put("conversationId", if (group) "group:$id" else {
        val pair = listOf(config.optString("selfIdentityId"), id).sorted()
        "p2p:${pair[0]}:${pair[1]}"
      })
    if (group) {
      NativeDiscoverySnapshot.groupJson(id)?.let { raw ->
        val hint = JSONObject(raw)
        result.put("name", hint.optString("groupName", result.optString("name")))
          .put("type", hint.optString("groupType")).put("groupEpoch", hint.optInt("groupEpoch"))
          .put("host", hint.optString("host")).put("port", hint.optInt("port"))
      }
      db.rawQuery("SELECT group_name, group_type, group_root_public_key, bound_lan_hint, group_epoch FROM groups g WHERE group_id = ? AND EXISTS (SELECT 1 FROM group_members mine WHERE mine.group_id = g.group_id AND mine.identity_id = ?) LIMIT 1",
        arrayOf(id, config.optString("selfIdentityId"))).use {
        if (it.moveToFirst()) result.put("name", it.getString(0)).put("type", it.getString(1))
          .put("publicKey", it.getString(2)).put("boundLanHint", it.getString(3)).put("groupEpoch", it.getInt(4)).put("joined", true)
      }
      if (result.optBoolean("joined")) db.rawQuery("SELECT nickname FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1",
        arrayOf(id, config.optString("selfIdentityId"))).use {
        if (it.moveToFirst()) result.put("myGroupNickname", it.getString(0))
      }
      val members = JSONArray()
      if (result.optBoolean("joined")) db.rawQuery("SELECT identity_id, nickname, public_key, grant_public_key FROM group_members WHERE group_id = ? ORDER BY joined_at",
        arrayOf(id)).use {
        while (it.moveToNext()) members.put(JSONObject().put("id", it.getString(0))
          .put("name", it.getString(1)).put("publicKey", it.getString(2)).put("grantPublicKey", it.getString(3)))
      }
      result.put("members", members)
      db.rawQuery("SELECT MIN(created_at) FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? AND acked_at IS NULL", arrayOf(id)).use {
        if (it.moveToFirst() && !it.isNull(0)) result.put("requestAt", it.getLong(0))
      }
    } else {
      NativeDiscoverySnapshot.peerJson(id)?.let { raw ->
        val hint = JSONObject(raw)
        result.put("name", hint.optString("nickname", result.optString("name")))
          .put("shareNickname", hint.optString("nickname")).put("publicKey", hint.optString("publicKey"))
          .put("host", hint.optString("host")).put("port", hint.optInt("port")).put("quicPort", hint.optInt("quicPort"))
      }
      db.rawQuery("SELECT COALESCE(NULLIF(remark, ''), nickname), public_key, enc_public_key, status, nickname, updated_at FROM contacts WHERE identity_id = ? LIMIT 1",
        arrayOf(id)).use {
        if (it.moveToFirst()) result.put("name", it.getString(0)).put("publicKey", it.getString(1))
          .put("encPublicKey", it.getString(2)).put("status", it.getString(3)).put("shareNickname", it.getString(4)).put("requestAt", it.getLong(5)).put("hasContact", true)
      }
      if (result.optString("status") == "requested") db.rawQuery(
        "SELECT MIN(created_at) FROM pending_lan_actions WHERE kind = 'friend_request' AND peer_identity_id = ? AND acked_at IS NULL", arrayOf(id)).use {
        if (it.moveToFirst() && !it.isNull(0)) result.put("requestAt", it.getLong(0))
      }
      if (id == config.optString("selfIdentityId")) {
        result.put("name", config.optString("selfNickname", "Me")).put("shareNickname", config.optString("selfNickname", "Me")).put("avatarId", config.optInt("selfAvatarId", 1))
        db.rawQuery("SELECT public_key, enc_public_key FROM identities WHERE identity_id = ? LIMIT 1", arrayOf(id)).use {
          if (it.moveToFirst()) result.put("publicKey", it.getString(0)).put("encPublicKey", it.getString(1))
        }
      } else if (result.optString("publicKey").isBlank()) {
        db.rawQuery("SELECT nickname, public_key, enc_public_key FROM group_members m WHERE identity_id = ? AND EXISTS (SELECT 1 FROM group_members mine WHERE mine.group_id = m.group_id AND mine.identity_id = ?) LIMIT 1", arrayOf(id, config.optString("selfIdentityId"))).use {
          if (it.moveToFirst()) result.put("name", it.getString(0)).put("publicKey", it.getString(1)).put("encPublicKey", it.getString(2))
        }
      }
      val shared = JSONArray()
      db.rawQuery("SELECT g.group_id, g.group_name FROM groups g JOIN group_members m ON m.group_id = g.group_id WHERE m.identity_id = ? AND EXISTS (SELECT 1 FROM group_members mine WHERE mine.group_id = g.group_id AND mine.identity_id = ?) ORDER BY g.group_name",
        arrayOf(id, config.optString("selfIdentityId"))).use {
        while (it.moveToNext()) shared.put(JSONObject().put("id", it.getString(0)).put("name", it.getString(1)))
      }
      result.put("sharedGroups", shared)
    }
    val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ? LIMIT 1",
      arrayOf(config.optString("selfIdentityId"), if (group) "group" else "peer", id)).use { it.moveToFirst() }
    return result.put("blocked", blocked)
  }

  fun relations(context: Context, profile: JSONObject, category: String): List<JSONObject> {
    val db = NativeChatSessionStore.readDatabase(context)
    val rows = ArrayList<JSONObject>()
    if (category == "members" && !NativeIdentityScope.isGroupMember(db, profile.optString("selfId"), profile.optString("id"))) return emptyList()
    if (category == "members") db.rawQuery("SELECT identity_id, nickname, public_key, grant_public_key FROM group_members WHERE group_id = ? ORDER BY joined_at", arrayOf(profile.optString("id"))).use {
      while (it.moveToNext()) rows.add(JSONObject().put("id", it.getString(0)).put("name", it.getString(1)).put("publicKey", it.getString(2)).put("grantPublicKey", it.getString(3)))
    } else db.rawQuery("SELECT g.group_id, g.group_name, g.group_type, g.bound_lan_hint FROM groups g JOIN group_members m ON m.group_id = g.group_id WHERE m.identity_id = ? AND EXISTS (SELECT 1 FROM group_members mine WHERE mine.group_id = g.group_id AND mine.identity_id = ?) ORDER BY g.group_name", arrayOf(profile.optString("id"), profile.optString("selfId"))).use {
      while (it.moveToNext()) rows.add(JSONObject().put("id", it.getString(0)).put("name", it.getString(1))
        .put("type", it.getString(2)).put("boundLanHint", it.getString(3)))
    }
    return rows
  }

  fun content(context: Context, profile: JSONObject, category: String, query: String = ""): List<JSONObject> {
    val db = NativeChatSessionStore.readDatabase(context)
    val group = profile.optBoolean("group")
    if (group && !NativeIdentityScope.isGroupMember(db, profile.optString("selfId"), profile.optString("id"))) return emptyList()
    val scope = if (group) "group_id" else "conversation_id"
    val target = if (group) profile.optString("id") else profile.optString("conversationId")
    val args = mutableListOf(target)
    var where = "$scope = ?"
    if (category != "search") where += " AND message_type = 'file'"
    if (category == "search") {
      where += " AND plaintext LIKE ? ESCAPE '\\'"
      args += "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
    }
    val result = ArrayList<JSONObject>()
    db.rawQuery("SELECT message_id, plaintext, created_at FROM messages WHERE $where ORDER BY order_id DESC LIMIT 500",
      args.toTypedArray()).use { cursor ->
      while (cursor.moveToNext()) {
        val id = cursor.getString(0)
        val plain = cursor.getString(1).orEmpty()
        val file = runCatching { JSONObject(plain) }.getOrNull()?.takeIf { it.has("fileId") }
        val mime = file?.optString("mime").orEmpty()
        if (category == "photos" && !mime.startsWith("image/")) continue
        if (category == "media" && !mime.startsWith("image/") && !mime.startsWith("video/")) continue
        if (category == "files" && (mime.startsWith("image/") || mime.startsWith("video/"))) continue
        val row = JSONObject().put("id", id).put("mime", mime).put("createdAt", cursor.getLong(2))
        val text = if (file != null) file.optString("fileName", "File") else if (plain.startsWith("qc:chat_reply:")) {
          runCatching { JSONObject(plain.removePrefix("qc:chat_reply:")).optString("text") }.getOrDefault(plain)
        } else plain
        row.put("text", text)
        if (file != null) row.put("fileId", file.optString("fileId"))
        result.add(row)
      }
    }
    val transfers = NativeChatSessionStore.loadTransfers(db, result.flatMap { listOf(it.optString("id"), it.optString("fileId")) }.filter { it.isNotBlank() }, completedOnly = true)
    result.forEach { row ->
      listOfNotNull(transfers[row.optString("id")], transfers[row.optString("fileId")])
        .maxByOrNull { it.updatedAt }?.uri?.let { row.put("uri", it) }
    }
    return result
  }
}
