package expo.modules.chatthread

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.lantransport.NativeIdentityKeyVault
import expo.modules.lantransport.NativeMessageCrypto

/** App identity and local installation metadata reads on NativeChatStorage. */
internal object NativeAppRepository {
  fun activeIdentityId(context: Context): String? {
    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    if (!file.isFile) return null
    return SQLiteDatabase.openDatabase(file.canonicalPath, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
        if (it.moveToFirst()) it.getString(0) else null
      }
    }
  }

  private const val MESSAGE_LIST_COLUMNS = "message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, created_at, delivery_status, is_outgoing, received_count, layout_meta"
  private const val GROUP_VIEW_BUCKETS = 16
  private fun sha256Hex(value: String): String {
    val bytes = java.security.MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    val alphabet = "0123456789abcdef"
    return buildString(bytes.size * 2) {
      bytes.forEach { byte ->
        val value = byte.toInt() and 0xff
        append(alphabet[value ushr 4]); append(alphabet[value and 0x0f])
      }
    }
  }
  private fun row(cursor: android.database.Cursor): JSONObject {
    val value = JSONObject()
    for (index in 0 until cursor.columnCount) {
      val item: Any? = when (cursor.getType(index)) {
        android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
        android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
        android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
        android.database.Cursor.FIELD_TYPE_BLOB -> android.util.Base64.encodeToString(cursor.getBlob(index), android.util.Base64.NO_WRAP)
        else -> cursor.getString(index)
      }
      value.put(cursor.getColumnName(index), item)
    }
    return value
  }

  private fun identity(cursor: android.database.Cursor) = JSONObject()
    .put("identity_id", cursor.getString(0)).put("public_key", cursor.getString(1))
    .put("enc_public_key", cursor.getString(2)).put("nickname", cursor.getString(3))
    .put("avatar_id", cursor.getInt(4)).put("created_at", cursor.getLong(5)).put("status", cursor.getString(6))

  private fun contact(cursor: android.database.Cursor) = JSONObject()
    .put("identity_id", cursor.getString(0)).put("public_key", cursor.getString(1))
    .put("enc_public_key", cursor.getString(2)).put("nickname", cursor.getString(3))
    .put("remark", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4))
    .put("status", cursor.getString(5)).put("installation_id", if (cursor.isNull(6)) JSONObject.NULL else cursor.getString(6))
    .put("last_seen_at", if (cursor.isNull(7)) JSONObject.NULL else cursor.getLong(7))
    .put("created_at", cursor.getLong(8)).put("updated_at", cursor.getLong(9))

  private fun group(cursor: android.database.Cursor) = JSONObject()
    .put("group_id", cursor.getString(0)).put("group_name", cursor.getString(1))
    .put("group_type", cursor.getString(2)).put("group_epoch", cursor.getLong(3))
    .put("group_root_public_key", cursor.getString(4))
    .put("bound_lan_hint", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
    .put("created_at", cursor.getLong(6)).put("joined_at", cursor.getLong(7))

  private fun groupMember(cursor: android.database.Cursor) = JSONObject()
    .put("group_id", cursor.getString(0)).put("identity_id", cursor.getString(1))
    .put("public_key", cursor.getString(2)).put("grant_public_key", cursor.getString(3))
    .put("enc_public_key", cursor.getString(4)).put("nickname", cursor.getString(5)).put("joined_at", cursor.getLong(6))

  /** One native query/verification boundary for inbound chat sender authorization. */
  fun inboundSenderContext(context: Context, ownerId: String, senderId: String, groupId: String?, digest: String, signature: String): String {
    require(ownerId.isNotBlank() && senderId.isNotBlank())
    val db = NativeChatSessionStore.readDatabase(context)
    val contactRow = db.rawQuery("SELECT * FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(senderId)).use { cursor ->
      if (cursor.moveToFirst()) row(cursor) else null
    }
    val memberPublicKey = if (groupId.isNullOrBlank()) null else db.rawQuery(
      "SELECT public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, senderId)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    val groupExists = groupId.isNullOrBlank() || db.rawQuery("SELECT 1 FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { it.moveToFirst() }
    val status = contactRow?.optString("status")
    val authorized = if (groupId.isNullOrBlank()) status == "accepted" else groupExists
    val publicKey = contactRow?.optString("public_key")?.takeIf { !it.isNullOrBlank() } ?: memberPublicKey.orEmpty()
    val peerBlocked = NativeChatSessionStore.isBlocked(context, ownerId, "peer", senderId)
    val groupBlocked = !groupId.isNullOrBlank() && NativeChatSessionStore.isBlocked(context, ownerId, "group", groupId)
    if (peerBlocked || groupBlocked) {
      return JSONObject().put("authorized", authorized).put("contact", contactRow ?: JSONObject.NULL)
        .put("senderPublicKey", publicKey).put("signatureInvalid", false)
        .put("peerBlocked", peerBlocked).put("groupBlocked", groupBlocked).toString()
    }
    val signatureInvalid = publicKey.isNotBlank() && digest.isNotBlank() && signature.isNotBlank() && !NativeMessageCrypto.verify(digest, signature, publicKey)
    return JSONObject().put("authorized", authorized).put("contact", contactRow ?: JSONObject.NULL)
      .put("senderPublicKey", publicKey).put("signatureInvalid", signatureInvalid)
      .put("peerBlocked", peerBlocked).put("groupBlocked", groupBlocked).toString()
  }

  private fun conversation(cursor: android.database.Cursor) = JSONObject()
    .put("conversation_id", cursor.getString(0)).put("kind", cursor.getString(1))
    .put("peer_identity_id", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2))
    .put("group_id", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3))
    .put("updated_at", cursor.getLong(4)).put("last_message_preview", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
    .put("unread_count", cursor.getInt(6))

  fun identities(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status FROM identities WHERE status = 'active' ORDER BY created_at ASC", null).use { cursor ->
      while (cursor.moveToNext()) rows.put(identity(cursor))
    }
    return rows.toString()
  }

  /**
   * Read one owner-consistent AppProvider directory snapshot.
   *
   * The expected owner is only a stale-request fence: the authoritative active
   * identity is read from SQLite inside the same read transaction as the
   * directory rows. This avoids mixing rows from different database moments
   * and prevents a stale RN identity projection from selecting another owner's
   * group roster.
   */
  fun appProviderDirectorySnapshot(context: Context, expectedIdentityId: String?): String {
    return NativeChatSessionStore.withSnapshot(context) { db ->
      val activeId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
        .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
      val activeStatus = if (activeId.isBlank()) "" else db.rawQuery(
        "SELECT status FROM identities WHERE identity_id = ? LIMIT 1", arrayOf(activeId),
      ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else "" }
      val ownerId = activeId.takeIf { activeStatus == "active" }.orEmpty()
      val expected = expectedIdentityId?.trim().orEmpty()
      check(expected.isBlank() || expected == ownerId) { "Active identity changed during directory refresh" }

      fun rows(sql: String, args: Array<String>? = null, map: (android.database.Cursor) -> JSONObject): JSONArray {
        val result = JSONArray()
        db.rawQuery(sql, args).use { cursor -> while (cursor.moveToNext()) result.put(map(cursor)) }
        return result
      }

      val identityRows = rows(
        "SELECT identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status FROM identities WHERE status = 'active' ORDER BY created_at ASC",
        map = ::identity,
      )
      val contactRows = rows(
        "SELECT identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at FROM contacts ORDER BY updated_at DESC",
        map = ::contact,
      )
      val groupRows = if (ownerId.isBlank()) JSONArray() else rows(
        "SELECT g.group_id, g.group_name, g.group_type, g.group_epoch, g.group_root_public_key, g.bound_lan_hint, g.created_at, g.joined_at FROM groups g INNER JOIN group_members m ON m.group_id = g.group_id WHERE m.identity_id = ? ORDER BY g.joined_at DESC",
        arrayOf(ownerId), ::group,
      )
      val memberRows = if (ownerId.isBlank()) JSONArray() else rows(
        "SELECT member.group_id, member.identity_id, member.public_key, member.grant_public_key, member.enc_public_key, member.nickname, member.joined_at FROM group_members AS member WHERE EXISTS (SELECT 1 FROM group_members AS own WHERE own.group_id = member.group_id AND own.identity_id = ?) ORDER BY member.joined_at ASC",
        arrayOf(ownerId), ::groupMember,
      )
      val result = JSONObject().put("identities", identityRows).put("contacts", contactRows)
        .put("groups", groupRows).put("groupMembers", memberRows)
      result.toString()
    }
  }

  /** Read AppProvider's active identity and full visible directory from one SQLite snapshot. */
  fun appProviderBootstrapSnapshot(
    context: Context,
    includeIdentityDirectory: Boolean = true,
    includeAppDirectory: Boolean = true,
  ): String {
    val db = NativeChatSessionStore.readDatabase(context)
    // Read-only connection. Android maps BEGIN to an exclusive write transaction.
    val activeId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    val activeIdentity = if (activeId.isBlank()) null else identity(context, activeId)?.let(::JSONObject)
      ?.takeIf { it.optString("status") == "active" }
    val ownerId = activeIdentity?.optString("identityId").orEmpty()
    val activity = runCatching { JSONObject(NativeActivityNoticeRepository.badgeSnapshot(context)) }
      .getOrElse {
        val unread = db.rawQuery("SELECT COALESCE(SUM(unread_count), 0) FROM conversations", null).use { cursor ->
          if (cursor.moveToFirst()) cursor.getInt(0) else 0
        }
        JSONObject().put("notices", JSONArray())
          .put("counts", JSONObject().put("contacts", 0).put("groups", 0))
          .put("chatsUnread", unread)
      }
    val identityCount = db.rawQuery("SELECT COUNT(*) FROM identities WHERE status = 'active'", null).use { cursor ->
      if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }
    val result = JSONObject()
      .put("activeIdentity", activeIdentity ?: JSONObject.NULL)
      .put("identities", if (includeIdentityDirectory) JSONArray(identities(context)) else JSONArray())
      .put("identityCount", identityCount)
      .put("contacts", if (includeAppDirectory) JSONArray(contacts(context)) else JSONArray())
      .put("groups", if (includeAppDirectory && ownerId.isNotBlank()) JSONArray(groupsForIdentity(context, ownerId)) else JSONArray())
      .put("groupMembers", if (includeAppDirectory && ownerId.isNotBlank()) JSONArray(groupMembersForIdentity(context, ownerId)) else JSONArray())
      .put("directoryOmitted", !includeAppDirectory)
      .put("activity", activity)
      .toString()
    return result
  }

  /** Directory roster projection is scoped to groups joined by the active local identity. */
  private fun groupMembersForIdentity(context: Context, identityId: String): String {
    require(identityId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT member.group_id, member.identity_id, member.public_key, member.grant_public_key, member.enc_public_key, member.nickname, member.joined_at " +
        "FROM group_members AS member WHERE EXISTS (SELECT 1 FROM group_members AS own WHERE own.group_id = member.group_id AND own.identity_id = ?) " +
        "ORDER BY member.joined_at ASC",
      arrayOf(identityId),
    ).use { cursor -> while (cursor.moveToNext()) rows.put(groupMember(cursor)) }
    return rows.toString()
  }

  fun identity(context: Context, id: String): String? {
    require(id.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status FROM identities WHERE identity_id = ? LIMIT 1", arrayOf(id)).use { cursor ->
      if (cursor.moveToFirst()) identity(cursor).toString() else null
    }
  }

  fun contacts(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at FROM contacts ORDER BY updated_at DESC", null).use { cursor ->
      while (cursor.moveToNext()) rows.put(contact(cursor))
    }
    return rows.toString()
  }

  fun contact(context: Context, id: String): String? {
    require(id.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(id)).use { cursor ->
      if (cursor.moveToFirst()) contact(cursor).toString() else null
    }
  }

  fun p2pSendTarget(context: Context, ownerId: String, peerId: String): String {
    require(ownerId.isNotBlank() && peerId.isNotBlank() && ownerId != peerId)
    val db = NativeChatSessionStore.readDatabase(context)
    val contactJson = db.rawQuery(
      "SELECT identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at FROM contacts WHERE identity_id = ? LIMIT 1",
      arrayOf(peerId),
    ).use { cursor ->
      if (!cursor.moveToFirst()) null else JSONObject()
        .put("identityId", cursor.getString(0))
        .put("publicKey", cursor.getString(1))
        .put("encPublicKey", cursor.getString(2))
        .put("nickname", cursor.getString(3))
        .put("remark", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4))
        .put("status", cursor.getString(5))
        .put("installationId", if (cursor.isNull(6)) JSONObject.NULL else cursor.getString(6))
        .put("lastSeenAt", if (cursor.isNull(7)) JSONObject.NULL else cursor.getLong(7))
        .put("createdAt", cursor.getLong(8))
        .put("updatedAt", cursor.getLong(9))
    }
    val blocked = db.rawQuery(
      "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1",
      arrayOf(ownerId, peerId),
    ).use { it.moveToFirst() }
    return JSONObject().put("contact", contactJson ?: JSONObject.NULL).put("blocked", blocked).toString()
  }

  fun groupsForIdentity(context: Context, identityId: String): String {
    require(identityId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT g.group_id, g.group_name, g.group_type, g.group_epoch, g.group_root_public_key, g.bound_lan_hint, g.created_at, g.joined_at FROM groups g INNER JOIN group_members m ON m.group_id = g.group_id WHERE m.identity_id = ? ORDER BY g.joined_at DESC", arrayOf(identityId)).use { cursor ->
      while (cursor.moveToNext()) rows.put(group(cursor))
    }
    return rows.toString()
  }

  fun groups(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT group_id, group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint, created_at, joined_at FROM groups ORDER BY joined_at DESC", null,
    ).use { cursor -> while (cursor.moveToNext()) rows.put(group(cursor)) }
    return rows.toString()
  }

  /** Compact migration preview; do not bridge entire message/file tables just to count them. */
  fun migrationMetaSummary(context: Context): String {
    val db = NativeChatSessionStore.readDatabase(context)
    fun count(sql: String): Int = db.rawQuery(sql, null).use { cursor ->
      if (cursor.moveToFirst()) cursor.getInt(0) else 0
    }
    val identities = JSONArray()
    db.rawQuery("SELECT nickname FROM identities WHERE status = 'active' ORDER BY created_at ASC LIMIT 3", null).use { cursor ->
      while (cursor.moveToNext()) identities.put(cursor.getString(0))
    }
    val plazas = JSONObject(NativePlazaRepository.migrationSummary(context))
    val completedTransfers = count("SELECT COUNT(*) FROM file_transfers WHERE status = 'completed' AND local_uri IS NOT NULL")
    val unavailableTransfers = count("SELECT COUNT(*) FROM file_transfers WHERE status != 'completed' OR local_uri IS NULL")
    val localFiles = count("SELECT COUNT(*) FROM file_announcements WHERE local_uri IS NOT NULL")
    val unavailableFiles = count("SELECT COUNT(*) FROM file_announcements WHERE local_uri IS NULL")
    return JSONObject()
      .put("identityCount", count("SELECT COUNT(*) FROM identities WHERE status = 'active'"))
      .put("contactCount", count("SELECT COUNT(*) FROM contacts"))
      .put("groupCount", count("SELECT COUNT(*) FROM groups") + plazas.optInt("plazaCount"))
      .put("messageCount", count("SELECT COUNT(*) FROM messages") + plazas.optInt("messageCount"))
      .put("attachmentCount", completedTransfers + localFiles + plazas.optInt("attachmentCount"))
      .put("unavailableAttachmentCount", unavailableTransfers + unavailableFiles)
      .put("nicknameSample", identities)
      .toString()
  }

  /** One bridge read for migration: all SQLite-backed bundle rows share one read transaction. */
  fun migrationBundleSnapshot(context: Context): String {
    return NativeChatSessionStore.withSnapshot(context) { db ->
      fun rows(sql: String): JSONArray {
        val result = JSONArray()
        db.rawQuery(sql, null).use { cursor -> while (cursor.moveToNext()) result.put(row(cursor)) }
        return result
      }
      val activeIdentityId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
        if (it.moveToFirst()) it.getString(0) else null
      }
      val snapshot = JSONObject()
        .put("identities", rows("SELECT identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status FROM identities WHERE status = 'active' ORDER BY created_at ASC"))
        .put("contacts", rows("SELECT identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at FROM contacts ORDER BY updated_at DESC"))
        .put("groups", rows("SELECT group_id, group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint, created_at, joined_at FROM groups ORDER BY created_at ASC"))
        .put("groupMembers", rows("SELECT group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at FROM group_members ORDER BY group_id ASC, joined_at ASC"))
        .put("conversations", rows("SELECT conversation_id, kind, peer_identity_id, group_id, updated_at, last_message_preview, unread_count FROM conversations ORDER BY updated_at DESC"))
        .put("messages", rows("SELECT * FROM messages ORDER BY created_at ASC"))
        .put("files", rows("SELECT file_id, file_name, file_size, file_hash, expired_at, sender_identity_id, file_ticket, local_uri, conversation_id, group_id, status, created_at, pull_host, pull_port, pull_quic_port, pull_quic_cert_fp FROM file_announcements ORDER BY created_at DESC"))
        .put("fileTransfers", rows("SELECT * FROM file_transfers ORDER BY created_at ASC"))
        .put("groupCryptoMeta", rows("SELECT group_id, committed_generation_id, group_mergle_root FROM group_crypto_meta ORDER BY group_id ASC"))
        .put("groupViewRecords", rows("SELECT group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity FROM group_view_records ORDER BY group_id ASC, member_id ASC"))
        .put("messageDeliveries", rows("SELECT message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, created_at FROM message_deliveries ORDER BY created_at ASC"))
        .put("plazaSubscriptions", rows("SELECT owner_id, plaza_id, name, nickname, joined_at, joined, unread, updated_at FROM plaza_subscriptions ORDER BY owner_id, plaza_id"))
        .put("plazaMessages", rows("SELECT owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at FROM plaza_messages ORDER BY owner_id, plaza_id, received_at, message_id"))
        .put("plazaMediaUris", rows("SELECT owner_id, plaza_id, message_id, local_uri FROM plaza_messages WHERE local_uri IS NOT NULL ORDER BY owner_id, plaza_id, message_id"))
        .put("plazaLikes", rows("SELECT owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine FROM plaza_likes ORDER BY owner_id, plaza_id, created_at, like_id"))
      if (activeIdentityId == null) snapshot.put("activeIdentityId", JSONObject.NULL) else snapshot.put("activeIdentityId", activeIdentityId)
      val secretNames = ArrayList<String>()
      val identityRows = snapshot.getJSONArray("identities")
      for (index in 0 until identityRows.length()) {
        val identity = identityRows.getJSONObject(index).optString("identity_id")
        if (identity.isNotBlank()) {
          secretNames.add("identity.private.$identity")
          secretNames.add("identity.enc.private.$identity")
        }
      }
      val groupRows = snapshot.getJSONArray("groups")
      for (index in 0 until groupRows.length()) {
        val group = groupRows.getJSONObject(index).optString("group_id")
        if (group.isNotBlank()) {
          secretNames.add("group.root.private.$group")
          secretNames.add("group.grant.private.$group")
          secretNames.add("group.grant.public.$group")
          secretNames.add("group.init.$group")
        }
      }
      val fileRows = snapshot.getJSONArray("files")
      for (index in 0 until fileRows.length()) {
        val fileId = fileRows.getJSONObject(index).optString("file_id")
        if (fileId.isNotBlank()) secretNames.add("file.content.$fileId")
      }
      require(secretNames.size <= 20_000) { "Too many migration secrets" }
      val secretValues = JSONObject()
      val vault = NativeIdentityKeyVault(context)
      vault.readMany(secretNames).forEach { (name, value) -> secretValues.put(name, value) }
      snapshot.put("secrets", secretValues)
      val result = snapshot.toString()
      result
    }
  }

  fun group(context: Context, groupId: String): String? {
    require(groupId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT group_id, group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint, created_at, joined_at FROM groups WHERE group_id = ? LIMIT 1",
      arrayOf(groupId),
    ).use { cursor -> if (cursor.moveToFirst()) group(cursor).toString() else null }
  }

  fun groupMembers(context: Context, groupId: String): String {
    require(groupId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at FROM group_members WHERE group_id = ? ORDER BY joined_at ASC",
      arrayOf(groupId),
    ).use { cursor -> while (cursor.moveToNext()) rows.put(groupMember(cursor)) }
    return rows.toString()
  }

  fun groupMemberPublicKey(context: Context, groupId: String, identityId: String): String? {
    require(groupId.isNotBlank() && identityId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1",
      arrayOf(groupId, identityId),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() } else null }
  }

  fun groupMemberGrantPublicKey(context: Context, groupId: String, identityId: String): String? {
    require(groupId.isNotBlank() && identityId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT grant_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1",
      arrayOf(groupId, identityId),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() } else null }
  }

  fun sharedGroupIds(context: Context, identityId: String, peerIdentityId: String): String {
    require(identityId.isNotBlank() && peerIdentityId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT DISTINCT a.group_id FROM group_members a JOIN group_members b ON a.group_id = b.group_id WHERE a.identity_id = ? AND b.identity_id = ? ORDER BY a.group_id",
      arrayOf(identityId, peerIdentityId),
    ).use { cursor -> while (cursor.moveToNext()) rows.put(cursor.getString(0)) }
    return rows.toString()
  }

  fun groupPeerIdentityIds(context: Context, groupId: String, identityId: String): String {
    require(groupId.isNotBlank() && identityId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT identity_id FROM group_members WHERE group_id = ? AND identity_id != ? ORDER BY identity_id",
      arrayOf(groupId, identityId),
    ).use { cursor -> while (cursor.moveToNext()) rows.put(cursor.getString(0)) }
    return rows.toString()
  }

  fun hasGroupMember(context: Context, groupId: String, identityId: String): Boolean {
    require(groupId.isNotBlank() && identityId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1",
      arrayOf(groupId, identityId),
    ).use { it.moveToFirst() }
  }

  fun groupJoinRequests(context: Context, groupId: String): String {
    require(groupId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT group_id, requester_identity_id, public_key, grant_public_key, enc_public_key, nickname, installation_id, created_at, reply_host, reply_port FROM group_join_requests WHERE group_id = ? ORDER BY created_at ASC",
      arrayOf(groupId),
    ).use { cursor ->
      while (cursor.moveToNext()) rows.put(JSONObject()
        .put("group_id", cursor.getString(0)).put("requester_identity_id", cursor.getString(1))
        .put("public_key", cursor.getString(2)).put("grant_public_key", cursor.getString(3))
        .put("enc_public_key", cursor.getString(4)).put("nickname", cursor.getString(5))
        .put("installation_id", cursor.getString(6)).put("created_at", cursor.getLong(7))
        .put("reply_host", if (cursor.isNull(8)) JSONObject.NULL else cursor.getString(8))
        .put("reply_port", if (cursor.isNull(9)) JSONObject.NULL else cursor.getInt(9)))
    }
    return rows.toString()
  }

  fun groupViewRecords(context: Context, groupId: String): String {
    require(groupId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity FROM group_view_records WHERE group_id = ? ORDER BY member_id ASC",
      arrayOf(groupId),
    ).use { cursor ->
      while (cursor.moveToNext()) rows.put(JSONObject()
        .put("group_id", cursor.getString(0)).put("member_id", cursor.getString(1)).put("status", cursor.getString(2))
        .put("grant_chain_digest", cursor.getString(3)).put("grant_chain_json", cursor.getString(4))
        .put("leave_tombstone_fp", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
        .put("event_time", cursor.getLong(6)).put("signature", cursor.getString(7)).put("signer_identity", cursor.getString(8)))
    }
    return rows.toString()
  }

  fun memberGrantChain(context: Context, groupId: String, memberId: String): String? {
    require(groupId.isNotBlank() && memberId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1",
      arrayOf(groupId, memberId),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
  }

  fun groupViewRecordStatus(context: Context, groupId: String, memberId: String): String? {
    require(groupId.isNotBlank() && memberId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT status FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1",
      arrayOf(groupId, memberId),
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
  }

  fun groupViewBucketRoots(context: Context, groupId: String): String {
    require(groupId.isNotBlank())
    val buckets = Array(GROUP_VIEW_BUCKETS) { mutableListOf<Pair<String, String>>() }
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT member_id, status, grant_chain_digest, leave_tombstone_fp, event_time FROM group_view_records WHERE group_id = ? ORDER BY member_id ASC",
      arrayOf(groupId),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val member = cursor.getString(0)
        val bucket = sha256Hex(member).substring(0, 4).toInt(16) % GROUP_VIEW_BUCKETS
        val canonical = listOf(member, cursor.getString(1), cursor.getString(2), if (cursor.isNull(3)) "" else cursor.getString(3), cursor.getLong(4).toString()).joinToString("|")
        buckets[bucket].add(member to canonical)
      }
    }
    val roots = buckets.map { bucket -> sha256Hex(bucket.sortedBy { it.first }.joinToString("\n") { it.second }) }
    return JSONArray(roots).toString()
  }

  fun groupViewRoot(context: Context, groupId: String): String {
    val roots = JSONArray(groupViewBucketRoots(context, groupId))
    return sha256Hex((0 until roots.length()).joinToString("|") { roots.getString(it) })
  }

  fun groupViewRoot(db: SQLiteDatabase, groupId: String): String {
    require(groupId.isNotBlank())
    val buckets = Array(GROUP_VIEW_BUCKETS) { mutableListOf<Pair<String, String>>() }
    db.rawQuery(
      "SELECT member_id, status, grant_chain_digest, leave_tombstone_fp, event_time FROM group_view_records WHERE group_id = ? ORDER BY member_id ASC",
      arrayOf(groupId),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val member = cursor.getString(0)
        val bucket = sha256Hex(member).substring(0, 4).toInt(16) % GROUP_VIEW_BUCKETS
        val canonical = listOf(member, cursor.getString(1), cursor.getString(2), if (cursor.isNull(3)) "" else cursor.getString(3), cursor.getLong(4).toString()).joinToString("|")
        buckets[bucket].add(member to canonical)
      }
    }
    val roots = buckets.map { bucket -> sha256Hex(bucket.sortedBy { it.first }.joinToString("\n") { it.second }) }
    return sha256Hex(roots.joinToString("|"))
  }

  fun openPendingLanActions(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at FROM pending_lan_actions WHERE acked_at IS NULL ORDER BY created_at ASC", null,
    ).use { cursor ->
      while (cursor.moveToNext()) rows.put(JSONObject()
        .put("id", cursor.getString(0)).put("kind", cursor.getString(1)).put("peer_identity_id", cursor.getString(2))
        .put("group_id", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3)).put("payload_json", cursor.getString(4))
        .put("created_at", cursor.getLong(5)).put("last_attempt_at", if (cursor.isNull(6)) JSONObject.NULL else cursor.getLong(6)))
    }
    return rows.toString()
  }

  fun flushablePendingLanActions(context: Context, now: Long, cooldown: Long, friendTtl: Long, joinTtl: Long): String {
    require(now > 0 && cooldown >= 0 && friendTtl > 0 && joinTtl > 0)
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at FROM pending_lan_actions WHERE acked_at IS NULL AND (last_attempt_at IS NULL OR last_attempt_at <= ?) AND (kind != 'friend_request' OR created_at >= ?) AND (kind != 'group_join_request' OR created_at >= ?) ORDER BY created_at ASC",
      arrayOf((now - cooldown).toString(), (now - friendTtl).toString(), (now - joinTtl).toString()),
    ).use { cursor ->
      while (cursor.moveToNext()) rows.put(JSONObject()
        .put("id", cursor.getString(0)).put("kind", cursor.getString(1)).put("peer_identity_id", cursor.getString(2))
        .put("group_id", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3)).put("payload_json", cursor.getString(4))
        .put("created_at", cursor.getLong(5)).put("last_attempt_at", if (cursor.isNull(6)) JSONObject.NULL else cursor.getLong(6)))
    }
    return rows.toString()
  }

  fun pendingLanActionCreatedAt(context: Context, kind: String, targetId: String, group: Boolean, newest: Boolean): Long? {
    require(kind.isNotBlank() && targetId.isNotBlank())
    val column = if (group) "group_id" else "peer_identity_id"
    val order = if (newest) "DESC" else "ASC"
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT created_at FROM pending_lan_actions WHERE kind = ? AND $column = ? AND acked_at IS NULL ORDER BY created_at $order LIMIT 1",
      arrayOf(kind, targetId),
    ).use { if (it.moveToFirst()) it.getLong(0) else null }
  }

  fun hasAnyGroupJoinRequest(context: Context, groupId: String): Boolean {
    require(groupId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT 1 FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? LIMIT 1",
      arrayOf(groupId),
    ).use { it.moveToFirst() }
  }

  fun conversations(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT conversation_id, kind, peer_identity_id, group_id, updated_at, last_message_preview, unread_count FROM conversations ORDER BY updated_at DESC", null,
    ).use { cursor -> while (cursor.moveToNext()) rows.put(conversation(cursor)) }
    return rows.toString()
  }

  fun conversation(context: Context, id: String): String? {
    require(id.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT conversation_id, kind, peer_identity_id, group_id, updated_at, last_message_preview, unread_count FROM conversations WHERE conversation_id = ? LIMIT 1", arrayOf(id),
    ).use { cursor -> if (cursor.moveToFirst()) conversation(cursor).toString() else null }
  }

  fun hasRelationStub(context: Context, stubHash: String): Boolean {
    require(stubHash.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT 1 FROM relation_stubs WHERE stub_hash = ? LIMIT 1", arrayOf(stubHash),
    ).use { it.moveToFirst() }
  }

  fun message(context: Context, id: String): String? {
    require(id.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT * FROM messages WHERE message_id = ? LIMIT 1", arrayOf(id)).use { cursor -> if (cursor.moveToFirst()) row(cursor).toString() else null }
  }

  /** One bounded read for the inbound idempotency branch; avoids a second JS/native hop for file state. */
  fun inboundDuplicateState(context: Context, id: String): String? {
    require(id.isNotBlank())
    val sql = """SELECT m.*, ft.status AS duplicate_file_transfer_status
      FROM messages m LEFT JOIN file_transfers ft ON ft.message_id = m.message_id
      WHERE m.message_id = ? LIMIT 1""".trimIndent()
    return NativeChatSessionStore.readDatabase(context).rawQuery(sql, arrayOf(id)).use { cursor ->
      if (!cursor.moveToFirst()) return@use null
      val transferColumn = cursor.getColumnIndex("duplicate_file_transfer_status")
      JSONObject()
        .put("message", row(cursor))
        .put("fileTransferStatus", if (transferColumn < 0 || cursor.isNull(transferColumn)) JSONObject.NULL else cursor.getString(transferColumn))
        .toString()
    }
  }

  fun pendingOutgoingMessages(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT * FROM messages WHERE is_outgoing = 1 AND delivery_status = 'pending' AND COALESCE(ciphertext, '') != '' ORDER BY created_at ASC", null).use { cursor ->
      while (cursor.moveToNext()) rows.put(row(cursor))
    }
    return rows.toString()
  }

  fun allMessages(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT * FROM messages ORDER BY created_at ASC", null).use { cursor ->
      while (cursor.moveToNext()) rows.put(row(cursor))
    }
    return rows.toString()
  }

  /** Check takeover conflicts in SQLite without copying the target history over the JS bridge. */
  fun migrationHistoryConflicts(
    context: Context,
    messageIdsJson: String,
    groupIdsJson: String,
    plazaSubscriptionsJson: String,
    plazaMessagesJson: String,
  ): String {
    val db = NativeChatSessionStore.readDatabase(context)
    db.execSQL("CREATE TEMP TABLE IF NOT EXISTS __migration_scope (kind INTEGER NOT NULL, a TEXT NOT NULL, b TEXT NOT NULL DEFAULT '', c TEXT NOT NULL DEFAULT '', PRIMARY KEY(kind, a, b, c))")
    db.execSQL("DELETE FROM temp.__migration_scope")
    val insert = db.compileStatement("INSERT OR IGNORE INTO temp.__migration_scope(kind, a, b, c) VALUES (?, ?, ?, ?)")
    fun addIds(kind: Int, raw: String) {
      val values = JSONArray(raw)
      require(values.length() <= 200_000)
      for (index in 0 until values.length()) {
        insert.clearBindings(); insert.bindLong(1, kind.toLong()); insert.bindString(2, values.getString(index)); insert.bindString(3, ""); insert.bindString(4, ""); insert.executeInsert()
      }
    }
    fun addPairs(kind: Int, raw: String, triples: Boolean) {
      val values = JSONArray(raw)
      require(values.length() <= 200_000)
      for (index in 0 until values.length()) {
        val tuple = values.getJSONArray(index)
        require(tuple.length() == if (triples) 3 else 2)
        insert.clearBindings(); insert.bindLong(1, kind.toLong()); insert.bindString(2, tuple.getString(0)); insert.bindString(3, tuple.getString(1)); insert.bindString(4, if (triples) tuple.getString(2) else ""); insert.executeInsert()
      }
    }
    try {
      addIds(1, messageIdsJson)
      addIds(2, groupIdsJson)
      addPairs(3, plazaSubscriptionsJson, false)
      addPairs(4, plazaMessagesJson, true)
      val conflicts = JSONObject()
        .put("messages", db.rawQuery("SELECT 1 FROM messages t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind = 1 AND s.a = t.message_id) LIMIT 1", null).use { it.moveToFirst() })
        .put("groups", db.rawQuery("SELECT 1 FROM groups t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind = 2 AND s.a = t.group_id) LIMIT 1", null).use { it.moveToFirst() })
        .put("plazaSubscriptions", db.rawQuery("SELECT 1 FROM plaza_subscriptions t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind = 3 AND s.a = t.owner_id AND s.b = t.plaza_id) LIMIT 1", null).use { it.moveToFirst() })
        .put("plazaMessages", db.rawQuery("SELECT 1 FROM plaza_messages t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind = 4 AND s.a = t.owner_id AND s.b = t.plaza_id AND s.c = t.message_id) LIMIT 1", null).use { it.moveToFirst() })
      return conflicts.toString()
    } finally {
      db.execSQL("DELETE FROM temp.__migration_scope")
      insert.close()
    }
  }

  fun migrationGroupCryptoMeta(context: Context): String = queryRows(context,
    "SELECT group_id, committed_generation_id, group_mergle_root FROM group_crypto_meta ORDER BY group_id ASC")

  fun groupCryptoMeta(context: Context, groupId: String): String? {
    require(groupId.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery(
      "SELECT committed_generation_id, held_generation_id, group_mergle_root FROM group_crypto_meta WHERE group_id = ? LIMIT 1",
      arrayOf(groupId),
    ).use { cursor -> if (!cursor.moveToFirst()) null else JSONObject()
      .put("committed_generation_id", cursor.getString(0))
      .put("held_generation_id", if (cursor.isNull(1)) JSONObject.NULL else cursor.getString(1))
      .put("group_mergle_root", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2)).toString() }
  }

  fun migrationGroupViewRecords(context: Context): String = queryRows(context,
    "SELECT group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity FROM group_view_records ORDER BY group_id ASC, member_id ASC")

  fun migrationMessageDeliveries(context: Context): String = queryRows(context,
    "SELECT message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, created_at FROM message_deliveries ORDER BY created_at ASC")

  internal fun queryRows(context: Context, sql: String): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery(sql, null).use { cursor -> while (cursor.moveToNext()) rows.put(row(cursor)) }
    return rows.toString()
  }

  private fun messageScope(scope: String): String {
    require(scope == "conversation_id" || scope == "group_id")
    return scope
  }

  fun messages(context: Context, scope: String, scopeId: String): String {
    val column = messageScope(scope)
    require(scopeId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT $MESSAGE_LIST_COLUMNS FROM messages WHERE $column = ? ORDER BY order_id ASC", arrayOf(scopeId)).use { cursor ->
      while (cursor.moveToNext()) rows.put(row(cursor))
    }
    return rows.toString()
  }

  fun recentMessages(context: Context, scope: String, scopeId: String, limit: Int): String {
    val column = messageScope(scope)
    require(scopeId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT $MESSAGE_LIST_COLUMNS FROM messages WHERE $column = ? ORDER BY order_id DESC LIMIT ?", arrayOf(scopeId, limit.toString())).use { cursor ->
      while (cursor.moveToNext()) rows.put(row(cursor))
    }
    val ordered = JSONArray()
    for (index in rows.length() - 1 downTo 0) ordered.put(rows.getJSONObject(index))
    return ordered.toString()
  }

  fun recentMessageSyncToken(context: Context, scope: String, scopeId: String, limit: Int): String {
    val column = messageScope(scope)
    require(scopeId.isNotBlank())
    val parts = mutableListOf<String>()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT message_id, order_id, delivery_status, received_count FROM messages WHERE $column = ? ORDER BY order_id DESC LIMIT ?", arrayOf(scopeId, limit.toString())).use { cursor ->
      while (cursor.moveToNext()) parts.add("${cursor.getString(0)}:${cursor.getString(1)}:${cursor.getString(2)}:${if (cursor.isNull(3)) 0 else cursor.getInt(3)}")
    }
    return parts.joinToString("|")
  }

  fun messagesBefore(context: Context, scope: String, scopeId: String, beforeOrderId: String, limit: Int): String {
    val column = messageScope(scope)
    require(scopeId.isNotBlank() && beforeOrderId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT $MESSAGE_LIST_COLUMNS FROM messages WHERE $column = ? AND order_id < ? ORDER BY order_id DESC LIMIT ?", arrayOf(scopeId, beforeOrderId, limit.toString())).use { cursor ->
      while (cursor.moveToNext()) rows.put(row(cursor))
    }
    val ordered = JSONArray()
    for (index in rows.length() - 1 downTo 0) ordered.put(rows.getJSONObject(index))
    return ordered.toString()
  }

  fun messagesAfter(context: Context, scope: String, scopeId: String, afterOrderId: String, limit: Int): String {
    val column = messageScope(scope)
    require(scopeId.isNotBlank() && afterOrderId.isNotBlank())
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT $MESSAGE_LIST_COLUMNS FROM messages WHERE $column = ? AND order_id > ? ORDER BY order_id ASC LIMIT ?", arrayOf(scopeId, afterOrderId, limit.toString())).use { cursor ->
      while (cursor.moveToNext()) rows.put(row(cursor))
    }
    return rows.toString()
  }

  private fun matchingMessages(db: android.database.sqlite.SQLiteDatabase, sql: String, args: Array<String>?,
    term: String, limit: Int, offset: Int = 0): String {
    val rows = JSONArray()
    if (limit <= 0) return rows.toString()
    var skipped = 0
    db.rawQuery(sql, args).use { cursor ->
      val plain = cursor.getColumnIndexOrThrow("plaintext")
      val type = cursor.getColumnIndexOrThrow("message_type")
      while (cursor.moveToNext()) {
        if (!NativeJsonText.chatText(cursor.getString(plain), cursor.getString(type)).contains(term, ignoreCase = true)) continue
        if (skipped++ < offset.coerceAtLeast(0)) continue
        rows.put(row(cursor))
        if (rows.length() >= limit) break
      }
    }
    return rows.toString()
  }

  fun searchMessages(context: Context, query: String, limit: Int): String {
    val term = query.trim()
    if (term.isEmpty()) return "[]"
    return matchingMessages(NativeChatSessionStore.readDatabase(context),
      "SELECT $MESSAGE_LIST_COLUMNS FROM messages WHERE message_type IN ('text', 'file') ORDER BY created_at DESC",
      null, term, limit.coerceIn(1, 1000))
  }

  fun searchConversationMessages(context: Context, ownerIdentityId: String, conversationId: String, query: String, limit: Int, offset: Int): String {
    val term = query.trim()
    if (term.isEmpty() || ownerIdentityId.isBlank() || conversationId.isBlank()) return "[]"
    val db = NativeChatSessionStore.readDatabase(context)
    val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else "" }
    val identityExists = db.rawQuery(
      "SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(activeOwner),
    ).use { it.moveToFirst() }
    val scope = db.rawQuery("SELECT kind, group_id FROM conversations WHERE conversation_id = ? LIMIT 1", arrayOf(conversationId)).use { cursor ->
      if (!cursor.moveToFirst()) return "[]"
      val kind = cursor.getString(0).orEmpty()
      val groupId = if (cursor.isNull(1)) null else cursor.getString(1)
      val isMember = kind == "group" && groupId?.let { NativeIdentityScope.isGroupMember(db, activeOwner, it) } == true
      NativeChatSearchScope.resolve(ownerIdentityId, activeOwner, identityExists, conversationId, kind, groupId, isMember)
        ?.let { it.column to it.id }
    }
    if (scope == null) return "[]"
    return matchingMessages(db,
      "SELECT $MESSAGE_LIST_COLUMNS FROM messages WHERE ${scope.first} = ? AND message_type IN ('text', 'file') ORDER BY order_id DESC, message_id DESC",
      arrayOf(scope.second), term, limit.coerceIn(1, 101), offset)
  }

  /** Compatibility bridge; owner resolution still happens natively for older callers. */
  fun searchConversationMessages(context: Context, conversationId: String, query: String, limit: Int, offset: Int): String =
    searchConversationMessages(context, activeIdentityId(context).orEmpty(), conversationId, query, limit, offset)

  fun draft(context: Context, key: String): String? {
    require(key.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT body FROM drafts WHERE draft_key = ? LIMIT 1", arrayOf(key)).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
  }

  fun groupMembers(context: Context): String {
    val rows = JSONArray()
    NativeChatSessionStore.readDatabase(context).rawQuery("SELECT group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at FROM group_members ORDER BY joined_at ASC", null).use { cursor ->
      while (cursor.moveToNext()) rows.put(groupMember(cursor))
    }
    return rows.toString()
  }

  fun appInstance(context: Context): String? {
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT installation_id, instance_name, current_lan_session_id, current_ip, app_version FROM app_instance LIMIT 1", null).use { cursor ->
      if (!cursor.moveToFirst()) return@use null
      JSONObject().put("installation_id", cursor.getString(0)).put("instance_name", cursor.getString(1))
        .put("current_lan_session_id", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2))
        .put("current_ip", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3)).put("app_version", cursor.getString(4)).toString()
    }
  }

  fun setting(context: Context, key: String): String? {
    require(key.isNotBlank())
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT value FROM settings WHERE key = ? LIMIT 1", arrayOf(key)).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
  }

  fun totalUnreadConversations(context: Context): Int {
    return NativeChatSessionStore.readDatabase(context).rawQuery("SELECT COALESCE(SUM(unread_count), 0) FROM conversations", null).use { cursor ->
      cursor.moveToFirst(); cursor.getInt(0)
    }
  }
}
