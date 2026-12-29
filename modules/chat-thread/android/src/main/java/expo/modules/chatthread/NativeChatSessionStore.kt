package expo.modules.chatthread

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Log
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.NativeLanTransportDispatch
import expo.modules.lantransport.NativeChannelAvailability

/**
 * Android's chat renderer reads its first message window from the same SQLite
 * file as Expo SQLite. The JS route still owns protocol actions, while no
 * message array needs to cross the React Native bridge for first paint.
 */
internal object NativeChatSessionStore {
  private const val TAG = "LLCHAT_SESSION"
  private const val REPLY_PREFIX = "qc:chat_reply:"
  private val mediaPreviewUris = ConcurrentHashMap<String, String>()
  // Accessed only on the serialized storage worker. Bound retained plaintext
  // and invalidate it when the database is replaced.
  private val payloadCache = object : LinkedHashMap<String, JSONObject?>(128, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject?>?): Boolean = size > 512
  }
  private data class MessageRenderKey(
    val id: String, val type: String, val sender: String, val plaintext: String, val createdAt: Long,
    val status: String, val mine: Boolean, val received: Int, val group: Boolean,
    val senderName: String?, val selfName: String, val selfId: String, val selfAvatar: Int,
    val transfer: Transfer?, val previewUri: String?, val locale: String, val zone: String,
  )
  private data class CachedMessage(val key: MessageRenderKey, val prototype: ChatThreadMessage)
  private val messageCache = object : LinkedHashMap<String, CachedMessage>(128, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMessage>?): Boolean = size > 1024
  }

  // RecyclerView and sender grouping mutate their rows. Cached prototypes
  // never leave storage, and each consumer receives an independent copy.
  private fun ChatThreadMessage.copyForDisplay() = ChatThreadMessage().also { out ->
    out.createdAtMs = createdAtMs; out.senderHeaderVisible = senderHeaderVisible
    out.mediaAlbum = mediaAlbum
    out.messageMetaVisible = messageMetaVisible; out.continuesPreviousSenderRun = continuesPreviousSenderRun
    out.continuesNextSenderRun = continuesNextSenderRun
    out.id = id; out.sourceMessageId = sourceMessageId; out.text = text; out.mine = mine; out.kind = kind
    out.sender = sender; out.senderIdentityId = senderIdentityId; out.time = time; out.status = status
    out.quoteSender = quoteSender; out.quotePreview = quotePreview; out.quoteTime = quoteTime; out.quoteMessageId = quoteMessageId
    out.fileName = fileName; out.fileGlyph = fileGlyph; out.animateEnter = animateEnter
    out.showAvatar = showAvatar; out.avatarLabel = avatarLabel; out.avatarId = avatarId
    out.imageUri = imageUri; out.mediaFileId = mediaFileId; out.mediaWidth = mediaWidth; out.mediaHeight = mediaHeight
    out.fileUri = fileUri; out.fileSubtitle = fileSubtitle; out.fileProgress = fileProgress
    out.fileMime = fileMime; out.mediaKind = mediaKind; out.videoPosterUri = videoPosterUri
  }

  private fun displayTime(timestamp: Long): String = MessageDateLabel.format(timestamp)

  private fun parsedPayload(value: String): JSONObject? {
    if (value.length > 16_384) return runCatching { JSONObject(value) }.getOrNull()
    if (payloadCache.containsKey(value)) return payloadCache[value]
    return runCatching { JSONObject(value) }.getOrNull().also { payloadCache[value] = it }
  }
  private data class WarmOpeningSnapshot(
    val snapshot: Snapshot,
    val dataVersion: String,
    val windowSize: Int,
  )
  // Both warming and opening run on NativeChatStorage. Bound retained history
  // even when the directory is large and prewarming eventually visits every row.
  private val warmOpeningSnapshots = object : LinkedHashMap<String, WarmOpeningSnapshot>(32, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WarmOpeningSnapshot>?) = size > 32
  }
  private val previewRevision = java.util.concurrent.atomic.AtomicLong()
  private val foregroundConversationLock = Any()
  @Volatile private var foregroundConversationOwner = ""
  @Volatile private var foregroundConversationId = ""
  private val sessionExecutor = NativeChatWorkQueue()
  // Owned only by NativeChatStorage. File identity detects a restored/replaced
  // database without reopening for every ACK or attachment progress update.
  private var database: SQLiteDatabase? = null
  private var databaseIdentity: String? = null
  private var connectionGeneration = 0L

  /** Visible native Chat is the Android unread source of truth. */
  fun setForegroundConversation(ownerIdentityId: String?, conversationId: String?) {
    synchronized(foregroundConversationLock) {
      foregroundConversationOwner = ownerIdentityId?.trim().orEmpty()
      foregroundConversationId = conversationId?.trim().orEmpty()
    }
  }

  fun isConversationForegroundActive(ownerIdentityId: String, conversationId: String): Boolean =
    synchronized(foregroundConversationLock) {
      foregroundConversationOwner == ownerIdentityId.trim() &&
        foregroundConversationId == conversationId.trim() &&
        foregroundConversationId.isNotBlank()
    }


  /** Dedicated WAL connection for Android transactions that require a write-capable handle.
   * Callers must end the transaction and close this handle.
   */
  internal fun openSnapshotDatabase(context: Context): SQLiteDatabase {
    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper())
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database is not ready" }
    return SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
  }

  internal fun <T> withSnapshot(context: Context, block: (SQLiteDatabase) -> T): T {
    val db = openSnapshotDatabase(context)
    try {
      db.beginTransactionNonExclusive()
      try {
        val result = block(db)
        db.setTransactionSuccessful()
        return result
      } finally {
        db.endTransaction()
      }
    } finally {
      db.close()
    }
  }

  internal fun readDatabase(context: Context): SQLiteDatabase {
    check(android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
      "Chat storage must not run on the UI thread"
    }
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database is not ready" }
    val stat = android.system.Os.stat(file.canonicalPath)
    val identity = "${file.canonicalPath}:${stat.st_dev}:${stat.st_ino}"
    database?.takeIf { it.isOpen && databaseIdentity == identity }?.let { return it }
    database?.close()
    database = null
    databaseIdentity = null
    warmOpeningSnapshots.clear()
    payloadCache.clear()
    MessageDateLabel.clear()
    messageCache.clear()
    return SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).also {
      database = it
      connectionGeneration++
      databaseIdentity = identity
    }
  }

  internal fun groupPresenceSummary(context: Context, groupId: String, selfId: String): Pair<Int, Int> {
    val db = readDatabase(context)
    val channelOnline = db.rawQuery("SELECT group_type, bound_lan_hint FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
      it.moveToFirst() && NativeChannelAvailability.groupOnline(context, it.getString(0).orEmpty(), it.getString(1))
    }
    data class ContactPresence(val id: String, val publicKey: String, val nickname: String)
    val contacts = ArrayList<ContactPresence>()
    db.rawQuery("SELECT identity_id, public_key, nickname FROM contacts", null).use { cursor ->
      while (cursor.moveToNext()) contacts.add(ContactPresence(
        cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty().trim().lowercase()))
    }
    // Resolve members without scanning the entire contact list for each one.
    // Preserve the first key match and require a unique nickname as before.
    val contactsByKey = java.util.TreeMap<String, ContactPresence>(String.CASE_INSENSITIVE_ORDER)
    val contactsByName = HashMap<String, MutableList<ContactPresence>>()
    contacts.forEach { contact ->
      if (contact.publicKey.isNotBlank() && !contactsByKey.containsKey(contact.publicKey)) contactsByKey[contact.publicKey] = contact
      contactsByName.getOrPut(contact.nickname) { ArrayList() }.add(contact)
    }
    val members = ArrayList<ContactPresence>()
    db.rawQuery("SELECT identity_id, public_key, nickname FROM group_members WHERE group_id = ?", arrayOf(groupId)).use { cursor ->
      while (cursor.moveToNext()) members.add(ContactPresence(
        cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty().trim().lowercase()))
    }
    val now = System.currentTimeMillis()
    val online = members.count { member ->
      if (!channelOnline) return@count false
      // Online reflects the local LAN group channel as well as remote members.
      if (member.id == selfId) return@count true
      fun peerLive(id: String, publicKey: String): Boolean =
        NativeDiscoverySnapshot.isPeerRecentlyLive(id, now, 5_000L, 8_000L) ||
          (publicKey.isNotBlank() && NativeDiscoverySnapshot.isPublicKeyRecentlyLive(publicKey, now, 5_000L, 8_000L))
      val direct = peerLive(member.id, member.publicKey)
      val byContactKey = member.publicKey.takeIf { it.isNotBlank() }?.let { key ->
        contactsByKey[key]?.let { peerLive(it.id, it.publicKey) }
      } == true
      val sameName = member.nickname.takeIf { it.length > 1 }?.let { contactsByName[it] }.orEmpty()
      val byUniqueName = sameName.size == 1 && peerLive(sameName.single().id, sameName.single().publicKey)
      direct || byContactKey || byUniqueName ||
        NativeDiscoverySnapshot.isGroupHeartbeatFresh(groupId, member.id, now, 8_000L)
    }
    return members.size to online
  }

  internal fun groupPresenceSummaryForConversation(context: Context, conversationId: String): Pair<Int, Int>? {
    val groupId = conversationId.removePrefix("group:").takeIf {
      conversationId.startsWith("group:") && it.isNotBlank()
    } ?: return null
    val db = readDatabase(context)
    val selfId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
    if (selfId.isBlank()) return null
    return groupPresenceSummary(context, groupId, selfId)
  }

  internal fun dataVersion(context: Context): String {
    val db = readDatabase(context)
    return db.rawQuery("PRAGMA data_version", null).use { cursor ->
      check(cursor.moveToFirst())
      "$databaseIdentity:$connectionGeneration:${cursor.getLong(0)}:${previewRevision.get()}:${Locale.getDefault()}:${TimeZone.getDefault().id}"
    }
  }

  internal fun openingDataVersion(context: Context, config: JSONObject): String {
    val conversationId = config.optString("conversationId")
    val groupId = conversationId.removePrefix("group:").takeIf {
      conversationId.startsWith("group:") && it.isNotBlank()
    }
    val channelOnline = groupId?.let { id ->
      val db = readDatabase(context)
      db.rawQuery("SELECT group_type, bound_lan_hint FROM groups WHERE group_id = ? LIMIT 1", arrayOf(id)).use { cursor ->
        cursor.moveToFirst() && NativeChannelAvailability.groupOnline(
          context.applicationContext,
          cursor.getString(0).orEmpty(),
          if (cursor.isNull(1)) null else cursor.getString(1),
        )
      }
    } ?: false
    return "${dataVersion(context)}:groupChannel=$channelOnline"
  }

  private fun openingCacheKey(config: JSONObject): String =
    "${config.optString("selfIdentityId")}|${config.optString("conversationId")}"

  /** Preserve the snapshot produced by Chats prewarming so opening does not repeat the SQLite query. */
  internal fun rememberWarmOpeningSnapshot(config: JSONObject, snapshot: Snapshot, version: String) {
    if (snapshot.unreadCount != 0 || snapshot.hasNewerWindow || snapshot.unreadWindowAnchorId != null ||
      config.optBoolean("forceTail") || config.optString("targetMessageId").let { it.isNotBlank() && it != "null" }) return
    warmOpeningSnapshots[openingCacheKey(config)] = WarmOpeningSnapshot(
      snapshot = snapshot,
      dataVersion = version,
      windowSize = config.optInt("windowSize", 24).coerceAtLeast(1),
    )
  }

  /** Called on NativeChatStorage; changed SQLite data always falls back to a fresh read. */
  internal fun loadOpeningSnapshot(context: Context, config: JSONObject): Snapshot {
    val target = config.optString("targetMessageId")
    val key = openingCacheKey(config)
    val ordinary = (target.isBlank() || target == "null") && config.optString("unreadWindowAnchorId").isBlank() &&
      !config.optBoolean("forceTail") && config.optInt("windowSize", 12) <= 24 && config.optInt("unreadCount", 0) == 0
    val version = if (ordinary) runCatching { openingDataVersion(context, config) }.getOrNull() else null
    if (version != null) {
      val cached = warmOpeningSnapshots[key]
      if (cached != null && config.optInt("unreadCount", 0) == 0 &&
        config.optInt("windowSize", 12) <= cached.windowSize &&
        cached.dataVersion == version) {
        // Message rows are safe to reuse for the first frame, but block state
        // controls whether the composer is enabled and must reflect the latest
        // local policy even when the warm message snapshot is reused.
        val conversationId = config.optString("conversationId")
        val group = conversationId.startsWith("group:")
        val targetId = if (group) conversationId.removePrefix("group:") else conversationId.removePrefix("p2p:")
        val ownerId = config.optString("selfIdentityId")
        val blocked = ownerId.isNotBlank() && targetId.isNotBlank() &&
          isBlocked(context, ownerId, if (group) "group" else "peer", targetId)
        Log.i(TAG, "opening-snapshot cache-hit conv=${conversationId.take(10)} rows=${cached.snapshot.messages.size} blocked=$blocked")
        return cached.snapshot.copy(blocked = blocked)
      }
      if (cached != null) warmOpeningSnapshots.remove(key, cached)
    }
    // The list badge is captured at the tap. A read-marker write can race the
    // opening query, so retain that count for this first snapshot only.
    val openingConfig = JSONObject(config.toString()).put("openingUnreadCount", config.optInt("unreadCount", 0))
    val snapshot = load(context, openingConfig)
    if (version != null && snapshot.unreadCount == 0 && version == runCatching { openingDataVersion(context, config) }.getOrNull()) {
      rememberWarmOpeningSnapshot(config, snapshot, version)
    }
    Log.i(TAG, "opening-snapshot cache-miss conv=${config.optString("conversationId").take(10)}")
    return snapshot
  }

  private fun invalidateDatabase() {
    runCatching { database?.close() }
    database = null
    databaseIdentity = null
    warmOpeningSnapshots.clear()
    payloadCache.clear()
    MessageDateLabel.clear()
    messageCache.clear()
  }

  data class Snapshot(
    val messages: List<ChatThreadMessage>,
    val unreadCount: Int,
    val blocked: Boolean = false,
    val mediaAnchor: String? = null,
    val headerTitle: String = "Chat",
    val headerAvatarId: Int = 1,
    val unreadWindowAnchorId: String? = null,
    val hasNewerWindow: Boolean = false,
    val unreadReadAnchorId: String? = null,
  )

  data class LatestPreview(
    val messageId: String, val text: String, val createdAt: Long, val uri: String?, val video: Boolean,
    val visual: Boolean = false,
  )

  fun latestPreview(context: Context, conversationId: String, groupId: String?, selfName: String): LatestPreview? {
    val db = readDatabase(context)
    val scope = if (groupId != null) "group_id" else "conversation_id"
    val scopeId = groupId ?: conversationId
    return db.rawQuery(
      "SELECT message_id, plaintext, created_at, sender_identity_id, is_outgoing FROM messages " +
        "WHERE $scope = ? ORDER BY order_id DESC LIMIT 1", arrayOf(scopeId),
    ).use { cursor ->
      if (!cursor.moveToFirst()) return@use null
      val id = cursor.getString(0)
      val plain = cursor.getString(1).orEmpty()
      val createdAt = cursor.getLong(2)
      val sender = cursor.getString(3).orEmpty()
      val mine = cursor.getInt(4) != 0
      formatLatestPreview(db, id, plain, createdAt, sender, mine, groupId, selfName)
    }
  }

  private fun formatLatestPreview(
    db: SQLiteDatabase, id: String, plain: String, createdAt: Long, sender: String,
    mine: Boolean, groupId: String?, selfName: String,
    names: MutableMap<Pair<String?, String>, String>? = null,
  ): LatestPreview {
      fun resolveName(): String = if (groupId != null) {
        querySenderNames(db, groupId, setOf(sender))[sender] ?: sender.take(8)
      } else db.rawQuery("SELECT COALESCE(NULLIF(remark, ''), nickname) FROM contacts WHERE identity_id = ? LIMIT 1",
        arrayOf(sender)).use { contact -> if (contact.moveToFirst()) contact.getString(0).orEmpty().ifBlank { sender.take(8) } else sender.take(8) }
      val senderName = if (mine) selfName else names?.getOrPut(groupId to sender) { resolveName() } ?: resolveName()
      val descriptor = parseFileDescriptor(plain)
      if (descriptor == null) {
        val text = if (plain.startsWith(REPLY_PREFIX)) runCatching {
          JSONObject(plain.removePrefix(REPLY_PREFIX)).optString("text")
        }.getOrDefault(plain) else plain
        return LatestPreview(id, "$senderName: $text", createdAt, null, false)
      }
      val fileId = descriptor.optString("fileId")
      val mime = descriptor.optString("mime")
      val video = mime.startsWith("video/")
      val image = mime.startsWith("image/")
      val local = db.rawQuery(
        "SELECT local_uri, status FROM file_transfers WHERE message_id = ? OR file_id = ? ORDER BY updated_at DESC LIMIT 1",
        arrayOf(id, fileId),
      ).use { transfer ->
        if (transfer.moveToFirst() && (mine || transfer.getString(1) == "completed")) {
          transfer.getString(0)?.let(::normalizeUri)
        } else null
      }
      val uri = if (mine) mediaPreviewUris[fileId] ?: local else local
      val label = when { image -> "Photo"; video -> "Video"; else -> descriptor.optString("fileName", "File") }
      return LatestPreview(id, "$senderName: $label", createdAt, uri?.takeIf { image || video }, video, image || video)
  }

  /** Resolve the list on the database worker before publishing any row. */
  fun latestPreviews(
    context: Context, scopes: List<Pair<String, String?>>, selfName: String,
  ): Map<String, LatestPreview> {
    if (scopes.isEmpty()) return emptyMap()
    val db = readDatabase(context)
    val result = mutableMapOf<String, LatestPreview>()
    val names = mutableMapOf<Pair<String?, String>, String>()
    scopes.chunked(150).forEach { chunk ->
      val values = chunk.joinToString(",") { "(?, ?)" }
      val args = chunk.flatMap { listOf(it.first, it.second.orEmpty()) }.toTypedArray()
      db.rawQuery(
        "WITH requested(id, group_id) AS (VALUES $values) " +
          "SELECT r.id, r.group_id, m.message_id, m.plaintext, m.created_at, m.sender_identity_id, m.is_outgoing " +
          "FROM requested r JOIN messages m ON m.message_id = CASE WHEN r.group_id = '' THEN " +
          "(SELECT x.message_id FROM messages x WHERE x.conversation_id = r.id ORDER BY x.order_id DESC LIMIT 1) " +
          "ELSE (SELECT x.message_id FROM messages x WHERE x.group_id = r.group_id ORDER BY x.order_id DESC LIMIT 1) END",
        args,
      ).use { cursor ->
        while (cursor.moveToNext()) {
          result[cursor.getString(0)] = formatLatestPreview(
            db, cursor.getString(2), cursor.getString(3).orEmpty(), cursor.getLong(4),
            cursor.getString(5).orEmpty(), cursor.getInt(6) != 0, cursor.getString(1).takeIf { it.isNotBlank() }, selfName, names,
          )
        }
      }
    }
    return result
  }

  fun registerMediaPreview(fileId: String, uri: String) {
    if (fileId.isBlank() || uri.isBlank()) return
    mediaPreviewUris[fileId] = uri
    previewRevision.incrementAndGet()
    NativeChatChanges.signal()
    if (mediaPreviewUris.size > 128) {
      mediaPreviewUris.keys.firstOrNull { it != fileId }?.let(mediaPreviewUris::remove)
    }
  }

  fun isBlocked(context: Context, owner: String, type: String, target: String): Boolean {
    require(owner.isNotBlank() && target.isNotBlank() && type in listOf("peer", "group", "plaza"))
    return readDatabase(context).rawQuery(
      "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ? LIMIT 1",
      arrayOf(owner, type, target),
    ).use { it.moveToFirst() }
  }

  private fun fileTransferRow(cursor: Cursor): JSONObject = JSONObject()
    .put("file_id", cursor.getString(0)).put("message_id", cursor.getString(1))
    .put("file_name", cursor.getString(2)).put("file_size", cursor.getLong(3))
    .put("file_hash", cursor.getString(4)).put("mime", cursor.getString(5))
    .put("local_uri", if (cursor.isNull(6)) JSONObject.NULL else cursor.getString(6))
    .put("bytes_transferred", cursor.getLong(7)).put("status", cursor.getString(8))
    .put("direction", cursor.getString(9))
    .put("peer_identity_id", if (cursor.isNull(10)) JSONObject.NULL else cursor.getString(10))
    .put("group_id", if (cursor.isNull(11)) JSONObject.NULL else cursor.getString(11))
    .put("created_at", cursor.getLong(12)).put("updated_at", cursor.getLong(13))

  private val fileTransferColumns = "file_id, message_id, file_name, file_size, file_hash, mime, local_uri, bytes_transferred, status, direction, peer_identity_id, group_id, created_at, updated_at"

  fun fileTransfer(context: Context, column: String, id: String): String? {
    require(column in listOf("file_id", "message_id") && id.isNotBlank())
    return readDatabase(context).rawQuery("SELECT $fileTransferColumns FROM file_transfers WHERE $column = ? LIMIT 1", arrayOf(id)).use { cursor ->
      if (cursor.moveToFirst()) fileTransferRow(cursor).toString() else null
    }
  }

  fun fileTransfers(context: Context, query: String, args: Array<String>): String {
    require(query.startsWith("WHERE") || query.startsWith("ORDER BY") || query.isBlank())
    val rows = JSONArray()
    readDatabase(context).rawQuery("SELECT $fileTransferColumns FROM file_transfers $query", args).use { cursor ->
      while (cursor.moveToNext()) rows.put(fileTransferRow(cursor))
    }
    return rows.toString()
  }

  /** Pending incoming transfer rows plus their message payload, without one bridge/SQLite read per row. */
  fun pendingFilePullJobs(context: Context, ownerIdentityId: String): String {
    val owner = ownerIdentityId.trim()
    require(owner.isNotBlank()) { "File-pull owner identity required" }
    val activeOwner = readDatabase(context).rawQuery(
      "SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null,
    ).use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
    require(activeOwner == owner) { "File-pull owner is not the active identity" }
    val columns = fileTransferColumns.split(",").joinToString(", ") { "file_transfers.${it.trim()}" }
    val rows = JSONArray()
    readDatabase(context).rawQuery(
      "SELECT $columns, messages.plaintext FROM file_transfers " +
        "INNER JOIN messages ON messages.message_id = file_transfers.message_id " +
        "WHERE file_transfers.status IN ('descriptor_sent','transferring','descriptor_pending','failed') " +
        "AND file_transfers.direction = 'incoming' " +
        "AND ((messages.group_id IS NULL AND messages.message_to = ?) OR " +
        "(messages.group_id IS NOT NULL AND EXISTS (SELECT 1 FROM group_members gm WHERE gm.group_id = messages.group_id AND gm.identity_id = ?))) " +
        "ORDER BY file_transfers.updated_at ASC LIMIT 256",
      arrayOf(owner, owner),
    ).use { cursor ->
      while (cursor.moveToNext()) {
        val fileId = cursor.getString(0)
        val messageId = cursor.getString(1)
        val plaintext = if (cursor.isNull(14)) null else cursor.getString(14)
        val descriptor = runCatching {
          if (plaintext == null || !plaintext.startsWith("{\"v\":1")) return@runCatching null
          val parsed = JSONObject(plaintext)
          if (parsed.optInt("v") != 1 || parsed.optString("fileId") != fileId || parsed.optString("fileName").isBlank()) null
          else JSONObject().put("v", 1).put("fileId", fileId).put("fileName", parsed.getString("fileName"))
            .put("fileSize", parsed.optLong("fileSize", cursor.getLong(2)))
            .put("fileHash", parsed.optString("fileHash", cursor.getString(4)))
            .put("mime", parsed.optString("mime", cursor.getString(5)))
            .also { value ->
              if (parsed.optString("hashAlg").isNotBlank()) value.put("hashAlg", parsed.getString("hashAlg"))
              if (parsed.has("w")) value.put("w", parsed.optInt("w"))
              if (parsed.has("h")) value.put("h", parsed.optInt("h"))
              if (parsed.has("replyTo")) value.put("replyTo", parsed.getJSONObject("replyTo"))
            }
        }.getOrNull()
        if (descriptor != null) rows.put(JSONObject()
          .put("transfer", fileTransferRow(cursor))
          .put("descriptor", descriptor))
      }
    }
    return rows.toString()
  }

  /** Recover and start durable Android file pulls without routing jobs through RN. */
  fun recoverPendingChatFilePullJobs(context: Context, ownerRaw: String): String {
    val owner = ownerRaw.trim()
    val pending = JSONArray(pendingFilePullJobs(context, owner))
    NativeChatFilePullQueue.setOwner(owner)
    val jobs = JSONArray()
    for (index in 0 until pending.length()) {
      val row = pending.getJSONObject(index)
      val transfer = row.getJSONObject("transfer")
      val descriptor = row.getJSONObject("descriptor")
      val fileId = transfer.optString("file_id").trim()
      val messageId = transfer.optString("message_id").trim()
      val peerIdentityId = transfer.optString("peer_identity_id").trim()
      if (fileId.isBlank() || descriptor.optString("fileId") != fileId || messageId.isBlank() || peerIdentityId.isBlank()) continue
      jobs.put(JSONObject().put("fileId", fileId).put("desc", descriptor)
        .put("selfIdentityId", owner).put("messageId", messageId)
        .put("peerIdentityId", peerIdentityId).put("enqueuedAt", System.currentTimeMillis()))
    }
    return NativeChatFilePullQueue.enqueueBatchAndRun(context.applicationContext, jobs.toString())
  }

  fun outgoingChatFilesToAnnounce(context: Context): String = fileTransfers(context, """
    WHERE direction = 'outgoing' AND local_uri IS NOT NULL AND (
      EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = file_transfers.message_id AND d.status NOT IN ('delivered','received'))
      OR file_id IN (SELECT recent.file_id FROM file_transfers recent WHERE recent.direction = 'outgoing' AND recent.local_uri IS NOT NULL ORDER BY recent.updated_at DESC LIMIT 40)
    ) ORDER BY updated_at DESC
  """.trimIndent(), emptyArray())

  fun fileAnnouncements(context: Context): String {
    val columns = "file_id, file_name, file_size, file_hash, expired_at, sender_identity_id, file_ticket, local_uri, conversation_id, group_id, status, created_at, pull_host, pull_port, pull_quic_port, pull_quic_cert_fp"
    val rows = JSONArray()
    readDatabase(context).rawQuery("SELECT $columns FROM file_announcements ORDER BY created_at DESC", null).use { cursor ->
      while (cursor.moveToNext()) rows.put(JSONObject()
        .put("file_id", cursor.getString(0)).put("file_name", cursor.getString(1)).put("file_size", cursor.getLong(2))
        .put("file_hash", cursor.getString(3)).put("expired_at", cursor.getLong(4)).put("sender_identity_id", cursor.getString(5))
        .put("file_ticket", cursor.getString(6)).put("local_uri", if (cursor.isNull(7)) JSONObject.NULL else cursor.getString(7))
        .put("conversation_id", if (cursor.isNull(8)) JSONObject.NULL else cursor.getString(8))
        .put("group_id", if (cursor.isNull(9)) JSONObject.NULL else cursor.getString(9)).put("status", cursor.getString(10))
        .put("created_at", cursor.getLong(11)).put("pull_host", if (cursor.isNull(12)) JSONObject.NULL else cursor.getString(12))
        .put("pull_port", if (cursor.isNull(13)) JSONObject.NULL else cursor.getInt(13))
        .put("pull_quic_port", if (cursor.isNull(14)) JSONObject.NULL else cursor.getInt(14))
        .put("pull_quic_cert_fp", if (cursor.isNull(15)) JSONObject.NULL else cursor.getString(15)))
    }
    return rows.toString()
  }

  fun execute(block: () -> Unit) {
    sessionExecutor.execute(NativeChatWorkQueue.Priority.INTERACTIVE, block)
  }

  fun executeDirectory(block: () -> Unit) {
    sessionExecutor.execute(NativeChatWorkQueue.Priority.DIRECTORY, block)
  }

  fun executeMaintenance(block: () -> Unit) {
    sessionExecutor.execute(NativeChatWorkQueue.Priority.MAINTENANCE, block)
  }

  fun executeWarm(block: () -> Unit) {
    sessionExecutor.execute(NativeChatWorkQueue.Priority.WARM, block)
  }

  fun load(
    context: Context,
    config: JSONObject,
  ): Snapshot {
    val conversationId = config.optString("conversationId")
    val groupId = conversationId.removePrefix("group:").takeIf { conversationId.startsWith("group:") && it.isNotBlank() }
    val group = groupId != null
    val requestedLimit = config.optInt("windowSize", 12).coerceAtLeast(1)
    val started = android.os.SystemClock.elapsedRealtime()
    val db = readDatabase(context)
    // The active account and presentation metadata are owned by native SQLite;
    // the bridge cannot select an account or override its presentation fields.
    val activeIdentityId = db.rawQuery(
      "SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null,
    ).use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
    val selfId = activeIdentityId
    var selfName = "Me"
    var selfAvatar = 1
    val identityFound = db.rawQuery(
      "SELECT nickname, avatar_id FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1",
      arrayOf(selfId),
    ).use { cursor ->
      if (cursor.moveToFirst()) {
        selfName = cursor.getString(0).orEmpty().ifBlank { "Me" }
        selfAvatar = cursor.getInt(1).coerceIn(1, 3)
        true
      } else false
    }
    val peer = if (group) "" else conversationId.removePrefix("p2p:").split(":")
      .firstOrNull { it.isNotBlank() && it != selfId } ?: selfId.takeIf { conversationId == "p2p:$selfId:$selfId" }.orEmpty()
    var headerTitle = if (group) {
      db.rawQuery("SELECT group_name FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0).orEmpty().trim().ifBlank { "Group" } else "Group"
      }
    } else if (peer == selfId) selfName else {
      db.rawQuery("SELECT remark, nickname FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0).orEmpty().trim().ifBlank { cursor.getString(1).orEmpty().trim() }.ifBlank { peer.take(10) }
        else peer.take(10)
      }
    }
    val headerAvatarId = if (!group && peer == selfId) selfAvatar else 1
    if (selfId.isBlank() || !identityFound || (group && !NativeIdentityScope.isGroupMember(db, selfId, groupId!!)) ||
      (!group && (!conversationId.startsWith("p2p:") || !conversationId.split(":").contains(selfId)))) {
      throw NativeChatAccessException("Chat is not available to this identity")
    }
    try {
      val forceTail = config.optBoolean("forceTail")
      // The directory badge may still be one frame behind a committed
      // mark-read. Never resurrect that stale count when reopening.
      val storedUnreadCount = queryUnreadCount(db, conversationId)
        ?: config.optInt("openingUnreadCount", 0).coerceAtLeast(0)
      val unreadCount = if (forceTail) 0 else storedUnreadCount
      // Include the complete unread run plus the usual recent context even if
      // a cold route has not received its JS warm snapshot yet.
      val warmOnly = config.optBoolean("warmOnly")
      val limit = if (warmOnly) 24 else if (forceTail) requestedLimit.coerceAtMost(NativeUnreadWindowPolicy.MAX_WINDOW)
        else maxOf(requestedLimit, unreadCount.coerceAtMost(NativeUnreadWindowPolicy.LARGE_UNREAD) + 12)
          .coerceIn(1, NativeUnreadWindowPolicy.MAX_WINDOW)
      // Read the live per-member receipt rows as well as durable validated ACKs.
      // This avoids displaying a stale denormalized count if an older database
      // missed the SQLite receipt-count trigger.
      val countProjection = if (group) """(
        SELECT COUNT(DISTINCT peer_id) FROM (
          SELECT d.recipient_identity_id AS peer_id FROM message_deliveries d
          WHERE d.message_id = messages.message_id AND d.status IN ('received','delivered')
          UNION
          SELECT a.ack_from AS peer_id FROM message_acks a
          WHERE a.target_message_id = messages.message_id AND a.ack_type IN ('received','delivered')
        )
      ) AS received_count""".trimIndent() else "received_count"
      // Bubble state comes from the durable message state. Network transitions
      // are handled by the outbox writer, never during a history read.
      val statusProjection = "delivery_status"
      val sql = if (group) {
        "SELECT message_id, message_type, sender_identity_id, plaintext, created_at, delivery_status, is_outgoing, received_count " +
          "FROM (SELECT message_id, order_id, message_type, sender_identity_id, plaintext, created_at, $statusProjection, is_outgoing, $countProjection " +
          "FROM messages WHERE group_id = ? ORDER BY order_id DESC LIMIT ?) ORDER BY order_id ASC"
      } else {
        "SELECT message_id, message_type, sender_identity_id, plaintext, created_at, delivery_status, is_outgoing, received_count " +
          "FROM (SELECT message_id, order_id, message_type, sender_identity_id, plaintext, created_at, delivery_status, is_outgoing, received_count " +
          "FROM messages WHERE conversation_id = ? ORDER BY order_id DESC LIMIT ?) ORDER BY order_id ASC"
      }
      val targetId = if (group) groupId!! else conversationId
      val scope = if (group) "group_id" else "conversation_id"
      val explicitTarget = config.optString("targetMessageId").takeIf { it.isNotBlank() && it != "null" }
      val savedUnreadAnchor = config.optString("unreadWindowAnchorId").takeIf { it.isNotBlank() && it != "null" }
      val unreadWindowAnchor = if (explicitTarget == null && !forceTail && !warmOnly) {
        savedUnreadAnchor ?: if (NativeUnreadWindowPolicy.needsAnchor(unreadCount, explicitTarget, forceTail, warmOnly)) db.rawQuery(
          "SELECT message_id FROM messages WHERE $scope = ? AND is_outgoing = 0 AND message_type != 'system' ORDER BY order_id DESC LIMIT 1 OFFSET ?",
          arrayOf(targetId, (unreadCount - 1).toString())).use { if (it.moveToFirst()) it.getString(0) else null }
          ?: db.rawQuery(
            "SELECT message_id FROM messages WHERE $scope = ? AND is_outgoing = 0 AND message_type != 'system' ORDER BY order_id ASC LIMIT 1",
            arrayOf(targetId)).use { if (it.moveToFirst()) it.getString(0) else null }
        else null
      } else null
      val targetMessageId = explicitTarget ?: unreadWindowAnchor
        ?: if (warmOnly && unreadCount > 0) db.rawQuery(
          "SELECT message_id FROM messages WHERE $scope = ? AND is_outgoing = 0 AND message_type != 'system' ORDER BY order_id DESC LIMIT 1 OFFSET ?",
          arrayOf(targetId, (unreadCount - 1).toString())).use { if (it.moveToFirst()) it.getString(0) else null }
        else null
      val anchorOrder = targetMessageId?.let { messageId ->
        db.rawQuery("SELECT order_id FROM messages WHERE $scope = ? AND message_id = ? LIMIT 1",
          arrayOf(targetId, messageId)).use { cursor ->
          if (cursor.moveToFirst()) cursor.getString(0) else null
        }
      }
      Log.i("LLCHAT_UNREAD", "snapshot conv=${conversationId.takeLast(10)} session=${config.optString("sessionId").takeLast(8)} " +
        "stored=$storedUnreadCount opening=${config.optInt("openingUnreadCount", 0)} effective=$unreadCount " +
        "forceTail=$forceTail warmOnly=$warmOnly explicit=${explicitTarget?.takeLast(8) ?: "-"} " +
        "savedAnchor=${savedUnreadAnchor?.takeLast(8) ?: "-"} resolvedAnchor=${unreadWindowAnchor?.takeLast(8) ?: "-"} " +
        "target=${targetMessageId?.takeLast(8) ?: "-"} anchorOrder=${anchorOrder ?: "-"}")
      val rows = if (anchorOrder != null) {
        val columns = "message_id, order_id, message_type, sender_identity_id, plaintext, created_at, $statusProjection, is_outgoing, $countProjection"
        val fields = "message_id, message_type, sender_identity_id, plaintext, created_at, delivery_status, is_outgoing, received_count"
        val before = if (unreadWindowAnchor != null) config.optInt("unreadWindowBefore", NativeUnreadWindowPolicy.BEFORE).coerceIn(1, NativeUnreadWindowPolicy.MAX_WINDOW)
          else (limit / 2).coerceAtLeast(1)
        val after = if (unreadWindowAnchor != null) config.optInt("unreadWindowAfter", NativeUnreadWindowPolicy.AFTER).coerceIn(1, NativeUnreadWindowPolicy.MAX_WINDOW)
          else (limit - before).coerceAtLeast(1)
        val around = "SELECT $fields FROM (" +
          "SELECT * FROM (SELECT $columns FROM messages WHERE $scope = ? AND order_id <= ? ORDER BY order_id DESC LIMIT ?) " +
          "UNION ALL SELECT * FROM (SELECT $columns FROM messages WHERE $scope = ? AND order_id > ? ORDER BY order_id ASC LIMIT ?)" +
          ") ORDER BY order_id ASC"
        db.rawQuery(around, arrayOf(targetId, anchorOrder, before.toString(),
          targetId, anchorOrder, after.toString())).use { cursor ->
          cursor.toMessages(db, groupId, group, selfId, selfName, selfAvatar)
        }
      } else db.rawQuery(sql, arrayOf(targetId, limit.toString())).use { cursor ->
        cursor.toMessages(db, groupId, group, selfId, selfName, selfAvatar)
      }
      // Never run media preparation on the session query queue.
      val validUnreadAnchor = unreadWindowAnchor?.takeIf { anchorOrder != null }
      if (validUnreadAnchor != null) insertUnreadSeparatorAt(rows, validUnreadAnchor)
      else if (unreadCount > 0 && anchorOrder == null) insertUnreadSeparator(rows, unreadCount)
      val unreadDividerIndex = rows.indexOfFirst { it.id == "sys-unread-separator" }
      val unreadReadAnchorId = if (unreadCount > 0 && unreadDividerIndex > 0) {
        rows.subList(0, unreadDividerIndex).lastOrNull { it.kind != "system" && it.kind != "unread" }?.id
      } else null
      Log.i("LLCHAT_UNREAD", "snapshot-rows conv=${conversationId.takeLast(10)} rows=${rows.size} " +
        "divider=$unreadDividerIndex validAnchor=${validUnreadAnchor?.takeLast(8) ?: "-"} " +
        "readAnchor=${unreadReadAnchorId?.takeLast(8) ?: "-"} " +
        "targetPresent=${targetMessageId != null && rows.any { it.id == targetMessageId || it.sourceMessageId == targetMessageId }}")
      // Private chats share the same sender-run geometry as group chats.
      org.telegram.ui.ChatMessageGrouping.bind(rows)
      val hasNewerWindow = if (validUnreadAnchor != null && anchorOrder != null) {
        val after = config.optInt("unreadWindowAfter", NativeUnreadWindowPolicy.AFTER).coerceIn(1, NativeUnreadWindowPolicy.MAX_WINDOW)
        db.rawQuery("SELECT 1 FROM messages WHERE $scope = ? AND order_id > ? ORDER BY order_id ASC LIMIT 1 OFFSET ?",
          arrayOf(targetId, anchorOrder, after.toString())).use { it.moveToFirst() }
      } else false
      Log.i(TAG, "loaded conv=${conversationId.take(10)} group=$group rows=${rows.size} ms=${android.os.SystemClock.elapsedRealtime() - started}")
      val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ? LIMIT 1",
        arrayOf(selfId, if (group) "group" else "peer", if (group) groupId!! else peer)).use { it.moveToFirst() }
      Log.i(TAG, "snapshot policy conv=${conversationId.take(10)} group=$group blocked=$blocked")
      return Snapshot(rows, unreadCount, blocked, targetMessageId, headerTitle, headerAvatarId,
        validUnreadAnchor, hasNewerWindow, unreadReadAnchorId)
    } catch (error: android.database.sqlite.SQLiteException) {
      invalidateDatabase()
      throw error
    }
  }

  /** Ratchet adoption is queued after the first message window is published. */
  fun ensureP2pSession(context: Context, conversationId: String): Boolean {
    if (!conversationId.startsWith("p2p:")) return false
    val db = readDatabase(context)
    val selfId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
    val peer = conversationId.removePrefix("p2p:").split(":")
      .firstOrNull { it.isNotBlank() && it != selfId }.orEmpty()
    if (selfId.isBlank() || peer.isBlank() || !conversationId.split(":").contains(selfId)) return false
    return NativeLanTransportDispatch.ensureP2pSession(selfId, peer)
  }

  internal fun prepareOpeningMedia(context: Context, rows: List<ChatThreadMessage>, unreadCount: Int, anchor: String? = null,
    shouldContinue: () -> Boolean = { true }): Boolean {
    var allPrepared = true
    openingMediaCandidates(rows, unreadCount, anchor).forEach { message ->
      if (!shouldContinue()) return false
      val video = message.mediaKind == "video"
      val uri = (if (video) message.fileUri else message.imageUri)?.takeIf { it.isNotBlank() } ?: return@forEach
      val fileId = message.mediaFileId?.takeIf { it.isNotBlank() } ?: return@forEach
      val preview = if (video) MediaBitmapCache.preparePersistentVideoPreview(context, fileId, uri)
        else MediaBitmapCache.preparePersistentPreview(context, fileId, uri)
      if (preview == null) allPrepared = false
      preview?.let {
        MediaBitmapCache.putPreview(uri, it)
        if (video) {
          message.videoPosterUri = MediaBitmapCache.persistentPreviewFile(context, fileId)
            ?.takeIf { file -> file.isFile }?.let { file -> Uri.fromFile(file).toString() }
          MediaBitmapCache.put(uri, it)
        }
      }
    }
    return allPrepared
  }

  private fun queryUnreadCount(db: SQLiteDatabase, conversationId: String): Int? = try {
    db.rawQuery("SELECT unread_count FROM conversations WHERE conversation_id = ? LIMIT 1", arrayOf(conversationId)).use { c ->
      if (c.moveToFirst()) c.getInt(0).coerceAtLeast(0) else null
    }
  } catch (_: Exception) { null }

  private fun Cursor.toMessages(
    db: SQLiteDatabase,
    groupId: String?,
    group: Boolean,
    selfId: String,
    selfName: String,
    selfAvatar: Int,
  ): MutableList<ChatThreadMessage> {
    val result = mutableListOf<ChatThreadMessage>()
    val transfers = queryTransfers(db)
    val senderIds = LinkedHashSet<String>()
    moveToPosition(-1)
    while (moveToNext()) getString(2)?.let(senderIds::add)
    val senderNames = if (group && groupId != null) querySenderNames(db, groupId, senderIds) else emptyMap()
    val renderLocale = Locale.getDefault().toString()
    val renderZone = TimeZone.getDefault().let {
      val now = System.currentTimeMillis()
      "${it.id}|${it.rawOffset}|${Math.floorDiv(now + it.getOffset(now), 86_400_000L)}|${NativeUiStrings.version}"
    }
    moveToPosition(-1)
    while (moveToNext()) {
      val id = getString(0) ?: continue
      val messageType = getString(1) ?: "text"
      val senderId = getString(2) ?: ""
      val plaintext = getString(3).orEmpty()
      val createdAt = getLong(4)
      val storedStatus = getString(5) ?: "sent"
      val mine = getInt(6) != 0
      val expired = mine && storedStatus == "failed" && db.rawQuery(
        "SELECT 1 FROM message_deliveries WHERE message_id = ? AND reason_code = 'expired' LIMIT 1", arrayOf(id)
      ).use { it.moveToFirst() }
      val status = when {
        expired -> "expired"
        else -> storedStatus
      }
      val receivedCount = getInt(7)
      val fileDescriptor = if (messageType != "system") parseFileDescriptor(plaintext) else null
      val fileId = fileDescriptor?.optString("fileId")
      val transfer = if (fileId != null) listOfNotNull(transfers[id], transfers[fileId]).maxByOrNull { it.updatedAt } else null
      val renderKey = MessageRenderKey(id, messageType, senderId, plaintext, createdAt, status, mine, receivedCount,
        group, senderNames[senderId], selfName, selfId, selfAvatar, transfer,
        if (mine && fileId != null) mediaPreviewUris[fileId] else null,
        renderLocale, renderZone)
      val cacheable = plaintext.length <= 16_384
      val cached = if (cacheable) messageCache[id] else null
      if (cached != null && cached.key == renderKey) {
        result += cached.prototype.copyForDisplay()
        continue
      }
      val message = ChatThreadMessage().apply {
        this.id = id
        createdAtMs = createdAt
        sourceMessageId = id
        this.mine = mine
        senderIdentityId = if (mine && selfId.isNotBlank()) selfId else senderId
        sender = if (group) if (mine) selfName else senderNames[senderId] ?: senderId.take(8) else null
        avatarLabel = if (mine) selfName else sender?.take(1) ?: senderId.take(1).ifBlank { "?" }
        avatarId = if (mine) selfAvatar else 1
        showAvatar = messageType != "system"
        time = displayTime(createdAt)
        this.status = if (!mine) null else when (status) {
          "pending", "paused" -> "Queued"
          "sending" -> if (group) "Sending · Received $receivedCount" else "Sending"
          "sent" -> if (group) "Sent · Received $receivedCount" else "Sent"
          "delivering" -> if (group) "Sent · Received $receivedCount" else "Delivering"
          "delivered" -> if (group) "Delivered · Received $receivedCount" else "Delivered"
          "expired" -> "Expired"
          "failed", "rejected" -> "⚠ Failed"
          else -> null
        }
      }

      if (messageType == "system") {
        message.text = plaintext
        message.kind = "system"
      } else {
        val descriptor = fileDescriptor
        if (descriptor != null) {
          val mime = descriptor.optString("mime", "application/octet-stream")
          val fileName = descriptor.optString("fileName", "Attachment")
          val fileId = descriptor.optString("fileId")
          val transfer = renderKey.transfer
          val uri = if (mine) mediaPreviewUris[fileId] ?: transfer?.uri else transfer?.uri
          val ready = mine || transfer?.status == "completed"
          val isImage = mime.startsWith("image/")
          val hasProgress = transfer?.let {
            it.total > 0 && it.status in setOf("descriptor_pending", "transferring")
          } == true
          val progressPercent = transfer?.takeIf { hasProgress }?.let {
            ((it.bytes.coerceAtLeast(0L) * 100L) / it.total.coerceAtLeast(1L)).coerceIn(0L, 100L)
          }
          val mediaKind = when {
            isImage -> "image"
            mime.startsWith("video/") -> "video"
            mime.startsWith("audio/") -> "audio"
            else -> "file"
          }
          message.apply {
            text = ""
            kind = "file"
            this.fileName = fileName
            fileGlyph = when (mediaKind) { "image" -> "▧"; "video" -> "▶"; "audio" -> "♫"; else -> "▤" }
            fileMime = mime
            this.mediaKind = mediaKind
            mediaFileId = fileId
            fileUri = if (ready && !isImage) uri else null
            imageUri = if (ready && isImage) uri else null
            mediaWidth = descriptor.optInt("w", 0)
            mediaHeight = descriptor.optInt("h", 0)
            if (mediaKind == "image" || mediaKind == "video") {
              mediaAlbum = ChatMediaAlbum.parse(descriptor.optJSONObject("album"))
            }
            fileSubtitle = when {
              transfer?.status == "descriptor_pending" && progressPercent != null -> "Preparing · $progressPercent%"
              transfer?.status == "transferring" && progressPercent != null -> "Downloading · $progressPercent%"
              else -> "${mediaKind.replaceFirstChar { it.uppercase() }} · ${formatBytes(descriptor.optLong("fileSize", 0))}"
            }
            fileProgress = progressPercent?.div(100.0)
          }
          val reply = descriptor.optJSONObject("replyTo")
          if (reply != null) message.apply {
            quoteSender = reply.optString("senderLabel").takeIf { it.isNotBlank() }
            quotePreview = reply.optString("preview").takeIf { it.isNotBlank() }
            quoteMessageId = reply.optString("messageId").takeIf { it.isNotBlank() }
            quoteTime = reply.optLong("createdAt", 0).takeIf { it > 0 }?.let(::displayTime)
          }
        } else {
          message.text = plaintext
          message.kind = "text"
          if (plaintext.startsWith(REPLY_PREFIX)) {
            try {
              val envelope = parsedPayload(plaintext.removePrefix(REPLY_PREFIX)) ?: throw IllegalArgumentException("Invalid reply")
              val reply = envelope.optJSONObject("replyTo")
              if (envelope.optInt("v") == 1 && reply != null) {
                message.text = envelope.optString("text")
                message.quoteSender = reply.optString("senderLabel").takeIf { it.isNotBlank() }
                message.quotePreview = reply.optString("preview").takeIf { it.isNotBlank() }
                message.quoteMessageId = reply.optString("messageId").takeIf { it.isNotBlank() }
                message.quoteTime = reply.optLong("createdAt", 0).takeIf { it > 0 }?.let {
                  displayTime(it)
                }
              }
            } catch (_: Exception) {
              // Keep malformed/legacy payload visible as plain text.
            }
          }
        }
      }
      if (cacheable) messageCache[id] = CachedMessage(renderKey, message.copyForDisplay())
      result += message
    }
    return result
  }

  internal data class Transfer(
    val uri: String?, val status: String, val bytes: Long, val total: Long, val updatedAt: Long,
  )

  /** At most 400 bound values per query, including repeated attachment IDs. */
  private fun Cursor.queryTransfers(db: SQLiteDatabase): Map<String, Transfer> {
    val keys = LinkedHashSet<String>()
    moveToPosition(-1)
    while (moveToNext()) {
      if (getString(1) != "file") continue
      val descriptor = parseFileDescriptor(getString(3).orEmpty()) ?: continue
      getString(0)?.takeIf { it.isNotBlank() }?.let(keys::add)
      descriptor.optString("fileId").takeIf { it.isNotBlank() }?.let(keys::add)
    }
    return loadTransfers(db, keys)
  }

  internal fun loadTransfers(db: SQLiteDatabase, keys: Collection<String>, completedOnly: Boolean = false): Map<String, Transfer> {
    val result = HashMap<String, Transfer>()
    keys.distinct().chunked(200).forEach { batch ->
      val placeholders = batch.joinToString(",") { "?" }
      db.rawQuery(
        "SELECT message_id, file_id, local_uri, status, bytes_transferred, file_size, updated_at " +
          "FROM file_transfers WHERE (message_id IN ($placeholders) OR file_id IN ($placeholders))" +
          if (completedOnly) " AND status = 'completed'" else "",
        (batch + batch).toTypedArray(),
      ).use { cursor ->
        while (cursor.moveToNext()) {
          val transfer = Transfer(cursor.getString(2)?.let(::normalizeUri),
            cursor.getString(3).orEmpty(), cursor.getLong(4), cursor.getLong(5), cursor.getLong(6))
          listOfNotNull(cursor.getString(0), cursor.getString(1)).forEach { key ->
            if (transfer.updatedAt >= (result[key]?.updatedAt ?: Long.MIN_VALUE)) result[key] = transfer
          }
        }
      }
    }
    return result
  }

  private fun querySenderNames(db: SQLiteDatabase, groupId: String, identities: Set<String>): Map<String, String> {
    val result = mutableMapOf<String, String>()
    identities.toList().chunked(200).forEach { ids ->
      db.rawQuery("SELECT identity_id, nickname FROM group_members WHERE group_id = ? AND identity_id IN (${ids.joinToString(",") { "?" }})",
        (listOf(groupId) + ids).toTypedArray()).use { cursor ->
        while (cursor.moveToNext()) result[cursor.getString(0)] = cursor.getString(1).orEmpty()
      }
    }
    return result
  }

  private fun parseFileDescriptor(plaintext: String): JSONObject? = try {
    if (!plaintext.startsWith("{\"v\":1")) null else parsedPayload(plaintext)?.takeIf { it.optInt("v") == 1 && it.has("fileId") }
  } catch (_: Exception) { null }

  private fun insertUnreadSeparator(rows: MutableList<ChatThreadMessage>, unreadCount: Int) {
    val incomingIndexes = rows.indices.filter { !rows[it].mine && rows[it].kind != "system" }
    if (incomingIndexes.isEmpty()) return
    val index = incomingIndexes[(incomingIndexes.size - unreadCount.coerceAtMost(incomingIndexes.size)).coerceAtLeast(0)]
    insertUnreadSeparatorAtIndex(rows, index)
  }

  private fun insertUnreadSeparatorAt(rows: MutableList<ChatThreadMessage>, id: String) {
    val index = rows.indexOfFirst { it.id == id }
    if (index >= 0) insertUnreadSeparatorAtIndex(rows, index)
  }

  private fun insertUnreadSeparatorAtIndex(rows: MutableList<ChatThreadMessage>, index: Int) {
    rows.add(index, ChatThreadMessage().apply {
      id = "sys-unread-separator"
      sourceMessageId = id
      text = "Unread messages"
      kind = "unread"
      mine = false
    })
  }

  private fun normalizeUri(value: String): String = if (value.startsWith("/")) Uri.fromFile(File(value)).toString() else value
  private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.getDefault(), "%.1f MB", bytes / (1024f * 1024f))
  }
}


internal fun openingMediaCandidates(
  rows: List<ChatThreadMessage>,
  unreadCount: Int,
  anchor: String?,
): List<ChatThreadMessage> {
  val incoming = rows.indices.filter { !rows[it].mine && rows[it].kind != "system" && rows[it].kind != "unread" }
  val anchorIndex = anchor?.let { id -> rows.indexOfFirst { it.id == id || it.sourceMessageId == id } } ?: -1
  val openingMedia = if (anchorIndex >= 0) rows.drop((anchorIndex - 4).coerceAtLeast(0)).take(12)
  else if (unreadCount > 0 && incoming.isNotEmpty()) {
    val firstUnread = incoming[(incoming.size - unreadCount).coerceIn(incoming.indices)]
    rows.drop(firstUnread).take(12)
  } else rows.takeLast(12).asReversed() // Warm from the bottom edge before applying the eight-item limit.
  return openingMedia.filter {
    !it.mediaFileId.isNullOrBlank() && when (it.mediaKind) {
      "image" -> !it.imageUri.isNullOrBlank()
      "video" -> !it.fileUri.isNullOrBlank()
      else -> false
    }
  }.take(8)
}
