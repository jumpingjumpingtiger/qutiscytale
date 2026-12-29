package expo.modules.chatthread

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileInputStream
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.lantransport.NativePlazaPacketValidator
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicLong
import expo.modules.lantransport.NativeMessageCrypto
import expo.modules.lantransport.NativeLanTransportDispatch
import expo.modules.lantransport.NativeIdentityKeyVault
import expo.modules.lantransport.NativeLegacySecureStoreSecret
import expo.modules.lantransport.NativeGroupGrantKeyStore
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.NativeScannedQrPayloads
import expo.modules.lantransport.LanWifiNetwork
import expo.modules.lantransport.NativeChannelAvailability
import expo.modules.lantransport.LanSign

/** Native writes use a separate serialized WAL lane; a busy writer cannot hold
 * the history/preview read queue or any window/back/IME callback.
 */
internal object NativeChatMutations {
  private fun groupChannelOnline(db: SQLiteDatabase, context: Context, group: String): Boolean =
    db.rawQuery("SELECT group_type, bound_lan_hint FROM groups WHERE group_id = ? LIMIT 1", arrayOf(group)).use {
      it.moveToFirst() && NativeChannelAvailability.groupOnline(context.applicationContext, it.getString(0).orEmpty(), it.getString(1))
    }

  /** Persist channel readiness separately from per-recipient delivery receipts.
   * A group can accept sends while its other members are offline.
   */
  fun reconcileOutgoingChannelStates(context: Context, owner: String, complete: (Throwable?) -> Unit) =
    mutateIfChanged(context, { error, _ -> complete(error) }) { db ->
      if (owner.isBlank()) return@mutateIfChanged false
      val now = System.currentTimeMillis()
      val wifi = LanWifiNetwork.isLanWifiAvailable(context)
      val peers = if (wifi) runCatching { JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L)) }.getOrDefault(JSONArray()) else JSONArray()
      val peerIds = HashSet<String>()
      val peerKeys = HashSet<String>()
      for (i in 0 until peers.length()) {
        val peer = peers.optJSONObject(i) ?: continue
        peerIds.add(peer.optString("identityId").lowercase())
        peer.optString("publicKey").takeIf { it.isNotBlank() }?.let { peerKeys.add(it.lowercase()) }
      }
      var changed = false
      db.beginTransaction()
      try {
        // A persisted group "sending" from the previous implementation means
        // the group channel already accepted the message. Never demote it on
        // a subsequent network loss. Recipient ACKs remain independent.
        db.execSQL("""UPDATE messages SET delivery_status = 'sent'
          WHERE sender_identity_id = ? AND is_outgoing = 1 AND group_id IS NOT NULL
          AND delivery_status = 'sending' AND COALESCE(ciphertext,'') != ''""", arrayOf(owner))
        if (db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) changed = true
        db.execSQL("""UPDATE messages SET delivery_status = 'delivering'
          WHERE sender_identity_id = ? AND is_outgoing = 1 AND group_id IS NOT NULL
          AND delivery_status = 'pending' AND EXISTS (SELECT 1 FROM message_deliveries d
            WHERE d.message_id = messages.message_id AND d.status IN ('sent','received','delivered','descriptor_received'))""", arrayOf(owner))
        if (db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) changed = true
        db.execSQL("""UPDATE messages SET delivery_status = 'delivered'
          WHERE sender_identity_id = ? AND is_outgoing = 1 AND group_id IS NOT NULL
          AND delivery_status IN ('pending','sending','delivering')
          AND EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id)
          AND NOT EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id
            AND d.status NOT IN ('received','delivered'))""", arrayOf(owner))
        if (db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) changed = true
        val groups = mutableListOf<String>()
        db.rawQuery("""SELECT DISTINCT group_id FROM messages WHERE sender_identity_id = ?
          AND is_outgoing = 1 AND group_id IS NOT NULL AND delivery_status IN ('pending','sending')
          AND LENGTH(message_id) = 32 AND COALESCE(ciphertext,'') != ''""", arrayOf(owner)).use {
          while (it.moveToNext()) groups.add(it.getString(0))
        }
        for (group in groups) {
          val online = groupChannelOnline(db, context, group)
          val onlySelf = online && db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id != ? LIMIT 1",
            arrayOf(group, owner)).use { !it.moveToFirst() }
          val target = if (!online) "pending" else if (onlySelf) "delivered" else "sent"
          db.execSQL("""UPDATE messages SET delivery_status = ? WHERE sender_identity_id = ? AND group_id = ?
            AND is_outgoing = 1 AND delivery_status IN ('pending','sending') AND delivery_status != ?
            AND LENGTH(message_id) = 32 AND COALESCE(ciphertext,'') != ''
            AND CAST(COALESCE(retry_until, created_at + CASE WHEN message_type = 'file' THEN ${NativeDeliveryRetention.FILE_TTL} ELSE ${NativeDeliveryRetention.TEXT_TTL} END) AS INTEGER) > ?""",
            arrayOf<Any>(target, owner, group, target, now))
          if (db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) changed = true
        }
        val direct = mutableListOf<Pair<String, String>>()
        db.rawQuery("""SELECT DISTINCT m.message_to, COALESCE(c.public_key,'') FROM messages m
          LEFT JOIN contacts c ON c.identity_id = m.message_to AND c.status = 'accepted'
          WHERE m.sender_identity_id = ? AND m.is_outgoing = 1 AND m.group_id IS NULL
          AND m.message_to != ? AND m.delivery_status IN ('pending','sending')
          AND LENGTH(m.message_id) = 32 AND COALESCE(m.ciphertext,'') != ''""", arrayOf(owner, owner)).use {
          while (it.moveToNext()) direct.add(it.getString(0) to it.getString(1).orEmpty())
        }
        for ((peer, key) in direct) {
          val online = wifi && (peer.lowercase() in peerIds || key.isNotBlank() && key.lowercase() in peerKeys)
          // Channel loss pauses the delivery worker; it never rewinds the
          // message's already-started state.
          if (!online) continue
          val target = "sending"
          db.execSQL("""UPDATE messages SET delivery_status = ? WHERE sender_identity_id = ? AND message_to = ?
            AND group_id IS NULL AND is_outgoing = 1 AND delivery_status = 'pending'
            AND delivery_status != ? AND LENGTH(message_id) = 32 AND COALESCE(ciphertext,'') != ''
            AND CAST(COALESCE(retry_until, created_at + CASE WHEN message_type = 'file' THEN ${NativeDeliveryRetention.FILE_TTL} ELSE ${NativeDeliveryRetention.TEXT_TTL} END) AS INTEGER) > ?""",
            arrayOf<Any>(target, owner, peer, target, now))
          if (db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) changed = true
        }
        db.setTransactionSuccessful()
      } finally { db.endTransaction() }
      changed
    }
  // Android rawQuery binds selectionArgs as strings. Give the expression integer
  // affinity so SQLite compares timestamps numerically, including in retry scans.
  private val deliveryDeadline = "CAST(COALESCE(m.retry_until, m.created_at + CASE WHEN m.message_type = 'file' THEN ${NativeDeliveryRetention.FILE_TTL} ELSE ${NativeDeliveryRetention.TEXT_TTL} END) AS INTEGER)"
  private val worker = Executors.newSingleThreadExecutor { Thread(it, "NativeChatMutations") }
  private data class PendingGroupKeyChallenge(val nonce: String, val generationId: String, val expiresAt: Long)
  private val pendingGroupKeyChallenges = java.util.concurrent.ConcurrentHashMap<String, PendingGroupKeyChallenge>()
  private val challengeRandom = SecureRandom()
  private val nativeFileOrderSequence = AtomicLong(0)
  /** Physical milliseconds, logical counter, sender and message ID.
   * The persisted conversation tail restores the clock after process death.
   * Older two-part IDs remain sortable and supply the initial counter. */
  private fun nextP2pOrderId(
    db: SQLiteDatabase, conversation: String, now: Long, sender: String, messageId: String,
  ): String {
    val observed = db.rawQuery(
      "SELECT order_id FROM messages WHERE conversation_id = ? ORDER BY order_id DESC LIMIT 1",
      arrayOf(conversation),
    ).use { cursor ->
      if (cursor.moveToFirst()) cursor.getString(0).orEmpty().split(':') else emptyList()
    }
    val physical = observed.getOrNull(0)?.toLongOrNull()?.takeIf { it in 1..9_999_999_999_999L } ?: 0L
    val logical = observed.getOrNull(1)?.toLongOrNull()?.takeIf { it in 0..99_999_999L } ?: 0L
    var time = maxOf(now, physical)
    var counter = if (time == physical) logical + 1L else 0L
    if (counter > 99_999_999L) { time++; counter = 0L }
    return "${time.toString().padStart(12, '0')}:${counter.toString().padStart(8, '0')}:$sender:$messageId"
  }
  private val nativeGroupTextSequence = AtomicLong(0)
  private val nativeGroupClock = NativeGroupLogicalClock()
  /** Advance past the persisted group tail, including messages received from
   * other devices. Wall clocks alone cannot preserve a reply's causal order.
   * Both text and file drafts use this clock, including after process restart.
   * Calls run on the serialized mutation worker.
   */
  private fun nextGroupOrderId(
    db: SQLiteDatabase, groupId: String, epoch: Int, now: Long, nodeId: String, sequence: Long,
  ): String {
    val prefix = "${epoch.toString().padStart(6, '0')}:"
    val observed = db.rawQuery(
      "SELECT order_id FROM messages WHERE group_id = ? AND order_id LIKE ? ORDER BY order_id DESC LIMIT 1",
      arrayOf(groupId, "$prefix%"),
    ).use { cursor ->
      if (cursor.moveToFirst()) cursor.getString(0).orEmpty().split(':').getOrNull(1)?.toLongOrNull() ?: 0L
      else 0L
    }
    require(observed in 0..9_999_999_999_998L) { "Group logical clock is out of range" }
    val clock = nativeGroupClock.next(now, observed)
    return "$prefix${clock.toString().padStart(12, '0')}:$nodeId:${sequence.toString().padStart(8, '0')}"
  }
  private val groupTextFanout = Executors.newSingleThreadExecutor { Thread(it, "NativeGroupTextFanout") }
  private val groupAnnouncementFanout = Executors.newSingleThreadExecutor { Thread(it, "NativeGroupAnnouncementFanout") }
  private val main = Handler(Looper.getMainLooper())
  /** Older creator builds omitted the public root from the group row.
   * Recover only from the locally held root secret and a chain it verifies.
   */
  private fun restoreMissingGroupRoot(
    db: SQLiteDatabase, context: Context, groupId: String, storedRoot: String, chainJson: String,
  ): String {
    val root = storedRoot.trim()
    if (root.isNotEmpty()) return root
    val secret = NativeIdentityKeyVault(context.applicationContext).read("group.root.private.$groupId")
      ?: return root
    val derived = NativeMessageCrypto.ed25519PublicFromPrivate(secret)
    if (!NativeMessageCrypto.verifyGrantChain(chainJson, derived, groupId)) return root
    db.execSQL(
      "UPDATE groups SET group_root_public_key = ? WHERE group_id = ? AND COALESCE(group_root_public_key, '') = ''",
      arrayOf<Any>(derived, groupId),
    )
    return derived
  }
  private var database: SQLiteDatabase? = null
  private var identity: String? = null
  private fun encodeNativeReplyText(text: String, replyToJson: String?): String {
    if (replyToJson.isNullOrBlank()) return text
    require(replyToJson.length <= 2_048) { "Reply reference is too large" }
    val reply = JSONObject(replyToJson)
    require(reply.optString("messageId").isNotBlank() && reply.optString("senderIdentityId").isNotBlank()) { "Reply reference is invalid" }
    require(reply.optString("kind") in listOf("text", "image", "video", "file")) { "Reply type is invalid" }
    return "qc:chat_reply:" + JSONObject().put("v", 1).put("text", text).put("replyTo", reply).toString()
  }
  private fun database(context: Context): SQLiteDatabase {
    check(Looper.myLooper() != Looper.getMainLooper())
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database unavailable" }
    val stat = android.system.Os.stat(file.canonicalPath)
    val nextIdentity = "${file.canonicalPath}:${stat.st_dev}:${stat.st_ino}"
    database?.takeIf { it.isOpen && identity == nextIdentity }?.let { return it }
    database?.close(); database = null; identity = null
    return SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING or SQLiteDatabase.NO_LOCALIZED_COLLATORS).also {
      it.setForeignKeyConstraintsEnabled(true)
      it.rawQuery("PRAGMA busy_timeout = 1200", null).use { cursor -> cursor.moveToFirst() }
      fun hasRetryColumn(): Boolean = it.rawQuery("PRAGMA table_info(messages)", null).use { cursor ->
        val name = cursor.getColumnIndex("name")
        var found = false
        while (cursor.moveToNext()) if (name >= 0 && cursor.getString(name) == "retry_until") found = true
        found
      }
      val hasMessages = it.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='messages'", null).use { cursor -> cursor.moveToFirst() }
      if (hasMessages && !hasRetryColumn()) {
        try { it.execSQL("ALTER TABLE messages ADD COLUMN retry_until INTEGER") }
        catch (error: android.database.sqlite.SQLiteException) { if (!hasRetryColumn()) throw error }
      }
      database = it; identity = nextIdentity
    }
  }
  private fun requireActiveOwner(db: SQLiteDatabase, owner: String, operation: String) {
    val active = db.rawQuery(
      "SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1",
      null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    require(active.isNotBlank() && active == owner) { "Active identity changed before $operation" }
  }

  /** Create a group, creator grant, initial view and solo crypto generation in one Android-owned operation. */
  fun createGroupNative(context: Context, rawName: String, rawType: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val app = context.applicationContext
      var groupId: String? = null
      var vault: NativeIdentityKeyVault? = null
      var writtenSecrets: List<String> = emptyList()
      try {
        val db = database(app)
        val groupName = rawName.trim().ifBlank { "New group" }
        val groupType = rawType.trim()
        require(groupType in setOf("lan_unbound", "lan_bound")) { "Invalid group type" }
        val self = db.rawQuery(
          "SELECT i.identity_id, i.public_key, i.enc_public_key, i.nickname FROM settings s JOIN identities i ON i.identity_id=s.value AND i.status='active' WHERE s.key='activeIdentityId' LIMIT 1", null,
        ).use { cursor ->
          require(cursor.moveToFirst()) { "No active identity" }
          listOf(cursor.getString(0).trim(), cursor.getString(1).trim(), cursor.getString(2).trim(), cursor.getString(3).trim())
        }
        val owner = self[0]
        require(owner.matches(Regex("^[a-f0-9]{32}$")) && self[1].matches(Regex("^[a-f0-9]{64}$"))) { "Active identity is unavailable" }
        val now = System.currentTimeMillis()
        val boundHint = if (groupType == "lan_bound") {
          LanWifiNetwork.currentLanBoundHint(app)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Could not read this Wi-Fi network for a LAN-bound group")
        } else null
        val creationPayload = listOf(groupName, groupType, self[1], now.toString()).joinToString("|")
        val (rootPrivate, rootPublic) = NativeMessageCrypto.ed25519Pair()
        val rootSignature = NativeMessageCrypto.sign(creationPayload, rootPrivate)
        groupId = NativeMessageCrypto.sha256("$rootPublic|$rootSignature").take(32)
        val group = groupId!!
        val (grantPrivate, grantPublic) = NativeMessageCrypto.ed25519Pair()
        val grantChallenge = "group-grant-self-check|$group"
        require(NativeMessageCrypto.verify(grantChallenge, NativeMessageCrypto.sign(grantChallenge, grantPrivate), grantPublic)) {
          "Generated creator grant key is invalid"
        }
        val rootGrantPayload = listOf(group, "0", "", grantPublic).joinToString("|")
        val rootGrantSignature = NativeMessageCrypto.sign(rootGrantPayload, rootPrivate)
        val grantChain = JSONArray().put(JSONObject()
          .put("groupId", group).put("sequence", 0).put("grantorPub", "")
          .put("granteePub", grantPublic).put("signature", rootGrantSignature))
        val grantDigest = NativeMessageCrypto.sha256("$rootGrantPayload|$rootGrantSignature")
        val generationId = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val initKey = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        vault = NativeIdentityKeyVault(app)
        val secrets = mapOf(
          "group.root.private.$group" to rootPrivate,
          "group.grant.private.$group" to grantPrivate,
          "group.grant.public.$group" to grantPublic,
          "group.init.$group" to JSONObject().put("generationId", generationId).put("initKeyHex", initKey).toString(),
        )
        writtenSecrets = secrets.keys.toList()
        vault.writeMany(secrets)

        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "creating the group")
          db.execSQL("INSERT INTO groups (group_id, group_name, group_type, group_epoch, group_key, group_root_public_key, bound_lan_hint, created_at, joined_at) VALUES (?, ?, ?, 1, '', ?, ?, ?, ?)",
            arrayOf<Any?>(group, groupName, groupType, rootPublic, boundHint, now, now))
          db.execSQL("INSERT INTO group_members (group_id, identity_id, public_key, nickname, nickname_is_custom, joined_at, grant_public_key, enc_public_key) VALUES (?, ?, ?, ?, 0, ?, ?, ?)",
            arrayOf<Any?>(group, owner, self[1], self[3], now, grantPublic, self[2]))
          db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, NULL, ?, 'group', ?, NULL, 0)",
            arrayOf<Any?>("group:$group", group, now))
          db.execSQL("INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity) VALUES (?, ?, 'active', ?, ?, NULL, ?, ?, ?)",
            arrayOf<Any?>(group, owner, grantDigest, grantChain.toString(), now, rootGrantSignature, owner))
          val viewRoot = NativeAppRepository.groupViewRoot(db, group)
          db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, ?, ?, ?)",
            arrayOf<Any?>(group, generationId, generationId, viewRoot))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val result = JSONObject().put("groupId", group).put("groupName", groupName).put("groupType", groupType)
          .put("groupEpoch", 1).put("groupRootPublicKey", rootPublic)
          .put("boundLanHint", boundHint ?: JSONObject.NULL).put("createdAt", now).put("joinedAt", now).toString()
        NativeChatChanges.signal()
        main.post { complete(result, null) }
      } catch (error: Throwable) {
        if (writtenSecrets.isNotEmpty()) runCatching { writtenSecrets.forEach { vault?.delete(it) } }
        main.post { complete(null, error) }
      }
    }
  }

  /** Announce a newly-created group to peers from the native liveness snapshot. */
  fun announceCreatedGroupNative(context: Context, groupId: String, complete: (Int?, Throwable?) -> Unit) {
    worker.execute {
      try {
        val app = context.applicationContext
        val db = database(app)
        val owner = db.rawQuery("SELECT value FROM settings WHERE key='activeIdentityId' LIMIT 1", null)
          .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
        require(owner.matches(Regex("^[a-f0-9]{32}$"))) { "No active identity" }
        val group = db.rawQuery(
          "SELECT g.group_name, g.group_type, g.group_epoch FROM groups g JOIN group_members m ON m.group_id=g.group_id AND m.identity_id=? WHERE g.group_id=? LIMIT 1",
          arrayOf(owner, groupId),
        ).use { cursor ->
          require(cursor.moveToFirst()) { "Group is not owned by the active identity" }
          JSONObject().put("groupId", groupId).put("groupName", cursor.getString(0))
            .put("groupType", cursor.getString(1)).put("groupEpoch", cursor.getInt(2))
        }
        val endpoint = NativeLanTransportDispatch.localEndpoint()
        val host = endpoint?.get("host")?.toString()?.trim().orEmpty()
        val port = (endpoint?.get("port") as? Number)?.toInt() ?: 0
        require(host.isNotBlank() && port in 1..65535) { "LAN endpoint is unavailable" }
        val peers = JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(System.currentTimeMillis(), 5_000L, 8_000L))
        val targets = (0 until peers.length()).mapNotNull { index ->
          peers.optJSONObject(index)?.let { peer ->
            val peerId = peer.optString("identityId").trim()
            if (peerId.isBlank() || peerId.equals(owner, true)) null else peerId to JSONObject()
              .put("selfIdentityId", owner)
              .put("peerIdentityId", peerId)
              .put("prefix", "qc:group_announce:")
              .put("body", JSONObject(group.toString()).put("host", host).put("port", port).put("hostIdentityId", owner))
              .put("host", peer.optString("host"))
              .put("port", peer.optInt("port"))
              .toString()
          }
        }
        groupAnnouncementFanout.execute {
          if (targets.isEmpty()) {
            main.post { complete(0, null) }
          } else {
            val done = CountDownLatch(targets.size)
            val sent = AtomicInteger(0)
            targets.forEach { (_, raw) ->
              NativeLanTransportDispatch.sendSystemMessage(raw) { error ->
                if (error == null) sent.incrementAndGet()
                done.countDown()
              }
            }
            done.await(12, TimeUnit.SECONDS)
            main.post { complete(sent.get(), null) }
          }
        }
      } catch (error: Throwable) {
        main.post { complete(null, error) }
      }
    }
  }

  /** Adopt/repair the active encryption key; the native vault stays authoritative. */
  private fun ensureActiveIdentityEncryptionKey(context: Context, db: SQLiteDatabase): Boolean {
    val identity = db.rawQuery(
      "SELECT i.identity_id, i.enc_public_key FROM settings s JOIN identities i ON i.identity_id = s.value WHERE s.key = 'activeIdentityId' AND i.status = 'active' LIMIT 1",
      null,
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() to (if (cursor.isNull(1)) "" else cursor.getString(1).trim()) else null }
      ?: return false
    val owner = identity.first
    val keyName = "identity.enc.private.$owner"
    val vault = NativeIdentityKeyVault(context)
    var publicKey = identity.second
    if (!vault.contains(keyName)) {
      val legacy = NativeLegacySecureStoreSecret.read(context, keyName)
      if (legacy != null) {
        vault.write(keyName, legacy)
        if (publicKey.isBlank()) publicKey = NativeMessageCrypto.x25519PublicFromPrivate(legacy)
      } else {
        val (privateKey, generatedPublicKey) = NativeMessageCrypto.x25519Pair()
        vault.write(keyName, privateKey)
        publicKey = generatedPublicKey
      }
    } else if (publicKey.isBlank()) {
      // Match the former repair path for an active identity with no public key.
      val (privateKey, generatedPublicKey) = NativeMessageCrypto.x25519Pair()
      vault.write(keyName, privateKey)
      publicKey = generatedPublicKey
    }
    // A failed cleanup is retried on the next bootstrap, as in secure-keys.ts.
    runCatching { NativeLegacySecureStoreSecret.delete(context, keyName) }
    if (publicKey == identity.second) return false
    db.beginTransaction()
    try {
      requireActiveOwner(db, owner, "repairing the active identity encryption key")
      db.execSQL("UPDATE identities SET enc_public_key = ? WHERE identity_id = ? AND status = 'active'", arrayOf(publicKey, owner))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
    return true
  }

  private fun recoverInterruptedOutgoingChatFileDrafts(db: SQLiteDatabase) {
    db.beginTransaction()
    try {
      db.execSQL("UPDATE messages SET delivery_status = 'failed' WHERE is_outgoing = 1 AND message_type = 'file' AND ciphertext = '' AND delivery_status IN ('pending','delivering')")
      db.execSQL("UPDATE file_transfers SET status = 'failed', updated_at = ? WHERE direction = 'outgoing' AND status = 'descriptor_pending' AND local_uri IS NULL AND message_id IN (SELECT message_id FROM messages WHERE is_outgoing = 1 AND message_type = 'file' AND ciphertext = '' AND delivery_status = 'failed')", arrayOf(System.currentTimeMillis()))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** UDP sends are never replayed after process death; fail only the active owner's stranded drafts. */
  private fun recoverInterruptedPlazaSends(db: SQLiteDatabase) {
    val owner = db.rawQuery("SELECT identity_id FROM identities WHERE status = 'active' LIMIT 1", null).use { cursor ->
      if (cursor.moveToFirst()) cursor.getString(0) else null
    } ?: return
    db.beginTransaction()
    try {
      db.execSQL("UPDATE plaza_messages SET status = 'failed' WHERE owner_id = ? AND status = 'sending'", arrayOf(owner))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Publish a native AppProvider snapshot; startup-only recovery/key adoption is explicitly gated. */
  fun getAppProviderBootstrapSnapshot(
    context: Context,
    appVersion: String,
    includeStartupState: Boolean,
    includeIdentityDirectory: Boolean = true,
    includeAppDirectory: Boolean = true,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      val appContext = context.applicationContext
      val db = database(appContext)
      var identityChanged = false
      var instanceChanged = false
      val result = runCatching {
        // Refresh the lightweight app-instance projection on every snapshot,
        // but only recover interrupted work and adopt legacy keys once at
        // process startup. AppProvider also requests this snapshot after normal
        // inbox/identity events; replaying recovery there can fail live drafts.
        val previousInstance = runCatching { NativeAppRepository.appInstance(appContext) }.getOrNull()
        val instance = ensureAppInstanceOnDb(appContext, db, appVersion)
        instanceChanged = previousInstance != instance
        if (includeStartupState) {
          runCatching { recoverInterruptedOutgoingChatFileDrafts(db) }
          runCatching { recoverInterruptedPlazaSends(db) }
        }
        if (includeStartupState) identityChanged = ensureActiveIdentityEncryptionKey(appContext, db)
        val snapshot = JSONObject(NativeAppRepository.appProviderBootstrapSnapshot(appContext, includeIdentityDirectory, includeAppDirectory))
        snapshot.put("instance", JSONObject(instance))
        snapshot.toString()
      }
      if (result.exceptionOrNull() is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }
        database = null
        identity = null
      }
      if (result.isSuccess && (includeStartupState || identityChanged || instanceChanged)) NativeChatChanges.signal()
      main.post { complete(result.getOrNull(), result.exceptionOrNull()) }
    }
  }

  /** Read one active identity after native key adoption; no identity secrets cross the bridge. */
  fun getActiveIdentityWithEncKey(context: Context, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val appContext = context.applicationContext
      val result = runCatching {
        val db = database(appContext)
        val changed = ensureActiveIdentityEncryptionKey(appContext, db)
        val activeId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
          .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
        if (changed) NativeChatChanges.signal()
        if (activeId.isBlank()) null else NativeAppRepository.identity(appContext, activeId)?.takeIf { JSONObject(it).optString("status") == "active" }
      }
      main.post { complete(result.getOrNull(), result.exceptionOrNull()) }
    }
  }
  private fun mutate(context: Context, complete: (Throwable?) -> Unit, write: (SQLiteDatabase) -> Unit) =
    mutateIfChanged(context, { error, _ -> complete(error) }) { db -> write(db); true }

  private fun mutateIfChanged(context: Context, complete: (Throwable?, Boolean) -> Unit, write: (SQLiteDatabase) -> Boolean) {
    worker.execute {
      val result = runCatching { write(database(context.applicationContext)) }
      val error = result.exceptionOrNull()
      val changed = result.getOrDefault(false)
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (changed) NativeChatChanges.signal()
      main.post { complete(error, changed) }
    }
  }
  private fun mutateFileProgress(context: Context, complete: (Throwable?) -> Unit,
    updates: () -> Map<String, NativeChatChanges.FileProgress>, write: (SQLiteDatabase) -> Unit) {
    worker.execute {
      val error = runCatching { write(database(context.applicationContext)) }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (error == null) NativeChatChanges.signalFileProgress(runCatching(updates).getOrDefault(emptyMap()))
      main.post { complete(error) }
    }
  }

  /** Create the visible attachment draft from the native identity and conversation state. */
  fun createOutgoingChatFileDraft(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      val error = runCatching {
        val request = JSONObject(raw)
        val conversation = request.getString("conversationId").trim()
        val sourceUri = request.getString("sourceUri").trim()
        val fileName = request.getString("fileName").trim().ifBlank { "attachment" }
        val mime = request.optString("mime", "application/octet-stream").trim().lowercase().ifBlank { "application/octet-stream" }
        val expectedOwner = request.optString("expectedOwnerId").trim()
        val fileSize = request.optLong("fileSize", 0L).coerceAtLeast(0L)
        require(sourceUri.startsWith("content://") || sourceUri.startsWith("file://")) { "Selected attachment URI is invalid" }
        require(conversation.startsWith("p2p:") || conversation.startsWith("group:")) { "Invalid chat conversation" }
        val db = database(context.applicationContext)
        val self = db.rawQuery("SELECT i.identity_id FROM settings s JOIN identities i ON i.identity_id = s.value AND i.status = 'active' WHERE s.key = 'activeIdentityId' LIMIT 1", null).use {
          require(it.moveToFirst()) { "Active identity unavailable" }; it.getString(0).trim()
        }
        NativeOwnerFence.requireExpectedOwner(expectedOwner, self)
        val installation = db.rawQuery("SELECT installation_id, current_ip FROM app_instance LIMIT 1", null).use {
          require(it.moveToFirst()) { "App installation identity unavailable" }
          Pair(it.getString(0).trim(), if (it.isNull(1)) "" else it.getString(1).trim())
        }
        require(installation.first.isNotBlank()) { "App installation identity unavailable" }
        val isGroup = conversation.startsWith("group:")
        val groupId = if (isGroup) conversation.removePrefix("group:").trim() else null
        val messageId = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val peerId: String?
        val groupEpoch: Int?
        val orderId: String
        val now = System.currentTimeMillis()
        if (isGroup) {
          require(!groupId.isNullOrBlank()) { "Invalid group conversation" }
          groupEpoch = db.rawQuery("SELECT group_epoch FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
            require(it.moveToFirst()) { "Group is unavailable" }; it.getInt(0)
          }
          require(groupEpoch > 0) { "Group epoch is invalid" }
          require(db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, self)).use { it.moveToFirst() }) { "Not a group member" }
          require(!db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'group' AND target_id = ? LIMIT 1", arrayOf(self, groupId)).use { it.moveToFirst() }) { "This group is blocked" }
          val nodeId = runCatching {
            val parts = installation.second.split('.').map { it.toInt() }
            if (parts.size != 4 || parts.any { it !in 0..255 }) "0000"
            else (((parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]) and 0xff).toString(16).padStart(2, '0')
          }.getOrDefault("0000")
          val sequence = nativeFileOrderSequence.incrementAndGet() % 100_000_000L
          orderId = nextGroupOrderId(db, groupId, groupEpoch, now, nodeId, sequence)
          peerId = null
        } else {
          val parts = conversation.removePrefix("p2p:").split(':')
          require(parts.size == 2 && parts.contains(self)) { "Conversation does not belong to the active identity" }
          peerId = parts.firstOrNull { it != self } ?: self
          require(conversation == "p2p:${listOf(self, peerId).sorted().joinToString(":")}") { "P2P conversation ID is not canonical" }
          require(peerId == self || db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? AND status = 'accepted' LIMIT 1", arrayOf(peerId)).use { it.moveToFirst() }) { "Formal P2P messages require an accepted contact" }
          require(!db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peerId)).use { it.moveToFirst() }) { "This person is blocked" }
          orderId = nextP2pOrderId(db, conversation, now, self, messageId)
          groupEpoch = null
        }
        val fileId = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val descriptor = JSONObject().put("v", 1).put("fileId", fileId).put("fileName", fileName)
          .put("fileSize", fileSize).put("fileHash", "0".repeat(64)).put("hashAlg", "sha256").put("mime", mime)
        val width = request.optDouble("width", 0.0); val height = request.optDouble("height", 0.0)
        if (width.isFinite() && height.isFinite() && width > 0.0 && height > 0.0) descriptor.put("w", width).put("h", height)
        if (mime.startsWith("image/") || mime.startsWith("video/")) {
          ChatMediaAlbum.parse(request.optJSONObject("album"))?.let { descriptor.put("album", it.json()) }
        }
        request.optJSONObject("replyTo")?.let { reply ->
          require(reply.optString("messageId").isNotBlank() && reply.optString("senderIdentityId").isNotBlank()) { "Reply reference is invalid" }
          descriptor.put("replyTo", reply)
        }
        val preview = (when { mime.startsWith("image/") -> "🖼"; mime.startsWith("video/") -> "🎬"; else -> "📎" }) + " " + fileName
        val layoutMeta = if (width > 0 && height > 0) JSONObject().put("v", 1).put("w", width).put("ih", height).toString() else null
        db.beginTransaction()
        try {
          if (expectedOwner.isNotBlank()) {
            val transactionOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
            NativeOwnerFence.requireExpectedOwner(expectedOwner, transactionOwner)
          }
          db.execSQL("INSERT INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, ?, ?, ?, 'file', ?, ?, ?, ?, ?, '', ?, 'pending', 1, ?)",
            arrayOf<Any?>(messageId, conversation, groupId, groupEpoch, orderId, self, peerId, self, installation.first, descriptor.toString(), now, layoutMeta))
          db.execSQL("INSERT INTO file_transfers (file_id, message_id, file_name, file_size, file_hash, mime, local_uri, bytes_transferred, status, direction, peer_identity_id, group_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, NULL, 0, 'descriptor_pending', 'outgoing', ?, ?, ?, ?)",
            arrayOf<Any?>(fileId, messageId, fileName, fileSize, "0".repeat(64), mime, peerId, groupId, now, now))
          db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, ?, ?, ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview",
            arrayOf<Any?>(conversation, peerId, groupId, if (isGroup) "group" else "p2p", now, preview))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        NativeChatSessionStore.registerMediaPreview(fileId, sourceUri)
        val message = JSONObject().put("messageId", messageId).put("conversationId", conversation)
          .put("groupId", groupId ?: JSONObject.NULL).put("groupEpoch", groupEpoch ?: JSONObject.NULL)
          .put("orderId", orderId).put("messageType", "file").put("messageFrom", self)
          .put("messageTo", peerId ?: JSONObject.NULL).put("senderIdentityId", self)
          .put("senderInstallationId", installation.first).put("plaintext", descriptor.toString())
          .put("ciphertext", "").put("createdAt", now).put("deliveryStatus", "pending")
          .put("isOutgoing", true).put("layoutMeta", layoutMeta?.let(::JSONObject) ?: JSONObject.NULL)
        val transfer = JSONObject().put("fileId", fileId).put("messageId", messageId).put("fileName", fileName)
          .put("fileSize", fileSize).put("fileHash", "0".repeat(64)).put("mime", mime)
          .put("localUri", JSONObject.NULL).put("bytesTransferred", 0).put("status", "descriptor_pending")
          .put("direction", "outgoing").put("peerIdentityId", peerId ?: JSONObject.NULL)
          .put("groupId", groupId ?: JSONObject.NULL).put("createdAt", now).put("updatedAt", now)
        result = JSONObject().put("message", message).put("transfer", transfer).put("preview", preview).toString()
      }.exceptionOrNull()
      if (error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }

  /** Finish an Android attachment draft from the native copy/hash result in one validated commit. */
  fun finalizeOutgoingChatFileDraft(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      var changedConversation: String? = null
      var changedMessage: String? = null
      var preparedFileId: String? = null
      var preparedLocalUri: String? = null
      val error = runCatching {
        val request = JSONObject(raw)
        val fileId = request.getString("fileId").trim()
        val localUri = request.getString("localUri").trim()
        preparedFileId = fileId
        preparedLocalUri = localUri
        val fileSize = request.getLong("fileSize")
        val fileHash = request.getString("fileHash").trim().lowercase()
        require(fileId.matches(Regex("[a-f0-9]{32}")) && fileHash.matches(Regex("[a-f0-9]{64}")) && fileSize >= 0)
        val uri = Uri.parse(localUri)
        require(uri.scheme == "file") { "Prepared chat file must be app-local" }
        val localFile = File(uri.path ?: error("Prepared chat file path is missing")).canonicalFile
        require(localFile.path.startsWith(context.filesDir.canonicalPath + File.separator) && localFile.isFile && localFile.length() == fileSize) { "Prepared chat file is unavailable or changed" }
        val db = database(context.applicationContext)
        data class Draft(val messageId: String, val conversation: String, val groupId: String?, val epoch: Int?, val orderId: String,
          val self: String, val peer: String?, val installation: String, val createdAt: Long, val descriptor: JSONObject,
          val fileName: String, val mime: String)
        val draft = db.rawQuery("SELECT m.message_id,m.conversation_id,m.group_id,m.group_epoch,m.order_id,m.sender_identity_id,m.message_to,m.sender_installation_id,m.created_at,m.plaintext,t.file_name,t.mime,t.local_uri,t.status FROM messages m JOIN file_transfers t ON t.message_id=m.message_id WHERE t.file_id=? AND m.is_outgoing=1 AND m.message_type='file' LIMIT 1", arrayOf(fileId)).use { cursor ->
          require(cursor.moveToFirst()) { "Outgoing attachment draft is unavailable" }
          require(cursor.getString(9).orEmpty().isNotBlank() && cursor.getString(12).isNullOrBlank() && cursor.getString(13) == "descriptor_pending") { "Outgoing attachment draft is no longer finalizable" }
          val descriptor = JSONObject(cursor.getString(9))
          require(descriptor.optString("fileId") == fileId && descriptor.optString("fileHash") == "0".repeat(64)) { "Outgoing attachment draft metadata is invalid" }
          Draft(cursor.getString(0), cursor.getString(1), cursor.getString(2), if (cursor.isNull(3)) null else cursor.getInt(3), cursor.getString(4),
            cursor.getString(5), cursor.getString(6), cursor.getString(7), cursor.getLong(8), descriptor, cursor.getString(10), cursor.getString(11))
        }
        val self = db.rawQuery("SELECT value FROM settings WHERE key='activeIdentityId' LIMIT 1", null).use { require(it.moveToFirst()); it.getString(0).trim() }
        require(self == draft.self) { "Active identity changed while the attachment was being prepared" }
        val descriptor = draft.descriptor.put("fileSize", fileSize).put("fileHash", fileHash)
        val width = request.optDouble("width", 0.0); val height = request.optDouble("height", 0.0)
        if (width.isFinite() && height.isFinite() && width > 0 && height > 0) descriptor.put("w", width).put("h", height)
        val body = descriptor.toString()
        val preview = (when { draft.mime.startsWith("image/") -> "🖼"; draft.mime.startsWith("video/") -> "🎬"; else -> "📎" }) + " " + draft.fileName
        val layoutMeta = if (descriptor.optDouble("w", 0.0) > 0 && descriptor.optDouble("h", 0.0) > 0)
          JSONObject().put("v", 1).put("w", descriptor.getDouble("w")).put("ih", descriptor.getDouble("h")).toString() else null
        val ciphertext: String
        val receiptToken: String?
        if (draft.groupId == null) {
          val peer = draft.peer ?: error("P2P recipient is missing")
          if (peer == self) {
            ciphertext = "local:${draft.messageId}"
            receiptToken = null
          } else {
          val target = db.rawQuery("SELECT enc_public_key,status FROM contacts WHERE identity_id=? LIMIT 1", arrayOf(peer)).use { cursor ->
            require(cursor.moveToFirst() && cursor.getString(1) == "accepted") { "Formal P2P messages require an accepted contact" }
            cursor.getString(0).orEmpty().trim().lowercase()
          }
          require(!db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id=? AND target_type='peer' AND target_id=? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }) { "This person is blocked" }
          val prepared = NativeLanTransportDispatch.prepareP2pText(JSONObject().put("selfIdentityId", self).put("peerIdentityId", peer)
            .put("conversationId", draft.conversation).put("messageId", draft.messageId).put("orderId", draft.orderId)
            .put("senderInstallationId", draft.installation).put("createdAt", draft.createdAt).put("plaintext", body)
            .put("peerEncPublicKey", target).toString()) ?: throw IllegalStateException("Native P2P attachment sealer is unavailable")
          ciphertext = JSONObject(prepared).getString("ciphertext")
          receiptToken = java.security.MessageDigest.getInstance("SHA-256").digest("qc-receipt-v3|$ciphertext".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
          }
        } else {
          val group = draft.groupId
          val epoch = draft.epoch ?: error("Group epoch is missing")
          require(draft.conversation == "group:$group" && db.rawQuery("SELECT 1 FROM groups WHERE group_id=? AND group_epoch=? AND EXISTS(SELECT 1 FROM group_members WHERE group_id=? AND identity_id=?) LIMIT 1", arrayOf(group, epoch.toString(), group, self)).use { it.moveToFirst() }) { "Group membership changed while the attachment was being prepared" }
          require(!db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id=? AND target_type='group' AND target_id=? LIMIT 1", arrayOf(self, group)).use { it.moveToFirst() }) { "This group is blocked" }
          ciphertext = "gpeer:pending:${draft.messageId}"
          receiptToken = null
        }
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
          val ownerNow = db.rawQuery("SELECT value FROM settings WHERE key='activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
          require(ownerNow == self) { "Active identity changed before the attachment was finalized" }
          val unchanged = db.rawQuery("SELECT 1 FROM messages m JOIN file_transfers t ON t.message_id=m.message_id WHERE m.message_id=? AND m.sender_identity_id=? AND m.ciphertext='' AND t.file_id=? AND t.local_uri IS NULL AND t.status='descriptor_pending' LIMIT 1", arrayOf(draft.messageId, self, fileId)).use { it.moveToFirst() }
          require(unchanged) { "Outgoing attachment draft changed before finalization" }
          db.execSQL("UPDATE messages SET plaintext=?,ciphertext=?,delivery_status='pending',layout_meta=? WHERE message_id=? AND ciphertext=''", arrayOf<Any?>(body, ciphertext, layoutMeta, draft.messageId))
          db.execSQL("UPDATE file_transfers SET file_size=?,file_hash=?,local_uri=?,bytes_transferred=?,status='completed',updated_at=? WHERE file_id=? AND message_id=? AND direction='outgoing'", arrayOf<Any?>(fileSize,fileHash,localUri,fileSize,now,fileId,draft.messageId))
          if (draft.groupId == null && draft.peer == self) {
            db.execSQL("UPDATE messages SET delivery_status='delivered' WHERE message_id=?", arrayOf(draft.messageId))
          } else if (draft.groupId == null) {
            db.execSQL("INSERT INTO message_deliveries (message_id,recipient_identity_id,status,reason_code,attempt_count,last_attempt_at,next_attempt_at,backfill,sealed_ciphertext,receipt_token,created_at) VALUES (?,?,'pending',NULL,0,NULL,NULL,0,NULL,?,?) ON CONFLICT(message_id,recipient_identity_id) DO UPDATE SET status=CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.status ELSE 'pending' END,receipt_token=COALESCE(message_deliveries.receipt_token,excluded.receipt_token)", arrayOf<Any?>(draft.messageId,draft.peer,receiptToken,draft.createdAt))
          } else {
            db.rawQuery("SELECT identity_id FROM group_members WHERE group_id=? AND identity_id!=?", arrayOf(draft.groupId,self)).use { cursor ->
              while (cursor.moveToNext()) db.execSQL("INSERT OR IGNORE INTO message_deliveries (message_id,recipient_identity_id,status,reason_code,attempt_count,last_attempt_at,next_attempt_at,backfill,sealed_ciphertext,receipt_token,created_at) VALUES (?,?,'pending',NULL,0,NULL,NULL,0,NULL,NULL,?)", arrayOf<Any?>(draft.messageId,cursor.getString(0),draft.createdAt))
            }
          }
          db.execSQL("UPDATE conversations SET updated_at=?,last_message_preview=? WHERE conversation_id=?", arrayOf<Any?>(now,preview,draft.conversation))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        NativeChatSessionStore.registerMediaPreview(fileId, localUri)
        changedConversation = draft.conversation; changedMessage = draft.messageId
        val message = JSONObject().put("messageId",draft.messageId).put("conversationId",draft.conversation).put("groupId",draft.groupId ?: JSONObject.NULL)
          .put("groupEpoch",draft.epoch ?: JSONObject.NULL).put("orderId",draft.orderId).put("messageType","file").put("messageFrom",self)
          .put("messageTo",draft.peer ?: JSONObject.NULL).put("senderIdentityId",self).put("senderInstallationId",draft.installation)
          .put("plaintext",body).put("ciphertext",ciphertext).put("createdAt",draft.createdAt).put("deliveryStatus",if (draft.groupId == null && draft.peer == self) "delivered" else "pending")
          .put("isOutgoing",true).put("layoutMeta",layoutMeta?.let(::JSONObject) ?: JSONObject.NULL)
        val transfer = JSONObject().put("fileId",fileId).put("messageId",draft.messageId).put("fileName",draft.fileName).put("fileSize",fileSize)
          .put("fileHash",fileHash).put("mime",draft.mime).put("localUri",localUri).put("bytesTransferred",fileSize)
          .put("status","completed").put("direction","outgoing").put("peerIdentityId",draft.peer ?: JSONObject.NULL)
          .put("groupId",draft.groupId ?: JSONObject.NULL).put("createdAt",draft.createdAt).put("updatedAt",now)
        result = JSONObject().put("message",message).put("transfer",transfer).put("preview",preview).toString()
      }.exceptionOrNull()
      var nativeAnnounced = false
      if (error == null && !result.isNullOrBlank() && !preparedFileId.isNullOrBlank() && !preparedLocalUri.isNullOrBlank()) {
        runCatching {
          val finalized = JSONObject(result!!)
          val transfer = finalized.getJSONObject("transfer")
          val message = finalized.getJSONObject("message")
          if (message.optString("messageTo") == message.optString("senderIdentityId")) {
            // Local saved messages are already finalized; suppress network fallback.
            nativeAnnounced = true
            result = finalized.put("nativeAnnounced", true).toString()
            return@runCatching
          }
          nativeAnnounced = NativeLanTransportDispatch.announceChatFile(mapOf(
            "fileId" to preparedFileId!!,
            "fileTicket" to preparedFileId!!,
            "localUri" to preparedLocalUri!!,
            "fileName" to transfer.getString("fileName"),
            "fileSize" to transfer.getLong("fileSize"),
            "fileHash" to transfer.getString("fileHash"),
            "expiredAt" to System.currentTimeMillis() + NativeDeliveryRetention.FILE_MAX_TTL,
          ))
          if (nativeAnnounced) {
            if (message.isNull("groupId")) dispatchP2pFileFromNativeSession(context.applicationContext, message.getString("messageId")) { _, _ -> }
            else dispatchGroupFileFromNativeSession(context.applicationContext, message.getString("messageId")) { _, _ -> }
          }
          result = finalized.put("nativeAnnounced", nativeAnnounced).toString()
        }
      }
      if (error == null) changedConversation?.let {
        NativeChatChanges.signal(it, changedMessage)
        NativeChatOutboxScheduler.requestImmediateFlush(context) { }
      }
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }
  // A retained chat with zero unread must not invalidate every subscriber
  // or trigger another JS badge query. Check and clear in one SQLite statement.
  fun markRead(context: Context, conversation: String, complete: (Throwable?, Boolean) -> Unit) =
    mutateIfChanged(context, complete) { db ->
      require(conversation.isNotBlank())
      db.compileStatement("UPDATE conversations SET unread_count = 0 WHERE conversation_id = ? AND unread_count > 0").use {
        it.bindString(1, conversation)
        it.executeUpdateDelete() > 0
      }
    }

  fun clearConversationUnread(context: Context, conversationId: String, complete: (Throwable?) -> Unit) =
    markRead(context, conversationId) { error, _ -> complete(error) }

  fun setDraft(context: Context, draftKey: String, body: String, now: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(draftKey.isNotBlank())
    db.execSQL("INSERT INTO drafts (draft_key, body, updated_at) VALUES (?, ?, ?) ON CONFLICT(draft_key) DO UPDATE SET body = excluded.body, updated_at = excluded.updated_at", arrayOf<Any?>(draftKey, body, now))
  }

  fun clearDraft(context: Context, draftKey: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(draftKey.isNotBlank())
    db.execSQL("DELETE FROM drafts WHERE draft_key = ?", arrayOf(draftKey))
  }

  /** Progress-only update. Preserve descriptor_pending until encryption/finalization completes. */
  fun updateChatFileProgress(context: Context, fileId: String, bytes: Long, total: Long, complete: (Throwable?) -> Unit) = mutateFileProgress(
    context, complete, { mapOf(fileId to NativeChatChanges.FileProgress(bytes, total)) }) { db ->
    require(fileId.isNotBlank())
    val boundedBytes = bytes.coerceAtLeast(0L)
    val boundedTotal = total.coerceAtLeast(0L)
    db.execSQL(
      "UPDATE file_transfers SET file_size = CASE WHEN file_size <= 0 AND ? > 0 THEN ? ELSE file_size END, bytes_transferred = CASE WHEN file_size > 0 THEN MIN(file_size, ?) WHEN ? > 0 THEN MIN(?, ?) ELSE ? END, status = CASE WHEN status IN ('descriptor_pending','completed') THEN status ELSE 'transferring' END, updated_at = ? WHERE file_id = ? AND status != 'completed'",
      arrayOf<Any?>(boundedTotal, boundedTotal, boundedBytes, boundedTotal, boundedBytes, boundedTotal, boundedBytes, System.currentTimeMillis(), fileId)
    )
  }

  /** Persist coalesced progress for concurrent inbound pulls in one worker turn and transaction. */
  fun updateChatFileProgressBatch(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutateFileProgress(
    context, complete, {
      val array = JSONArray(raw)
      (0 until array.length()).associate { index ->
        val item = array.getJSONObject(index)
        item.getString("fileId") to NativeChatChanges.FileProgress(item.optLong("bytes"), item.optLong("total"))
      }
    }) { db ->
    val updates = JSONArray(raw)
    require(updates.length() <= 64) { "Too many chat-file progress updates" }
    val now = System.currentTimeMillis()
    db.beginTransaction()
    try {
      for (index in 0 until updates.length()) {
        val update = updates.getJSONObject(index)
        val fileId = update.optString("fileId").trim()
        require(fileId.isNotBlank()) { "fileId required" }
        val bytes = update.optLong("bytes").coerceAtLeast(0L)
        val total = update.optLong("total").coerceAtLeast(0L)
        db.execSQL(
          "UPDATE file_transfers SET file_size = CASE WHEN file_size <= 0 AND ? > 0 THEN ? ELSE file_size END, bytes_transferred = CASE WHEN file_size > 0 THEN MIN(file_size, ?) WHEN ? > 0 THEN MIN(?, ?) ELSE ? END, status = CASE WHEN status IN ('descriptor_pending','completed') THEN status ELSE 'transferring' END, updated_at = ? WHERE file_id = ? AND status != 'completed'",
          arrayOf<Any?>(total, total, bytes, total, bytes, total, bytes, now, fileId),
        )
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Finalize the local outgoing copy in native SQLite after copy/hash completes. */
  fun completeOutgoingChatFileTransfer(context: Context, fileId: String, fileSize: Long, updatedAt: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(fileId.isNotBlank() && fileSize >= 0L)
    db.execSQL(
      "UPDATE file_transfers SET file_size = ?, bytes_transferred = ?, status = 'completed', updated_at = ? WHERE file_id = ? AND direction = 'outgoing'",
      arrayOf<Any?>(fileSize, fileSize, updatedAt, fileId),
    )
    val exists = db.rawQuery("SELECT 1 FROM file_transfers WHERE file_id = ? AND direction = 'outgoing' AND status = 'completed' LIMIT 1", arrayOf(fileId)).use { it.moveToFirst() }
    require(exists) { "Outgoing file transfer is unavailable" }
  }

  fun upsertConversation(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val id = value.getString("conversationId").trim(); val kind = value.getString("kind")
    require(id.isNotBlank() && kind in listOf("p2p", "group"))
    // Upserts also update previews for outgoing messages. Read markers are
    // cleared explicitly by markRead, never by a stale preview update.
    db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = excluded.group_id, kind = excluded.kind, updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = MAX(conversations.unread_count, excluded.unread_count)",
      arrayOf<Any?>(id, value.optString("peerIdentityId").takeUnless { it.isBlank() || it == "null" }, value.optString("groupId").takeUnless { it.isBlank() || it == "null" }, kind, value.getLong("updatedAt"), value.optString("lastMessagePreview").takeUnless { it == "null" }, value.optInt("unreadCount")))
  }

  fun insertMessage(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    require(messageId.isNotBlank() && value.getString("orderId").isNotBlank() && value.getString("messageType").isNotBlank())
    val conversationId = (value.opt("conversationId").takeUnless { it == null || it == JSONObject.NULL }) as? String
    val groupId = (value.opt("groupId").takeUnless { it == null || it == JSONObject.NULL }) as? String
    val groupEpoch = value.opt("groupEpoch").takeUnless { it == null || it == JSONObject.NULL }
    val messageTo = (value.opt("messageTo").takeUnless { it == null || it == JSONObject.NULL }) as? String
    val plaintext = (value.opt("plaintext").takeUnless { it == null || it == JSONObject.NULL }) as? String
    val ciphertext = (value.opt("ciphertext").takeUnless { it == null || it == JSONObject.NULL }) as? String
    val layoutMeta = value.optJSONObject("layoutMeta")?.toString()
    db.execSQL("""
      INSERT OR REPLACE INTO messages
        (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to,
         sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
    """.trimIndent(), arrayOf<Any?>(messageId, conversationId, groupId, groupEpoch, value.getString("orderId"), value.getString("messageType"),
      value.getString("messageFrom"), messageTo, value.getString("senderIdentityId"), value.getString("senderInstallationId"),
      plaintext, ciphertext, value.getLong("createdAt"), value.getString("deliveryStatus"), if (value.optBoolean("isOutgoing")) 1 else 0, layoutMeta))
  }

  fun importGroupCryptoMeta(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("group_id").trim()
    require(groupId.isNotBlank())
    val root = (value.opt("group_mergle_root").takeUnless { it == null || it == JSONObject.NULL }) as? String
    db.execSQL("""
      INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root)
      VALUES (?, ?, NULL, ?)
      ON CONFLICT(group_id) DO UPDATE SET
        committed_generation_id = excluded.committed_generation_id,
        held_generation_id = NULL,
        group_mergle_root = excluded.group_mergle_root
    """.trimIndent(), arrayOf<Any?>(groupId, value.getString("committed_generation_id"), root))
  }

  fun importGroupViewRecord(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("group_id").trim()
    val memberId = value.getString("member_id").trim()
    require(groupId.isNotBlank() && memberId.isNotBlank())
    val tombstone = (value.opt("leave_tombstone_fp").takeUnless { it == null || it == JSONObject.NULL }) as? String
    db.execSQL("""
      INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(group_id, member_id) DO UPDATE SET
        status = excluded.status, grant_chain_digest = excluded.grant_chain_digest,
        grant_chain_json = excluded.grant_chain_json, leave_tombstone_fp = excluded.leave_tombstone_fp,
        event_time = excluded.event_time, signature = excluded.signature, signer_identity = excluded.signer_identity
    """.trimIndent(), arrayOf<Any?>(groupId, memberId, value.getString("status"), value.optString("grant_chain_digest"),
      value.optString("grant_chain_json"), tombstone, value.getLong("event_time"), value.optString("signature"), value.optString("signer_identity")))
  }

  fun importMessageDelivery(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("message_id").trim()
    val recipient = value.getString("recipient_identity_id").trim()
    require(messageId.isNotBlank() && recipient.isNotBlank())
    val status = value.getString("status").let { if (it == "received" || it == "delivered") it else "pending" }
    val reason = (value.opt("reason_code").takeUnless { it == null || it == JSONObject.NULL }) as? String
    val lastAttempt = value.opt("last_attempt_at").takeUnless { it == null || it == JSONObject.NULL }
    db.execSQL("""
      INSERT INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, sealed_ciphertext, receipt_token, created_at, next_attempt_at, backfill)
      VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, ?, NULL, 0)
      ON CONFLICT(message_id, recipient_identity_id) DO NOTHING
    """.trimIndent(), arrayOf<Any?>(messageId, recipient, status, reason, value.optInt("attempt_count"), lastAttempt, value.getLong("created_at")))
  }

  fun importMigrationMessageBatch(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val root = JSONObject(raw)
    val messages = root.optJSONArray("messages") ?: org.json.JSONArray()
    val deliveries = root.optJSONArray("deliveries") ?: org.json.JSONArray()
    require(messages.length() <= 100 && deliveries.length() <= 100)
    db.beginTransaction()
    try {
      for (index in 0 until messages.length()) {
        val value = messages.getJSONObject(index)
        val messageId = value.getString("messageId").trim()
        require(messageId.isNotBlank() && value.getString("orderId").isNotBlank() && value.getString("messageType").isNotBlank())
        val conversationId = value.opt("conversationId").takeUnless { it == null || it == JSONObject.NULL } as? String
        val groupId = value.opt("groupId").takeUnless { it == null || it == JSONObject.NULL } as? String
        val groupEpoch = value.opt("groupEpoch").takeUnless { it == null || it == JSONObject.NULL }
        val messageTo = value.opt("messageTo").takeUnless { it == null || it == JSONObject.NULL } as? String
        val plaintext = value.opt("plaintext").takeUnless { it == null || it == JSONObject.NULL } as? String
        val ciphertext = value.opt("ciphertext").takeUnless { it == null || it == JSONObject.NULL } as? String
        val layoutMeta = value.optJSONObject("layoutMeta")?.toString()
        db.execSQL("""INSERT OR REPLACE INTO messages
          (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to,
           sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""".trimIndent(),
          arrayOf<Any?>(messageId, conversationId, groupId, groupEpoch, value.getString("orderId"), value.getString("messageType"),
            value.getString("messageFrom"), messageTo, value.getString("senderIdentityId"), value.getString("senderInstallationId"),
            plaintext, ciphertext, value.getLong("createdAt"), value.getString("deliveryStatus"), if (value.optBoolean("isOutgoing")) 1 else 0, layoutMeta))
      }
      for (index in 0 until deliveries.length()) {
        val value = deliveries.getJSONObject(index)
        val messageId = value.getString("message_id").trim()
        val recipient = value.getString("recipient_identity_id").trim()
        require(messageId.isNotBlank() && recipient.isNotBlank())
        val status = value.getString("status").let { if (it == "received" || it == "delivered") it else "pending" }
        val reason = value.opt("reason_code").takeUnless { it == null || it == JSONObject.NULL } as? String
        val lastAttempt = value.opt("last_attempt_at").takeUnless { it == null || it == JSONObject.NULL }
        db.execSQL("""INSERT INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, sealed_ciphertext, receipt_token, created_at, next_attempt_at, backfill)
          VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, ?, NULL, 0)
          ON CONFLICT(message_id, recipient_identity_id) DO NOTHING""".trimIndent(),
          arrayOf<Any?>(messageId, recipient, status, reason, value.optInt("attempt_count"), lastAttempt, value.getLong("created_at")))
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun importPlazaMigration(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val root = JSONObject(raw)
    val ownersJson = root.optJSONArray("owners") ?: JSONArray()
    val owners = (0 until ownersJson.length()).map { ownersJson.getString(it).trim() }.toSet()
    val subscriptions = root.optJSONArray("plazaSubscriptions") ?: org.json.JSONArray()
    val messages = root.optJSONArray("plazaMessages") ?: org.json.JSONArray()
    val likes = root.optJSONArray("plazaLikes") ?: org.json.JSONArray()
    val idPattern = Regex("^[a-f0-9]{32}$")
    fun requireOwner(owner: String) {
      require(idPattern.matches(owner) && owners.contains(owner)) { "Invalid plaza migration owner" }
    }
    val subscriptionKeys = mutableSetOf<String>()
    for (i in 0 until subscriptions.length()) {
      val p = subscriptions.getJSONObject(i)
      val owner = p.getString("owner_id").trim()
      val plaza = p.getString("plaza_id").trim()
      requireOwner(owner)
      require(idPattern.matches(plaza) && p.getString("name").isNotBlank() && p.getString("name").length <= 80)
      require(p.getString("nickname").isNotBlank() && p.getString("nickname").length <= 40)
      require(p.getInt("joined") in 0..1 && p.getInt("unread") >= 0 && p.getLong("updated_at") > 0L)
      subscriptionKeys.add("$owner\u0000$plaza")
    }
    for (i in 0 until messages.length()) {
      val p = messages.getJSONObject(i)
      val owner = p.getString("owner_id").trim()
      val plaza = p.getString("plaza_id").trim()
      val messageId = p.getString("message_id").trim()
      val envelope = p.getString("envelope")
      val packet = JSONObject(envelope)
      val timestamp = packet.optLong("timestamp", 0L)
      requireOwner(owner)
      require(subscriptionKeys.contains("$owner\u0000$plaza") && idPattern.matches(messageId))
      require(NativePlazaPacketValidator.isValid(envelope, timestamp) && packet.optString("type") == "message" &&
        packet.optString("plazaId") == plaza && packet.optString("messageId") == messageId) { "Invalid plaza migration message" }
      val hasFile = packet.optJSONObject("file") != null
      val uri = p.optString("local_uri").takeUnless { it.isBlank() || it == "null" }
      require(hasFile == (uri != null)) { "Plaza migration attachment is missing or unexpected" }
      require(p.getInt("mine") in 0..1 && p.getLong("received_at") > 0L)
      require(p.getString("status") in listOf("sending", "sent", "failed", "received"))
    }
    for (i in 0 until likes.length()) {
      val p = likes.getJSONObject(i)
      val owner = p.getString("owner_id").trim()
      val plaza = p.getString("plaza_id").trim()
      val likeId = p.getString("like_id").trim()
      val targetId = p.getString("target_message_id").trim()
      val nickname = p.getString("nickname")
      requireOwner(owner)
      require(subscriptionKeys.contains("$owner\u0000$plaza") && idPattern.matches(likeId) && idPattern.matches(targetId))
      require(nickname.isNotBlank() && nickname.length <= 40 && p.getLong("created_at") > 0L && p.getInt("mine") in 0..1)
    }
    db.beginTransaction()
    try {
      for (i in 0 until subscriptions.length()) {
        val p = subscriptions.getJSONObject(i)
        db.execSQL("""INSERT INTO plaza_subscriptions(owner_id, plaza_id, name, nickname, joined_at, joined, unread, updated_at)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(owner_id, plaza_id) DO UPDATE SET
          name=excluded.name, nickname=excluded.nickname, joined_at=excluded.joined_at, joined=excluded.joined, unread=excluded.unread, updated_at=excluded.updated_at""".trimIndent(),
          arrayOf<Any?>(p.getString("owner_id"), p.getString("plaza_id"), p.getString("name"), p.getString("nickname"), p.getLong("joined_at"), p.getInt("joined"), p.getInt("unread"), p.getLong("updated_at")))
      }
      for (i in 0 until messages.length()) {
        val p = messages.getJSONObject(i)
        val uri = p.optString("local_uri").takeUnless { it.isBlank() || it == "null" }
        val status = p.getString("status").let { if (it == "sending") "failed" else it }
        db.execSQL("""INSERT INTO plaza_messages(owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at)
          VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(owner_id, plaza_id, message_id) DO UPDATE SET local_uri=excluded.local_uri, status=excluded.status""".trimIndent(),
          arrayOf<Any?>(p.getString("owner_id"), p.getString("plaza_id"), p.getString("message_id"), p.getString("envelope"), uri, p.getInt("mine"), status, p.getLong("received_at")))
      }
      for (i in 0 until likes.length()) {
        val p = likes.getJSONObject(i)
        db.execSQL("INSERT OR IGNORE INTO plaza_likes(owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine) VALUES (?, ?, ?, ?, ?, ?, ?)",
          arrayOf<Any?>(p.getString("owner_id"), p.getString("plaza_id"), p.getString("target_message_id"), p.getString("like_id"), p.getString("nickname"), p.getLong("created_at"), p.getInt("mine")))
      }
      NativeJsonText.backfillPlazaReplies(db)
      db.execSQL("""UPDATE plaza_messages SET reply_count = (
        SELECT COUNT(*) FROM plaza_messages AS reply
        WHERE reply.owner_id = plaza_messages.owner_id AND reply.plaza_id = plaza_messages.plaza_id
          AND reply.reply_to_message_id = plaza_messages.message_id
      )""".trimIndent())
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  fun bumpConversationUnread(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val id = value.getString("conversationId").trim(); val kind = value.getString("kind")
    require(id.isNotBlank() && kind in listOf("p2p", "group"))
    db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = excluded.group_id, kind = excluded.kind, updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count + excluded.unread_count",
      arrayOf<Any?>(id, value.optString("peerIdentityId").takeUnless { it.isBlank() || it == "null" }, value.optString("groupId").takeUnless { it.isBlank() || it == "null" }, kind, value.getLong("updatedAt"), value.optString("lastMessagePreview").takeUnless { it == "null" }, if (value.optBoolean("incrementUnread", true)) 1 else 0))
  }

  fun deleteConversation(context: Context, conversationId: String, groupId: String?, ownerIdentityId: String? = null, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(conversationId.isNotBlank())
    db.beginTransaction()
    try {
      ownerIdentityId?.takeIf { it.isNotBlank() }?.let { requireActiveOwner(db, it, "deleting a conversation") }
      if (!groupId.isNullOrBlank()) {
        db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE group_id = ?)", arrayOf(groupId))
        db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE group_id = ?)", arrayOf(groupId))
        db.execSQL("DELETE FROM messages WHERE group_id = ?", arrayOf(groupId))
        db.execSQL("DELETE FROM file_announcements WHERE group_id = ?", arrayOf(groupId))
        db.execSQL("DELETE FROM drafts WHERE draft_key = ? OR draft_key = ?", arrayOf("group:$groupId", conversationId))
        db.execSQL("DELETE FROM conversations WHERE group_id = ?", arrayOf(groupId))
      } else {
        db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE conversation_id = ?)", arrayOf(conversationId))
        db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE conversation_id = ?)", arrayOf(conversationId))
        db.execSQL("DELETE FROM messages WHERE conversation_id = ?", arrayOf(conversationId))
        db.execSQL("DELETE FROM file_announcements WHERE conversation_id = ?", arrayOf(conversationId))
        db.execSQL("DELETE FROM drafts WHERE draft_key = ?", arrayOf(conversationId))
        db.execSQL("DELETE FROM conversations WHERE conversation_id = ?", arrayOf(conversationId))
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun clearConversationHistory(context: Context, conversationId: String, groupId: String?, ownerIdentityId: String? = null, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(conversationId.isNotBlank())
    val column = if (groupId.isNullOrBlank()) "conversation_id" else "group_id"
    val value = groupId?.takeIf { it.isNotBlank() } ?: conversationId
    db.beginTransaction()
    try {
      ownerIdentityId?.takeIf { it.isNotBlank() }?.let { requireActiveOwner(db, it, "clearing chat history") }
      db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE $column = ?)", arrayOf(value))
      db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE $column = ?)", arrayOf(value))
      db.execSQL("DELETE FROM messages WHERE $column = ?", arrayOf(value))
      db.execSQL("DELETE FROM file_announcements WHERE $column = ?", arrayOf(value))
      db.execSQL("UPDATE conversations SET last_message_preview = NULL, unread_count = 0 WHERE conversation_id = ?", arrayOf(conversationId))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun updateMessageStatus(context: Context, messageId: String, status: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(messageId.isNotBlank() && status in listOf("pending", "sent", "delivering", "delivered", "rejected", "paused", "failed"))
    db.execSQL("UPDATE messages SET delivery_status = ? WHERE message_id = ?", arrayOf(status, messageId))
  }

  fun upsertContact(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val identityId = value.getString("identityId").trim()
    val nickname = value.getString("nickname").trim()
    val status = value.getString("status")
    require(identityId.isNotBlank() && nickname.isNotBlank() && status in listOf("discovered", "requested", "incoming", "accepted", "rejected", "blocked"))
    db.execSQL("""
      INSERT INTO contacts (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(identity_id) DO UPDATE SET
        public_key = excluded.public_key,
        enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE contacts.enc_public_key END,
        nickname = excluded.nickname, remark = excluded.remark, status = excluded.status,
        installation_id = excluded.installation_id, last_seen_at = excluded.last_seen_at, updated_at = excluded.updated_at
    """.trimIndent(), arrayOf<Any?>(identityId, value.optString("publicKey"), value.optString("encPublicKey"), nickname,
      value.optString("remark").takeUnless { it == "null" || it.isBlank() }, status,
      value.optString("installationId").takeUnless { it == "null" || it.isBlank() },
      if (value.has("lastSeenAt") && !value.isNull("lastSeenAt")) value.getLong("lastSeenAt") else null,
      value.getLong("createdAt"), value.getLong("updatedAt")))
  }

  /** Apply an inbound friend request against the active owner, block state and TTL atomically. */
  fun processIncomingFriendRequest(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var state: String? = null
      var changed = false
      val error = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim()
        val peer = request.getString("peerIdentityId").trim()
        val expectedSender = request.getString("expectedSenderIdentityId").trim()
        val publicKey = request.optString("publicKey").trim().lowercase()
        val encPublicKey = request.optString("encPublicKey").trim().lowercase()
        val nickname = request.optString("nickname").trim().take(40)
        val installationId = request.optString("installationId").trim().take(160)
        val now = request.getLong("now")
        require(owner.matches(Regex("[a-f0-9]{32}")) && peer.matches(Regex("[a-f0-9]{32}")) && owner != peer && expectedSender == peer)
        require(publicKey.matches(Regex("[a-f0-9]{64}")) && LanSign.deriveIdentityId(publicKey) == peer) { "Friend request identity does not match its public key" }
        require(encPublicKey.isEmpty() || encPublicKey.matches(Regex("[a-f0-9]{64}")))
        require(nickname.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val currentOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
          require(currentOwner == owner) { "Active identity changed while receiving friend request" }
          val blocked = db.rawQuery(
            "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1",
            arrayOf(owner, peer),
          ).use { it.moveToFirst() }
          val existing = db.rawQuery(
            "SELECT public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at FROM contacts WHERE identity_id = ? LIMIT 1",
            arrayOf(peer),
          ).use { cursor ->
            if (!cursor.moveToFirst()) null else JSONObject()
              .put("publicKey", cursor.getString(0)).put("encPublicKey", cursor.getString(1))
              .put("nickname", cursor.getString(2)).put("remark", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3))
              .put("status", cursor.getString(4)).put("installationId", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
              .put("lastSeenAt", if (cursor.isNull(6)) JSONObject.NULL else cursor.getLong(6))
              .put("createdAt", cursor.getLong(7)).put("updatedAt", cursor.getLong(8))
          }
          state = when {
            blocked || existing?.optString("status") == "blocked" -> "blocked"
            existing?.optString("status") == "accepted" -> "accepted"
            existing?.optString("status") == "incoming" && existing.optLong("updatedAt") > 0L && now - existing.optLong("updatedAt") > 600_000L -> "expired"
            else -> {
              val preserveClock = existing?.optString("status") == "incoming" && existing.optLong("updatedAt") > 0L
              db.execSQL(
                """INSERT INTO contacts (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at)
                  VALUES (?, ?, ?, ?, ?, 'incoming', ?, ?, ?, ?)
                  ON CONFLICT(identity_id) DO UPDATE SET public_key=excluded.public_key,
                    enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE contacts.enc_public_key END,
                    nickname=excluded.nickname, status='incoming', installation_id=excluded.installation_id,
                    last_seen_at=excluded.last_seen_at, updated_at=excluded.updated_at""".trimIndent(),
                arrayOf<Any?>(peer, publicKey, encPublicKey.ifEmpty { existing?.optString("encPublicKey").orEmpty() }, nickname,
                  existing?.optString("remark")?.takeUnless { it == "null" }, installationId.ifEmpty { existing?.optString("installationId")?.takeUnless { it == "null" } },
                  now, existing?.optLong("createdAt")?.takeIf { it > 0L } ?: now,
                  if (preserveClock) existing!!.getLong("updatedAt") else now),
              )
              changed = !preserveClock
              "incoming"
            }
          }
          if (state == "incoming") {
            val noticeName = existing?.optString("remark")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
              ?: nickname
            val noticeConflict = if (changed) {
              "ON CONFLICT(id) DO UPDATE SET title=excluded.title, body=excluded.body, peer_identity_id=excluded.peer_identity_id, created_at=excluded.created_at, dismissed_at=NULL"
            } else {
              // Retries must not resurrect a dismissed notice or move it to the top.
              "ON CONFLICT(id) DO NOTHING"
            }
            db.execSQL(
              "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, 'friend_incoming', 'contacts', ?, 'Accept or reject in Contacts.', ?, NULL, ?, NULL) " + noticeConflict,
              arrayOf<Any?>("friend_incoming:$peer", "$noticeName wants to be friends", peer, now),
            )
          }
          db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (error == null && changed) NativeChatChanges.signal()
      main.post { complete(state, error) }
    }
  }

  /** Commit an authenticated remote friend-accept event and its conversation atomically. */
  fun processInboundFriendAccept(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var state: String? = null
      var changed = false
      var acceptedOwner = ""
      var acceptedPeer = ""
      val error = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim()
        val peer = request.getString("peerIdentityId").trim()
        acceptedOwner = owner
        acceptedPeer = peer
        val expectedSender = request.getString("expectedSenderIdentityId").trim()
        val publicKey = request.optString("publicKey").trim().lowercase()
        val encPublicKey = request.optString("encPublicKey").trim().lowercase()
        val nickname = request.optString("nickname").trim().take(40)
        val installationId = request.optString("installationId").trim().take(160)
        val now = request.getLong("now")
        require(owner.matches(Regex("[a-f0-9]{32}")) && peer.matches(Regex("[a-f0-9]{32}")) && owner != peer && expectedSender == peer)
        require(publicKey.matches(Regex("[a-f0-9]{64}")) && LanSign.deriveIdentityId(publicKey) == peer) { "Friend accept identity does not match its public key" }
        require(encPublicKey.isEmpty() || encPublicKey.matches(Regex("[a-f0-9]{64}")))
        require(nickname.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val active = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
          require(active == owner) { "Active identity changed while receiving friend acceptance" }
          val existing = db.rawQuery("SELECT status, enc_public_key, nickname, remark, installation_id, created_at FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { cursor ->
            if (!cursor.moveToFirst()) null else JSONObject()
              .put("status", cursor.getString(0)).put("encPublicKey", cursor.getString(1)).put("nickname", cursor.getString(2))
              .put("remark", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3))
              .put("installationId", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4)).put("createdAt", cursor.getLong(5))
          }
          val blocked = existing?.optString("status") == "blocked" || db.rawQuery(
            "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(owner, peer),
          ).use { it.moveToFirst() }
          if (blocked) {
            state = "blocked"
          } else {
            val wasAccepted = existing?.optString("status") == "accepted"
            db.execSQL(
              """INSERT INTO contacts (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'accepted', ?, ?, ?, ?)
                ON CONFLICT(identity_id) DO UPDATE SET public_key=excluded.public_key,
                  enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE contacts.enc_public_key END,
                  nickname=excluded.nickname, status='accepted', installation_id=excluded.installation_id,
                  last_seen_at=excluded.last_seen_at, updated_at=excluded.updated_at""".trimIndent(),
              arrayOf<Any?>(peer, publicKey, encPublicKey.ifEmpty { existing?.optString("encPublicKey").orEmpty() }, nickname,
                existing?.optString("remark")?.takeUnless { it == "null" }, installationId.ifEmpty { existing?.optString("installationId")?.takeUnless { it == "null" } },
                now, existing?.optLong("createdAt")?.takeIf { it > 0L } ?: now, now),
            )
            if (!wasAccepted) {
              db.execSQL("DELETE FROM relation_stubs WHERE relation_type = 'friend' AND peer_or_group_id = ?", arrayOf(peer))
              db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peer))
              db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ? AND kind IN ('friend_request','friend_accept','friend_reject','friend_delete')", arrayOf(peer))
            } else {
              db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE peer_identity_id = ? AND kind = 'friend_request' AND acked_at IS NULL", arrayOf<Any?>(now, peer))
            }
            val conversationId = "p2p:${listOf(owner, peer).sorted().joinToString(":")}"
            db.execSQL(
              "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, NULL, 'p2p', ?, NULL, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id=excluded.peer_identity_id, group_id=NULL, kind='p2p', updated_at=MAX(conversations.updated_at, excluded.updated_at)",
              arrayOf<Any?>(conversationId, peer, now),
            )
            val noticeName = existing?.optString("remark")?.trim()?.takeIf { it.isNotBlank() && it != "null" }
              ?: nickname
            if (!wasAccepted) {
              db.execSQL(
                "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, 'friend_accepted', 'contacts', ?, 'Tap to start chatting.', ?, NULL, ?, NULL) " +
                  "ON CONFLICT(id) DO UPDATE SET title=excluded.title, body=excluded.body, peer_identity_id=excluded.peer_identity_id, created_at=excluded.created_at, dismissed_at=NULL",
                arrayOf<Any?>("friend_accepted:$peer", "$noticeName accepted your friend request", peer, now),
              )
            }
            changed = !wasAccepted
            state = if (wasAccepted) "accepted_existing" else "accepted_changed"
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && state == "accepted_changed") {
        NativeLanTransportDispatch.clearP2pSession(acceptedOwner, acceptedPeer)
      }
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(state, error) }
    }
  }

  /** Apply a remote friend-reject and acknowledge its queued request without JS read/write hops. */
  fun processInboundFriendReject(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val error = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim()
        val peer = request.getString("peerIdentityId").trim()
        val expectedSender = request.getString("expectedSenderIdentityId").trim()
        val now = request.getLong("now")
        require(owner.matches(Regex("[a-f0-9]{32}")) && peer.matches(Regex("[a-f0-9]{32}")) && owner != peer && expectedSender == peer)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val active = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
          require(active == owner) { "Active identity changed while receiving friend rejection" }
          val status = db.rawQuery("SELECT status FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { if (it.moveToFirst()) it.getString(0) else null }
          if (status == "requested") {
            db.execSQL("UPDATE contacts SET status = 'rejected', updated_at = ? WHERE identity_id = ? AND status = 'requested'", arrayOf<Any?>(now, peer))
            changed = true
          }
          db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE kind = 'friend_incoming' AND peer_identity_id = ? AND dismissed_at IS NULL", arrayOf<Any?>(now, peer))
          db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE peer_identity_id = ? AND kind = 'friend_request' AND acked_at IS NULL", arrayOf<Any?>(now, peer))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(error == null, error) }
    }
  }

  /** Bind nickname control to its authenticated sender and update contact/roster in one write transaction. */
  fun processInboundNicknameUpdate(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      var processed = false
      val error = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim()
        val peer = request.getString("peerIdentityId").trim()
        val expectedSender = request.getString("expectedSenderIdentityId").trim()
        val nickname = request.getString("nickname").trim().take(40)
        val publicKey = request.optString("publicKey").trim().lowercase()
        val groupId = request.optString("groupId").trim().takeIf { it.isNotBlank() && it != "null" }
        val now = request.getLong("now")
        require(owner.matches(Regex("[a-f0-9]{32}")) && peer.matches(Regex("[a-f0-9]{32}")) && owner != peer && expectedSender == peer)
        require(nickname.isNotBlank())
        require(publicKey.isEmpty() || publicKey.matches(Regex("[a-f0-9]{64}")) && LanSign.deriveIdentityId(publicKey) == peer) { "Nickname update identity does not match its public key" }
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val active = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
          require(active == owner) { "Active identity changed while receiving nickname update" }
          if (groupId != null) {
            val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, peer)).use { it.moveToFirst() }
            if (member) {
              db.execSQL("UPDATE group_members SET nickname = ?, nickname_is_custom = 1 WHERE group_id = ? AND identity_id = ?", arrayOf(nickname, groupId, peer))
              changed = true
              processed = true
            }
          } else {
            val contact = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { it.moveToFirst() }
            if (contact) {
              if (publicKey.isNotBlank()) {
                db.execSQL("UPDATE contacts SET nickname = ?, public_key = ?, updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(nickname, publicKey, now, peer))
              } else {
                db.execSQL("UPDATE contacts SET nickname = ?, updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(nickname, now, peer))
              }
            }
            val rosterRows = db.compileStatement("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0").run {
              bindString(1, nickname); bindString(2, peer); executeUpdateDelete()
            }
            changed = contact || rosterRows > 0
            processed = true
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(error == null && processed, error) }
    }
  }

  /** Decide whether an authenticated group invite may proceed before RN performs the remaining join orchestration. */
  fun evaluateInboundGroupInvite(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val appContext = context.applicationContext
      val result = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim().lowercase()
        val groupId = request.getString("groupId").trim().lowercase()
        val sender = request.getString("senderIdentityId").trim().lowercase()
        val inviter = request.getString("inviterIdentityId").trim().lowercase()
        val inviterPublicKey = request.optString("inviterPublicKey").trim().lowercase()
        val inviteExpiry = request.optLong("expiredAt", 0L)
        require(owner.matches(Regex("[a-f0-9]{32}")) && groupId.matches(Regex("[a-f0-9]{32}")))
        require(sender.matches(Regex("[a-f0-9]{32}")) && inviter.matches(Regex("[a-f0-9]{32}")))
        if (inviter != sender || inviteExpiry < System.currentTimeMillis()) return@runCatching "ignored"
        if (inviterPublicKey.isNotBlank() &&
          (!inviterPublicKey.matches(Regex("[a-f0-9]{64}")) || LanSign.deriveIdentityId(inviterPublicKey) != sender)
        ) return@runCatching "ignored"
        val db = database(appContext)
        requireActiveOwner(db, owner, "evaluating a group invitation")
        val salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null)
          .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
        val leftStub = salt.isNotBlank() && NativeMessageCrypto.sha256("$owner|$groupId|$salt|group").let { hash ->
          db.rawQuery("SELECT 1 FROM relation_stubs WHERE stub_hash = ? LIMIT 1", arrayOf(hash)).use { it.moveToFirst() }
        }
        val alreadyMember = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { it.moveToFirst() }
        if (leftStub || alreadyMember) {
          db.beginTransaction()
          try {
            db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE kind = 'group_join_request' AND group_id = ? AND acked_at IS NULL", arrayOf<Any?>(System.currentTimeMillis(), groupId))
            db.setTransactionSuccessful()
          } finally { db.endTransaction() }
          return@runCatching if (leftStub) "ignored" else "already_member"
        }
        val selfGrant = runCatching {
          NativeIdentityKeyVault(appContext).read("group.grant.public.$groupId")?.trim()?.lowercase().orEmpty()
        }.getOrDefault("")
        val chain = request.optJSONArray("grantChain") ?: JSONArray()
        val chainHolder = (0 until chain.length()).map { chain.getJSONObject(it) }
          .sortedBy { it.optInt("sequence", -1) }.lastOrNull()?.let {
            it.optString("granteePub").ifBlank { it.optString("granteeIdentityPub") }.trim().lowercase()
          }.orEmpty()
        val hasPendingRequest = db.rawQuery("SELECT 1 FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? LIMIT 1", arrayOf(groupId)).use { it.moveToFirst() }
        if (hasPendingRequest || (selfGrant.isNotBlank() && chainHolder == selfGrant)) "accept" else "ignored"
      }
      main.post { complete(result.getOrNull(), result.exceptionOrNull()) }
    }
  }

  /** Evaluate an authenticated Android group invite and commit eligible joins without JS policy hops. */
  fun processInboundGroupInvite(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val request = runCatching { JSONObject(raw) }.getOrElse { complete(null, it); return }
    val owner = request.optString("ownerIdentityId").trim().lowercase()
    val sender = request.optString("senderIdentityId").trim().lowercase()
    val invite = runCatching { request.getJSONObject("invite") }.getOrElse { complete(null, it); return }
    val groupId = invite.optString("groupId").trim().lowercase()
    val inviteType = invite.optString("groupType").ifBlank { "lan_unbound" }
    val now = request.optLong("now", System.currentTimeMillis())
    val evaluation = JSONObject()
      .put("ownerIdentityId", owner)
      .put("groupId", groupId)
      .put("senderIdentityId", sender)
      .put("inviterIdentityId", invite.optString("inviterIdentityId"))
      .put("inviterPublicKey", invite.optString("inviterPublicKey"))
      .put("expiredAt", invite.optLong("expiredAt", 0L))
      .put("grantChain", invite.optJSONArray("grantChain") ?: JSONArray())
      .toString()
    evaluateInboundGroupInvite(context, evaluation) { decision, decisionError ->
      if (decisionError != null) {
        complete(null, decisionError)
        return@evaluateInboundGroupInvite
      }
      when (decision) {
        "ignored" -> complete(JSONObject().put("kind", "ignored").toString(), null)
        "already_member" -> recordGroupJoinedActivityNotice(context, groupId, now) { _, noticeError ->
          if (noticeError != null) complete(null, noticeError)
          else complete(JSONObject().put("kind", "group_joined").put("groupId", groupId).toString(), null)
        }
        "accept" -> {
          if (inviteType == "lan_bound") {
            // RN must present the foreground location permission prompt and
            // verify the current BSSID before the native join commit.
            complete(JSONObject().put("kind", "join_after_lan_bound_check").toString(), null)
          } else {
            val join = JSONObject()
              .put("selfIdentityId", owner)
              .put("authenticatedSenderIdentityId", sender)
              .put("invite", invite)
              .put("now", now)
              .toString()
            joinGroupFromInvite(context, join) { groupJson, joinError ->
              if (joinError != null) complete(null, joinError)
              else {
                val joinedId = runCatching { JSONObject(groupJson ?: "{}").optString("groupId") }.getOrDefault("")
                if (joinedId.isBlank()) complete(null, IllegalStateException("Native group join did not return a group"))
                else complete(JSONObject().put("kind", "group_joined").put("groupId", joinedId).toString(), null)
              }
            }
          }
        }
        else -> complete(JSONObject().put("kind", "ignored").toString(), null)
      }
    }
  }

  /** Validate a direct group announcement against native membership and live-peer state. */
  fun processInboundGroupAnnouncement(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      val appContext = context.applicationContext
      val result = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim().lowercase()
        val sender = request.getString("senderIdentityId").trim().lowercase()
        val body = request.getJSONObject("announcement")
        val groupId = body.optString("groupId").trim().lowercase()
        require(owner.matches(Regex("[a-f0-9]{32}")) && sender.matches(Regex("[a-f0-9]{32}")))
        requireActiveOwner(database(appContext), owner, "processing a group announcement")
        val alreadyMember = database(appContext).rawQuery(
          "SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1",
          arrayOf(groupId, owner),
        ).use { it.moveToFirst() }
        if (alreadyMember) false else NativeDiscoverySnapshot.recordAuthenticatedGroupAnnouncement(sender, body.toString())
      }
      val error = result.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result.getOrDefault(false), error) }
    }
  }

  /** Build, validate, persist, and announce an Android invite join from native identity and invite data. */
  fun joinGroupFromInvite(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val appContext = context.applicationContext
      val prepared = runCatching {
        val input = JSONObject(raw)
        val owner = input.getString("selfIdentityId").trim().lowercase()
        val authenticatedSender = input.optString("authenticatedSenderIdentityId").trim().lowercase()
        val invite = input.getJSONObject("invite")
        val groupId = invite.getString("groupId").trim().lowercase()
        val inviter = invite.getString("inviterIdentityId").trim().lowercase()
        val now = input.optLong("now", System.currentTimeMillis())
        val expiresAt = invite.optLong("expiredAt", 0L)
        require(owner.matches(Regex("[a-f0-9]{32}")) && groupId.matches(Regex("[a-f0-9]{32}")) && inviter.matches(Regex("[a-f0-9]{32}")))
        require(authenticatedSender == inviter) { "Group invite inviter does not match the authenticated sender" }
        require(expiresAt >= now) { "Invite expired" }
        val db = database(appContext)
        requireActiveOwner(db, owner, "joining a group")
        val self = db.rawQuery("SELECT public_key, enc_public_key, nickname FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(owner)).use { cursor ->
          require(cursor.moveToFirst()) { "Active identity is unavailable" }
          JSONObject().put("publicKey", cursor.getString(0).orEmpty().trim().lowercase())
            .put("encPublicKey", if (cursor.isNull(1)) "" else cursor.getString(1).trim().lowercase())
            .put("nickname", cursor.getString(2).orEmpty().trim().take(40))
        }
        val existing = db.rawQuery("SELECT group_epoch, group_root_public_key, bound_lan_hint, created_at FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { cursor ->
          if (!cursor.moveToFirst()) null else JSONObject()
            .put("groupEpoch", cursor.getInt(0)).put("groupRootPublicKey", if (cursor.isNull(1)) "" else cursor.getString(1))
            .put("boundLanHint", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2)).put("createdAt", cursor.getLong(3))
        }
        val name = invite.getString("groupName").trim().take(80)
        val groupType = invite.optString("groupType").ifBlank { "lan_unbound" }
        val groupEpoch = invite.optInt("groupEpoch", existing?.optInt("groupEpoch", 1) ?: 1).coerceAtLeast(1)
        val root = invite.optString("groupRootPublicKey").trim().ifBlank { existing?.optString("groupRootPublicKey").orEmpty() }.lowercase()
        require(name.isNotBlank() && root.matches(Regex("[a-f0-9]{64}"))) { "Invite is missing a valid group root" }
        require(groupType in setOf("lan_bound", "lan_unbound"))
        val inviteBound = invite.optString("boundLanHint").takeUnless { it.isBlank() || it == "null" }
        val bound = inviteBound ?: existing?.optString("boundLanHint")?.takeUnless { it.isBlank() || it == "null" }
        val grantPublicKey = NativeGroupGrantKeyStore.ensurePublicKey(appContext, groupId).trim().lowercase()
        val members = JSONArray()
        val inviteMembers = invite.optJSONArray("members") ?: JSONArray()
        for (index in 0 until inviteMembers.length()) {
          val member = inviteMembers.optJSONObject(index) ?: continue
          val memberId = member.optString("identityId").trim().lowercase()
          if (memberId.isBlank()) continue
          members.put(JSONObject().put("groupId", groupId).put("identityId", memberId)
            .put("publicKey", member.optString("publicKey").trim().lowercase())
            .put("grantPublicKey", member.optString("grantPublicKey").trim().lowercase())
            .put("encPublicKey", member.optString("encPublicKey").trim().lowercase())
            .put("nickname", member.optString("nickname").trim().ifBlank { memberId.take(8) }.take(40)).put("joinedAt", now))
        }
        val inviterRow = (0 until inviteMembers.length()).mapNotNull { inviteMembers.optJSONObject(it) }
          .firstOrNull { it.optString("identityId").equals(inviter, true) }
        members.put(JSONObject().put("groupId", groupId).put("identityId", inviter)
          .put("publicKey", invite.optString("inviterPublicKey").trim().ifBlank { inviterRow?.optString("publicKey").orEmpty() }.lowercase())
          .put("grantPublicKey", inviterRow?.optString("grantPublicKey").orEmpty().trim().lowercase())
          .put("encPublicKey", inviterRow?.optString("encPublicKey").orEmpty().trim().lowercase())
          .put("nickname", invite.optString("inviterNickname").trim().ifBlank { inviterRow?.optString("nickname").orEmpty().ifBlank { inviter.take(8) } }.take(40)).put("joinedAt", now))
        members.put(JSONObject().put("groupId", groupId).put("identityId", owner).put("publicKey", self.getString("publicKey"))
          .put("grantPublicKey", grantPublicKey).put("encPublicKey", self.getString("encPublicKey"))
          .put("nickname", self.getString("nickname")).put("joinedAt", now))

        var salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
        if (salt.isBlank()) {
          salt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
          db.execSQL("INSERT INTO settings (key, value) VALUES ('relationStubSalt', ?) ON CONFLICT(key) DO NOTHING", arrayOf(salt))
          salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use { cursor -> require(cursor.moveToFirst()); cursor.getString(0).trim() }
        }
        val stubHash = NativeMessageCrypto.sha256("$owner|$groupId|$salt|group")
        val group = JSONObject().put("groupId", groupId).put("groupName", name).put("groupType", groupType)
          .put("groupEpoch", groupEpoch).put("groupRootPublicKey", root)
          .put("boundLanHint", bound ?: JSONObject.NULL).put("createdAt", existing?.optLong("createdAt", now) ?: now).put("joinedAt", now)
        val chain = invite.optJSONArray("grantChain") ?: JSONArray()
        require(chain.length() > 0) { "Invite missing grant chain — membership cannot be certified" }
        val holder = (0 until chain.length()).map { chain.getJSONObject(it) }.sortedBy { it.optInt("sequence", -1) }.lastOrNull()?.let {
          it.optString("granteePub").ifBlank { it.optString("granteeIdentityPub") }.trim().lowercase()
        }.orEmpty()
        val commit = JSONObject().put("selfIdentityId", owner).put("group", group).put("members", members)
          .put("conversationId", "group:$groupId").put("now", now).put("relationStubHash", stubHash)
          .put("grantChain", chain).put("inviterIdentityId", inviter).put("inviteExpiredAt", expiresAt)
        Triple(commit.toString(), owner, JSONObject().put("groupId", groupId).put("inviterIdentityId", inviter)
          .put("selfGrantPublicKey", grantPublicKey).put("requestRoster", true)
          .put("requestGrantExtension", holder != grantPublicKey))
      }
      if (prepared.isFailure) {
        val error = prepared.exceptionOrNull()
        if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
        main.post { complete(null, error) }
        return@execute
      }
      val (commitRaw, owner, finishOptions) = prepared.getOrThrow()
      commitJoinedGroupSnapshot(context, commitRaw) { commitError ->
        if (commitError != null) {
          complete(null, commitError)
        } else {
          completeJoinedGroupInvite(context, JSONObject(finishOptions.toString()).put("ownerIdentityId", owner).toString()) {
            complete(JSONObject(commitRaw).getJSONObject("group").toString(), null)
          }
        }
      }
    }
  }

  /** Commit group invite membership seed rows as one owner-checked transaction. */
  fun commitJoinedGroupSnapshot(context: Context, raw: String, complete: (Throwable?) -> Unit) {
    val joinedGroupId = runCatching { JSONObject(raw).getJSONObject("group").getString("groupId").trim() }.getOrNull()
    mutate(context, { error ->
      if (error == null && !joinedGroupId.isNullOrBlank()) NativeGroupPeerHelloDispatch.rosterChanged(joinedGroupId)
      complete(error)
    }) { db ->
    val request = JSONObject(raw)
    val owner = request.getString("selfIdentityId").trim()
    val group = request.getJSONObject("group")
    val groupId = group.getString("groupId").trim().lowercase()
    val groupName = group.getString("groupName").trim().take(80)
    val groupType = group.getString("groupType")
    val groupEpoch = group.getLong("groupEpoch")
    val rootPublicKey = group.getString("groupRootPublicKey").trim().lowercase()
    val conversationId = request.getString("conversationId").trim()
    val now = request.getLong("now")
    val inviteExpiredAt = request.optLong("inviteExpiredAt", Long.MAX_VALUE)
    val members = request.optJSONArray("members") ?: JSONArray()
    val grantChain = request.optJSONArray("grantChain")
    val inviterIdentityId = request.optString("inviterIdentityId").trim().lowercase()
    val relationStubHash = request.optString("relationStubHash").takeIf { it.matches(Regex("[a-fA-F0-9]{64}")) }
      ?: error("Group invitation relation state is unavailable")
    require(owner.matches(Regex("[a-f0-9]{32}")) && groupId.matches(Regex("[a-f0-9]{32}")) && inviterIdentityId.matches(Regex("[a-f0-9]{32}")))
    require(groupName.isNotBlank() && groupType in listOf("lan_bound", "lan_unbound") && groupEpoch > 0L)
    require(rootPublicKey.matches(Regex("[a-f0-9]{64}")))
    require(conversationId == "group:$groupId" && members.length() in 1..1024)
    require(now > 0L && inviteExpiredAt >= now) { "Group invitation expired" }
    db.beginTransaction()
    try {
      val active = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
      require(active == owner) { "Active identity changed while joining group" }
      val leftStubPresent = db.rawQuery("SELECT 1 FROM relation_stubs WHERE stub_hash = ? LIMIT 1", arrayOf(relationStubHash)).use { it.moveToFirst() }
      require(!leftStubPresent) { "Group invitation suppressed by a local leave" }
      val selfMemberPresent = (0 until members.length()).any { members.getJSONObject(it).optString("identityId").equals(owner, true) }
      require(selfMemberPresent) { "Group invitation is missing the local member" }
      db.execSQL(
        """INSERT INTO groups (group_id, group_name, group_type, group_epoch, group_key, group_root_public_key, bound_lan_hint, created_at, joined_at)
          VALUES (?, ?, ?, ?, '', ?, ?, ?, ?)
          ON CONFLICT(group_id) DO UPDATE SET group_name=excluded.group_name, group_type=excluded.group_type,
            group_epoch=excluded.group_epoch, group_root_public_key=excluded.group_root_public_key,
            bound_lan_hint=excluded.bound_lan_hint""".trimIndent(),
        arrayOf<Any?>(groupId, groupName, groupType, groupEpoch, rootPublicKey,
          group.optString("boundLanHint").takeUnless { it.isBlank() || it == "null" }, group.getLong("createdAt"), group.getLong("joinedAt")),
      )
      for (index in 0 until members.length()) {
        val member = members.getJSONObject(index)
        val memberId = member.getString("identityId").trim().lowercase()
        val nickname = member.getString("nickname").trim().take(40)
        val publicKey = member.optString("publicKey").trim().lowercase()
        val grantPublicKey = member.optString("grantPublicKey").trim().lowercase()
        val encPublicKey = member.optString("encPublicKey").trim().lowercase()
        require(memberId.matches(Regex("[a-f0-9]{32}")) && nickname.isNotBlank())
        require(publicKey.isEmpty() || publicKey.matches(Regex("[a-f0-9]{64}")) && LanSign.deriveIdentityId(publicKey) == memberId)
        require(grantPublicKey.isEmpty() || grantPublicKey.matches(Regex("[a-f0-9]{64}")))
        require(encPublicKey.isEmpty() || encPublicKey.matches(Regex("[a-f0-9]{64}")))
        db.execSQL(
          """INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key=excluded.public_key,
              grant_public_key=CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_members.grant_public_key END,
              enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_members.enc_public_key END,
              nickname=CASE WHEN group_members.nickname_is_custom=1 THEN group_members.nickname ELSE excluded.nickname END""".trimIndent(),
          arrayOf<Any?>(groupId, memberId, publicKey, grantPublicKey, encPublicKey, nickname, member.getLong("joinedAt")),
        )
      }
      if (grantChain != null) {
        require(grantChain.length() > 0 && NativeMessageCrypto.verifyGrantChain(grantChain.toString(), rootPublicKey, groupId)) {
          "Group invitation grant chain is invalid"
        }
        val links = (0 until grantChain.length()).map { grantChain.getJSONObject(it) }
          .sortedBy { it.optInt("sequence", -1) }
        val holder = links.lastOrNull()?.let {
          it.optString("granteePub").ifBlank { it.optString("granteeIdentityPub") }.trim().lowercase()
        }.orEmpty()
        val vaultedSelfGrant = runCatching {
          NativeIdentityKeyVault(context.applicationContext).read("group.grant.public.$groupId")?.trim()?.lowercase().orEmpty()
        }.getOrDefault("")
        val hasPendingJoin = db.rawQuery("SELECT 1 FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? LIMIT 1", arrayOf(groupId)).use { it.moveToFirst() }
        require(hasPendingJoin || (vaultedSelfGrant.isNotBlank() && holder == vaultedSelfGrant)) {
          "Group invitation has no matching pending request or local grant"
        }
        val targetMember = if (holder == vaultedSelfGrant) owner else inviterIdentityId
        if (targetMember.isNotBlank()) {
          val last = links.last()
          val digest = NativeMessageCrypto.sha256(links.joinToString("\n") { link ->
            val grantor = link.optString("grantorPub").ifBlank { link.optString("grantorIdentityPub") }
            val grantee = link.optString("granteePub").ifBlank { link.optString("granteeIdentityPub") }
            "${link.optString("groupId")}|${link.optInt("sequence")}|$grantor|$grantee|${link.optString("signature")}"
          })
          val chainJson = grantChain.toString()
          db.execSQL("""INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
            VALUES (?, ?, 'active', ?, ?, NULL, ?, ?, ?)
            ON CONFLICT(group_id, member_id) DO UPDATE SET status='active', grant_chain_digest=excluded.grant_chain_digest,
              grant_chain_json=excluded.grant_chain_json, leave_tombstone_fp=NULL,
              event_time=MAX(group_view_records.event_time, excluded.event_time), signature=excluded.signature, signer_identity=excluded.signer_identity
            WHERE group_view_records.status!='left' OR excluded.event_time>group_view_records.event_time""".trimIndent(),
            arrayOf<Any?>(groupId, targetMember, digest, chainJson, now, last.optString("signature"), targetMember))
          val viewRoot = NativeAppRepository.groupViewRoot(db, groupId)
          db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, '0', NULL, ?) ON CONFLICT(group_id) DO UPDATE SET group_mergle_root=excluded.group_mergle_root",
            arrayOf<Any?>(groupId, viewRoot))
        }
      }
      db.execSQL("DELETE FROM relation_stubs WHERE stub_hash = ?", arrayOf(relationStubHash))
      db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE kind = 'group_join_request' AND group_id = ? AND acked_at IS NULL", arrayOf<Any?>(now, groupId))
      db.execSQL(
        "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, NULL, ?, 'group', ?, NULL, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id=NULL, group_id=excluded.group_id, kind='group', updated_at=excluded.updated_at",
        arrayOf<Any?>(conversationId, groupId, now),
      )
      val joinedAt = group.optLong("joinedAt", now)
      val instanceKey = "$groupId:$joinedAt"
      db.execSQL(
        "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, 'group_joined', 'groups', ?, 'Tap to open the group chat.', NULL, ?, ?, NULL) ON CONFLICT(id) DO NOTHING",
        arrayOf<Any?>("group_joined:$instanceKey", "You joined “$groupName”", groupId, now),
      )
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }
  }

  /** Finish an Android invite join without bouncing group protocol decisions through RN. */
  fun completeJoinedGroupInvite(context: Context, raw: String, complete: (Throwable?) -> Unit) {
    worker.execute {
      val appContext = context.applicationContext
      val result = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim().lowercase()
        val groupId = request.getString("groupId").trim().lowercase()
        val inviter = request.optString("inviterIdentityId").trim().lowercase()
        val selfGrant = request.optString("selfGrantPublicKey").trim().lowercase()
        val requestRoster = request.optBoolean("requestRoster", false)
        val requestGrant = request.optBoolean("requestGrantExtension", false)
        require(owner.matches(Regex("[a-f0-9]{32}")) && groupId.matches(Regex("[a-f0-9]{32}")))
        requireActiveOwner(database(appContext), owner, "finishing a group invitation")
        require(database(appContext).rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { it.moveToFirst() }) {
          "Active identity is not a member of the joined group"
        }
        require(inviter.isBlank() || inviter.matches(Regex("[a-f0-9]{32}")))
        require(selfGrant.isBlank() || selfGrant.matches(Regex("[a-f0-9]{64}")))
        Triple(owner, groupId, JSONObject()
          .put("inviterIdentityId", inviter)
          .put("selfGrantPublicKey", selfGrant)
          .put("requestRoster", requestRoster && inviter.isNotBlank())
          .put("requestGrantExtension", requestGrant && inviter.isNotBlank()))
      }
      if (result.isFailure) {
        main.post { complete(result.exceptionOrNull()) }
        return@execute
      }
      val (owner, groupId, options) = result.getOrThrow()
      main.post {
        broadcastGroupSyncFromDatabase(context, owner, groupId, "join", null) {
          val inviter = options.optString("inviterIdentityId")
          val requests = mutableListOf<JSONObject>()
          if (options.optBoolean("requestRoster")) {
            requests += JSONObject().put("selfIdentityId", owner).put("peerIdentityId", inviter)
              .put("prefix", "qc:group_sync_request:").put("body", JSONObject().put("groupId", groupId))
          }
          if (options.optBoolean("requestGrantExtension")) {
            requests += JSONObject().put("selfIdentityId", owner).put("peerIdentityId", inviter)
              .put("prefix", "qc:group_grant_request:")
              .put("body", JSONObject().put("groupId", groupId).put("granteeIdentityId", owner)
                .put("granteeGrantPub", options.optString("selfGrantPublicKey")))
          }
          if (requests.isEmpty()) {
            complete(null)
          } else {
            var remaining = requests.size
            requests.forEach { sendRequest ->
              NativeLanTransportDispatch.sendSystemMessage(sendRequest.toString()) {
                synchronized(requests) {
                  remaining -= 1
                  if (remaining == 0) main.post { complete(null) }
                }
              }
            }
          }
        }
      }
    }
  }

  /** Resolve peer labels, update contact liveness and fill roster metadata atomically. */
  fun syncDiscoveredPeerMetadata(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      val error = runCatching {
        val value = JSONObject(raw)
        val id = value.getString("identityId").trim()
        val incomingNickname = value.optString("nickname")
        val stubNickname = id.take(8)
        val incomingPublicKey = value.optString("publicKey").trim()
        val incomingEncPublicKey = value.optString("encPublicKey").trim()
        val incomingInstallationId = value.optString("installationId")
        val now = value.getLong("now")
        require(id.isNotBlank() && now > 0)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val old = db.rawQuery(
            "SELECT public_key, enc_public_key, nickname, remark, status, installation_id, created_at, updated_at FROM contacts WHERE identity_id = ? LIMIT 1",
            arrayOf(id),
          ).use { cursor ->
            if (!cursor.moveToFirst()) null else JSONObject()
              .put("public_key", cursor.getString(0).orEmpty())
              .put("enc_public_key", cursor.getString(1).orEmpty())
              .put("nickname", cursor.getString(2).orEmpty())
              .put("remark", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3))
              .put("status", cursor.getString(4))
              .put("installation_id", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
              .put("created_at", cursor.getLong(6)).put("updated_at", cursor.getLong(7))
          }
          fun isStubNickname(candidate: String): Boolean {
            val trimmed = candidate.trim()
            return trimmed.isEmpty() || trimmed == stubNickname || trimmed == id
          }
          val oldNickname = old?.optString("nickname").orEmpty()
          val nickname = if (!isStubNickname(incomingNickname)) incomingNickname
            else if (!isStubNickname(oldNickname)) oldNickname
            else incomingNickname.ifEmpty { oldNickname.ifEmpty { stubNickname } }
          require(nickname.trim().isNotEmpty())
          val publicKey = incomingPublicKey.ifEmpty { old?.optString("public_key").orEmpty() }
          val encPublicKey = incomingEncPublicKey.ifEmpty { old?.optString("enc_public_key").orEmpty() }
          val remark = old?.opt("remark")?.takeUnless { it == JSONObject.NULL }
          val status = old?.optString("status")?.takeIf { it in listOf("discovered", "requested", "incoming", "accepted", "rejected", "blocked") } ?: "discovered"
          val installationId = incomingInstallationId.ifEmpty { old?.optString("installation_id")?.takeUnless { it == "null" }.orEmpty() }
          val createdAt = if (old != null) old.optLong("created_at") else now
          val updatedAt = if (old != null) old.optLong("updated_at") else now
          db.execSQL(
            "INSERT INTO contacts (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) " +
              "ON CONFLICT(identity_id) DO UPDATE SET public_key = excluded.public_key, enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE contacts.enc_public_key END, nickname = excluded.nickname, remark = excluded.remark, status = excluded.status, installation_id = excluded.installation_id, last_seen_at = excluded.last_seen_at, updated_at = excluded.updated_at",
            arrayOf<Any?>(id, publicKey, encPublicKey, nickname, remark, status, installationId.ifEmpty { null }, now, createdAt, updatedAt),
          )
          if (nickname == stubNickname || nickname == id) {
            db.execSQL("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0 AND (nickname IS NULL OR nickname = '' OR nickname = ? OR nickname = ?)", arrayOf(nickname, id, stubNickname, id))
          } else {
            db.execSQL("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0", arrayOf(nickname, id))
          }
          if (publicKey.isNotBlank()) {
            db.execSQL("UPDATE group_members SET public_key = ? WHERE identity_id = ? AND (public_key IS NULL OR public_key = '')", arrayOf(publicKey, id))
          }
          val rosterReconciled = reconcileGroupMembersForPeerInTransaction(db, id, nickname, stubNickname, publicKey)
          db.setTransactionSuccessful()
          result = JSONObject()
            .put("identity_id", id).put("public_key", publicKey).put("enc_public_key", encPublicKey)
            .put("nickname", nickname).put("remark", remark ?: JSONObject.NULL).put("status", status)
            .put("installation_id", installationId.ifEmpty { JSONObject.NULL }).put("last_seen_at", now)
            .put("created_at", createdAt).put("updated_at", updatedAt)
            .put("roster_reconciliation_handled", true).put("roster_reconciled", rosterReconciled).toString()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (error == null) NativeChatChanges.signal()
      main.post { complete(result, error) }
    }
  }

  /** Merge stale roster aliases as part of the discovered-contact transaction. */
  private fun reconcileGroupMembersForPeerInTransaction(
    db: SQLiteDatabase,
    identityId: String,
    nickname: String,
    stubNickname: String,
    publicKey: String,
  ): Boolean {
    data class Member(val groupId: String, val identityId: String, val publicKey: String, val nickname: String, val joinedAt: Long)
    fun members(sql: String, args: Array<String>): List<Member> = db.rawQuery(sql, args).use { cursor ->
      buildList {
        while (cursor.moveToNext()) add(Member(cursor.getString(0), cursor.getString(1), cursor.getString(2) ?: "", cursor.getString(3) ?: "", cursor.getLong(4)))
      }
    }
    var changed = false
    fun migrate(row: Member) {
      if (row.identityId == identityId) return
      val resolvedPublicKey = publicKey.ifBlank { row.publicKey }
      val resolvedNickname = nickname.ifBlank { row.nickname }
      db.execSQL("""INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
        VALUES (?, ?, ?, '', '', ?, ?) ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key = excluded.public_key,
        grant_public_key = CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_members.grant_public_key END,
        enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_members.enc_public_key END,
        nickname = CASE WHEN group_members.nickname_is_custom = 1 THEN group_members.nickname ELSE excluded.nickname END""".trimIndent(),
        arrayOf<Any?>(row.groupId, identityId, resolvedPublicKey, resolvedNickname, row.joinedAt))
      db.delete("group_members", "group_id = ? AND identity_id = ?", arrayOf(row.groupId, row.identityId))
      changed = true
    }
    if (publicKey.isNotBlank()) {
      members("SELECT group_id, identity_id, public_key, nickname, joined_at FROM group_members WHERE public_key = ? AND identity_id != ?", arrayOf(publicKey, identityId)).forEach(::migrate)
    }
    if (nickname.isNotBlank() && nickname != stubNickname && nickname != identityId) {
      members("SELECT group_id, identity_id, public_key, nickname, joined_at FROM group_members WHERE lower(nickname) = lower(?) AND identity_id != ?", arrayOf(nickname, identityId)).forEach { row ->
        val count = db.rawQuery("SELECT COUNT(*) FROM group_members WHERE group_id = ? AND lower(nickname) = lower(?)", arrayOf(row.groupId, nickname)).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
        if (count != 1) return@forEach
        if (row.publicKey.isNotBlank() && publicKey.isNotBlank() && row.publicKey != publicKey) return@forEach
        migrate(row)
      }
    }
    return changed
  }

  fun deleteContact(context: Context, identityId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(identityId.isNotBlank())
    db.beginTransaction()
    try {
      val p2p = "SELECT conversation_id FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?"
      val privateMessages = "group_id IS NULL AND (message_from = ? OR message_to = ? OR sender_identity_id = ?)"
      db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE conversation_id IN ($p2p))", arrayOf(identityId))
      db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE conversation_id IN ($p2p))", arrayOf(identityId))
      db.execSQL("DELETE FROM messages WHERE conversation_id IN ($p2p)", arrayOf(identityId))
      db.execSQL("DELETE FROM file_announcements WHERE conversation_id IN ($p2p)", arrayOf(identityId))
      db.execSQL("DELETE FROM drafts WHERE draft_key IN ($p2p)", arrayOf(identityId))
      db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE $privateMessages)", arrayOf(identityId, identityId, identityId))
      db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE $privateMessages)", arrayOf(identityId, identityId, identityId))
      db.execSQL("DELETE FROM messages WHERE $privateMessages", arrayOf(identityId, identityId, identityId))
      db.execSQL("DELETE FROM file_announcements WHERE group_id IS NULL AND sender_identity_id = ?", arrayOf(identityId))
      db.execSQL("DELETE FROM contacts WHERE identity_id = ?", arrayOf(identityId))
      db.execSQL("DELETE FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?", arrayOf(identityId))
      db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(identityId))
      db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ?", arrayOf(identityId))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Delete a friend relationship, persist its tombstone, and queue the signed control packet atomically. */
  fun deleteContactAndQueueFriendDelete(
    context: Context,
    peerIdentityId: String,
    expectedOwnerIdentityId: String? = null,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      var changed = false
      var owner = ""
      val now = System.currentTimeMillis()
      val error = runCatching {
        require(peerIdentityId.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
          }
          require(owner.isNotBlank() && owner != peerIdentityId) { "Invalid active identity or friend" }
          require(expectedOwnerIdentityId.isNullOrBlank() || owner == expectedOwnerIdentityId.trim()) {
            "Active identity changed. Reopen the profile and try again."
          }
          val contact = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peerIdentityId)).use { it.moveToFirst() }
          require(contact) { "Contact is no longer available" }
          var salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
          }
          if (salt.isBlank()) {
            salt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            db.execSQL("INSERT INTO settings (key, value) VALUES ('relationStubSalt', ?) ON CONFLICT(key) DO NOTHING", arrayOf(salt))
            salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use { cursor ->
              require(cursor.moveToFirst()) { "Could not initialize relation tombstone salt" }
              cursor.getString(0)
            }
          }
          val stubHash = MessageDigest.getInstance("SHA-256")
            .digest("$owner|$peerIdentityId|$salt|friend".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
          db.execSQL("INSERT OR REPLACE INTO relation_stubs (stub_hash, relation_type, peer_or_group_id, created_at) VALUES (?, 'friend', ?, ?)", arrayOf<Any?>(stubHash, peerIdentityId, now))

          val identity = db.rawQuery("SELECT public_key FROM identities WHERE identity_id = ? LIMIT 1", arrayOf(owner)).use { cursor ->
            require(cursor.moveToFirst()) { "Active identity is unavailable" }
            cursor.getString(0).orEmpty()
          }
          val signature = runCatching {
            val privateKey = NativeIdentityKeyVault(context.applicationContext).read("identity.private.$owner")
              ?: error("Identity signing key is unavailable")
            NativeMessageCrypto.sign("friend_delete|$owner|$now", privateKey)
          }.getOrDefault("")
          val actionId = "friend_delete:$peerIdentityId"
          val payload = JSONObject()
            .put("identityId", owner)
            .put("deletedAt", now)
            .put("publicKey", identity)
            .put("signature", signature)
            .toString()

          db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE conversation_id IN (SELECT conversation_id FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?))", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE conversation_id IN (SELECT conversation_id FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?))", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM messages WHERE conversation_id IN (SELECT conversation_id FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?)", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE group_id IS NULL AND (message_from = ? OR message_to = ? OR sender_identity_id = ?))", arrayOf(peerIdentityId, peerIdentityId, peerIdentityId))
          db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE group_id IS NULL AND (message_from = ? OR message_to = ? OR sender_identity_id = ?))", arrayOf(peerIdentityId, peerIdentityId, peerIdentityId))
          db.execSQL("DELETE FROM messages WHERE group_id IS NULL AND (message_from = ? OR message_to = ? OR sender_identity_id = ?)", arrayOf(peerIdentityId, peerIdentityId, peerIdentityId))
          db.execSQL("DELETE FROM file_announcements WHERE conversation_id IN (SELECT conversation_id FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?)", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM file_announcements WHERE group_id IS NULL AND sender_identity_id = ?", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM drafts WHERE draft_key IN (SELECT conversation_id FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?)", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM contacts WHERE identity_id = ?", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peerIdentityId))
          db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ?", arrayOf(peerIdentityId))
          db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'friend_delete', ?, NULL, ?, ?, NULL, NULL)", arrayOf<Any?>(actionId, peerIdentityId, payload, now))
          db.setTransactionSuccessful()
          changed = true
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && changed) {
        NativeChatChanges.signal()
        NativeLanTransportDispatch.clearP2pSession(owner, peerIdentityId)
        NativePendingLanActionDispatcher.flush(
          context.applicationContext,
          owner,
          now,
          15_000L,
          600_000L,
          300_000L,
          5_000L,
          8_000L,
        ) { _, dispatchError ->
          if (dispatchError != null) Log.w("ChatThread", "Friend-delete message queued for retry", dispatchError)
          main.post { complete(owner, null) }
        }
      } else main.post { complete(null, error) }
    }
  }

  fun demoteContactToStranger(context: Context, identityId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(identityId.isNotBlank())
    db.beginTransaction()
    try {
      db.execSQL("UPDATE contacts SET status = 'discovered', updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(System.currentTimeMillis(), identityId))
      val changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
      if (changed) {
        db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(identityId))
        db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ?", arrayOf(identityId))
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Backfill legacy group conversation rows and return only the active identity's threads. */
  fun visibleConversations(context: Context, identityId: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: org.json.JSONArray? = null
      var backfilled = false
      val error = runCatching {
        require(identityId.isNotBlank())
        val db = database(context.applicationContext)
        val snapshot = visibleConversationsOnDb(db, identityId)
        result = snapshot.first
        backfilled = snapshot.second
      }.exceptionOrNull()
      if (backfilled && error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result?.toString(), error) }
    }
  }

  /** Backfill legacy group rows and read the active identity's conversation list on one write connection. */
  private fun visibleConversationsOnDb(db: SQLiteDatabase, identityId: String): Pair<org.json.JSONArray, Boolean> {
    require(identityId.isNotBlank())
    var backfilled = false
    db.beginTransaction()
    try {
      db.rawQuery("SELECT m.group_id, MAX(m.created_at), g.joined_at FROM messages m JOIN groups g ON g.group_id = m.group_id JOIN group_members mine ON mine.group_id = g.group_id AND mine.identity_id = ? WHERE m.group_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM conversations c WHERE c.kind = 'group' AND c.group_id = m.group_id) GROUP BY m.group_id", arrayOf(identityId)).use { cursor ->
        while (cursor.moveToNext()) {
          val groupId = cursor.getString(0)
          db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, NULL, ?, 'group', ?, NULL, 0) ON CONFLICT(conversation_id) DO NOTHING", arrayOf<Any?>("group:$groupId", groupId, cursor.getLong(1).takeIf { !cursor.isNull(1) && it > 0 } ?: cursor.getLong(2)))
          backfilled = true
        }
      }
      val rows = org.json.JSONArray()
      db.rawQuery("SELECT c.conversation_id, c.kind, c.peer_identity_id, c.group_id, c.updated_at, c.last_message_preview, c.unread_count FROM conversations c WHERE (c.kind = 'group' AND EXISTS (SELECT 1 FROM group_members m WHERE m.group_id = c.group_id AND m.identity_id = ?)) OR (c.kind = 'p2p' AND instr(':' || c.conversation_id || ':', ':' || ? || ':') > 0) ORDER BY c.updated_at DESC", arrayOf(identityId, identityId)).use { cursor ->
        while (cursor.moveToNext()) rows.put(JSONObject().put("conversation_id", cursor.getString(0)).put("kind", cursor.getString(1))
          .put("peer_identity_id", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2))
          .put("group_id", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3))
          .put("updated_at", cursor.getLong(4)).put("last_message_preview", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
          .put("unread_count", cursor.getInt(6)))
      }
      db.setTransactionSuccessful()
      return rows to backfilled
    } finally { db.endTransaction() }
  }

  fun commitP2pSendSuccess(context: Context, messageId: String, recipient: String, attemptCount: Int, now: Long, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var resultingStatus: String? = null
      val error = runCatching {
        require(messageId.isNotBlank() && recipient.isNotBlank() && attemptCount > 0)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          db.execSQL("UPDATE message_deliveries SET status = 'sent', reason_code = NULL, last_attempt_at = ?, next_attempt_at = ?, attempt_count = ? WHERE message_id = ? AND recipient_identity_id = ? AND status NOT IN ('received','delivered','rejected','descriptor_received')", arrayOf<Any?>(now, now + maxOf(30_000L, NativeDeliveryRetention.backoff(attemptCount)), attemptCount, messageId, recipient))
          resultingStatus = db.rawQuery("SELECT status FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { check(it.moveToFirst()) { "Delivery row is unavailable" }; it.getString(0) }
          val messageStatus = if (resultingStatus == "delivered") "delivered" else "sent"
          db.execSQL("UPDATE messages SET delivery_status = ? WHERE message_id = ? AND is_outgoing = 1 AND group_id IS NULL AND delivery_status IN ('pending','sending','delivering','sent')", arrayOf(messageStatus, messageId))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) resultingStatus else null, error) }
    }
  }

  fun sendP2pMessageAndCommit(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val value = runCatching { JSONObject(raw) }.getOrElse { complete(null, it); return }
    val peer = value.optString("peerIdentityId").trim()
    val messageId = value.optString("messageId").trim()
    val host = value.optString("host").trim()
    val port = value.optInt("port", 0)
    val payload = value.optJSONObject("payload")?.toString()
    val attemptCount = value.optInt("attemptCount", 1)
    val commitMode = value.optString("commitMode", "p2p")
    if (peer.isBlank() || messageId.isBlank() || payload.isNullOrBlank() || attemptCount < 1 || commitMode !in listOf("p2p", "group")) {
      complete(null, IllegalArgumentException("Invalid P2P send transaction")); return
    }
    NativeLanTransportDispatch.sendP2pMessage(peer, host, port, payload) { sendError ->
      if (sendError != null) {
        complete(null, sendError)
      } else if (commitMode == "group") {
        commitGroupDeliverySendSuccess(context, messageId, peer, System.currentTimeMillis(), complete)
      } else {
        commitP2pSendSuccess(context, messageId, peer, attemptCount, System.currentTimeMillis(), complete)
      }
    }
  }

  /** Build and dispatch an encrypted ACK-request control packet without returning to RN. */
  fun sendAckRequestNative(
    selfIdentityId: String,
    selfInstallationId: String,
    peerIdentityId: String,
    host: String,
    port: Int,
    targetMessageId: String,
    complete: (Throwable?) -> Unit,
  ) {
    val self = selfIdentityId.trim()
    val installation = selfInstallationId.trim()
    val peer = peerIdentityId.trim()
    val target = targetMessageId.trim()
    if (self.isBlank() || installation.isBlank() || peer.isBlank() || target.isBlank() || host.isBlank() || port !in 1..65535) {
      complete(IllegalArgumentException("Invalid ACK request parameters"))
      return
    }
    val raw = JSONObject()
      .put("selfIdentityId", self)
      .put("selfInstallationId", installation)
      .put("peerIdentityId", peer)
      .put("host", host)
      .put("port", port)
      .put("prefix", "qc:ack_request:")
      .put("requireEncrypted", true)
      .put("bodyJson", JSONObject().put("targetMessageId", target).toString())
      .toString()
    NativeLanTransportDispatch.sendSystemMessage(raw, complete)
  }

  /** Dispatch a bounded set of file-completion receipt probes through one bridge call. */
  fun sendAckRequestsNative(
    selfIdentityId: String,
    selfInstallationId: String,
    peerIdentityId: String,
    host: String,
    port: Int,
    targetMessageIdsJson: String,
    complete: (Throwable?) -> Unit,
  ) {
    val targets = runCatching { JSONArray(targetMessageIdsJson) }.getOrElse { complete(it); return }
    if (targets.length() !in 1..4) { complete(IllegalArgumentException("ACK request batch must contain 1–4 targets")); return }
    val ids = buildList {
      for (index in 0 until targets.length()) {
        val id = targets.optString(index).trim()
        if (!Regex("[a-f0-9]{32}").matches(id)) { complete(IllegalArgumentException("Invalid ACK request target")); return }
        add(id)
      }
    }.distinct()
    if (ids.isEmpty()) { complete(null); return }
    val gate = Any()
    var remaining = ids.size
    var firstError: Throwable? = null
    ids.forEach { id ->
      sendAckRequestNative(selfIdentityId, selfInstallationId, peerIdentityId, host, port, id) { error ->
        val finished = synchronized(gate) {
          if (firstError == null && error != null) firstError = error
          --remaining == 0
        }
        if (finished) complete(firstError)
      }
    }
  }

  /** Dispatch already-reserved P2P/group retries as one bridge operation; sealing/signing, QUIC send and commit stay native. */
  fun sendReservedDeliveryBatch(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val candidates = runCatching { JSONArray(raw) }.getOrElse { complete(null, it); return }
    if (candidates.length() > 16) { complete(null, IllegalArgumentException("Delivery batch exceeds limit")); return }
    val processed = JSONArray()
    val sent = JSONArray()
    val failedPeers = org.json.JSONArray()
    val failedPeerSet = mutableSetOf<String>()

    fun finish(error: Throwable? = null) {
      if (error != null) { complete(null, error); return }
      complete(JSONObject().put("processedMessageIds", processed).put("sentMessageIds", sent).put("failedPeerIds", failedPeers).toString(), null)
    }

    lateinit var sendAt: (Int) -> Unit
    fun dispatchPrepared(payload: JSONObject, messageId: String, self: String, peer: String, host: String, port: Int, attemptCount: Int, commitMode: String, index: Int, requestAck: Boolean, installationId: String) {
      if (requestAck && installationId.isNotBlank()) {
        // The reserved retry batch owns both payload and ACK-request dispatch;
        // network work stays native and is intentionally fire-and-forget.
        sendAckRequestNative(selfIdentityId = self, selfInstallationId = installationId,
          peerIdentityId = peer, host = host, port = port, targetMessageId = messageId) { }
      }
      val request = JSONObject()
        .put("peerIdentityId", peer)
        .put("host", host)
        .put("port", port)
        .put("payload", payload)
        .put("messageId", messageId)
        .put("attemptCount", attemptCount)
        .put("commitMode", commitMode)
      processed.put(messageId)
      sendP2pMessageAndCommit(context.applicationContext, request.toString()) { _, sendError ->
        if (sendError == null) sent.put(messageId)
        else {
          android.util.Log.w("LLCHAT_OUTBOX", "Transport retry failed: ${sendError.javaClass.simpleName}")
          NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
          failedPeerSet.add(peer)
          if ((0 until failedPeers.length()).none { failedPeers.optString(it) == peer }) failedPeers.put(peer)
        }
        sendAt(index + 1)
      }
    }

    sendAt = fun(index: Int) {
      if (index >= candidates.length()) { finish(); return }
      val item = candidates.optJSONObject(index)
      if (item == null) { sendAt(index + 1); return }
      val message = item.optJSONObject("message")
      val delivery = item.optJSONObject("delivery")
      if (message == null || delivery == null) { sendAt(index + 1); return }
      val messageId = message.optString("message_id").trim()
      val self = message.optString("sender_identity_id").trim()
      val groupId = message.optString("group_id").takeUnless { it.isBlank() || it == "null" }
      val peer = if (groupId == null) message.optString("message_to").trim() else delivery.optString("recipient_identity_id").trim()
      val conversation = message.optString("conversation_id").trim()
      val ciphertext = message.optString("ciphertext").trim()
      val reasonCode = delivery.optString("reason_code").takeIf { it == "decode_failed" || it == "auth_failed" }
      val host = item.optString("host").trim()
      val port = item.optInt("port", 0)
      val attemptCount = delivery.optInt("attempt_count", 0)
      val requestAck = item.optBoolean("requestAck")
      val installationId = item.optString("selfInstallationId").trim()
      if (peer in failedPeerSet) {
        if (messageId.isNotBlank()) processed.put(messageId)
        sendAt(index + 1)
        return
      }
      if (messageId.isBlank() || self.isBlank() || peer.isBlank() || conversation.isBlank() || ciphertext.isBlank() || host.isBlank() || port !in 1..65535 || attemptCount < 1) {
        if (messageId.isNotBlank()) processed.put(messageId)
        sendAt(index + 1)
        return
      }

      worker.execute {
        val eligible = runCatching {
          val db = database(context.applicationContext)
          val activeOwner = db.rawQuery("SELECT 1 FROM settings WHERE key = 'activeIdentityId' AND value = ? LIMIT 1", arrayOf(self)).use { it.moveToFirst() }
          if (!activeOwner) return@runCatching false
          val deliveryActive = db.rawQuery("SELECT 1 FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? AND status NOT IN ('received','delivered','rejected','descriptor_received') LIMIT 1", arrayOf(messageId, peer)).use { it.moveToFirst() }
          val senderMatches = db.rawQuery("SELECT 1 FROM messages WHERE message_id = ? AND sender_identity_id = ? AND is_outgoing = 1 LIMIT 1", arrayOf(messageId, self)).use { it.moveToFirst() }
          if (groupId == null) {
            val contactAccepted = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? AND status = 'accepted' LIMIT 1", arrayOf(peer)).use { it.moveToFirst() }
            val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }
            val p2pMatches = db.rawQuery("SELECT 1 FROM messages WHERE message_id = ? AND sender_identity_id = ? AND message_to = ? AND group_id IS NULL AND is_outgoing = 1 LIMIT 1", arrayOf(messageId, self, peer)).use { it.moveToFirst() }
            contactAccepted && !blocked && deliveryActive && senderMatches && p2pMatches
          } else {
            val groupMatches = message.optString("group_id") == groupId && conversation == "group:$groupId"
            val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, peer)).use { it.moveToFirst() }
            groupMatches && member && deliveryActive && senderMatches
          }
        }.getOrElse { error -> main.post { finish(error) }; return@execute }
        if (!eligible) {
          android.util.Log.w("LLCHAT_OUTBOX", "Reserved delivery skipped by ownership or membership check")
          processed.put(messageId)
          main.post { sendAt(index + 1) }
          return@execute
        }
        if (groupId != null && !NativeLanTransportDispatch.hasGroupPeerSession(self, peer, groupId)) {
          NativeGroupPeerHelloDispatch.request(self, peer, groupId)
          runCatching {
            database(context.applicationContext).execSQL(
              "UPDATE message_deliveries SET status = 'pending', attempt_count = MAX(0, attempt_count - 1), next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused')",
              arrayOf<Any>(System.currentTimeMillis() + 4_000L, messageId, peer)
            )
          }
          processed.put(messageId)
          main.post { sendAt(index + 1) }
          return@execute
        }
        if (groupId == null && reasonCode != null) {
          val recovery = runCatching {
            val db = database(context.applicationContext)
            val encPublic = db.rawQuery("SELECT enc_public_key FROM contacts WHERE identity_id = ? AND status = 'accepted' LIMIT 1", arrayOf(peer)).use {
              if (it.moveToFirst()) it.getString(0)?.trim()?.lowercase().orEmpty() else ""
            }
            require(encPublic.matches(Regex("[0-9a-f]{64}"))) { "Accepted contact encryption key is unavailable" }
            val plaintext = message.optString("plaintext").takeIf { it.isNotBlank() } ?: error("P2P recovery plaintext is unavailable")
            val inner = JSONObject()
              .put("innerType", "p2p_content")
              .put("body", plaintext)
              .put("messageId", messageId)
              .put("conversationId", conversation)
              .toString()
            NativeLanTransportDispatch.resealP2pAfterDecryptFailure(JSONObject()
              .put("selfIdentityId", self)
              .put("peerIdentityId", peer)
              .put("peerEncPublicKey", encPublic)
              .put("inner", inner)
              .toString()) ?: error("Native P2P recovery sealer is unavailable")
          }
          if (recovery.isFailure) {
            android.util.Log.w("LLCHAT_OUTBOX", "P2P retry reseal failed: ${recovery.exceptionOrNull()?.javaClass?.simpleName}")
            NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
            processed.put(messageId)
            failedPeerSet.add(peer)
            if ((0 until failedPeers.length()).none { failedPeers.optString(it) == peer }) failedPeers.put(peer)
            main.post { sendAt(index + 1) }
            return@execute
          }
          val repairedWire = recovery.getOrThrow()
          persistSealedDelivery(context.applicationContext,
            JSONObject().put("messageId", messageId).put("recipientIdentityId", peer)
              .put("sealedCiphertext", repairedWire)
              .put("receiptToken", NativeMessageCrypto.sha256("qc-receipt-v3|$repairedWire"))
              .toString()) { persistError ->
            if (persistError != null) {
              NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
              processed.put(messageId)
              failedPeerSet.add(peer)
              if ((0 until failedPeers.length()).none { failedPeers.optString(it) == peer }) failedPeers.put(peer)
              sendAt(index + 1)
            } else {
              val payload = runCatching {
                NativeLanTransportDispatch.prepareP2pDeliveryEnvelope(JSONObject()
                  .put("selfIdentityId", self)
                  .put("peerIdentityId", peer)
                  .put("conversationId", conversation)
                  .put("messageId", messageId)
                  .put("orderId", message.optString("order_id"))
                  .put("messageType", message.optString("message_type"))
                  .put("messageFrom", message.optString("message_from"))
                  .put("senderInstallationId", message.optString("sender_installation_id"))
                  .put("createdAt", message.optLong("created_at"))
                  .put("ciphertext", repairedWire)
                  .put("protocolVersion", 2)
                  .toString()) ?: error("Native P2P envelope signer is unavailable")
              }
              if (payload.isFailure) {
                NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
                processed.put(messageId)
                failedPeerSet.add(peer)
                if ((0 until failedPeers.length()).none { failedPeers.optString(it) == peer }) failedPeers.put(peer)
                sendAt(index + 1)
              } else {
                dispatchPrepared(JSONObject(payload.getOrThrow()), messageId, self, peer, host, port, attemptCount, "p2p", index, requestAck, installationId)
              }
            }
          }
          return@execute
        }
        val prepared = runCatching {
          if (groupId == null) {
            fun legacyField(name: String): String = message.optString(name).trim().takeUnless { it == "null" }.orEmpty()
            val storedFrom = legacyField("message_from")
            val storedInstallation = legacyField("sender_installation_id")
            val senderInstallation = storedInstallation.ifBlank { installationId }
            val order = legacyField("order_id")
            val type = legacyField("message_type")
            require(storedFrom.isBlank() || storedFrom == self) { "P2P sender mismatch" }
            require(order.isNotBlank()) { "P2P order ID missing" }
            require(type in setOf("text", "file", "system")) { "P2P message type unsupported" }
            require(senderInstallation.isNotBlank()) { "P2P installation ID missing" }
            NativeLanTransportDispatch.prepareP2pDeliveryEnvelope(JSONObject()
              .put("selfIdentityId", self)
              .put("peerIdentityId", peer)
              .put("conversationId", conversation)
              .put("messageId", messageId)
              .put("orderId", order)
              .put("messageType", type)
              .put("messageFrom", self)
              .put("senderInstallationId", senderInstallation)
              .put("createdAt", message.optLong("created_at"))
              .put("ciphertext", ciphertext)
              .put("protocolVersion", if (ciphertext.startsWith("{")) 2 else 1)
              .toString()) ?: error("Native P2P envelope signer is unavailable")
          } else {
            val groupEpoch = message.optInt("group_epoch", 0)
            val plaintext = message.optString("plaintext")
            require(groupEpoch > 0 && plaintext.isNotEmpty()) { "Group delivery plaintext is unavailable" }
            val groupRequest = JSONObject()
              .put("selfIdentityId", self)
              .put("peerIdentityId", peer)
              .put("groupId", groupId)
              .put("messageId", messageId)
              .put("plaintext", plaintext)
              .put("groupEpoch", groupEpoch)
              .put("createdAt", message.optLong("created_at"))
              .put("orderId", message.optString("order_id"))
              .put("messageType", message.optString("message_type"))
              .put("messageFrom", message.optString("message_from"))
              .put("senderInstallationId", message.optString("sender_installation_id"))
              .put("conversationId", conversation)
            val sealedWire = delivery.optString("sealed_ciphertext").takeUnless { delivery.isNull("sealed_ciphertext") || it.isBlank() || it == "null" }
            if (sealedWire != null) groupRequest.put("sealedCiphertext", sealedWire)
            val preparedGroup = NativeLanTransportDispatch.prepareGroupDeliveryEnvelope(groupRequest.toString())
              ?: error("Native group delivery envelope signer is unavailable")
            val preparedJson = JSONObject(preparedGroup)
            val wire = preparedJson.optString("wire").takeIf { it.isNotBlank() } ?: error("Native group ciphertext is unavailable")
            val token = NativeMessageCrypto.sha256("qc-receipt-v3|$wire")
            setDeliverySealedCiphertext(context.applicationContext,
              JSONObject().put("messageId", messageId).put("recipientIdentityId", peer)
                .put("sealedCiphertext", wire).put("receiptToken", token).toString()) { persistError ->
                if (persistError != null) {
                  NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
                  processed.put(messageId)
                  failedPeerSet.add(peer)
                  if ((0 until failedPeers.length()).none { failedPeers.optString(it) == peer }) failedPeers.put(peer)
                  sendAt(index + 1)
                } else {
                  dispatchPrepared(preparedJson.getJSONObject("payload"), messageId, self, peer, host, port, attemptCount, "group", index, requestAck, installationId)
                }
              }
            return@execute
          }
        }
        if (prepared.isFailure) {
          android.util.Log.w("LLCHAT_OUTBOX", "Retry envelope preparation failed: ${prepared.exceptionOrNull()?.javaClass?.simpleName}, group=${groupId != null}")
          processed.put(messageId)
          failedPeerSet.add(peer)
          failedPeers.put(peer)
          main.post { sendAt(index + 1) }
          return@execute
        }
        dispatchPrepared(JSONObject(prepared.getOrThrow()), messageId, self, peer, host, port, attemptCount, "p2p", index, requestAck, installationId)
      }
    }

    sendAt(0)
  }

  /** Derive the group label from recipient delivery records. */
  private fun refreshGroupDeliveryStatus(db: SQLiteDatabase, messageId: String) {
    db.execSQL("""
      UPDATE messages SET delivery_status = CASE
        WHEN NOT EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id
          AND d.status NOT IN ('received','delivered')) THEN 'delivered'
        WHEN EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id
          AND d.status IN ('sent','received','delivered','descriptor_received')) THEN 'delivering'
        WHEN messages.delivery_status IN ('sending','sent','delivering') THEN messages.delivery_status
        ELSE 'pending' END
      WHERE message_id = ? AND is_outgoing = 1 AND group_id IS NOT NULL
        AND delivery_status IN ('pending','sending','delivering','sent','delivered')
    """.trimIndent(), arrayOf(messageId))
  }

  /** Repair the cached group receipt total from both durable delivery rows and ACK records. */
  private fun refreshGroupReceivedCount(db: SQLiteDatabase, messageId: String) {
    db.execSQL("""
      UPDATE messages SET received_count = (
        SELECT COUNT(DISTINCT peer_id) FROM (
          SELECT d.recipient_identity_id AS peer_id FROM message_deliveries d
          WHERE d.message_id = messages.message_id AND d.status IN ('received','delivered')
          UNION
          SELECT a.ack_from AS peer_id FROM message_acks a
          WHERE a.target_message_id = messages.message_id AND a.ack_type IN ('received','delivered')
        )
      ) WHERE message_id = ? AND group_id IS NOT NULL
    """.trimIndent(), arrayOf(messageId))
  }

  private fun commitGroupDeliverySendSuccess(context: Context, messageId: String, recipient: String, now: Long, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var status: String? = null
      val error = runCatching {
        require(messageId.isNotBlank() && recipient.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val groupId = db.rawQuery("SELECT group_id FROM messages WHERE message_id = ? AND is_outgoing = 1 AND group_id IS NOT NULL LIMIT 1", arrayOf(messageId)).use {
            if (it.moveToFirst()) it.getString(0) else null
          }
          require(!groupId.isNullOrBlank()) { "Outgoing group message is unavailable" }
          val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, recipient)).use { it.moveToFirst() }
          require(member) { "Recipient is not a member of this group" }
          db.execSQL(
            "UPDATE message_deliveries SET status = CASE WHEN status IN ('received','delivered','rejected','descriptor_received') THEN status ELSE 'sent' END, reason_code = CASE WHEN status IN ('received','delivered','rejected','descriptor_received') THEN reason_code ELSE NULL END, attempt_count = CASE WHEN status IN ('received','delivered','rejected','descriptor_received') THEN attempt_count ELSE MAX(attempt_count, 1) END, last_attempt_at = CASE WHEN status IN ('received','delivered','rejected','descriptor_received') THEN last_attempt_at ELSE ? END, next_attempt_at = CASE WHEN status IN ('received','delivered','rejected','descriptor_received') THEN next_attempt_at ELSE ? END, backfill = CASE WHEN status IN ('received','delivered','rejected','descriptor_received') THEN backfill ELSE 0 END WHERE message_id = ? AND recipient_identity_id = ?",
            arrayOf<Any?>(now, now + 30_000L, messageId, recipient)
          )
          status = db.rawQuery("SELECT status FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use {
            if (it.moveToFirst()) it.getString(0) else null
          }
          require(status != null) { "Group delivery row is unavailable" }
          refreshGroupDeliveryStatus(db, messageId)
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(status, error) }
    }
  }

  fun deleteMessage(context: Context, messageId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(messageId.isNotBlank())
    db.beginTransaction()
    try {
      db.execSQL("DELETE FROM message_deliveries WHERE message_id = ?", arrayOf(messageId))
      db.execSQL("DELETE FROM message_acks WHERE target_message_id = ?", arrayOf(messageId))
      db.execSQL("DELETE FROM messages WHERE message_id = ?", arrayOf(messageId))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun markDeliveryStatus(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val recipient = value.getString("recipientIdentityId").trim()
    val status = value.getString("status")
    val reason = value.optString("reasonCode").takeIf { it.isNotBlank() && it != "null" }
    require(messageId.isNotBlank() && recipient.isNotBlank())
    require(status in listOf("pending", "sent", "descriptor_received", "received", "delivered", "rejected", "paused", "failed_give_up_for_now"))
    require(reason == null || reason in listOf("not_friend", "blocked", "left_group", "not_member", "generation_mismatch", "decode_failed", "auth_failed", "duplicate", "busy_or_rate_limited"))
    val now = System.currentTimeMillis()
    val nextAt = if (status == "descriptor_received") now + 30_000L else null
    db.execSQL(
      "UPDATE message_deliveries SET status = ?, reason_code = COALESCE(?, reason_code), last_attempt_at = ?, next_attempt_at = ?, attempt_count = attempt_count + CASE WHEN ? IN ('sent','pending') THEN 1 ELSE 0 END WHERE message_id = ? AND recipient_identity_id = ? AND (? <> 'descriptor_received' OR status NOT IN ('received','delivered','rejected'))",
      arrayOf<Any?>(status, reason, now, nextAt, status, messageId, recipient, status),
    )
  }

  /** Commit authenticated qc:reject state and reset the matching sender session on Android. */
  fun processInboundProtocolReject(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var kind = "ignored"
      var changed = false
      var resetGroup: String? = null
      var resetP2p = false
      var resetOwner = ""
      var resetPeer = ""
      val app = context.applicationContext
      val error = runCatching {
        val value = JSONObject(raw)
        val owner = value.getString("ownerIdentityId").trim().lowercase()
        val sender = value.getString("senderIdentityId").trim().lowercase()
        resetOwner = owner
        resetPeer = sender
        val messageId = value.optString("targetMessageId").trim()
        val reason = value.optString("reasonCode").trim()
        require(owner.matches(Regex("[a-f0-9]{32}")) && sender.matches(Regex("[a-f0-9]{32}")) && owner != sender)
        require(messageId.isNotBlank() && reason in setOf("not_friend", "blocked", "left_group", "not_member", "generation_mismatch", "decode_failed", "auth_failed", "duplicate", "busy_or_rate_limited"))
        val db = database(app)
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "applying a delivery rejection")
          val status = if (reason in setOf("not_friend", "blocked", "left_group", "not_member")) "rejected" else "paused"
          db.execSQL(
            "UPDATE message_deliveries SET status = ?, reason_code = COALESCE(?, reason_code), last_attempt_at = ?, next_attempt_at = NULL WHERE message_id = ? AND recipient_identity_id = ?",
            arrayOf<Any?>(status, reason, now, messageId, sender),
          )
          changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          val target = db.rawQuery("SELECT group_id, created_at FROM messages WHERE message_id = ? AND is_outgoing = 1 LIMIT 1", arrayOf(messageId)).use { cursor ->
            if (cursor.moveToFirst()) (cursor.getString(0)?.takeIf(String::isNotBlank) to cursor.getLong(1)) else null
          }
          if (changed && target != null && (reason == "decode_failed" || reason == "auth_failed")) {
            resetGroup = target?.first
            resetP2p = target?.first == null
            if (resetGroup != null) {
              // Group ciphertext is bound to the retired peer-session key.
              // Discard cached wires for this peer so retries seal with the
              // newly negotiated session. Keep the durable message and ID.
              db.execSQL(
                "UPDATE message_deliveries SET sealed_ciphertext = NULL, receipt_token = NULL, next_attempt_at = NULL, " +
                  "status = CASE WHEN status = 'sent' THEN 'pending' ELSE status END " +
                  "WHERE recipient_identity_id = ? AND status IN ('pending','paused','sent') " +
                  "AND message_id IN (SELECT message_id FROM messages WHERE group_id = ? AND is_outgoing = 1)",
                arrayOf(sender, resetGroup),
              )
            }
          }
          if (reason == "not_friend" || reason == "blocked") {
            val contact = db.rawQuery("SELECT status, updated_at FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(sender)).use { cursor ->
              if (cursor.moveToFirst()) cursor.getString(0).orEmpty() to cursor.getLong(1) else null
            }
            val staleAccepted = contact?.first == "accepted" && (target == null || target.second < contact.second)
            if (!staleAccepted) {
              if (contact != null) {
                db.execSQL("UPDATE contacts SET status = ?, updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(if (reason == "blocked") "blocked" else "rejected", now, sender))
                changed = true
              }
              var salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use {
                if (it.moveToFirst()) it.getString(0).orEmpty().trim() else ""
              }
              if (salt.isBlank()) {
                salt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                db.execSQL("INSERT INTO settings (key, value) VALUES ('relationStubSalt', ?) ON CONFLICT(key) DO NOTHING", arrayOf(salt))
                salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use { cursor ->
                  require(cursor.moveToFirst()) { "Could not initialize relation tombstone salt" }
                  cursor.getString(0).trim()
                }
              }
              val stubHash = NativeMessageCrypto.sha256("$owner|$sender|$salt|friend")
              db.execSQL("INSERT OR REPLACE INTO relation_stubs (stub_hash, relation_type, peer_or_group_id, created_at) VALUES (?, 'friend', ?, ?)", arrayOf<Any?>(stubHash, sender, now))
              changed = true
              kind = "friend_rejected"
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && (resetP2p || resetGroup != null)) {
        runCatching {
          if (resetP2p) NativeLanTransportDispatch.clearP2pSession(resetOwner, resetPeer)
          else {
            val group = resetGroup.orEmpty()
            NativeLanTransportDispatch.clearGroupPeerSession(resetOwner, resetPeer, group)
            val ephemeral = NativeLanTransportDispatch.ensureGroupPeerEphemeral(resetOwner, resetPeer, group)
            if (!ephemeral.isNullOrBlank()) NativeLanTransportDispatch.sendSignedGroupPeerHello(resetOwner, resetPeer, group, ephemeral) { helloError ->
              if (helloError != null) Log.w("NativeProtocolReject", "group ratchet recovery hello failed", helloError)
            }
          }
        }.onFailure { Log.w("NativeProtocolReject", "could not reset rejected sender session", it) }
      }
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) kind else null, error) }
    }
  }

  fun failDeliveryPermanently(context: Context, messageId: String, recipient: String, clearReason: Boolean, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(messageId.isNotBlank() && recipient.isNotBlank())
    db.beginTransaction()
    try {
      db.execSQL(
        "UPDATE message_deliveries SET status = 'failed_give_up_for_now', reason_code = CASE WHEN ? THEN NULL ELSE reason_code END, next_attempt_at = NULL WHERE message_id = ? AND recipient_identity_id = ? AND status NOT IN ('received','delivered','rejected','descriptor_received')",
        arrayOf<Any?>(if (clearReason) 1 else 0, messageId, recipient),
      )
      db.execSQL(
        "UPDATE messages SET delivery_status = 'failed' WHERE message_id = ? AND group_id IS NULL AND is_outgoing = 1 AND EXISTS (SELECT 1 FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? AND status = 'failed_give_up_for_now')",
        arrayOf(messageId, messageId, recipient),
      )
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun upsertDelivery(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val recipient = value.getString("recipientIdentityId").trim()
    val status = value.getString("status")
    require(messageId.isNotBlank() && recipient.isNotBlank())
    require(status in listOf("pending", "sent", "descriptor_received", "received", "delivered", "rejected", "paused", "failed_give_up_for_now"))
    db.execSQL("""
      INSERT INTO message_deliveries
        (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(message_id, recipient_identity_id) DO UPDATE SET
        status = CASE
          WHEN message_deliveries.status IN ('received','delivered','rejected') THEN message_deliveries.status
          WHEN excluded.status IN ('received','delivered','rejected') THEN excluded.status
          WHEN message_deliveries.status = 'descriptor_received' THEN message_deliveries.status
          ELSE excluded.status END,
        reason_code = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.reason_code ELSE excluded.reason_code END,
        attempt_count = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.attempt_count ELSE excluded.attempt_count END,
        last_attempt_at = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.last_attempt_at ELSE excluded.last_attempt_at END,
        next_attempt_at = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.next_attempt_at ELSE excluded.next_attempt_at END,
        backfill = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.backfill ELSE excluded.backfill END,
        sealed_ciphertext = COALESCE(message_deliveries.sealed_ciphertext, excluded.sealed_ciphertext),
        receipt_token = COALESCE(message_deliveries.receipt_token, excluded.receipt_token)
    """.trimIndent(), arrayOf<Any?>(messageId, recipient, status, value.optString("reasonCode").takeUnless { it.isBlank() || it == "null" }, value.optInt("attemptCount"), value.opt("lastAttemptAt")?.takeUnless { it == JSONObject.NULL }, value.opt("nextAttemptAt")?.takeUnless { it == JSONObject.NULL }, if (value.optBoolean("backfill")) 1 else 0, value.optString("sealedCiphertext").takeUnless { it.isBlank() || it == "null" }, value.optString("receiptToken").takeUnless { it.isBlank() || it == "null" }, value.getLong("createdAt")))
  }

  fun setDeliverySealedCiphertext(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val recipient = value.getString("recipientIdentityId").trim()
    val ciphertext = value.getString("sealedCiphertext")
    val receiptToken = value.getString("receiptToken").trim().lowercase()
    require(messageId.isNotBlank() && recipient.isNotBlank() && ciphertext.isNotBlank())
    require(receiptToken.matches(Regex("^[0-9a-f]{64}$")))
    db.execSQL("UPDATE message_deliveries SET sealed_ciphertext = ?, receipt_token = ?, reason_code = NULL WHERE message_id = ? AND recipient_identity_id = ?", arrayOf(ciphertext, receiptToken, messageId, recipient))
  }

  fun persistSealedDelivery(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val recipient = value.getString("recipientIdentityId").trim()
    val ciphertext = value.getString("sealedCiphertext")
    val receiptToken = value.getString("receiptToken").trim().lowercase()
    require(messageId.isNotBlank() && recipient.isNotBlank() && ciphertext.isNotBlank())
    require(receiptToken.matches(Regex("^[0-9a-f]{64}$")))
    db.beginTransaction()
    try {
      db.execSQL("UPDATE messages SET ciphertext = ? WHERE message_id = ? AND is_outgoing = 1", arrayOf(ciphertext, messageId))
      check(db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) == 1 }) { "Outgoing message is unavailable" }
      db.execSQL("UPDATE message_deliveries SET sealed_ciphertext = ?, receipt_token = ?, reason_code = NULL WHERE message_id = ? AND recipient_identity_id = ?", arrayOf(ciphertext, receiptToken, messageId, recipient))
      check(db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) == 1 }) { "Delivery row is unavailable" }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun deferFileCompletionProbe(context: Context, messageId: String, recipient: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(messageId.isNotBlank() && recipient.isNotBlank())
    val now = System.currentTimeMillis()
    db.execSQL("UPDATE message_deliveries SET last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status = 'descriptor_received'", arrayOf<Any?>(now, now + 30_000L, messageId, recipient))
  }

  /** Reserve due file receipt probes before network dispatch to prevent duplicate concurrent sends. */
  fun reserveFileCompletionProbes(context: Context, recipient: String, now: Long, limit: Int, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result = "[]"
      var changed = false
      val error = runCatching {
        require(recipient.isNotBlank() && limit in 1..16)
        val db = database(context.applicationContext)
        val rows = org.json.JSONArray()
        db.beginTransaction()
        try {
          val ids = mutableListOf<String>()
          db.rawQuery(
            "SELECT d.message_id FROM message_deliveries d INNER JOIN messages m ON m.message_id = d.message_id WHERE d.recipient_identity_id = ? AND d.status = 'descriptor_received' AND m.message_type = 'file' AND (d.next_attempt_at IS NULL OR d.next_attempt_at <= ?) ORDER BY d.created_at ASC LIMIT ?",
            arrayOf(recipient, now.toString(), limit.toString()),
          ).use { cursor -> while (cursor.moveToNext()) ids.add(cursor.getString(0)) }
          for (messageId in ids) {
            db.execSQL(
              "UPDATE message_deliveries SET last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status = 'descriptor_received' AND (next_attempt_at IS NULL OR next_attempt_at <= ?)",
              arrayOf<Any?>(now, now + 30_000L, messageId, recipient, now),
            )
            val reserved = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (!reserved) continue
            changed = true
            db.rawQuery("SELECT ${NativeDeliveryRepository.COLUMNS} FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { cursor ->
              if (cursor.moveToFirst()) rows.put(NativeDeliveryRepository.row(cursor))
            }
          }
          db.setTransactionSuccessful()
          result = rows.toString()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && changed) NativeChatChanges.signal()
      main.post { complete(result, error) }
    }
  }

  /** Atomically reserve due file completion probes for a live peer batch. */
  fun reserveFileCompletionProbesForPeers(context: Context, recipientsJson: String, now: Long, limit: Int, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result = "{}"
      var changed = false
      val error = runCatching {
        require(limit in 1..16)
        val input = JSONArray(recipientsJson)
        require(input.length() <= 256)
        val recipients = (0 until input.length()).map { input.getString(it).trim() }.filter { it.isNotBlank() }.distinct()
        val db = database(context.applicationContext)
        val batches = JSONObject()
        db.beginTransaction()
        try {
          for (recipient in recipients) {
            val rows = JSONArray()
            val ids = mutableListOf<String>()
            db.rawQuery(
              "SELECT d.message_id FROM message_deliveries d INNER JOIN messages m ON m.message_id = d.message_id WHERE d.recipient_identity_id = ? AND d.status = 'descriptor_received' AND m.message_type = 'file' AND (d.next_attempt_at IS NULL OR d.next_attempt_at <= ?) ORDER BY d.created_at ASC LIMIT ?",
              arrayOf(recipient, now.toString(), limit.toString()),
            ).use { cursor -> while (cursor.moveToNext()) ids.add(cursor.getString(0)) }
            for (messageId in ids) {
              db.execSQL(
                "UPDATE message_deliveries SET last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status = 'descriptor_received' AND (next_attempt_at IS NULL OR next_attempt_at <= ?)",
                arrayOf<Any?>(now, now + 30_000L, messageId, recipient, now),
              )
              if (!db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) continue
              changed = true
              db.rawQuery("SELECT ${NativeDeliveryRepository.COLUMNS} FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { cursor ->
                if (cursor.moveToFirst()) rows.put(NativeDeliveryRepository.row(cursor))
              }
            }
            if (rows.length() > 0) batches.put(recipient, rows)
          }
          db.setTransactionSuccessful()
          result = batches.toString()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && changed) NativeChatChanges.signal()
      main.post { complete(result, error) }
    }
  }

  /** Counts only; never include message bodies, keys or peer identifiers in diagnostics. */
  fun deliveryQueueSummary(context: Context, owner: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val result = runCatching {
        val db = database(context.applicationContext)
        db.rawQuery("""SELECT COALESCE(d.status, 'missing'), COALESCE(d.reason_code, '-'), COUNT(*),
          SUM(CASE WHEN d.next_attempt_at IS NULL OR d.next_attempt_at <= ? THEN 1 ELSE 0 END)
          FROM messages m LEFT JOIN message_deliveries d ON d.message_id = m.message_id
          WHERE m.is_outgoing = 1 AND m.sender_identity_id = ?
          AND m.delivery_status IN ('pending','sent','delivering','paused','failed')
          GROUP BY d.status, d.reason_code""", arrayOf(System.currentTimeMillis().toString(), owner)).use { cursor ->
          val counts = mutableListOf<String>()
          while (cursor.moveToNext()) counts.add("${cursor.getString(0)}/${cursor.getString(1)}=${cursor.getInt(2)}(due=${cursor.getInt(3)})")
          val summary = counts.joinToString(",").ifBlank { "empty" }
          val eligibility = db.rawQuery("""SELECT COUNT(*),
            SUM(CASE WHEN COALESCE(m.ciphertext, '') != '' THEN 1 ELSE 0 END),
            SUM(CASE WHEN $deliveryDeadline > ? THEN 1 ELSE 0 END),
            SUM(CASE WHEN COALESCE(m.ciphertext, '') != '' AND $deliveryDeadline > ? THEN 1 ELSE 0 END)
            FROM message_deliveries d JOIN messages m ON m.message_id = d.message_id
            WHERE m.is_outgoing = 1 AND m.sender_identity_id = ? AND d.status IN ('pending','paused')""",
            arrayOf(System.currentTimeMillis().toString(), System.currentTimeMillis().toString(), owner)).use {
            it.moveToFirst(); "rows=${it.getInt(0)} cipher=${it.getInt(1)} inWindow=${it.getInt(2)} eligible=${it.getInt(3)}"
          }
          "$summary $eligibility"
        }
      }
      main.post { complete(result.getOrNull(), result.exceptionOrNull()) }
    }
  }

  /** Explicit user action. Never revive rejected or already acknowledged recipients. */
  fun retryOrExtendDelivery(context: Context, messageId: String, owner: String, extend: Boolean, complete: (Throwable?) -> Unit) =
    mutate(context, complete) { db ->
      db.beginTransaction()
      try {
        requireActiveOwner(db, owner, "retrying a message")
        val row = db.rawQuery(
          "SELECT message_type, created_at, retry_until, ciphertext FROM messages WHERE message_id = ? AND sender_identity_id = ? AND is_outgoing = 1",
          arrayOf(messageId, owner),
        ).use {
          require(it.moveToFirst() && !it.getString(3).isNullOrBlank()) { "Outgoing message is unavailable" }
          Triple(it.getString(0), it.getLong(1), if (it.isNull(2)) null else it.getLong(2))
        }
        val now = System.currentTimeMillis()
        val isFile = row.first == "file"
        require(!extend || isFile) { "Only file delivery can be extended" }
        val deadline = if (isFile) row.second + NativeDeliveryRetention.FILE_MAX_TTL else now + NativeDeliveryRetention.TEXT_TTL
        require(deadline > now) { "The file retry period has ended. Send the file again." }
        if (isFile) {
          val uri = db.rawQuery("SELECT local_uri FROM file_transfers WHERE message_id = ? AND direction = 'outgoing' LIMIT 1", arrayOf(messageId)).use {
            require(it.moveToFirst()) { "Local file is unavailable" }
            it.getString(0).orEmpty()
          }
          val parsed = Uri.parse(uri)
          require(parsed.scheme == "file" && File(parsed.path.orEmpty()).isFile) { "Local file is unavailable" }
        }
        val eligible = db.rawQuery(
          if (extend) "SELECT 1 FROM message_deliveries WHERE message_id = ? AND (status IN ('pending','paused','sent','descriptor_received') OR (status = 'failed_give_up_for_now' AND reason_code = 'expired')) LIMIT 1"
          else "SELECT 1 FROM message_deliveries WHERE message_id = ? AND status = 'failed_give_up_for_now' AND reason_code = 'expired' LIMIT 1",
          arrayOf(messageId),
        ).use { it.moveToFirst() }
        require(eligible) { "Message is no longer eligible for retry" }
        db.execSQL("UPDATE messages SET retry_until = ? WHERE message_id = ?", arrayOf<Any?>(deadline, messageId))
        db.execSQL("""UPDATE message_deliveries SET status = 'pending', reason_code = NULL, attempt_count = 0,
          next_attempt_at = NULL WHERE message_id = ? AND status = 'failed_give_up_for_now' AND reason_code = 'expired'""", arrayOf(messageId))
        db.execSQL("""UPDATE messages SET delivery_status = 'pending' WHERE message_id = ? AND delivery_status = 'failed'
          AND EXISTS (SELECT 1 FROM message_deliveries WHERE message_id = ? AND status = 'pending')""", arrayOf(messageId, messageId))
        db.setTransactionSuccessful()
      } finally { db.endTransaction() }
    }

  fun expireStaleDeliveries(context: Context, textCutoff: Long, fileCutoff: Long, complete: (Throwable?) -> Unit) = mutateIfChanged(context, { error, _ -> complete(error) }) { db ->
    var changed = false
    db.beginTransaction()
    try {
      val now = textCutoff + NativeDeliveryRetention.TEXT_TTL
      db.execSQL("""UPDATE message_deliveries SET status = 'failed_give_up_for_now', reason_code = 'expired', next_attempt_at = NULL
        WHERE (status IN ('pending','sent','descriptor_received','paused') OR (status = 'failed_give_up_for_now' AND reason_code IS NULL))
        AND message_id IN (SELECT message_id FROM messages WHERE is_outgoing = 1 AND
          ((retry_until IS NOT NULL AND retry_until <= ?) OR (retry_until IS NULL AND
            ((message_type = 'file' AND created_at <= ?) OR (message_type != 'file' AND created_at <= ?)))))""", arrayOf<Any?>(now, fileCutoff, textCutoff))
      changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
      if (changed) {
      db.execSQL("UPDATE messages SET delivery_status = 'failed' WHERE is_outgoing = 1 AND group_id IS NULL AND delivery_status IN ('pending','sending','sent','paused') AND EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id AND d.status = 'failed_give_up_for_now')")
      db.execSQL("""UPDATE messages SET delivery_status = 'failed' WHERE is_outgoing = 1 AND group_id IS NOT NULL
        AND delivery_status IN ('pending','sending','sent','delivering','paused')
        AND EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id AND d.reason_code = 'expired')
        AND NOT EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = messages.message_id AND d.status IN ('pending','paused','sent','descriptor_received'))""")
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
    changed
  }

  /** Compare-and-set retry reservation before a potentially slow network send. */
  fun reserveDeliveryAttempt(
    context: Context,
    messageId: String,
    recipient: String,
    expectedAttempt: Int,
    now: Long,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      var result = JSONObject().put("state", "stale").toString()
      var changed = false
      val error = runCatching {
        val db = database(context.applicationContext)
        require(messageId.isNotBlank() && recipient.isNotBlank() && expectedAttempt >= 0)
        db.beginTransaction()
        try {
          if (expectedAttempt >= Int.MAX_VALUE) {
            db.execSQL(
              "UPDATE message_deliveries SET status = 'failed_give_up_for_now', next_attempt_at = NULL WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused') AND attempt_count = ? AND (next_attempt_at IS NULL OR next_attempt_at <= ?)",
              arrayOf<Any?>(messageId, recipient, expectedAttempt, now),
            )
            val exhausted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (exhausted) {
              db.execSQL(
                "UPDATE messages SET delivery_status = 'failed' WHERE message_id = ? AND group_id IS NULL AND is_outgoing = 1 AND EXISTS (SELECT 1 FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? AND status = 'failed_give_up_for_now')",
                arrayOf(messageId, messageId, recipient),
              )
              result = JSONObject().put("state", "exhausted").toString()
              changed = true
            }
          } else {
            val nextAttempt = expectedAttempt + 1
            val backoff = NativeDeliveryRetention.backoff(nextAttempt)
            val nextAt = now + backoff
            db.execSQL(
              "UPDATE message_deliveries SET status = 'pending', attempt_count = ?, last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused') AND attempt_count = ? AND (next_attempt_at IS NULL OR next_attempt_at <= ?) AND EXISTS (SELECT 1 FROM messages m WHERE m.message_id = message_deliveries.message_id AND $deliveryDeadline > ?)",
              arrayOf<Any?>(nextAttempt, now, nextAt, messageId, recipient, expectedAttempt, now, now),
            )
            val reserved = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (reserved) {
              result = JSONObject()
                .put("state", "reserved")
                .put("attemptCount", nextAttempt)
                .put("lastAttemptAt", now)
                .put("nextAttemptAt", nextAt)
                .put("requestAck", nextAttempt >= 3)
                .toString()
              changed = true
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }

  /** Select, validate against the active sender, and reserve a small due batch
   * in one SQLite transaction. This prevents JS-side per-row read/claim races. */
  fun reserveDueDeliveryBatch(
    context: Context,
    senderIdentityId: String,
    recipient: String,
    now: Long,
    limit: Int,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      var result = "[]"
      val error = runCatching {
        require(senderIdentityId.isNotBlank() && recipient.isNotBlank() && limit in 1..16)
        val db = database(context.applicationContext)
        val rows = org.json.JSONArray()
        var changed = false
        db.beginTransaction()
        try {
          val candidates = mutableListOf<Pair<String, Int>>()
          db.rawQuery(
            "SELECT d.message_id, d.attempt_count FROM message_deliveries d INNER JOIN messages m ON m.message_id = d.message_id WHERE d.recipient_identity_id = ? AND d.status IN ('pending','paused') AND (d.next_attempt_at IS NULL OR d.next_attempt_at <= ?) AND m.is_outgoing = 1 AND COALESCE(m.ciphertext, '') != '' AND m.sender_identity_id = ? AND $deliveryDeadline > ? ORDER BY d.created_at ASC LIMIT ?",
            arrayOf(recipient, now.toString(), senderIdentityId, now.toString(), limit.toString()),
          ).use { cursor -> while (cursor.moveToNext()) candidates.add(cursor.getString(0) to cursor.getInt(1)) }
          for ((messageId, expectedAttempt) in candidates) {
            if (expectedAttempt >= Int.MAX_VALUE) {
              db.execSQL("UPDATE message_deliveries SET status = 'failed_give_up_for_now', next_attempt_at = NULL WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused') AND attempt_count = ? AND (next_attempt_at IS NULL OR next_attempt_at <= ?)", arrayOf<Any?>(messageId, recipient, expectedAttempt, now))
              val exhausted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
              if (exhausted) {
                db.execSQL("UPDATE messages SET delivery_status = 'failed' WHERE message_id = ? AND group_id IS NULL AND is_outgoing = 1", arrayOf(messageId))
                changed = true
              }
              continue
            }
            val nextAttempt = expectedAttempt + 1
            val backoff = NativeDeliveryRetention.backoff(nextAttempt)
            val nextAt = now + backoff
            db.execSQL("UPDATE message_deliveries SET status = 'pending', attempt_count = ?, last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused') AND attempt_count = ? AND (next_attempt_at IS NULL OR next_attempt_at <= ?)", arrayOf<Any?>(nextAttempt, now, nextAt, messageId, recipient, expectedAttempt, now))
            val reserved = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (!reserved) continue
            changed = true
            val message = db.rawQuery("SELECT * FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use { cursor ->
              if (!cursor.moveToFirst()) null else JSONObject().apply {
                for (i in 0 until cursor.columnCount) {
                  val value: Any? = when (cursor.getType(i)) {
                    android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                    android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                    android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                    android.database.Cursor.FIELD_TYPE_BLOB -> android.util.Base64.encodeToString(cursor.getBlob(i), android.util.Base64.NO_WRAP)
                    else -> cursor.getString(i)
                  }
                  put(cursor.getColumnName(i), value)
                }
              }
            } ?: continue
            val delivery = db.rawQuery("SELECT message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { cursor ->
              if (!cursor.moveToFirst()) null else JSONObject().apply {
                val names = arrayOf("message_id", "recipient_identity_id", "status", "reason_code", "attempt_count", "last_attempt_at", "next_attempt_at", "backfill", "sealed_ciphertext", "receipt_token", "created_at")
                for (i in names.indices) {
                  val value: Any? = when (cursor.getType(i)) {
                    android.database.Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                    android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(i)
                    android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                    else -> cursor.getString(i)
                  }
                  put(names[i], value)
                }
              }
            } ?: continue
            rows.put(JSONObject().put("message", message).put("delivery", delivery).put("requestAck", nextAttempt >= 3))
          }
          db.setTransactionSuccessful()
          result = rows.toString()
        } finally { db.endTransaction() }
        if (changed) NativeChatChanges.signal()
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }

  private fun cursorToJson(cursor: Cursor): JSONObject = JSONObject().apply {
    for (index in 0 until cursor.columnCount) {
      val value: Any? = when (cursor.getType(index)) {
        Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
        Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
        Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
        Cursor.FIELD_TYPE_BLOB -> android.util.Base64.encodeToString(cursor.getBlob(index), android.util.Base64.NO_WRAP)
        else -> cursor.getString(index)
      }
      put(cursor.getColumnName(index), value)
    }
  }

  /** Reserve peer-fair delivery batches under one global outbox budget. */
  fun reserveDueDeliveryBatches(
    context: Context,
    senderIdentityId: String,
    recipientsJson: String,
    now: Long,
    perPeerLimit: Int,
    globalLimit: Int,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      var result = "{}"
      var changed = false
      val error = runCatching {
        require(senderIdentityId.isNotBlank() && perPeerLimit in 1..16 && globalLimit in 1..64)
        val recipients = org.json.JSONArray(recipientsJson)
        require(recipients.length() <= 256)
        val peerIds = (0 until recipients.length()).map { recipients.getString(it).trim() }.filter { it.isNotBlank() }.distinct()
        val db = database(context.applicationContext)
        val batches = JSONObject()
        var remaining = globalLimit
        db.beginTransaction()
        try {
          for (recipient in peerIds) {
            if (remaining <= 0) break
            // A previous experimental build persisted the optimistic `pending-*`
            // UI key as the real id for group messages. Those rows cannot be
            // safely resealed because the id participates in the authenticated
            // message data. Quarantine them in the same transaction as retry
            // reservation so Android does not bridge doomed rows to RN.
            db.execSQL(
              "UPDATE message_deliveries SET status = 'failed_give_up_for_now', reason_code = NULL, next_attempt_at = NULL WHERE recipient_identity_id = ? AND status IN ('pending','paused') AND (next_attempt_at IS NULL OR next_attempt_at <= ?) AND message_id LIKE 'pending-%' AND EXISTS (SELECT 1 FROM messages m WHERE m.message_id = message_deliveries.message_id AND m.sender_identity_id = ? AND m.group_id IS NOT NULL AND m.is_outgoing = 1)",
              arrayOf<Any?>(recipient, now, senderIdentityId),
            )
            if (db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) changed = true
            val rows = org.json.JSONArray()
            val candidates = mutableListOf<Pair<String, Int>>()
            db.rawQuery(
              // Keep interactive sends responsive while draining older deliveries.
              // Only prioritize first attempts in the recent window so retries
              // and historical deliveries still make progress.
              "SELECT d.message_id, d.attempt_count FROM message_deliveries d INNER JOIN messages m ON m.message_id = d.message_id WHERE d.recipient_identity_id = ? AND d.status IN ('pending','paused') AND (d.next_attempt_at IS NULL OR d.next_attempt_at <= ?) AND m.is_outgoing = 1 AND COALESCE(m.ciphertext, '') != '' AND m.sender_identity_id = ? AND $deliveryDeadline > ? ORDER BY CASE WHEN d.attempt_count = 0 AND d.created_at >= ${now - 60_000L} THEN 0 ELSE 1 END, COALESCE(d.last_attempt_at, 0) ASC, d.created_at ASC LIMIT ?",
              arrayOf(recipient, now.toString(), senderIdentityId, now.toString(), minOf(perPeerLimit, remaining).toString()),
            ).use { cursor -> while (cursor.moveToNext()) candidates.add(cursor.getString(0) to cursor.getInt(1)) }
            for ((messageId, expectedAttempt) in candidates) {
              if (expectedAttempt >= Int.MAX_VALUE) {
                db.execSQL("UPDATE message_deliveries SET status = 'failed_give_up_for_now', next_attempt_at = NULL WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused') AND attempt_count = ? AND (next_attempt_at IS NULL OR next_attempt_at <= ?)", arrayOf<Any?>(messageId, recipient, expectedAttempt, now))
                if (db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) {
                  db.execSQL("UPDATE messages SET delivery_status = 'failed' WHERE message_id = ? AND group_id IS NULL AND is_outgoing = 1", arrayOf(messageId))
                  changed = true
                }
                continue
              }
              val nextAttempt = expectedAttempt + 1
              val backoff = NativeDeliveryRetention.backoff(nextAttempt)
              db.execSQL("UPDATE message_deliveries SET status = 'pending', attempt_count = ?, last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused') AND attempt_count = ? AND (next_attempt_at IS NULL OR next_attempt_at <= ?)", arrayOf<Any?>(nextAttempt, now, now + backoff, messageId, recipient, expectedAttempt, now))
              if (!db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }) continue
              changed = true
              val message = db.rawQuery("SELECT * FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use { cursor -> if (cursor.moveToFirst()) cursorToJson(cursor) else null } ?: continue
              if (message.isNull("group_id")) {
                val wire = message.optString("ciphertext")
                if (wire.isNotBlank()) {
                  val token = NativeMessageCrypto.sha256("qc-receipt-v3|$wire")
                  db.execSQL("UPDATE message_deliveries SET receipt_token = ? WHERE message_id = ? AND recipient_identity_id = ? AND (receipt_token IS NULL OR TRIM(receipt_token) = '')", arrayOf(token, messageId, recipient))
                }
              }
              val delivery = db.rawQuery("SELECT ${NativeDeliveryRepository.COLUMNS} FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { cursor -> if (cursor.moveToFirst()) NativeDeliveryRepository.row(cursor) else null } ?: continue
              rows.put(JSONObject().put("message", message).put("delivery", delivery).put("requestAck", nextAttempt >= 3))
              remaining -= 1
            }
            if (rows.length() > 0) batches.put(recipient, rows)
          }
          db.setTransactionSuccessful()
          result = batches.toString()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && changed) NativeChatChanges.signal()
      main.post { complete(result, error) }
    }
  }

  /** Convert legacy pending one-to-one messages into durable delivery rows atomically. */
  fun enqueueLegacyP2pDeliveries(
    context: Context,
    senderIdentityId: String,
    limit: Int,
    complete: (Int, Throwable?) -> Unit,
  ) {
    worker.execute {
      var inserted = 0
      val error = runCatching {
        require(senderIdentityId.isNotBlank() && limit in 1..500)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val candidates = mutableListOf<Triple<String, String, Long>>()
          db.rawQuery(
            "SELECT m.message_id, m.message_to, m.created_at FROM messages m WHERE m.is_outgoing = 1 AND m.delivery_status = 'pending' AND COALESCE(m.ciphertext, '') != '' AND m.sender_identity_id = ? AND m.group_id IS NULL AND m.message_to IS NOT NULL AND NOT EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id = m.message_id) ORDER BY m.created_at ASC LIMIT ?",
            arrayOf(senderIdentityId, limit.toString()),
          ).use { cursor -> while (cursor.moveToNext()) candidates.add(Triple(cursor.getString(0), cursor.getString(1), cursor.getLong(2))) }
          for ((messageId, recipientId, createdAt) in candidates) {
            db.execSQL(
              "INSERT OR IGNORE INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 0, NULL, NULL, ?)",
              arrayOf<Any?>(messageId, recipientId, createdAt),
            )
            inserted += db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && inserted > 0) NativeChatChanges.signal()
      main.post { complete(inserted, error) }
    }
  }

  /** Enqueue only entitled, previously undelivered group history for a new member. */
  fun backfillOwnGroupMessagesToMember(
    context: Context,
    groupId: String,
    memberId: String,
    limit: Int,
    complete: (Int, Throwable?) -> Unit,
  ) {
    worker.execute {
      var enqueued = 0
      val error = runCatching {
        require(groupId.isNotBlank() && memberId.isNotBlank() && limit in 1..100)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val joinedAt = db.rawQuery(
            "SELECT joined_at FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1",
            arrayOf(groupId, memberId),
          ).use { if (it.moveToFirst()) it.getLong(0) else Long.MAX_VALUE }
          val rows = mutableListOf<Triple<String, String, Long>>()
          db.rawQuery(
            "SELECT message_id, sender_identity_id, created_at FROM messages WHERE group_id = ? AND is_outgoing = 1 AND COALESCE(ciphertext, '') != '' AND created_at >= ? ORDER BY created_at DESC LIMIT ?",
            arrayOf(groupId, joinedAt.toString(), limit.toString()),
          ).use { cursor -> while (cursor.moveToNext()) rows.add(Triple(cursor.getString(0), cursor.getString(1), cursor.getLong(2))) }
          val selfId = rows.firstOrNull()?.second
          if (selfId != null && memberId.trim().lowercase() != selfId.trim().lowercase()) {
            rows.forEach { (messageId, _, createdAt) ->
              db.execSQL(
                "INSERT OR IGNORE INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 1, NULL, NULL, ?)",
                arrayOf<Any?>(messageId, memberId, createdAt),
              )
              enqueued += db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) }
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && enqueued > 0) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(enqueued, error) }
    }
  }

  /** Enqueue newly learned members' eligible group history in one SQLite transaction. */
  fun backfillOwnGroupMessagesToMembers(context: Context, ownerIdentityId: String, groupId: String, memberIdsJson: String, limit: Int, complete: (Int, Throwable?) -> Unit) {
    worker.execute {
      var enqueued = 0
      val error = runCatching {
        require(ownerIdentityId.matches(Regex("[a-fA-F0-9]{32}")) && groupId.isNotBlank() && limit in 1..100)
        val idsJson = JSONArray(memberIdsJson)
        require(idsJson.length() <= 256)
        val memberIds = (0 until idsJson.length()).map { idsJson.getString(it).trim().lowercase() }.filter { it.isNotBlank() }.distinct()
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
          require(activeOwner.equals(ownerIdentityId, true)) { "Active identity changed before group backfill" }
          for (memberId in memberIds) {
            val joinedAt = db.rawQuery("SELECT joined_at FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, memberId)).use {
              if (it.moveToFirst()) it.getLong(0) else Long.MAX_VALUE
            }
            if (joinedAt == Long.MAX_VALUE) continue
            val rows = mutableListOf<Triple<String, String, Long>>()
            db.rawQuery(
              "SELECT message_id, sender_identity_id, created_at FROM messages WHERE group_id = ? AND sender_identity_id = ? AND is_outgoing = 1 AND COALESCE(ciphertext, '') != '' AND created_at >= ? ORDER BY created_at DESC LIMIT ?",
              arrayOf(groupId, ownerIdentityId, joinedAt.toString(), limit.toString()),
            ).use { cursor -> while (cursor.moveToNext()) rows.add(Triple(cursor.getString(0), cursor.getString(1), cursor.getLong(2))) }
            val authorId = rows.firstOrNull()?.second?.trim()?.lowercase()
            if (authorId.isNullOrBlank() || memberId == authorId) continue
            for ((messageId, _, createdAt) in rows) {
              db.execSQL(
                "INSERT OR IGNORE INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 1, NULL, NULL, ?)",
                arrayOf<Any?>(messageId, memberId, createdAt),
              )
              enqueued += db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) }
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && enqueued > 0) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(enqueued, error) }
    }
  }

  /** Read and broadcast the current group roster without materializing it in RN. */
  fun broadcastGroupSyncFromDatabase(context: Context, ownerIdentityId: String, groupId: String, reason: String, leaveIdentityId: String?, complete: (Throwable?) -> Unit) {
    worker.execute {
      var payloadRaw: String? = null
      val error = runCatching {
        val owner = ownerIdentityId.trim().lowercase()
        val id = groupId.trim().lowercase()
        require(owner.matches(Regex("[a-f0-9]{32}")) && id.matches(Regex("[a-f0-9]{32}")))
        require(reason in setOf("join", "leave", "rotate", "bootstrap"))
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
          require(activeOwner.equals(owner, true)) { "Active identity changed before group sync broadcast" }
          val group = db.rawQuery("SELECT group_id, group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint FROM groups WHERE group_id = ? LIMIT 1", arrayOf(id)).use { cursor ->
            require(cursor.moveToFirst()) { "Group is unavailable" }
            JSONObject().put("groupId", cursor.getString(0)).put("groupName", cursor.getString(1))
              .put("groupType", cursor.getString(2)).put("groupEpoch", cursor.getInt(3))
              .put("groupRootPublicKey", if (cursor.isNull(4)) "" else cursor.getString(4))
              .put("boundLanHint", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
          }
          val members = JSONArray()
          db.rawQuery("SELECT identity_id, public_key, grant_public_key, enc_public_key, nickname FROM group_members WHERE group_id = ? ORDER BY joined_at ASC, identity_id ASC", arrayOf(id)).use { cursor ->
            while (cursor.moveToNext()) {
              members.put(JSONObject().put("identityId", cursor.getString(0)).put("publicKey", cursor.getString(1))
                .put("grantPublicKey", if (cursor.isNull(2)) "" else cursor.getString(2))
                .put("encPublicKey", if (cursor.isNull(3)) "" else cursor.getString(3)).put("nickname", cursor.getString(4)))
            }
          }
          require(members.length() in 1..1024) { "Group roster is invalid" }
          require((0 until members.length()).any { members.getJSONObject(it).optString("identityId").equals(owner, true) }) { "Active identity is not a group member" }
          val payload = JSONObject().put("groupId", group.getString("groupId")).put("groupName", group.getString("groupName"))
            .put("groupType", group.getString("groupType")).put("groupEpoch", group.getInt("groupEpoch"))
            .put("groupRootPublicKey", group.optString("groupRootPublicKey")).put("members", members)
            .put("reason", reason).put("initiatedBy", owner).put("createdAt", System.currentTimeMillis())
            .put("boundLanHint", group.opt("boundLanHint"))
          if (!leaveIdentityId.isNullOrBlank()) payload.put("leaveIdentityId", leaveIdentityId.trim().lowercase())
          payloadRaw = payload.toString()
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val payload = checkNotNull(payloadRaw)
        NativeLanTransportDispatch.sendGroupSync(payload) { transportError ->
          main.post { complete(transportError) }
        }
      }.exceptionOrNull()
      if (error != null) {
        if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
        main.post { complete(error) }
      }
    }
  }

  fun forceDueDeliveriesForPeer(context: Context, recipient: String, complete: (Int, Throwable?) -> Unit) {
    worker.execute {
      var changed = 0
      val error = runCatching {
        require(recipient.isNotBlank())
        val db = database(context.applicationContext)
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
          db.execSQL("""UPDATE message_deliveries SET next_attempt_at = NULL, status = 'pending'
            WHERE recipient_identity_id = ? AND (status IN ('pending','paused','sent') OR
              (status = 'failed_give_up_for_now' AND reason_code IS NULL))
            AND message_id IN (SELECT m.message_id FROM messages m WHERE m.is_outgoing = 1
              AND m.sender_identity_id = (SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1)
              AND m.message_id NOT LIKE 'pending-%' AND $deliveryDeadline > ?)""", arrayOf<Any?>(recipient, now))
          changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) }
          if (changed > 0) db.execSQL("""UPDATE messages SET delivery_status = 'pending' WHERE is_outgoing = 1
            AND delivery_status = 'failed' AND message_id IN (SELECT message_id FROM message_deliveries
              WHERE recipient_identity_id = ? AND status = 'pending' AND reason_code IS NULL)""", arrayOf(recipient))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed > 0) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  /** Wake only pending deliveries for the newly established group session. */
  fun onGroupPeerSessionReady(context: Context, owner: String, peer: String, group: String) {
    worker.execute {
      val changed = runCatching {
        val db = database(context.applicationContext)
        db.execSQL("""UPDATE message_deliveries SET next_attempt_at = NULL
          WHERE recipient_identity_id = ? AND status IN ('pending','paused')
          AND message_id IN (SELECT message_id FROM messages WHERE is_outgoing = 1
            AND sender_identity_id = ? AND group_id = ? AND message_id NOT LIKE 'pending-%')""",
          arrayOf(peer, owner, group))
        db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) }
      }.getOrDefault(0)
      if (changed > 0) NativeChatOutboxScheduler.requestImmediateFlush(context) { }
    }
  }

  fun demoteStuckSentDeliveriesForPeer(context: Context, recipient: String, cutoff: Long, limit: Int, complete: (Int, Throwable?) -> Unit) {
    worker.execute {
      var changed = 0
      val error = runCatching {
        require(recipient.isNotBlank() && cutoff > 0L && limit in 1..32)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          db.execSQL("""UPDATE message_deliveries
            SET next_attempt_at = NULL, status = 'pending'
            WHERE rowid IN (
              SELECT rowid FROM message_deliveries
              WHERE recipient_identity_id = ? AND status = 'sent'
                AND ((next_attempt_at IS NOT NULL AND next_attempt_at <= ?) OR
                  (next_attempt_at IS NULL AND (last_attempt_at IS NULL OR last_attempt_at <= ?)))
              ORDER BY created_at ASC LIMIT ?
            )""".trimIndent(), arrayOf<Any?>(recipient, cutoff, cutoff - 30_000L, limit))
          changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed > 0) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  /** Demote stale sent rows for all currently routable peers in one SQLite transaction. */
  fun demoteStuckSentDeliveriesForPeers(context: Context, recipientsJson: String, cutoff: Long, limit: Int, complete: (Int, Throwable?) -> Unit) {
    worker.execute {
      var changed = 0
      val error = runCatching {
        require(cutoff > 0L && limit in 1..32)
        val recipients = JSONArray(recipientsJson)
        require(recipients.length() <= 256)
        val peerIds = (0 until recipients.length()).map { recipients.getString(it).trim() }.filter { it.isNotBlank() }.distinct()
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          for (recipient in peerIds) {
            db.execSQL("""UPDATE message_deliveries SET next_attempt_at = NULL, status = 'pending'
              WHERE rowid IN (SELECT rowid FROM message_deliveries
              WHERE recipient_identity_id = ? AND status = 'sent'
                AND ((next_attempt_at IS NOT NULL AND next_attempt_at <= ?) OR
                  (next_attempt_at IS NULL AND (last_attempt_at IS NULL OR last_attempt_at <= ?)))
              ORDER BY created_at ASC LIMIT ?)""".trimIndent(), arrayOf<Any?>(recipient, cutoff, cutoff - 30_000L, limit))
            changed += db.rawQuery("SELECT changes()", null).use { it.moveToFirst(); it.getInt(0) }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed > 0) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  /** Persist an inbound or optimistic Plaza post and unread/reply counters atomically. */
  fun persistPlazaMessage(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var inserted = false
      val error = runCatching {
        val value = JSONObject(raw)
        val owner = value.getString("ownerId").trim()
        val plaza = value.getString("plazaId").trim()
        val message = value.getString("messageId").trim()
        val envelope = value.getString("envelope")
        val uri = value.optString("localUri").takeIf { it.isNotBlank() && it != "null" }
        val mine = value.getBoolean("mine")
        val status = value.getString("status")
        val receivedAt = value.getLong("receivedAt")
        val reading = value.optBoolean("reading", false)
        require(owner.isNotBlank() && plaza.isNotBlank() && message.isNotBlank() && envelope.isNotBlank())
        require(status in listOf("sending", "sent", "failed", "received"))
        val packet = JSONObject(envelope)
        require(Regex("[a-f0-9]{32}").matches(plaza) && Regex("[a-f0-9]{32}").matches(message))
        require(packet.optInt("v") == 1 && packet.optString("type") == "message" && packet.optString("plazaId") == plaza && packet.optString("messageId") == message)
        require(packet.has("file") == (uri != null))
        val quote = packet.optJSONObject("quote")
        val replyTo = if (packet.optString("type") == "message") quote?.optString("messageId")?.takeIf { !it.isNullOrBlank() && it != "null" } else null
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val joined = db.rawQuery("SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ?", arrayOf(owner, plaza)).use { it.moveToFirst() && it.getInt(0) != 0 }
          if (!joined) {
            if (mine) error("You have left this plaza.")
          } else {
            val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() }
            if (blocked) {
              db.setTransactionSuccessful()
              return@runCatching
            }
            db.execSQL("INSERT OR IGNORE INTO plaza_messages (owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at, reply_to_message_id, reply_count) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)", arrayOf<Any?>(owner, plaza, message, envelope, uri, if (mine) 1 else 0, status, receivedAt, replyTo))
            inserted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (inserted) {
              if (replyTo != null) db.execSQL("UPDATE plaza_messages SET reply_count = reply_count + 1 WHERE owner_id = ? AND plaza_id = ? AND message_id = ?", arrayOf(owner, plaza, replyTo))
              val replies = db.rawQuery("SELECT COUNT(*) FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND reply_to_message_id = ?", arrayOf(owner, plaza, message)).use { it.moveToFirst(); it.getInt(0) }
              if (replies > 0) db.execSQL("UPDATE plaza_messages SET reply_count = ? WHERE owner_id = ? AND plaza_id = ? AND message_id = ?", arrayOf<Any?>(replies, owner, plaza, message))
              db.execSQL("UPDATE plaza_subscriptions SET updated_at = ?, unread = unread + ? WHERE owner_id = ? AND plaza_id = ?", arrayOf<Any?>(receivedAt, if (!mine && !reading) 1 else 0, owner, plaza))
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && inserted) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(inserted, error) }
    }
  }

  /** Validate and route an inbound Plaza packet, then persist it in one native transaction. */
  fun processIncomingPlazaPacket(
    context: Context,
    ownerId: String,
    packetJson: String,
    localUri: String?,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      var outcome = JSONObject().put("kind", "ignored").put("discardUri", localUri != null)
      val error = runCatching {
        val owner = ownerId.trim()
        require(owner.isNotBlank()) { "Missing Plaza owner" }
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "processing a Plaza packet")
        require(NativePlazaPacketValidator.isValid(packetJson)) { "Invalid Plaza packet" }
        val packet = JSONObject(packetJson)
        val type = packet.getString("type")
        if (type == "advert") {
          outcome = JSONObject().put("kind", "advert").put("plazaId", packet.optString("plazaId")).put("discardUri", localUri != null)
          return@runCatching
        }
        val plaza = packet.getString("plazaId")
        if (type == "message") {
          require(packet.has("file") == (localUri != null)) { "Plaza attachment URI does not match packet" }
        } else {
          require(localUri == null) { "Plaza reaction cannot contain a file" }
        }

        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "committing a Plaza packet")
          val joined = db.rawQuery(
            "SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1",
            arrayOf(owner, plaza),
          ).use { it.moveToFirst() && it.getInt(0) != 0 }
          val blocked = db.rawQuery(
            "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1",
            arrayOf(owner, plaza),
          ).use { it.moveToFirst() }
          if (!joined || blocked) {
            outcome = JSONObject().put("kind", "ignored").put("plazaId", plaza).put("discardUri", localUri != null)
          } else if (type == "like") {
            db.execSQL(
              "INSERT OR IGNORE INTO plaza_likes(owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine) VALUES (?, ?, ?, ?, ?, ?, 0)",
              arrayOf<Any?>(owner, plaza, packet.getString("targetMessageId"), packet.getString("likeId"), packet.getString("nickname"), packet.getLong("timestamp")),
            )
            val inserted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            outcome = JSONObject().put("kind", if (inserted) "inserted" else "duplicate").put("plazaId", plaza).put("discardUri", false)
          } else {
            val messageId = packet.getString("messageId")
            val receivedAt = System.currentTimeMillis()
            val existingUri = db.rawQuery(
              "SELECT local_uri FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND message_id = ? LIMIT 1",
              arrayOf(owner, plaza, messageId),
            ).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null }
            db.execSQL(
              "INSERT OR IGNORE INTO plaza_messages (owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at, reply_to_message_id, reply_count) VALUES (?, ?, ?, ?, ?, 0, 'received', ?, ?, 0)",
              arrayOf<Any?>(owner, plaza, messageId, packetJson, localUri, receivedAt, packet.optJSONObject("quote")?.optString("messageId")?.takeIf { !it.isNullOrBlank() }),
            )
            val inserted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (inserted) {
              val replyTo = packet.optJSONObject("quote")?.optString("messageId")?.takeIf { !it.isNullOrBlank() }
              if (replyTo != null) db.execSQL(
                "UPDATE plaza_messages SET reply_count = reply_count + 1 WHERE owner_id = ? AND plaza_id = ? AND message_id = ?",
                arrayOf(owner, plaza, replyTo),
              )
              val replies = db.rawQuery(
                "SELECT COUNT(*) FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND reply_to_message_id = ?",
                arrayOf(owner, plaza, messageId),
              ).use { it.moveToFirst(); it.getInt(0) }
              if (replies > 0) db.execSQL(
                "UPDATE plaza_messages SET reply_count = ? WHERE owner_id = ? AND plaza_id = ? AND message_id = ?",
                arrayOf<Any?>(replies, owner, plaza, messageId),
              )
              db.execSQL(
                "UPDATE plaza_subscriptions SET updated_at = ?, unread = unread + ? WHERE owner_id = ? AND plaza_id = ?",
                arrayOf<Any?>(receivedAt, if (NativePlazaReadingState.current(owner) == plaza) 0 else 1, owner, plaza),
              )
            }
            outcome = JSONObject()
              .put("kind", if (inserted) "inserted" else "duplicate")
              .put("plazaId", plaza)
              .put("discardUri", !inserted && localUri != null && localUri != existingUri)
          }
          db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
      }.exceptionOrNull()
      // Android Plaza surfaces observe SQLite directly; keep the bridge result
      // to the commit key and avoid materializing a duplicate JS projection.
      if (error == null && outcome.optString("kind") == "inserted") NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) outcome.toString() else null, error) }
    }
  }

  /** Persist an inbound reaction only for an active, locally unblocked Plaza subscription. */
  fun persistIncomingPlazaLike(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var inserted = false
      val error = runCatching {
        val value = JSONObject(raw)
        val owner = value.getString("ownerId").trim()
        val plaza = value.getString("plazaId").trim()
        val target = value.getString("targetMessageId").trim()
        val likeId = value.getString("likeId").trim()
        val nickname = value.getString("nickname").trim()
        val timestamp = value.getLong("timestamp")
        require(owner.isNotBlank() && Regex("[a-f0-9]{32}").matches(plaza) && Regex("[a-f0-9]{32}").matches(target) &&
          Regex("[a-f0-9]{32}").matches(likeId) && nickname.isNotBlank() && nickname.length <= 40 && timestamp > 0)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val joined = db.rawQuery("SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() && it.getInt(0) != 0 }
          val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() }
          if (joined && !blocked) {
            db.execSQL("INSERT OR IGNORE INTO plaza_likes(owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine) VALUES (?, ?, ?, ?, ?, ?, 0)", arrayOf<Any?>(owner, plaza, target, likeId, nickname, timestamp))
            inserted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && inserted) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(inserted, error) }
    }
  }

  /** Send an already-persisted local Plaza post once, then commit its terminal state natively. */
  fun sendPlazaPacketAndCommit(
    context: Context,
    ownerId: String,
    messageId: String,
    packetJson: String,
    localUri: String?,
    complete: (String?, Throwable?) -> Unit,
  ) {
    val packet = runCatching { JSONObject(packetJson) }.getOrElse { complete(null, it); return }
    val owner = ownerId.trim()
    val id = messageId.trim()
    val plaza = packet.optString("plazaId").trim()
    if (owner.isBlank() || id.isBlank() || plaza.isBlank() || packet.optString("type") != "message" || packet.optString("messageId") != id) {
      complete(null, IllegalArgumentException("Invalid Plaza send request")); return
    }
    worker.execute {
      val error = runCatching {
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "sending a Plaza message")
        val joined = db.rawQuery("SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() && it.getInt(0) != 0 }
        require(joined) { "You have left this plaza." }
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() }
        require(!blocked) { "This plaza is blocked. Unblock it before posting." }
        val rowMatches = db.rawQuery("SELECT envelope, local_uri FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND message_id = ? AND mine = 1 AND status = 'sending' LIMIT 1", arrayOf(owner, plaza, id)).use {
          it.moveToFirst() && it.getString(0) == packetJson && (if (it.isNull(1)) null else it.getString(1)) == localUri
        }
        require(rowMatches) { "Local Plaza message does not match the send request" }
      }.exceptionOrNull()
      if (error != null) {
        main.post { complete(null, error) }
        return@execute
      }

      NativeLanTransportDispatch.sendPlazaPacket(packetJson, localUri) { sendError ->
        val status = if (sendError == null) "sent" else "failed"
        mutatePlaza(context, "status", JSONObject().put("ownerId", owner).put("messageId", id).put("status", status).put("plazaId", plaza).toString()) { _, commitError ->
          val finalError = sendError ?: commitError
          if (finalError != null) {
            complete(null, finalError)
          } else {
            complete(JSONObject().put("status", status).toString(), null)
          }
        }
      }
    }
  }

  /** Compose, persist, dispatch and finalize an Android Plaza message without RN owning protocol state. */
  fun sendPlazaAttachmentNative(
    context: Context,
    ownerId: String,
    plazaId: String,
    text: String,
    quoteJson: String?,
    sourceUri: String,
    fileName: String,
    mimeType: String,
    width: Double?,
    height: Double?,
    complete: (String?, Throwable?) -> Unit,
  ) {
    val uri = sourceUri.trim()
    val owner = ownerId.trim()
    val plaza = plazaId.trim()
    val name = fileName.trim().ifBlank { "Attachment" }.take(180)
    val mime = mimeType.trim().ifBlank { "application/octet-stream" }.take(100)
    if (owner.isBlank() || !Regex("[a-f0-9]{32}").matches(plaza) || uri.isBlank()) {
      complete(null, IllegalArgumentException("Invalid Plaza attachment request")); return
    }
    if (runCatching { quoteJson?.takeIf { it.isNotBlank() }?.let(::JSONObject) }.isFailure) {
      complete(null, IllegalArgumentException("Invalid Plaza reply reference")); return
    }
    val started = NativeLanTransportDispatch.preparePlazaFile(uri) { prepared, prepareError ->
      if (prepareError != null || prepared == null) {
        complete(null, prepareError ?: IllegalStateException("Plaza attachment preparation failed"))
        return@preparePlazaFile
      }
      val preparedUri = prepared["uri"]?.toString()?.trim().orEmpty()
      try {
        require(preparedUri.isNotBlank()) { "Plaza attachment URI is unavailable" }
        val size = (prepared["size"] as? Number)?.toLong() ?: error("Plaza attachment size is unavailable")
        val hash = prepared["hash"]?.toString()?.lowercase().orEmpty()
        require(size in 0..(16L * 1024 * 1024) && hash.matches(Regex("[a-f0-9]{64}"))) {
          "Plaza attachment metadata is invalid"
        }
        val preparedWidth = (prepared["width"] as? Number)?.toDouble()?.takeIf { it in 1.0..100_000.0 }
        val preparedHeight = (prepared["height"] as? Number)?.toDouble()?.takeIf { it in 1.0..100_000.0 }
        val file = JSONObject().put("name", name).put("mime", mime).put("size", size).put("hash", hash)
        (preparedWidth ?: width?.takeIf { it in 1.0..100_000.0 })?.let { file.put("width", it) }
        (preparedHeight ?: height?.takeIf { it in 1.0..100_000.0 })?.let { file.put("height", it) }
        sendPlazaMessageNative(context, owner, plaza, text, quoteJson, file.toString(), preparedUri,
          complete = { result, error ->
            complete(result, error)
          },
        )
      } catch (error: Throwable) {
        if (preparedUri.isNotBlank()) NativeLanTransportDispatch.removePlazaFiles(listOf(preparedUri))
        complete(null, error)
      }
    }
    if (!started) complete(null, IllegalStateException("Plaza transport is not ready"))
  }

  /** Compose, persist, dispatch and finalize an Android Plaza message without RN owning protocol state. */
  fun sendPlazaMessageNative(
    context: Context,
    ownerId: String,
    plazaId: String,
    text: String,
    quoteJson: String?,
    fileJson: String?,
    localUri: String?,
    complete: (String?, Throwable?) -> Unit,
  ) {
    val owner = ownerId.trim()
    val plaza = plazaId.trim()
    val body = text.trim()
    val uri = localUri?.trim()?.takeIf { it.isNotBlank() }
    val quote = runCatching { quoteJson?.takeIf { it.isNotBlank() }?.let(::JSONObject) }.getOrElse { complete(null, it); return }
    val file = runCatching { fileJson?.takeIf { it.isNotBlank() }?.let(::JSONObject) }.getOrElse { complete(null, it); return }
    if (owner.isBlank() || !Regex("[a-f0-9]{32}").matches(plaza) || (file != null) != (uri != null)) {
      complete(null, IllegalArgumentException("Invalid Plaza message request")); return
    }
    worker.execute {
      var persistedForSend = false
      var packetJsonForSend: String? = null
      val result = runCatching {
        val db = database(context.applicationContext)
        val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
          if (it.moveToFirst()) it.getString(0).trim() else ""
        }
        require(activeOwner == owner) { "Active identity changed; message was not sent." }
        val subscription = db.rawQuery("SELECT name, nickname, joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1", arrayOf(owner, plaza)).use { cursor ->
          require(cursor.moveToFirst() && cursor.getInt(2) != 0) { "You have left this plaza." }
          Triple(cursor.getString(0).trim(), cursor.getString(1).trim(), cursor.getInt(2) != 0)
        }
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() }
        require(!blocked) { "This plaza is blocked. Unblock it before posting." }
        val now = System.currentTimeMillis()
        val messageId = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
        val packet = JSONObject()
          .put("v", 1).put("type", "message").put("plazaId", plaza)
          .put("name", subscription.first).put("nickname", subscription.second)
          .put("timestamp", now).put("messageId", messageId).put("text", body)
        if (file != null) packet.put("file", file)
        if (quote != null) packet.put("quote", quote)
        val wire = packet.toString()
        require(NativePlazaPacketValidator.isValid(wire, now)) { "Message is invalid or too long (maximum 8,000 characters)." }
        val replyTo = quote?.optString("messageId")?.takeIf { it.isNotBlank() && it != "null" }
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "committing a Plaza message")
          val stillJoined = db.rawQuery("SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() && it.getInt(0) != 0 }
          val becameBlocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() }
          require(stillJoined && !becameBlocked) { "Plaza state changed before sending." }
          db.execSQL("INSERT INTO plaza_messages (owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at, reply_to_message_id, reply_count) VALUES (?, ?, ?, ?, ?, 1, 'sending', ?, ?, 0)", arrayOf<Any?>(owner, plaza, messageId, wire, uri, now, replyTo))
          if (replyTo != null) db.execSQL("UPDATE plaza_messages SET reply_count = reply_count + 1 WHERE owner_id = ? AND plaza_id = ? AND message_id = ?", arrayOf(owner, plaza, replyTo))
          db.execSQL("UPDATE plaza_subscriptions SET updated_at = ? WHERE owner_id = ? AND plaza_id = ?", arrayOf<Any?>(now, owner, plaza))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        persistedForSend = true
        packetJsonForSend = wire
        NativeChatChanges.signal()
        JSONObject().put("messageId", messageId).toString()
      }
      val initial = result.getOrElse { error ->
        if (!persistedForSend && uri != null) NativeLanTransportDispatch.removePlazaFiles(listOf(uri))
        if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
        main.post { complete(null, error) }
        return@execute
      }
      main.post { complete(initial, null) }
      val initialJson = JSONObject(initial)
      val messageId = initialJson.optString("messageId")
      val packetJson = packetJsonForSend
      if (packetJson.isNullOrBlank()) return@execute
      NativeLanTransportDispatch.sendPlazaPacket(packetJson, uri) { sendError ->
        val status = if (sendError == null) "sent" else "failed"
        mutatePlaza(context, "status", JSONObject().put("ownerId", owner).put("messageId", messageId).put("status", status).put("plazaId", plaza).toString()) { _, commitError ->
          val finalError = commitError ?: sendError
          if (finalError != null) Log.w("NativePlaza", "Plaza send committed as $status", finalError)
        }
      }
    }
  }

  /** Insert an optimistic Plaza reaction, dispatch it on the native UDP lane, and roll it back on failure. */
  fun sendPlazaLikeAndCommit(
    context: Context,
    ownerId: String,
    packetJson: String,
    complete: (Boolean, Throwable?) -> Unit,
  ) {
    val packet = runCatching { JSONObject(packetJson) }.getOrElse { complete(false, it); return }
    val owner = ownerId.trim()
    val plaza = packet.optString("plazaId").trim()
    val likeId = packet.optString("likeId").trim()
    val target = packet.optString("targetMessageId").trim()
    val nickname = packet.optString("nickname").trim()
    val timestamp = packet.optLong("timestamp", 0L)
    if (owner.isBlank() || !Regex("[a-f0-9]{32}").matches(plaza) || !Regex("[a-f0-9]{32}").matches(likeId) ||
      !Regex("[a-f0-9]{32}").matches(target) || nickname.isBlank() || nickname.length > 40 ||
      packet.optInt("v") != 1 || packet.optString("type") != "like" || timestamp <= 0L) {
      complete(false, IllegalArgumentException("Invalid Plaza reaction")); return
    }
    worker.execute {
      val inserted = runCatching {
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "sending a Plaza reaction")
        val joined = db.rawQuery("SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() && it.getInt(0) != 0 }
        require(joined) { "You have left this plaza." }
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1", arrayOf(owner, plaza)).use { it.moveToFirst() }
        require(!blocked) { "This plaza is blocked. Unblock it before reacting." }
        db.execSQL("INSERT OR IGNORE INTO plaza_likes(owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine) VALUES (?, ?, ?, ?, ?, ?, 1)", arrayOf<Any?>(owner, plaza, target, likeId, nickname, timestamp))
        db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
      }.getOrElse { error -> main.post { complete(false, error) }; return@execute }
      // The unique local-per-post index makes repeated likes idempotent.
      // An existing reaction needs no second network dispatch.
      if (!inserted) { main.post { complete(true, null) }; return@execute }
      NativeLanTransportDispatch.sendPlazaPacket(packetJson, null) { sendError ->
        if (sendError == null) {
          NativeChatChanges.signal()
          main.post { complete(true, null) }
        } else {
          mutatePlaza(context, "unlike", JSONObject().put("ownerId", owner).put("plazaId", plaza).put("likeId", likeId).toString()) { _, rollbackError ->
            main.post { complete(false, rollbackError?.let { IllegalStateException("Plaza reaction send failed and rollback failed", sendError) } ?: sendError) }
          }
        }
      }
    }
  }

  /** Build and send a Plaza like from the authoritative local subscription row. */
  fun sendPlazaLikeFromLocalState(
    context: Context,
    ownerId: String,
    plazaId: String,
    targetMessageId: String,
    complete: (Boolean, Throwable?) -> Unit,
  ) {
    val owner = ownerId.trim()
    val plaza = plazaId.trim()
    val target = targetMessageId.trim()
    if (owner.isBlank() || !Regex("[a-f0-9]{32}").matches(plaza) || !Regex("[a-f0-9]{32}").matches(target)) {
      complete(false, IllegalArgumentException("Invalid Plaza reaction")); return
    }
    worker.execute {
      val packet = runCatching {
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "sending a Plaza reaction")
        val subscription = db.rawQuery(
          "SELECT name, nickname, joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1",
          arrayOf(owner, plaza),
        ).use { cursor ->
          require(cursor.moveToFirst() && cursor.getInt(2) != 0) { "You have left this plaza." }
          cursor.getString(0).trim() to cursor.getString(1).trim()
        }
        require(subscription.first.isNotBlank() && subscription.second.isNotBlank()) { "Plaza subscription metadata is invalid." }
        val blocked = db.rawQuery(
          "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1",
          arrayOf(owner, plaza),
        ).use { it.moveToFirst() }
        require(!blocked) { "This plaza is blocked. Unblock it before reacting." }
        val packet = JSONObject()
          .put("v", 1)
          .put("type", "like")
          .put("plazaId", plaza)
          .put("name", subscription.first)
          .put("nickname", subscription.second)
          .put("timestamp", System.currentTimeMillis())
          .put("likeId", ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) })
          .put("targetMessageId", target)
        val wire = packet.toString()
        require(NativePlazaPacketValidator.isValid(wire)) { "Invalid Plaza reaction" }
        wire
      }.getOrElse { error -> main.post { complete(false, error) }; return@execute }
      sendPlazaLikeAndCommit(context, owner, packet, complete)
    }
  }

  fun mutatePlaza(context: Context, action: String, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val error = runCatching {
        val value = JSONObject(raw)
        val owner = value.optString("ownerId").trim()
        val plaza = value.optString("plazaId").trim()
        require(owner.isNotBlank() && Regex("[a-f0-9]{32}").matches(plaza))
        val db = database(context.applicationContext)
        // Fence every mutation, including delayed send-status/reaction rollback
        // callbacks, so an old identity session cannot write after a switch.
        requireActiveOwner(db, owner, "updating a Plaza")
        when (action) {
          "join" -> {
            val name = value.getString("name").trim()
            val nickname = value.getString("nickname").trim()
            val now = value.getLong("now")
            require(Regex("[a-f0-9]{32}").matches(plaza) && name.isNotBlank() && name.length <= 80 && nickname.isNotBlank() && nickname.length <= 40 && now > 0)
            db.beginTransaction()
            try {
              requireActiveOwner(db, owner, "joining a Plaza")
              val blocked = db.rawQuery(
                "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ? LIMIT 1",
                arrayOf(owner, plaza),
              ).use { it.moveToFirst() }
              require(!blocked) { "Unblock this plaza before joining." }
              val alreadyJoined = db.rawQuery(
                "SELECT joined FROM plaza_subscriptions WHERE owner_id = ? AND plaza_id = ? LIMIT 1",
                arrayOf(owner, plaza),
              ).use { it.moveToFirst() && it.getInt(0) != 0 }
              if (!alreadyJoined) {
                val joinedCount = db.rawQuery(
                  "SELECT COUNT(*) FROM plaza_subscriptions WHERE owner_id = ? AND joined = 1",
                  arrayOf(owner),
                ).use { it.moveToFirst(); it.getInt(0) }
                require(joinedCount < 64) { "You can join up to 64 plazas." }
              }
              db.execSQL("INSERT INTO plaza_subscriptions(owner_id, plaza_id, name, nickname, joined_at, updated_at) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT(owner_id, plaza_id) DO UPDATE SET joined = 1, name = excluded.name, nickname = excluded.nickname, updated_at = excluded.updated_at", arrayOf<Any?>(owner, plaza, name, nickname, now, now))
              db.setTransactionSuccessful()
              changed = true
            } finally {
              db.endTransaction()
            }
          }
          "leave" -> { db.execSQL("UPDATE plaza_subscriptions SET joined = 0, unread = 0 WHERE owner_id = ? AND plaza_id = ? AND EXISTS (SELECT 1 FROM settings WHERE key = 'activeIdentityId' AND value = ?)", arrayOf(owner, plaza, owner)); changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 } }
          "block" -> {
            db.beginTransaction()
            try {
              requireActiveOwner(db, owner, "blocking a Plaza")
              db.execSQL(
                "INSERT OR IGNORE INTO blocked_chats(owner_id, target_type, target_id, created_at) VALUES (?, 'plaza', ?, ?)",
                arrayOf<Any?>(owner, plaza, System.currentTimeMillis()),
              )
              changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
              db.setTransactionSuccessful()
            } finally { db.endTransaction() }
          }
          "unblock" -> {
            db.beginTransaction()
            try {
              requireActiveOwner(db, owner, "unblocking a Plaza")
              db.execSQL(
                "DELETE FROM blocked_chats WHERE owner_id = ? AND target_type = 'plaza' AND target_id = ?",
                arrayOf(owner, plaza),
              )
              changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
              db.setTransactionSuccessful()
            } finally { db.endTransaction() }
          }
          "read" -> { db.execSQL("UPDATE plaza_subscriptions SET unread = 0 WHERE owner_id = ? AND plaza_id = ? AND EXISTS (SELECT 1 FROM settings WHERE key = 'activeIdentityId' AND value = ?)", arrayOf(owner, plaza, owner)); changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 } }
          "status" -> {
            val message = value.getString("messageId").trim(); val status = value.getString("status")
            require(message.isNotBlank() && status in listOf("sending", "sent", "failed", "received"))
            db.execSQL("UPDATE plaza_messages SET status = ? WHERE owner_id = ? AND plaza_id = ? AND message_id = ? AND mine = 1", arrayOf(status, owner, plaza, message))
            changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          }
          "like" -> {
            val target = value.getString("targetMessageId").trim(); val likeId = value.getString("likeId").trim(); val nickname = value.getString("nickname"); val timestamp = value.getLong("timestamp"); val mine = if (value.optBoolean("mine")) 1 else 0
            require(target.isNotBlank() && likeId.isNotBlank())
            db.execSQL("INSERT OR IGNORE INTO plaza_likes(owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine) VALUES (?, ?, ?, ?, ?, ?, ?)", arrayOf(owner, plaza, target, likeId, nickname, timestamp, mine))
            changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          }
          "unlike" -> {
            val likeId = value.getString("likeId").trim()
            require(likeId.isNotBlank())
            db.execSQL("DELETE FROM plaza_likes WHERE owner_id = ? AND plaza_id = ? AND like_id = ? AND mine = 1", arrayOf(owner, plaza, likeId))
            changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          }
          else -> error("Unsupported Plaza mutation")
        }
      }.exceptionOrNull()
      if (error == null && changed) {
        NativeChatChanges.signal()
        if (action == "join" || action == "leave") {
          // Apply the committed membership set to the live UDP session natively.
          NativeLanTransportDispatch.syncPlazaSubscriptions()
        }
      }
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  fun clearPlaza(context: Context, owner: String, plaza: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var uris = "[]"
      val error = runCatching {
        require(owner.isNotBlank() && plaza.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "clearing Plaza history")
          val values = org.json.JSONArray()
          db.rawQuery("SELECT local_uri FROM plaza_messages WHERE owner_id = ? AND plaza_id = ? AND local_uri IS NOT NULL", arrayOf(owner, plaza)).use { cursor ->
            while (cursor.moveToNext()) values.put(cursor.getString(0))
          }
          db.execSQL("DELETE FROM plaza_messages WHERE owner_id = ? AND plaza_id = ?", arrayOf(owner, plaza))
          db.execSQL("UPDATE plaza_subscriptions SET unread = 0 WHERE owner_id = ? AND plaza_id = ?", arrayOf(owner, plaza))
          db.setTransactionSuccessful()
          uris = values.toString()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) uris else null, error) }
    }
  }

  fun recoverPlazaInterrupted(context: Context, owner: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(owner.isNotBlank())
    requireActiveOwner(db, owner, "recovering Plaza sends")
    db.execSQL("UPDATE plaza_messages SET status = 'failed' WHERE owner_id = ? AND status = 'sending'", arrayOf(owner))
  }

  fun upsertFileTransfer(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val fileId = value.getString("fileId").trim()
    val messageId = value.getString("messageId").trim()
    val status = value.getString("status")
    val direction = value.getString("direction")
    require(fileId.isNotBlank() && messageId.isNotBlank())
    require(status in listOf("descriptor_pending", "descriptor_sent", "transferring", "completed", "failed"))
    require(direction in listOf("incoming", "outgoing"))
    db.execSQL("""
      INSERT INTO file_transfers
        (file_id, message_id, file_name, file_size, file_hash, mime, local_uri, bytes_transferred, status, direction, peer_identity_id, group_id, created_at, updated_at)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(file_id) DO UPDATE SET local_uri = excluded.local_uri, bytes_transferred = excluded.bytes_transferred,
        status = excluded.status, updated_at = excluded.updated_at
    """.trimIndent(), arrayOf<Any?>(fileId, messageId, value.getString("fileName"), value.getLong("fileSize"), value.getString("fileHash"), value.optString("mime", "application/octet-stream"), value.optString("localUri").takeUnless { it == "null" || it.isBlank() }, value.optLong("bytesTransferred"), status, direction, value.optString("peerIdentityId").takeUnless { it == "null" || it.isBlank() }, value.optString("groupId").takeUnless { it == "null" || it.isBlank() }, value.getLong("createdAt"), value.getLong("updatedAt")))
  }

  fun verifyAndCommitIncomingChatFile(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      val error = runCatching {
        val value = JSONObject(raw)
        val fileId = value.getString("fileId").trim()
        val messageId = value.getString("messageId").trim()
        val selfIdentityId = value.getString("selfIdentityId").trim()
        val peerIdentityId = value.getString("peerIdentityId").trim()
        val uriText = value.getString("localUri").trim()
        val expectedSize = value.getLong("fileSize")
        val expectedHash = value.optString("fileHash").trim().lowercase()
        val now = value.getLong("updatedAt")
        require(fileId.isNotBlank() && messageId.isNotBlank() && selfIdentityId.isNotBlank() && peerIdentityId.isNotBlank() &&
          uriText.isNotBlank() && expectedSize >= 0 && now > 0)
        val uri = Uri.parse(uriText)
        require(uri.scheme == "file") { "Incoming chat file is not a local app file" }
        val file = File(uri.path ?: error("Incoming chat file path is missing")).canonicalFile
        val appFiles = context.applicationContext.filesDir.canonicalPath
        require(file.path.startsWith(appFiles + File.separator)) { "Incoming chat file is outside app storage" }
        require(file.isFile) { "Incoming chat file is missing" }
        require(file.length() == expectedSize) { "chat file size mismatch: got ${file.length()}, expected $expectedSize" }
        if (expectedHash.isNotBlank()) {
          require(expectedHash.matches(Regex("[0-9a-f]{64}"))) { "Invalid chat file SHA-256" }
          val digest = MessageDigest.getInstance("SHA-256")
          file.inputStream().buffered(256 * 1024).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
              val count = input.read(buffer)
              if (count < 0) break
              if (count > 0) digest.update(buffer, 0, count)
            }
          }
          val actualHash = digest.digest().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
          if (actualHash != expectedHash) {
            runCatching { file.delete() }
            error("chat file SHA-256 mismatch")
          }
        }

        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val transfer = db.rawQuery(
            "SELECT file_size, direction, local_uri, file_hash, status, peer_identity_id, group_id FROM file_transfers WHERE file_id = ? AND message_id = ? LIMIT 1",
            arrayOf(fileId, messageId),
          ).use { cursor ->
            require(cursor.moveToFirst()) { "Incoming chat transfer is missing" }
            listOf(
              cursor.getLong(0).toString(),
              cursor.getString(1),
              if (cursor.isNull(2)) "" else cursor.getString(2),
              if (cursor.isNull(3)) "" else cursor.getString(3),
              cursor.getString(4),
              if (cursor.isNull(5)) "" else cursor.getString(5),
              if (cursor.isNull(6)) "" else cursor.getString(6),
            )
          }
          require(transfer[0].toLong() == expectedSize && transfer[1] == "incoming" && transfer[4] == "transferring") { "Incoming chat transfer metadata changed" }
          require(transfer[5] == peerIdentityId) { "Incoming chat transfer sender changed" }
          require(transfer[2].isEmpty() || transfer[2] == uriText) { "Incoming chat file path changed" }
          require(expectedHash.isBlank() || transfer[3].equals(expectedHash, ignoreCase = true)) { "Incoming chat file hash metadata changed" }
          db.execSQL(
            "UPDATE file_transfers SET local_uri = ?, bytes_transferred = ?, status = 'completed', updated_at = ? WHERE file_id = ? AND message_id = ? AND direction = 'incoming'",
            arrayOf<Any?>(uriText, expectedSize, now, fileId, messageId),
          )
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val messageReceipt = db.rawQuery("SELECT ciphertext, sender_identity_id, group_id FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use { cursor ->
          if (!cursor.moveToFirst()) null else {
            Triple(if (cursor.isNull(0)) "" else cursor.getString(0), cursor.getString(1), if (cursor.isNull(2)) "" else cursor.getString(2))
          }
        }
        if (messageReceipt != null) {
          require(messageReceipt.second == peerIdentityId) { "Incoming message sender changed" }
          val ciphertext = messageReceipt.first
          if (ciphertext.isNotBlank()) {
            val ackType = if (messageReceipt.third.isNotBlank()) "received" else "delivered"
            NativeLanTransportDispatch.sendReceiptAck(selfIdentityId, ciphertext, ackType, peerIdentityId) { }
          }
        }
        NativeChatChanges.signal()
        result = JSONObject().put("localUri", uriText).put("fileSize", expectedSize).toString()
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }

  /** Start an already authenticated incoming descriptor without a JS storage round trip. */
  fun prepareIncomingChatFilePull(context: Context, raw: String, complete: (Long?, Throwable?) -> Unit) {
    worker.execute {
      val result = runCatching {
        val value = JSONObject(raw)
        val fileId = value.getString("fileId").trim()
        val messageId = value.getString("messageId").trim()
        val self = value.getString("selfIdentityId").trim()
        val peer = value.getString("peerIdentityId").trim()
        val localUri = value.getString("localUri").trim()
        val expectedSize = value.getLong("fileSize")
        require(fileId.isNotBlank() && messageId.isNotBlank() && self.isNotBlank() && peer.isNotBlank() && expectedSize >= 0)
        val uri = Uri.parse(localUri)
        require(uri.scheme == "file")
        val path = File(uri.path ?: error("Incoming chat destination is missing")).canonicalFile
        require(path.path.startsWith(File(context.filesDir, "LanLocalChat/chat-files").canonicalPath + File.separator)) {
          "Incoming chat destination is outside its private folder"
        }
        val db = database(context.applicationContext)
        val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
          .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
        require(activeOwner == self) { "Incoming file pull owner changed" }
        db.beginTransaction()
        try {
          val row = db.rawQuery("SELECT file_size, direction, peer_identity_id, status FROM file_transfers WHERE file_id = ? AND message_id = ? LIMIT 1", arrayOf(fileId, messageId)).use { cursor ->
            require(cursor.moveToFirst()) { "Incoming file transfer row is missing" }
            listOf(cursor.getLong(0), cursor.getString(1), cursor.getString(2).orEmpty(), cursor.getString(3))
          }
          require(row[1] == "incoming" && row[2] == peer && row[0] == expectedSize) { "Incoming file descriptor no longer matches its transfer row" }
          require(row[3] != "completed") { "Incoming chat file is already completed" }
          db.execSQL("UPDATE file_transfers SET local_uri = ?, bytes_transferred = ?, status = 'transferring', updated_at = ? WHERE file_id = ? AND message_id = ? AND direction = 'incoming'", arrayOf<Any?>(localUri, path.length().coerceAtMost(expectedSize), System.currentTimeMillis(), fileId, messageId))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        path.length().coerceAtMost(expectedSize)
      }
      if (result.isSuccess) NativeChatChanges.signal()
      main.post { complete(result.getOrNull(), result.exceptionOrNull()) }
    }
  }

  fun failIncomingChatFilePull(context: Context, fileId: String, messageId: String, bytes: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    db.execSQL("UPDATE file_transfers SET bytes_transferred = MIN(file_size, ?), status = 'failed', updated_at = ? WHERE file_id = ? AND message_id = ? AND direction = 'incoming' AND status != 'completed'", arrayOf<Any?>(bytes.coerceAtLeast(0L), System.currentTimeMillis(), fileId, messageId))
  }

  /** Resolve the authenticated inbound message locally and send its control receipt natively. */
  fun recoverDuplicateInboundMessage(
    context: Context,
    selfIdentityId: String,
    messageId: String,
    senderIdentityId: String,
    messageType: String,
    complete: (String, Throwable?) -> Unit,
  ) {
    worker.execute {
      val result = runCatching {
        val owner = selfIdentityId.trim()
        val id = messageId.trim()
        val sender = senderIdentityId.trim()
        require(owner.isNotBlank() && id.isNotBlank() && sender.isNotBlank())
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "recovering a duplicate message")
        val existing = db.rawQuery(
          "SELECT m.sender_identity_id, m.message_type, m.group_id, m.is_outgoing, ft.status FROM messages m LEFT JOIN file_transfers ft ON ft.message_id = m.message_id WHERE m.message_id = ? LIMIT 1",
          arrayOf(id),
        ).use { cursor ->
          if (!cursor.moveToFirst()) null else arrayOf(
            cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty(),
            if (cursor.isNull(2)) "" else cursor.getString(2),
            cursor.getInt(3).toString(), if (cursor.isNull(4)) "" else cursor.getString(4),
          )
        } ?: return@runCatching false

        // A reused message ID is still a duplicate, but must never trigger a
        // receipt or file pull for a different authenticated sender.
        if (messageType != "system" && existing[0] == sender && existing[3] == "0") {
          val isFile = existing[1] == "file"
          val transferStatus = existing[4]
          val incompleteFile = isFile && transferStatus != "completed"
          val ackType = when {
            incompleteFile -> "descriptor_received"
            existing[2].isNotBlank() -> "received"
            else -> "delivered"
          }
          if (incompleteFile) {
            runCatching { NativeChatSessionStore.recoverPendingChatFilePullJobs(context.applicationContext, owner) }
              .onFailure { Log.w("NativeInbox", "Could not resume duplicate file pull", it) }
          }
          sendStoredMessageReceipt(context.applicationContext, owner, id, sender, ackType) { error ->
            if (error != null) Log.w("NativeInbox", "Could not send duplicate receipt", error)
          }
        }
        true
      }
      val error = result.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (result.getOrDefault(false)) "handled" else "missing", error) }
    }
  }

  /** Answer a signed ACK probe from the locally stored inbound message row. */
  fun respondToInboundAckProbe(
    context: Context,
    selfIdentityId: String,
    messageId: String,
    senderIdentityId: String,
    complete: (Boolean, Throwable?) -> Unit,
  ) {
    worker.execute {
      val result = runCatching {
        val owner = selfIdentityId.trim()
        val id = messageId.trim()
        val sender = senderIdentityId.trim()
        require(owner.isNotBlank() && id.isNotBlank() && sender.isNotBlank())
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "answering an ACK probe")
        val existing = db.rawQuery(
          "SELECT m.sender_identity_id, m.message_type, m.group_id, m.is_outgoing, ft.status FROM messages m LEFT JOIN file_transfers ft ON ft.message_id = m.message_id WHERE m.message_id = ? LIMIT 1",
          arrayOf(id),
        ).use { cursor ->
          if (!cursor.moveToFirst()) null else arrayOf(
            cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty(),
            if (cursor.isNull(2)) "" else cursor.getString(2),
            cursor.getInt(3).toString(), if (cursor.isNull(4)) "" else cursor.getString(4),
          )
        } ?: return@runCatching false
        if (existing[0] == sender && existing[1] != "system" && existing[3] == "0") {
          val ackType = when {
            existing[1] == "file" && existing[4] == "completed" -> if (existing[2].isNotBlank()) "received" else "delivered"
            existing[1] == "file" && existing[4].isNotBlank() -> "descriptor_received"
            existing[1] == "file" -> null
            existing[2].isNotBlank() -> "received"
            else -> "delivered"
          }
          if (ackType != null) {
            sendStoredMessageReceipt(context.applicationContext, owner, id, sender, ackType) { error ->
              if (error != null) Log.w("NativeInbox", "Could not answer ACK probe", error)
            }
          }
        }
        true
      }
      val error = result.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result.getOrDefault(false), error) }
    }
  }

  /** Resolve the authenticated inbound message locally and send its control receipt natively. */
  fun sendStoredMessageReceipt(
    context: Context,
    selfIdentityId: String,
    messageId: String,
    peerIdentityId: String,
    ackType: String,
    complete: (Throwable?) -> Unit,
  ) {
    worker.execute {
      val error = runCatching {
        val self = selfIdentityId.trim()
        val message = messageId.trim()
        val peer = peerIdentityId.trim()
        require(self.isNotBlank() && message.isNotBlank() && peer.isNotBlank())
        require(ackType in listOf("descriptor_received", "delivered", "received"))
        val db = database(context.applicationContext)
        val stored = db.rawQuery(
          "SELECT ciphertext, sender_identity_id, message_type, is_outgoing FROM messages WHERE message_id = ? LIMIT 1",
          arrayOf(message),
        ).use { cursor ->
          require(cursor.moveToFirst()) { "Receipt message is missing" }
          Triple(
            if (cursor.isNull(0)) "" else cursor.getString(0),
            cursor.getString(1),
            cursor.getString(2) to cursor.getInt(3),
          )
        }
        require(stored.second == peer && stored.third.second == 0) { "Receipt message sender changed" }
        require(ackType != "descriptor_received" || stored.third.first == "file") { "Descriptor receipt requires a file message" }
        require(stored.first.isNotBlank()) { "Receipt message ciphertext is missing" }
        NativeLanTransportDispatch.sendMessageReceipt(self, message, ackType, peer) { sendError ->
          main.post { complete(sendError) }
        }
      }.exceptionOrNull()
      if (error != null) main.post { complete(error) }
    }
  }

  fun upsertFileAnnouncement(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val fileId = value.getString("fileId").trim()
    val status = value.getString("status")
    require(fileId.isNotBlank() && status in listOf("announced", "downloading", "completed", "expired", "failed"))
    db.execSQL("""
      INSERT INTO file_announcements
        (file_id, file_name, file_size, file_hash, expired_at, sender_identity_id, file_ticket, local_uri, conversation_id, group_id, status, created_at, pull_host, pull_port, pull_quic_port, pull_quic_cert_fp)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(file_id) DO UPDATE SET status = excluded.status, local_uri = excluded.local_uri,
        file_ticket = excluded.file_ticket, expired_at = excluded.expired_at,
        pull_host = COALESCE(excluded.pull_host, pull_host), pull_port = COALESCE(excluded.pull_port, pull_port),
        pull_quic_port = COALESCE(excluded.pull_quic_port, pull_quic_port), pull_quic_cert_fp = COALESCE(excluded.pull_quic_cert_fp, pull_quic_cert_fp)
    """.trimIndent(), arrayOf<Any?>(fileId, value.getString("fileName"), value.getLong("fileSize"), value.getString("fileHash"), value.getLong("expiredAt"), value.getString("senderIdentityId"), value.getString("fileTicket"), value.optString("localUri").takeUnless { it == "null" || it.isBlank() }, value.optString("conversationId").takeUnless { it == "null" || it.isBlank() }, value.optString("groupId").takeUnless { it == "null" || it.isBlank() }, status, value.getLong("createdAt"), value.optString("pullHost").takeUnless { it == "null" || it.isBlank() }, value.optInt("pullPort").takeIf { value.has("pullPort") && !value.isNull("pullPort") }, value.optInt("pullQuicPort").takeIf { value.has("pullQuicPort") && !value.isNull("pullQuicPort") }, value.optString("pullQuicCertFp").takeUnless { it == "null" || it.isBlank() }))
  }

  /** Claim one owner-scoped remote-file ticket before LanTransport starts writing bytes. */
  fun beginFileDownloadNative(
    context: Context,
    fileId: String,
    ticket: String,
    sender: String,
    expectedOwner: String,
    expectedSize: Long,
    expectedHash: String,
    complete: (Throwable?) -> Unit,
  ) = mutate(context, complete) { db ->
    val id = fileId.trim().lowercase()
    val token = ticket.trim().lowercase()
    val peer = sender.trim().lowercase()
    val ownerExpected = expectedOwner.trim().lowercase()
    val hash = expectedHash.trim().lowercase()
    require(Regex("^[a-f0-9]{32}$").matches(id) && Regex("^[a-f0-9]{32}$").matches(token)) { "Invalid file ticket" }
    require(Regex("^[a-f0-9]{32}$").matches(peer) && expectedSize in 0..(16L * 1024 * 1024) && Regex("^[a-f0-9]{64}$").matches(hash)) { "Invalid file metadata" }
    require(ownerExpected.isNotBlank()) { "Expected active identity is required" }
    val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    require(owner.isNotBlank() && owner == ownerExpected) { "Active identity changed before starting a file download" }
    db.beginTransaction()
    try {
      requireActiveOwner(db, owner, "starting a file download")
      val changed = db.compileStatement(
        "UPDATE file_announcements SET status = 'downloading' WHERE file_id = ? AND file_ticket = ? AND sender_identity_id = ? AND file_size = ? AND lower(file_hash) = ? AND status IN ('announced','failed')",
      ).run {
        bindString(1, id); bindString(2, token); bindString(3, peer); bindLong(4, expectedSize); bindString(5, hash); executeUpdateDelete()
      }
      require(changed == 1) { "File ticket is stale, already downloading, or unavailable" }
      requireActiveOwner(db, ownerExpected, "committing file download start")
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Commit a failed state only for the exact active-owner ticket being downloaded. */
  fun failFileDownloadNative(
    context: Context,
    fileId: String,
    ticket: String,
    sender: String,
    expectedOwner: String,
    complete: (Throwable?) -> Unit,
  ) = mutate(context, complete) { db ->
    val id = fileId.trim().lowercase()
    val token = ticket.trim().lowercase()
    val peer = sender.trim().lowercase()
    val ownerExpected = expectedOwner.trim().lowercase()
    require(Regex("^[a-f0-9]{32}$").matches(id) && Regex("^[a-f0-9]{32}$").matches(token) && Regex("^[a-f0-9]{32}$").matches(peer)) { "Invalid file ticket" }
    require(ownerExpected.isNotBlank()) { "Expected active identity is required" }
    val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    require(owner.isNotBlank() && owner == ownerExpected) { "Active identity changed before failing a file download" }
    db.beginTransaction()
    try {
      requireActiveOwner(db, ownerExpected, "failing a file download")
      val changed = db.compileStatement(
        "UPDATE file_announcements SET status = 'failed' WHERE file_id = ? AND file_ticket = ? AND sender_identity_id = ? AND status = 'downloading'",
      ).run {
        bindString(1, id); bindString(2, token); bindString(3, peer); executeUpdateDelete()
      }
      require(changed == 1) { "File ticket changed before failure could be recorded" }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Mark only an expired, unchanged remote-file ticket as expired for the current owner. */
  fun expireFileTicketNative(
    context: Context,
    fileId: String,
    ticket: String,
    sender: String,
    expectedOwner: String,
    now: Long,
    complete: (Throwable?) -> Unit,
  ) = mutate(context, complete) { db ->
    val id = fileId.trim().lowercase()
    val token = ticket.trim().lowercase()
    val peer = sender.trim().lowercase()
    val ownerExpected = expectedOwner.trim().lowercase()
    require(Regex("^[a-f0-9]{32}$").matches(id) && Regex("^[a-f0-9]{32}$").matches(token) && Regex("^[a-f0-9]{32}$").matches(peer)) { "Invalid file ticket" }
    require(ownerExpected.isNotBlank()) { "Expected active identity is required" }
    val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    require(owner == ownerExpected) { "Active identity changed before expiring a file ticket" }
    db.beginTransaction()
    try {
      requireActiveOwner(db, ownerExpected, "expiring a file ticket")
      val changed = db.compileStatement(
        "UPDATE file_announcements SET status = 'expired' WHERE file_id = ? AND file_ticket = ? AND sender_identity_id = ? AND expired_at < ? AND status IN ('announced','failed')",
      ).run {
        bindString(1, id); bindString(2, token); bindString(3, peer); bindLong(4, now); executeUpdateDelete()
      }
      require(changed == 1) { "File ticket changed or is no longer eligible for expiry" }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Prepare a Me/Files picker selection, persist its local announcement and key, then publish natively. */
  fun announcePickedFile(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val appContext = context.applicationContext
    val request = runCatching { JSONObject(raw) }.getOrElse { error ->
      main.post { complete(null, error) }
      return
    }
    val owner = request.optString("ownerIdentityId").trim().lowercase()
    val sourceUri = request.optString("sourceUri").trim()
    val fileName = request.optString("fileName").trim().take(180)
    val expectedSize = request.optLong("expectedSize", -1L)
    if (owner.isBlank() || sourceUri.isBlank() || fileName.isBlank() || expectedSize < -1L) {
      main.post { complete(null, IllegalArgumentException("Invalid selected file")) }
      return
    }
    val random = SecureRandom()
    val fileId = NativeMessageCrypto.hex(ByteArray(16).also(random::nextBytes))
    val fileTicket = NativeMessageCrypto.hex(ByteArray(16).also(random::nextBytes))
    val contentKey = NativeMessageCrypto.hex(ByteArray(32).also(random::nextBytes))
    val now = System.currentTimeMillis()
    val expiredAt = now + 24L * 60L * 60L * 1000L
    val safeName = fileName.replace(Regex("[^\\w.\\-]+"), "_").take(100).ifBlank { "file.bin" }
    val target = File(File(File(appContext.filesDir, "LanLocalChat"), "shared-files"), "$fileId-$safeName")
    worker.execute {
      val ownerError = runCatching { requireActiveOwner(database(appContext), owner, "announcing a file") }.exceptionOrNull()
      if (ownerError != null) {
        main.post { complete(null, ownerError) }
        return@execute
      }
      NativeAttachmentTasks.enqueue(appContext, sourceUri, android.net.Uri.fromFile(target).toString(), fileId, {}, prepared@{ result ->
        val file = result.getOrElse { copyError ->
          main.post { complete(null, copyError) }
          return@prepared
        }
        val localUri = file["localUri"] as? String
        val fileSize = file["fileSize"] as? Long
        val fileHash = file["fileHash"] as? String
        val commitError = runCatching {
          require(localUri != null && fileSize != null && fileHash != null) { "Native file preparation returned incomplete metadata" }
          require(expectedSize < 0L || expectedSize == fileSize) { "Selected file changed while it was being copied" }
          val db = database(appContext)
          requireActiveOwner(db, owner, "committing a file announcement")
          val vault = NativeIdentityKeyVault(appContext)
          val secretName = "file.content.$fileId"
          val previousSecret = vault.read(secretName)
          var committed = false
          try {
            db.beginTransaction()
            db.execSQL(
              "INSERT INTO file_announcements (file_id,file_name,file_size,file_hash,expired_at,sender_identity_id,file_ticket,local_uri,conversation_id,group_id,status,created_at) VALUES (?,?,?,?,?,?,?, ?,NULL,NULL,'announced',?)",
              arrayOf<Any?>(fileId, fileName, fileSize, fileHash, expiredAt, owner, fileTicket, localUri, now),
            )
            vault.write(secretName, contentKey)
            db.setTransactionSuccessful()
            committed = true
          } finally {
            db.endTransaction()
            if (!committed) {
              if (previousSecret == null) vault.delete(secretName) else vault.write(secretName, previousSecret)
            }
          }
          NativeChatChanges.signal()
          NativeLanTransportDispatch.announceChatFile(mapOf(
            "fileId" to fileId, "fileTicket" to fileTicket, "localUri" to localUri,
            "fileName" to fileName, "fileSize" to fileSize, "fileHash" to fileHash, "expiredAt" to expiredAt,
          ))
          JSONObject().put("fileId", fileId).put("fileName", fileName).put("fileSize", fileSize)
            .put("fileHash", fileHash).put("expiredAt", expiredAt).put("senderIdentityId", owner)
            .put("fileTicket", fileTicket).put("localUri", localUri).put("conversationId", JSONObject.NULL)
            .put("groupId", JSONObject.NULL).put("status", "announced").put("createdAt", now).toString()
        }.getOrElse { error ->
          target.delete()
          main.post { complete(null, error) }
          return@prepared
        }
        main.post { complete(commitError, null) }
      })
    }
  }

  /** Verify a locally owned announcement and rotate/re-publish its ticket without JS file IO. */
  fun refreshLocalFileTicket(context: Context, rawFileId: String, complete: (String?, Throwable?) -> Unit) {
    val appContext = context.applicationContext
    worker.execute {
      val result = runCatching {
        val fileId = rawFileId.trim().lowercase()
        require(Regex("^[a-f0-9]{32}$").matches(fileId)) { "Invalid file ID" }
        val db = database(appContext)
        val row = db.rawQuery(
          "SELECT file_name,file_size,file_hash,expired_at,sender_identity_id,file_ticket,local_uri,conversation_id,group_id,status,created_at FROM file_announcements WHERE file_id = ? LIMIT 1",
          arrayOf(fileId),
        ).use { cursor ->
          require(cursor.moveToFirst()) { "File announcement no longer exists" }
          List(cursor.columnCount) { index -> if (cursor.isNull(index)) null else cursor.getString(index) }
        }
        val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
          .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
        val owner = row[4].orEmpty().trim()
        requireActiveOwner(db, owner, "refreshing a file ticket")
        require(activeOwner == owner) { "Active identity changed before refreshing a file ticket" }
        val localUri = row[6].orEmpty().trim()
        require(localUri.isNotBlank()) { "Cannot refresh — no local file on this device" }
        val input = appContext.contentResolver.openInputStream(Uri.parse(localUri))
          ?: error("Shared file no longer exists")
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        input.buffered().use { stream ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
            size += count
          }
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val now = System.currentTimeMillis()
        val oldExpiry = row[3]?.toLongOrNull() ?: 0L
        val oldSize = row[1]?.toLongOrNull() ?: -1L
        val oldHash = row[2].orEmpty().lowercase()
        var ticket = row[5].orEmpty()
        var expiry = oldExpiry
        var status = row[9].orEmpty()
        if (expiry < now || oldSize != size || oldHash != hash) {
          ticket = NativeMessageCrypto.hex(ByteArray(16).also(SecureRandom()::nextBytes))
          expiry = now + 24L * 60L * 60L * 1000L
          status = "announced"
          db.beginTransaction()
          try {
            requireActiveOwner(db, owner, "committing a refreshed file ticket")
            db.execSQL(
              "UPDATE file_announcements SET file_size = ?,file_hash = ?,expired_at = ?,file_ticket = ?,status = ? WHERE file_id = ? AND sender_identity_id = ?",
              arrayOf<Any?>(size, hash, expiry, ticket, status, fileId, owner),
            )
            require(android.database.DatabaseUtils.longForQuery(db, "SELECT changes()", null) == 1L) { "File announcement changed during refresh" }
            db.setTransactionSuccessful()
          } finally { db.endTransaction() }
          NativeChatChanges.signal()
        }
        NativeLanTransportDispatch.announceChatFile(mapOf(
          "fileId" to fileId, "fileTicket" to ticket, "localUri" to localUri,
          "fileName" to row[0].orEmpty(), "fileSize" to size, "fileHash" to hash, "expiredAt" to expiry,
        ))
        JSONObject().put("fileId", fileId).put("fileName", row[0].orEmpty()).put("fileSize", size)
          .put("fileHash", hash).put("expiredAt", expiry).put("senderIdentityId", owner)
          .put("fileTicket", ticket).put("localUri", localUri)
          .put("conversationId", row[7] ?: JSONObject.NULL).put("groupId", row[8] ?: JSONObject.NULL)
          .put("status", status).put("createdAt", row[10]?.toLongOrNull() ?: now).toString()
      }
      main.post { result.fold({ complete(it, null) }, { complete(null, it) }) }
    }
  }

  /** Persist a scanned remote file ticket and its optional content key on the native worker. */
  fun rememberRemoteFileTicket(context: Context, raw: String, complete: (Throwable?) -> Unit) {
    worker.execute {
      val error = runCatching {
        val value = JSONObject(raw)
        val file = value.getJSONObject("announcement")
        val fileId = file.getString("fileId").trim().lowercase()
        val fileTicket = file.getString("fileTicket").trim().lowercase()
        val fileName = file.getString("fileName").trim()
        val fileSize = file.getLong("fileSize")
        val fileHash = file.getString("fileHash").trim().lowercase()
        val expiredAt = file.getLong("expiredAt")
        val sender = file.getString("senderIdentityId").trim().lowercase()
        val contentKey = value.optString("contentKey").takeUnless { it.isBlank() || it == "null" }
        val host = file.optString("pullHost").takeUnless { it.isBlank() || it == "null" }
        val port = if (file.has("pullPort") && !file.isNull("pullPort")) file.getInt("pullPort") else null
        val quicPort = if (file.has("pullQuicPort") && !file.isNull("pullQuicPort")) file.getInt("pullQuicPort") else null
        val cert = file.optString("pullQuicCertFp").trim().lowercase().takeUnless { it.isBlank() || it == "null" }
        require(Regex("^[a-f0-9]{32}$").matches(fileId) && Regex("^[a-f0-9]{32}$").matches(fileTicket))
        require(fileName.isNotBlank() && fileName.length <= 180 && fileSize in 0..(16L * 1024 * 1024))
        require(Regex("^[a-f0-9]{64}$").matches(fileHash) && Regex("^[a-f0-9]{32}$").matches(sender) && expiredAt > System.currentTimeMillis())
        require(contentKey == null || Regex("^[a-f0-9]{64}$").matches(contentKey.lowercase()))
        require(host == null || host.length <= 253)
        require(port == null || port in 1..65535)
        require(quicPort == null || quicPort in 1..65535)
        require(cert == null || Regex("^[a-f0-9]{64}$").matches(cert))

        val db = database(context.applicationContext)
        val vault = NativeIdentityKeyVault(context.applicationContext)
        val secretName = "file.content.$fileId"
        val previousSecret = if (contentKey != null) vault.read(secretName) else null
        var committed = false
        try {
          db.beginTransaction()
          db.execSQL("""
            INSERT INTO file_announcements
              (file_id, file_name, file_size, file_hash, expired_at, sender_identity_id, file_ticket, local_uri, conversation_id, group_id, status, created_at, pull_host, pull_port, pull_quic_port, pull_quic_cert_fp)
            VALUES (?, ?, ?, ?, ?, ?, ?, NULL, NULL, NULL, 'announced', ?, ?, ?, ?, ?)
            ON CONFLICT(file_id) DO UPDATE SET status = CASE WHEN file_announcements.local_uri IS NOT NULL THEN file_announcements.status ELSE 'announced' END, file_name = excluded.file_name, file_size = excluded.file_size,
              file_hash = excluded.file_hash, expired_at = excluded.expired_at, sender_identity_id = excluded.sender_identity_id,
              file_ticket = excluded.file_ticket, pull_host = COALESCE(excluded.pull_host, file_announcements.pull_host),
              pull_port = COALESCE(excluded.pull_port, file_announcements.pull_port),
              pull_quic_port = COALESCE(excluded.pull_quic_port, file_announcements.pull_quic_port),
              pull_quic_cert_fp = COALESCE(excluded.pull_quic_cert_fp, file_announcements.pull_quic_cert_fp)
          """.trimIndent(), arrayOf<Any?>(fileId, fileName, fileSize, fileHash, expiredAt, sender, fileTicket, System.currentTimeMillis(), host, port, quicPort, cert))
          if (contentKey != null) vault.write(secretName, contentKey.lowercase())
          db.setTransactionSuccessful()
          committed = true
        } finally {
          db.endTransaction()
          if (!committed && contentKey != null) {
            if (previousSecret == null) vault.delete(secretName) else vault.write(secretName, previousSecret)
          }
        }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null) NativeChatChanges.signal()
      main.post { complete(error) }
    }
  }

  fun deleteFileAnnouncement(context: Context, fileId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(fileId.isNotBlank())
    db.execSQL("DELETE FROM file_announcements WHERE file_id = ?", arrayOf(fileId))
  }

  /** Remove a Files entry, its app-private local copy and its content key as one native action. */
  fun deleteFileAnnouncementNative(context: Context, rawFileId: String, complete: (Throwable?) -> Unit) {
    val appContext = context.applicationContext
    worker.execute {
      val error = runCatching {
        val fileId = rawFileId.trim().lowercase()
        require(Regex("^[a-f0-9]{32}$").matches(fileId)) { "Invalid file ID" }
        val db = database(appContext)
        val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
          .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
        require(activeOwner.isNotBlank()) { "No active identity" }
        val localUri = db.rawQuery("SELECT local_uri FROM file_announcements WHERE file_id = ? LIMIT 1", arrayOf(fileId))
          .use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null }
        val vault = NativeIdentityKeyVault(appContext)
        val secretName = "file.content.$fileId"
        val previousSecret = vault.read(secretName)
        var committed = false
        try {
          db.beginTransaction()
          requireActiveOwner(db, activeOwner, "deleting a file record")
          db.execSQL("DELETE FROM file_announcements WHERE file_id = ?", arrayOf(fileId))
          vault.delete(secretName)
          db.setTransactionSuccessful()
          committed = true
        } finally {
          db.endTransaction()
          if (!committed && previousSecret != null) vault.write(secretName, previousSecret)
        }
        NativeLanTransportDispatch.removeChatFile(fileId)
        if (localUri != null) runCatching {
          val uri = Uri.parse(localUri)
          if (uri.scheme == "file") {
            val path = File(uri.path ?: "").canonicalFile
            val root = File(appContext.filesDir, "LanLocalChat").canonicalFile
            if (path.path.startsWith(root.path + File.separator)) path.delete()
          }
        }
        NativeChatChanges.signal()
      }.exceptionOrNull()
      main.post { complete(error) }
    }
  }

  /** Hash a finished Me/Files download and commit its completed row without reading bytes in JS. */
  fun completeFileDownloadNative(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val appContext = context.applicationContext
    worker.execute {
      val result = runCatching {
        val value = JSONObject(raw)
        val fileId = value.getString("fileId").trim().lowercase()
        val ticket = value.getString("fileTicket").trim().lowercase()
        val sender = value.getString("senderIdentityId").trim().lowercase()
        val owner = value.getString("activeIdentityId").trim().lowercase()
        val expectedSize = value.getLong("expectedSize")
        val expectedHash = value.getString("expectedHash").trim().lowercase()
        val localUri = value.getString("localUri").trim()
        require(Regex("^[a-f0-9]{32}$").matches(fileId) && Regex("^[a-f0-9]{32}$").matches(ticket)) { "Invalid file ticket" }
        require(Regex("^[a-f0-9]{32}$").matches(sender) && owner.isNotBlank()) { "Invalid file identity" }
        require(expectedSize in 0..(16L * 1024 * 1024) && Regex("^[a-f0-9]{64}$").matches(expectedHash)) { "Invalid expected file metadata" }
        val uri = Uri.parse(localUri)
        require(uri.scheme == "file") { "Downloaded file URI is invalid" }
        val local = File(uri.path ?: error("Downloaded file path is missing")).canonicalFile
        require(local.path.startsWith(appContext.filesDir.canonicalPath + File.separator)) { "Downloaded file is outside app storage" }
        require(local.isFile && local.length() == expectedSize) { "File size mismatch" }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(local).buffered().use { input ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
          }
        }
        val actualHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        require(actualHash == expectedHash) { "File SHA-256 mismatch" }
        val db = database(appContext)
        requireActiveOwner(db, owner, "completing a file download")
        val createdAt = db.rawQuery(
          "SELECT file_name,expired_at,conversation_id,group_id,created_at FROM file_announcements WHERE file_id = ? AND file_ticket = ? AND sender_identity_id = ? AND file_size = ? AND lower(file_hash) = ? AND status = 'downloading' LIMIT 1",
          arrayOf(fileId, ticket, sender, expectedSize.toString(), expectedHash),
        ).use { cursor ->
          require(cursor.moveToFirst()) { "File ticket changed while downloading" }
          List(cursor.columnCount) { index -> if (cursor.isNull(index)) null else cursor.getString(index) }
        }
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "committing a completed file download")
          db.execSQL(
            "UPDATE file_announcements SET local_uri = ?,status = 'completed' WHERE file_id = ? AND file_ticket = ? AND sender_identity_id = ? AND status = 'downloading'",
            arrayOf(localUri, fileId, ticket, sender),
          )
          require(android.database.DatabaseUtils.longForQuery(db, "SELECT changes()", null) == 1L) { "File ticket changed before completion" }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        JSONObject().put("fileId", fileId).put("fileName", createdAt[0] ?: "").put("fileSize", expectedSize)
          .put("fileHash", expectedHash).put("expiredAt", createdAt[1]?.toLongOrNull() ?: 0L).put("senderIdentityId", sender)
          .put("fileTicket", ticket).put("localUri", localUri).put("conversationId", createdAt[2] ?: JSONObject.NULL)
          .put("groupId", createdAt[3] ?: JSONObject.NULL).put("status", "completed").put("createdAt", createdAt[4]?.toLongOrNull() ?: 0L).toString()
      }
      if (result.isSuccess) NativeChatChanges.signal()
      main.post { complete(result.getOrNull(), result.exceptionOrNull()) }
    }
  }

  fun writeSetting(context: Context, key: String, value: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(key.isNotBlank())
    db.execSQL("INSERT INTO settings (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf(key, value))
    if (key == "activeIdentityId") {
      NativeChatFilePullQueue.setOwner(value)
      NativeLanTransportDispatch.syncPlazaSubscriptions()
    }
  }

  /** Atomically bind the temporary migration-bootstrap marker to the active native identity. */
  fun setActiveIdentityAsMigrationBootstrap(context: Context, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var activeIdentityId: String? = null
      val error = runCatching {
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).trim() else "" }
          check(owner.isNotBlank()) { "No active identity is available for migration" }
          val active = db.rawQuery("SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(owner)).use { it.moveToFirst() }
          check(active) { "Active identity is unavailable for migration" }
          db.execSQL("INSERT INTO settings(key, value) VALUES ('migrationBootstrapIdentityId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf(owner))
          db.setTransactionSuccessful()
          activeIdentityId = owner
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null) NativeChatChanges.signal()
      main.post { complete(activeIdentityId, error) }
    }
  }

  fun upsertRelationStub(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val hash = value.getString("stubHash").trim()
    val type = value.getString("relationType").trim()
    val target = value.getString("peerOrGroupId").trim()
    val createdAt = value.getLong("createdAt")
    require(hash.isNotBlank() && type in listOf("friend", "group") && target.isNotBlank() && createdAt > 0L)
    db.execSQL("INSERT OR REPLACE INTO relation_stubs (stub_hash, relation_type, peer_or_group_id, created_at) VALUES (?, ?, ?, ?)", arrayOf<Any?>(hash, type, target, createdAt))
  }

  fun deleteRelationStub(context: Context, stubHash: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(stubHash.isNotBlank())
    db.execSQL("DELETE FROM relation_stubs WHERE stub_hash = ?", arrayOf(stubHash))
  }

  /** Resolve or mutate one owner-scoped relationship tombstone without exposing its salt/hash preimage to RN. */
  fun operateRelationStub(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val result = runCatching {
        val value = JSONObject(raw)
        val operation = value.getString("operation").trim()
        val owner = value.getString("ownerIdentityId").trim().lowercase()
        val target = value.getString("peerOrGroupId").trim().lowercase()
        val type = value.getString("relationType").trim()
        val now = value.optLong("createdAt", System.currentTimeMillis())
        require(operation in setOf("compute", "upsert", "has", "delete"))
        require(owner.matches(Regex("[a-f0-9]{32}")) && target.matches(Regex("[a-f0-9]{32}")) && owner != target)
        require(type in setOf("friend", "group"))
        if (operation == "upsert") require(now > 0L)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "accessing a relationship tombstone")
          var salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0).orEmpty().trim() else ""
          }
          if (salt.isBlank()) {
            salt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            db.execSQL("INSERT INTO settings (key, value) VALUES ('relationStubSalt', ?) ON CONFLICT(key) DO NOTHING", arrayOf(salt))
            salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use { cursor ->
              require(cursor.moveToFirst()) { "Could not initialize relation tombstone salt" }
              cursor.getString(0).trim()
            }
          }
          val hash = NativeMessageCrypto.sha256("$owner|$target|$salt|$type")
          var exists = false
          when (operation) {
            "upsert" -> {
              db.execSQL("INSERT OR REPLACE INTO relation_stubs (stub_hash, relation_type, peer_or_group_id, created_at) VALUES (?, ?, ?, ?)", arrayOf<Any?>(hash, type, target, now))
              exists = true
              changed = true
            }
            "has" -> exists = db.rawQuery("SELECT 1 FROM relation_stubs WHERE stub_hash = ? LIMIT 1", arrayOf(hash)).use { it.moveToFirst() }
            "delete" -> changed = db.delete("relation_stubs", "stub_hash = ?", arrayOf(hash)) > 0
          }
          db.setTransactionSuccessful()
          JSONObject().put("hash", hash).put("exists", exists).put("changed", changed).toString()
        } finally { db.endTransaction() }
      }
      val error = result.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && changed) NativeChatChanges.signal()
      main.post { complete(result.getOrNull(), error) }
    }
  }

  fun deleteP2pSessionMeta(context: Context, peerIdentityId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(peerIdentityId.isNotBlank())
    db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peerIdentityId))
  }

  fun clearPeerRelationshipMetadata(context: Context, peerIdentityId: String, actionKinds: List<String>, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val allowedKinds = setOf("friend_request", "friend_accept", "friend_reject", "friend_delete")
    require(peerIdentityId.isNotBlank() && actionKinds.all { it in allowedKinds })
    db.beginTransaction()
    try {
      db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peerIdentityId))
      if (actionKinds.isNotEmpty()) {
        val marks = actionKinds.joinToString(",") { "?" }
        db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ? AND kind IN ($marks)", arrayOf(peerIdentityId, *actionKinds.toTypedArray()))
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Atomically mark a contact requested, reset stale friendship state, and queue its fresh request. */
  fun beginFriendRequest(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val error = runCatching {
        val value = JSONObject(raw)
        val peerId = value.getString("peerIdentityId").trim()
        val actionId = value.getString("actionId").trim()
        val payload = value.getString("payloadJson")
        val now = value.getLong("createdAt")
        require(peerId.isNotBlank() && actionId == "friend_request:$peerId" && payload.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val contact = value.optJSONObject("contact")
          if (contact != null) {
            require(contact.getString("identityId").trim() == peerId)
            db.execSQL(
              "INSERT INTO contacts (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'requested', ?, ?, ?, ?) " +
                "ON CONFLICT(identity_id) DO UPDATE SET public_key=CASE WHEN excluded.public_key != '' THEN excluded.public_key ELSE contacts.public_key END, enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE contacts.enc_public_key END, nickname=CASE WHEN excluded.nickname != '' THEN excluded.nickname ELSE contacts.nickname END, status='requested', installation_id=COALESCE(excluded.installation_id, contacts.installation_id), last_seen_at=excluded.last_seen_at, updated_at=excluded.updated_at",
              arrayOf<Any?>(peerId, contact.optString("publicKey"), contact.optString("encPublicKey"), contact.optString("nickname"), null, contact.optString("installationId").takeUnless { it.isBlank() || it == "null" }, now, now, now)
            )
            changed = true
          } else {
            db.execSQL("UPDATE contacts SET status = 'requested', updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(now, peerId))
            changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          }
          if (changed) {
            db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peerId))
            db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ? AND kind IN ('friend_request','friend_accept','friend_reject','friend_delete')", arrayOf(peerId))
            db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'friend_request', ?, NULL, ?, ?, NULL, NULL)", arrayOf<Any?>(actionId, peerId, payload, now))
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  /** Build and persist a friend request from the active native identity/contact rows. */
  fun beginFriendRequestFromLocalIdentity(context: Context, raw: String, complete: (Boolean, String?, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      var committedOwner: String? = null
      var committedPeer: String? = null
      val error = runCatching {
        val value = JSONObject(raw)
        val callerIdentityId = value.optString("selfIdentityId").trim()
        val peerId = value.getString("peerIdentityId").trim()
        committedPeer = peerId
        val sourceGroupId = value.optString("sourceGroupId").trim()
        var peerPublicKey = value.optString("publicKey").trim().lowercase()
        var peerEncPublicKey = value.optString("encPublicKey").trim().lowercase()
        var peerNickname = value.optString("nickname").trim()
        var peerInstallationId = value.optString("installationId").trim()
        require(peerId.matches(Regex("^[a-f0-9]{32}$")) && (callerIdentityId.isBlank() || peerId != callerIdentityId))
        require(peerPublicKey.isEmpty() || peerPublicKey.matches(Regex("[0-9a-f]{64}")) && LanSign.deriveIdentityId(peerPublicKey) == peerId)
        require(peerEncPublicKey.isEmpty() || peerEncPublicKey.matches(Regex("[0-9a-f]{64}")))
        val db = database(context.applicationContext)
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
          val activeId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0) else null
          }
          require(activeId != null && (callerIdentityId.isBlank() || activeId == callerIdentityId)) { "Active identity changed; retry friend request" }
          committedOwner = activeId
          if (peerPublicKey.isEmpty() || peerNickname.isEmpty() || peerInstallationId.isEmpty()) {
            db.rawQuery("SELECT public_key, enc_public_key, nickname, installation_id FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peerId)).use { cursor ->
              if (cursor.moveToFirst()) {
                if (peerPublicKey.isEmpty()) peerPublicKey = cursor.getString(0).orEmpty().trim().lowercase()
                if (peerEncPublicKey.isEmpty()) peerEncPublicKey = cursor.getString(1).orEmpty().trim().lowercase()
                if (peerNickname.isEmpty()) peerNickname = cursor.getString(2).orEmpty().trim()
                if (peerInstallationId.isEmpty()) peerInstallationId = if (cursor.isNull(3)) "" else cursor.getString(3).trim()
              }
            }
            if (peerPublicKey.isEmpty() || peerNickname.isEmpty() || peerInstallationId.isEmpty()) {
              NativeDiscoverySnapshot.peerJson(peerId)?.let { rawPeer ->
                val peer = JSONObject(rawPeer)
                if (peerPublicKey.isEmpty()) peerPublicKey = peer.optString("publicKey").trim().lowercase()
                if (peerEncPublicKey.isEmpty()) peerEncPublicKey = peer.optString("encPublicKey").trim().lowercase()
                if (peerNickname.isEmpty()) peerNickname = peer.optString("nickname").trim()
                if (peerInstallationId.isEmpty()) peerInstallationId = peer.optString("installationId").trim()
              }
            }
            if (peerPublicKey.isEmpty() || peerEncPublicKey.isEmpty() || peerNickname.isEmpty()) {
              val memberSql = if (sourceGroupId.isNotBlank()) {
                "SELECT public_key, enc_public_key, nickname FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1"
              } else {
                "SELECT public_key, enc_public_key, nickname FROM group_members WHERE identity_id = ? ORDER BY joined_at DESC LIMIT 1"
              }
              val memberArgs = if (sourceGroupId.isNotBlank()) arrayOf(sourceGroupId, peerId) else arrayOf(peerId)
              db.rawQuery(memberSql, memberArgs).use { cursor ->
                if (cursor.moveToFirst()) {
                  if (peerPublicKey.isEmpty()) peerPublicKey = cursor.getString(0).orEmpty().trim().lowercase()
                  if (peerEncPublicKey.isEmpty()) peerEncPublicKey = cursor.getString(1).orEmpty().trim().lowercase()
                  if (peerNickname.isEmpty()) peerNickname = cursor.getString(2).orEmpty().trim()
                }
              }
            }
          }
          require(peerPublicKey.isEmpty() || peerPublicKey.matches(Regex("[0-9a-f]{64}")) && LanSign.deriveIdentityId(peerPublicKey) == peerId)
          require(peerEncPublicKey.isEmpty() || peerEncPublicKey.matches(Regex("[0-9a-f]{64}")))
          require(peerNickname.isNotBlank() && peerNickname.length <= 40)
          val self = db.rawQuery(
            "SELECT public_key, enc_public_key, nickname FROM identities WHERE identity_id = ? LIMIT 1",
            arrayOf(activeId)
          ).use { cursor ->
            require(cursor.moveToFirst()) { "Active identity unavailable" }
            JSONObject().put("identityId", activeId).put("publicKey", cursor.getString(0))
              .put("encPublicKey", if (cursor.isNull(1)) "" else cursor.getString(1))
              .put("nickname", if (cursor.isNull(2)) "" else cursor.getString(2))
          }
          val installationId = db.rawQuery("SELECT installation_id FROM app_instance LIMIT 1", null).use {
            require(it.moveToFirst()) { "App installation identity unavailable" }
            it.getString(0)
          }
          require(installationId.isNotBlank())
          db.execSQL(
            "INSERT INTO contacts (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at) VALUES (?, ?, ?, ?, NULL, 'requested', ?, ?, ?, ?) " +
              "ON CONFLICT(identity_id) DO UPDATE SET public_key=excluded.public_key, enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE contacts.enc_public_key END, nickname=CASE WHEN excluded.nickname != '' THEN excluded.nickname ELSE contacts.nickname END, status='requested', installation_id=COALESCE(excluded.installation_id, contacts.installation_id), last_seen_at=excluded.last_seen_at, updated_at=excluded.updated_at",
            arrayOf<Any?>(peerId, peerPublicKey, peerEncPublicKey, peerNickname, peerInstallationId.ifEmpty { null }, now, now, now)
          )
          val payload = withFriendRoutingHint(JSONObject().put("identityId", activeId).put("publicKey", self.getString("publicKey"))
            .put("encPublicKey", self.getString("encPublicKey")).put("nickname", self.getString("nickname"))
            .put("installationId", installationId), friendRoutingPeer(peerId)).toString()
          db.execSQL("DELETE FROM relation_stubs WHERE relation_type = 'friend' AND peer_or_group_id = ?", arrayOf(peerId))
          db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peerId))
          db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ? AND kind IN ('friend_request','friend_accept','friend_reject','friend_delete')", arrayOf(peerId))
          db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'friend_request', ?, NULL, ?, ?, NULL, NULL)",
            arrayOf<Any?>("friend_request:$peerId", peerId, payload, now))
          db.setTransactionSuccessful()
          changed = true
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) {
        Log.i("NativeFriend", "friend request committed; queued for LAN delivery")
        if (committedOwner != null && committedPeer != null) {
          NativeLanTransportDispatch.clearP2pSession(committedOwner!!, committedPeer!!)
        }
        NativeChatChanges.signal()
      }
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, committedOwner, error) }
    }
  }

  /** Atomically replace a group's join request and prune stale requests for that group. */
  fun queueGroupJoinRequest(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("groupId").trim()
    val peerId = value.getString("peerIdentityId").trim()
    val actionId = value.getString("actionId").trim()
    val payload = value.getString("payloadJson")
    val body = JSONObject(payload)
    val now = value.getLong("createdAt")
    require(groupId.isNotBlank() && peerId.isNotBlank() && actionId == "group_join_request:$peerId:$groupId" && payload.isNotBlank())
    val bodyPublicKey = body.optString("publicKey").trim()
    val activePublicKey = db.rawQuery(
      "SELECT i.public_key FROM settings s JOIN identities i ON i.identity_id = s.value AND i.status = 'active' WHERE s.key = 'activeIdentityId' LIMIT 1",
      null,
    ).use { if (it.moveToFirst()) it.getString(0).orEmpty().trim() else "" }
    require(bodyPublicKey.isNotBlank() && bodyPublicKey.equals(activePublicKey, ignoreCase = true)) {
      "Group join request identity is not active"
    }
    db.beginTransaction()
    try {
      db.execSQL("DELETE FROM relation_stubs WHERE relation_type = 'group' AND peer_or_group_id = ?", arrayOf(groupId))
      db.execSQL("DELETE FROM pending_lan_actions WHERE id = ?", arrayOf(actionId))
      db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'group_join_request', ?, ?, ?, ?, NULL, NULL)", arrayOf<Any?>(actionId, peerId, groupId, payload, now))
      db.execSQL("DELETE FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? AND id != ?", arrayOf(groupId, actionId))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Build, queue, and dispatch an Android group-join request from a validated QR in native code. */
  fun requestGroupJoinFromDiscovery(context: Context, groupIdRaw: String, complete: (Boolean, Throwable?) -> Unit) {
    val groupId = groupIdRaw.trim().lowercase()
    if (!Regex("[a-f0-9]{32}").matches(groupId)) {
      complete(false, IllegalArgumentException("Invalid group ID"))
      return
    }
    worker.execute {
      val candidate = runCatching {
        NativeLanTransportDispatch.startActiveDiscoveryAndWait()?.let { throw it }
        val app = context.applicationContext
        val owner = NativeAppRepository.activeIdentityId(app).orEmpty().trim().lowercase()
        require(Regex("[a-f0-9]{32}").matches(owner)) { "Active identity unavailable" }
        require(!NativeAppRepository.hasGroupMember(app, groupId, owner)) { "You are already a member of this group" }
        val snapshot = JSONObject(NativeDiscoverySnapshot.snapshot(owner))
        val groupRows = snapshot.optJSONArray("groups") ?: JSONArray()
        val group = (0 until groupRows.length())
          .mapNotNull { groupRows.optJSONObject(it) }
          .firstOrNull { it.optString("groupId").equals(groupId, ignoreCase = true) }
          ?: error("This group is no longer visible on the LAN")
        val now = System.currentTimeMillis()
        val livePeers = JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L))
        val liveById = (0 until livePeers.length()).mapNotNull { livePeers.optJSONObject(it) }
          .associateBy { it.optString("identityId").trim().lowercase() }
        val announcers = group.optJSONArray("announcers")
        val announcerIds = if (announcers != null && announcers.length() > 0) {
          (0 until announcers.length()).mapNotNull { announcers.optJSONObject(it)?.optString("identityId")?.trim()?.lowercase() }
        } else listOf(group.optString("hostIdentityId").trim().lowercase())
        val peers = announcerIds.distinct().mapNotNull { liveById[it] }
          .filter { it.optString("host").isNotBlank() && it.optString("host") != "0.0.0.0" && it.optInt("port") in 1..65535 }
        val peer = peers.randomOrNull() ?: error("No online group member is available. Keep Discover on and try again.")
        JSONObject()
          .put("selfIdentityId", owner)
          .put("groupId", groupId)
          .put("peerIdentityId", peer.optString("identityId"))
          .put("host", peer.optString("host"))
          .put("port", peer.optInt("port"))
          .put("expiredAt", now + 60_000L)
      }
      val error = candidate.exceptionOrNull()
      if (error != null) {
        main.post { complete(false, error) }
        return@execute
      }
      // Reuse the native QR request path for identity/key construction, owner
      // fencing, relation-stub removal, durable queueing and native QUIC flush.
      requestGroupJoinFromQr(context.applicationContext, candidate.getOrThrow().toString(), complete)
    }
  }

  fun requestGroupJoinFromQr(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      val request = runCatching {
        val submitted = JSONObject(raw)
        val token = submitted.optString("scanToken").trim()
        if (token.isBlank()) submitted else {
          val qrRaw = NativeScannedQrPayloads.consumeGroupJoinPayload(token)
            ?: throw IllegalArgumentException("Scanned group QR expired or was already used")
          val parsed = NativeQrPayloadParser.parse(qrRaw)
          val payload = JSONObject(parsed.payloadJson ?: throw IllegalArgumentException("Group QR is invalid or expired"))
          val resolved = JSONObject()
          when (payload.optString("kind")) {
            "group_invite" -> resolved.put("peerIdentityId", payload.getString("inviterIdentityId"))
            "group_discover" -> {
              resolved.put("peerIdentityId", payload.getString("hostIdentityId"))
              payload.optString("host").takeIf { it.isNotBlank() }?.let { resolved.put("host", it) }
              if (payload.has("port")) resolved.put("port", payload.optInt("port"))
            }
            else -> throw IllegalArgumentException("This QR is not a group join request")
          }
          resolved.put("groupId", payload.getString("groupId"))
            .put("expiredAt", payload.getLong("expiredAt"))
        }
      }.getOrElse {
        main.post { complete(false, it) }
        return@execute
      }
      // QR confirmation is a foreground user action. Ensure the native LAN
      // session is bound to the current SQLite owner before resolving the
      // inviter endpoint or dispatching the durable join request; the Expo
      // route remains responsible only for permission and confirmation UI.
      NativeLanTransportDispatch.startActiveDiscoveryAndWait()?.let { startError ->
        main.post { complete(false, startError) }
        return@execute
      }
      val built = runCatching {
        val callerOwner = request.optString("selfIdentityId").trim()
        val groupId = request.getString("groupId").trim().lowercase()
        val peerId = request.getString("peerIdentityId").trim()
        require((callerOwner.isBlank() || Regex("[a-f0-9]{32}").matches(callerOwner)) && Regex("[a-f0-9]{32}").matches(groupId) && Regex("[a-f0-9]{32}").matches(peerId))
        val expiresAt = request.getLong("expiredAt")
        require(expiresAt > System.currentTimeMillis()) { "This group invite has expired" }
        val db = database(context.applicationContext)
        val self = db.rawQuery(
          "SELECT i.identity_id, i.public_key, i.enc_public_key, i.nickname, a.installation_id " +
            "FROM settings s JOIN identities i ON i.identity_id = s.value AND i.status = 'active' " +
            "JOIN app_instance a ON 1 = 1 WHERE s.key = 'activeIdentityId' LIMIT 1",
          null,
        ).use { cursor ->
          require(cursor.moveToFirst()) { "Active identity unavailable" }
          val activeId = cursor.getString(0).trim()
          require(callerOwner.isBlank() || activeId == callerOwner) { "Active identity changed; retry group join" }
          JSONObject()
            .put("identityId", activeId)
            .put("publicKey", cursor.getString(1).trim().lowercase())
            .put("encPublicKey", if (cursor.isNull(2)) "" else cursor.getString(2).trim().lowercase())
            .put("nickname", if (cursor.isNull(3)) "" else cursor.getString(3).trim())
            .put("installationId", cursor.getString(4).trim())
        }
        require(self.optString("installationId").isNotBlank()) { "App installation identity unavailable" }
        require(self.optString("nickname").isNotBlank()) { "Identity nickname unavailable" }

        val grantPublicKey = NativeGroupGrantKeyStore.ensurePublicKey(context.applicationContext, groupId)

        val now = System.currentTimeMillis()
        val livePeer = runCatching {
          val peers = JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L))
          (0 until peers.length()).asSequence().map { peers.getJSONObject(it) }
            .firstOrNull { it.optString("identityId").equals(peerId, ignoreCase = true) }
        }.getOrNull()
        val qrHost = request.optString("host").trim().takeIf { it.isNotBlank() && it != "0.0.0.0" }
        val qrPort = request.optInt("port", 0).takeIf { it in 1..65535 }
        val host = livePeer?.optString("host")?.trim()?.takeIf { it.isNotBlank() && it != "0.0.0.0" } ?: qrHost
        val port = livePeer?.optInt("port", 0)?.takeIf { it in 1..65535 } ?: qrPort
        val localEndpoint = NativeLanTransportDispatch.localEndpoint()
        val body = JSONObject()
          .put("groupId", groupId)
          .put("publicKey", self.optString("publicKey"))
          .put("encPublicKey", self.optString("encPublicKey"))
          .put("grantPublicKey", grantPublicKey)
          .put("nickname", self.optString("nickname"))
          .put("installationId", self.optString("installationId"))
        val replyHost = localEndpoint?.get("host") as? String
        val replyPort = localEndpoint?.get("port") as? Int ?: 0
        if (!replyHost.isNullOrBlank() && replyPort in 1..65535) body.put("replyHost", replyHost).put("replyPort", replyPort)
        if (!host.isNullOrBlank() && port != null) body.put("peerHost", host).put("peerPort", port)
        JSONObject()
          .put("ownerIdentityId", self.optString("identityId"))
          .put("groupId", groupId)
          .put("peerIdentityId", peerId)
          .put("actionId", "group_join_request:$peerId:$groupId")
          .put("payloadJson", body.toString())
          .put("createdAt", now)
          .toString()
      }.getOrElse {
        main.post { complete(false, it) }
        return@execute
      }
      queueGroupJoinRequest(context.applicationContext, built) { queueError ->
        if (queueError != null) {
          complete(false, queueError)
        } else {
          val request = JSONObject(built)
          NativePendingLanActionDispatcher.flush(
            context.applicationContext,
            request.optString("ownerIdentityId"),
            System.currentTimeMillis(),
            15_000L,
            600_000L,
            300_000L,
            5_000L,
            8_000L,
          ) { _, flushError -> complete(flushError == null, flushError) }
        }
      }
    }
  }

  /** Atomically reject a contact and persist the corresponding control action. */
  fun rejectFriendRequest(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val error = runCatching {
        val value = JSONObject(raw)
        val peerId = value.getString("peerIdentityId").trim()
        val actionId = value.getString("actionId").trim()
        val payload = value.getString("payloadJson")
        val expectedOwner = JSONObject(payload).optString("identityId").trim()
        val now = value.getLong("createdAt")
        require(peerId.matches(Regex("[a-f0-9]{32}")) && expectedOwner.matches(Regex("[a-f0-9]{32}")) &&
          peerId != expectedOwner && actionId == "friend_reject:$peerId" && now > 0L)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).trim() else "" }
          check(activeOwner == expectedOwner) { "Active identity changed while rejecting friend request" }
          db.execSQL("UPDATE contacts SET status = 'rejected', updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(now, peerId))
          changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          if (changed) {
            db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'friend_reject', ?, NULL, ?, ?, NULL, NULL) ON CONFLICT(id) DO UPDATE SET payload_json = excluded.payload_json, last_attempt_at = NULL, acked_at = NULL", arrayOf<Any?>(actionId, peerId, payload, now))
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  /** Atomically accept a contact, preserve/create its conversation, and optionally queue accept. */
  fun acceptFriendRequest(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      var response = JSONObject().put("ownerIdentityId", JSONObject.NULL).put("contact", JSONObject.NULL).put("sessionReset", false).toString()
      var resetOwner: String? = null
      var resetPeer: String? = null
      val error = runCatching {
        val value = JSONObject(raw)
        val peerId = value.getString("peerIdentityId").trim()
        val requestedOwner = value.optString("selfIdentityId").trim()
        val now = value.optLong("updatedAt", System.currentTimeMillis())
        val resetExisting = value.optBoolean("resetExisting")
        val queueAction = value.optJSONObject("queueAction")
        require(peerId.matches(Regex("[a-f0-9]{32}")) && now > 0L)
        if (queueAction != null) {
          require(queueAction.optString("actionId") == "friend_accept:$peerId" && queueAction.optString("payloadJson").isNotBlank())
        }
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).trim() else "" }
          check(activeOwner.matches(Regex("[a-f0-9]{32}")) && (requestedOwner.isBlank() || activeOwner == requestedOwner)) {
            "Active identity changed while accepting friend request"
          }
          val selfId = activeOwner
          val conversationId = "p2p:${listOf(selfId, peerId).sorted().joinToString(":")}"
          val priorStatus = db.rawQuery("SELECT status FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peerId)).use { if (it.moveToFirst()) it.getString(0) else null }
          if (priorStatus != null) {
            val relationshipChanged = priorStatus != "accepted" || resetExisting
            if (queueAction != null) {
              val body = JSONObject(queueAction.getString("payloadJson"))
              require(body.optString("identityId") == selfId) { "Friend-accept action does not match active identity" }
            }
            db.execSQL("UPDATE contacts SET status = 'accepted', updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(now, peerId))
            if (relationshipChanged) {
              db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peerId))
              db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ? AND kind IN ('friend_request','friend_accept','friend_reject','friend_delete')", arrayOf(peerId))
              db.execSQL("DELETE FROM relation_stubs WHERE relation_type = 'friend' AND peer_or_group_id = ?", arrayOf(peerId))
              resetOwner = selfId
              resetPeer = peerId
            }
            db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, NULL, 'p2p', ?, NULL, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = NULL, kind = 'p2p', updated_at = excluded.updated_at", arrayOf<Any?>(conversationId, peerId, now))
            if (queueAction != null) {
              val payload = queueAction.getString("payloadJson")
              db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'friend_accept', ?, NULL, ?, ?, NULL, NULL) ON CONFLICT(id) DO UPDATE SET payload_json = excluded.payload_json, last_attempt_at = NULL, acked_at = NULL", arrayOf<Any?>(queueAction.getString("actionId"), peerId, payload, now))
            }
            changed = true
            val contactJson = db.rawQuery(
              "SELECT identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at FROM contacts WHERE identity_id = ? LIMIT 1",
              arrayOf(peerId),
            ).use { cursor ->
              if (!cursor.moveToFirst()) null else JSONObject()
                .put("identity_id", cursor.getString(0))
                .put("public_key", cursor.getString(1).orEmpty())
                .put("enc_public_key", cursor.getString(2).orEmpty())
                .put("nickname", cursor.getString(3).orEmpty())
                .put("remark", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4))
                .put("status", cursor.getString(5))
                .put("installation_id", if (cursor.isNull(6)) JSONObject.NULL else cursor.getString(6))
                .put("last_seen_at", if (cursor.isNull(7)) JSONObject.NULL else cursor.getLong(7))
                .put("created_at", cursor.getLong(8))
                .put("updated_at", cursor.getLong(9))
            }
            response = JSONObject().put("ownerIdentityId", selfId).put("contact", contactJson ?: JSONObject.NULL)
              .put("sessionReset", relationshipChanged).toString()
          } else {
            response = JSONObject().put("ownerIdentityId", selfId).put("contact", JSONObject.NULL).put("sessionReset", false).toString()
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && resetOwner != null && resetPeer != null) {
        if (!NativeLanTransportDispatch.clearP2pSession(resetOwner!!, resetPeer!!)) {
          Log.w("NativeFriend", "Ratchet reset callback was unavailable after friend-accept commit")
        }
      }
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) response else null, error) }
    }
  }

  /** Build and commit an Android profile accept/reject action from native identity/contact rows. */
  fun updateFriendRelationshipFromProfile(
    context: Context,
    peerIdentityId: String,
    decision: String,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      var ownerResult: String? = null
      val now = System.currentTimeMillis()
      val error = runCatching {
        val peer = peerIdentityId.trim().lowercase()
        require(peer.matches(Regex("[a-f0-9]{32}")) && decision in setOf("accept", "reject"))
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0).trim().lowercase() else ""
          }
          require(owner.matches(Regex("[a-f0-9]{32}")) && owner != peer) { "Active identity is unavailable" }
          val contactExists = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { it.moveToFirst() }
          if (contactExists) {
            val self = db.rawQuery("SELECT public_key, enc_public_key, nickname FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(owner)).use { cursor ->
              require(cursor.moveToFirst()) { "Active identity is unavailable" }
              JSONObject()
                .put("publicKey", cursor.getString(0).orEmpty())
                .put("encPublicKey", if (cursor.isNull(1)) "" else cursor.getString(1).orEmpty())
                .put("nickname", if (cursor.isNull(2)) "" else cursor.getString(2).orEmpty())
            }
            val installation = db.rawQuery("SELECT installation_id FROM app_instance LIMIT 1", null).use { cursor ->
              require(cursor.moveToFirst()) { "App installation identity is unavailable" }
              cursor.getString(0).orEmpty().trim()
            }
            require(installation.isNotBlank()) { "App installation identity is unavailable" }
            if (decision == "accept") {
              val salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use {
                if (it.moveToFirst()) it.getString(0).orEmpty() else ""
              }
              if (salt.isNotBlank()) {
                val stubHash = MessageDigest.getInstance("SHA-256")
                  .digest("$owner|$peer|$salt|friend".toByteArray(Charsets.UTF_8))
                  .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                db.execSQL("DELETE FROM relation_stubs WHERE stub_hash = ?", arrayOf(stubHash))
              }
              db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peer))
              db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ? AND kind IN ('friend_request','friend_accept','friend_reject','friend_delete')", arrayOf(peer))
              val conversation = "p2p:${listOf(owner, peer).sorted().joinToString(":")}"
              db.execSQL("UPDATE contacts SET status = 'accepted', updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(now, peer))
              db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, NULL, 'p2p', ?, NULL, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = NULL, kind = 'p2p', updated_at = excluded.updated_at", arrayOf<Any?>(conversation, peer, now))
              val payload = withFriendRoutingHint(JSONObject().put("identityId", owner).put("publicKey", self.optString("publicKey"))
                .put("encPublicKey", self.optString("encPublicKey")).put("nickname", self.optString("nickname"))
                .put("installationId", installation), friendRoutingPeer(peer)).toString()
              db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'friend_accept', ?, NULL, ?, ?, NULL, NULL)", arrayOf<Any?>("friend_accept:$peer", peer, payload, now))
            } else {
              db.execSQL("UPDATE contacts SET status = 'rejected', updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(now, peer))
              val payload = withFriendRoutingHint(JSONObject().put("identityId", owner), friendRoutingPeer(peer)).toString()
              db.execSQL("INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at) VALUES (?, 'friend_reject', ?, NULL, ?, ?, NULL, NULL) ON CONFLICT(id) DO UPDATE SET payload_json = excluded.payload_json, created_at = excluded.created_at, last_attempt_at = NULL, acked_at = NULL", arrayOf<Any?>("friend_reject:$peer", peer, payload, now))
            }
            // Resolve the actionable Contacts banner in the same transaction as
            // the relationship change and its durable LAN control action.
            db.execSQL(
              "UPDATE activity_notices SET dismissed_at = ? WHERE id = ? AND dismissed_at IS NULL",
              arrayOf<Any?>(now, "friend_incoming:$peer"),
            )
            ownerResult = owner
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && ownerResult != null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(ownerResult, error) }
    }
  }

  fun insertIdentity(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val id = value.getString("identityId").trim(); val status = value.getString("status")
    require(id.isNotBlank() && status in listOf("active", "archived"))
    db.execSQL("INSERT INTO identities (identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(identity_id) DO UPDATE SET public_key = excluded.public_key, enc_public_key = excluded.enc_public_key, nickname = excluded.nickname, avatar_id = excluded.avatar_id, status = excluded.status",
      arrayOf<Any?>(id, value.getString("publicKey"), value.optString("encPublicKey"), value.getString("nickname"), value.optInt("avatarId", 1).let { if (it == 2 || it == 3) it else 1 }, value.getLong("createdAt"), status))
  }

  /** Import roster rows in one serialized SQLite transaction to avoid per-row bridge and commit overhead. */
  fun importMigrationCoreBatch(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val root = JSONObject(raw)
    db.beginTransaction()
    try {
      requireNoIndependentMigrationHistory(db, root.optJSONObject("migrationHistoryScope")
        ?: error("Migration history scope is missing"))
      val identities = root.optJSONArray("identities") ?: org.json.JSONArray()
      for (i in 0 until identities.length()) {
        val value = identities.getJSONObject(i); val id = value.getString("identityId").trim(); val status = value.getString("status")
        require(id.isNotBlank() && status in listOf("active", "archived"))
        db.execSQL("INSERT INTO identities (identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(identity_id) DO UPDATE SET public_key = excluded.public_key, enc_public_key = excluded.enc_public_key, nickname = excluded.nickname, avatar_id = excluded.avatar_id, status = excluded.status",
          arrayOf<Any?>(id, value.getString("publicKey"), value.optString("encPublicKey"), value.getString("nickname"), value.optInt("avatarId", 1).let { if (it == 2 || it == 3) it else 1 }, value.getLong("createdAt"), status))
      }
      val contacts = root.optJSONArray("contacts") ?: org.json.JSONArray()
      for (i in 0 until contacts.length()) {
        val value = contacts.getJSONObject(i); val id = value.getString("identityId").trim(); val nickname = value.getString("nickname").trim(); val status = value.getString("status")
        require(id.isNotBlank() && nickname.isNotBlank() && status in listOf("discovered", "requested", "incoming", "accepted", "rejected", "blocked"))
        db.execSQL("INSERT INTO contacts (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(identity_id) DO UPDATE SET public_key=excluded.public_key, enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE contacts.enc_public_key END, nickname=excluded.nickname, remark=excluded.remark, status=excluded.status, installation_id=excluded.installation_id, last_seen_at=excluded.last_seen_at, updated_at=excluded.updated_at",
          arrayOf<Any?>(id, value.optString("publicKey"), value.optString("encPublicKey"), nickname, value.optString("remark").takeUnless { it == "null" || it.isBlank() }, status, value.optString("installationId").takeUnless { it == "null" || it.isBlank() }, if (value.has("lastSeenAt") && !value.isNull("lastSeenAt")) value.getLong("lastSeenAt") else null, value.getLong("createdAt"), value.getLong("updatedAt")))
      }
      val groups = root.optJSONArray("groups") ?: org.json.JSONArray()
      for (i in 0 until groups.length()) {
        val value = groups.getJSONObject(i); val id = value.getString("groupId").trim()
        require(id.isNotBlank() && value.getString("groupName").isNotBlank())
        db.execSQL("INSERT INTO groups (group_id, group_name, group_type, group_epoch, group_key, group_root_public_key, bound_lan_hint, created_at, joined_at) VALUES (?, ?, ?, ?, '', ?, ?, ?, ?) ON CONFLICT(group_id) DO UPDATE SET group_name=excluded.group_name, group_type=excluded.group_type, group_epoch=excluded.group_epoch, group_root_public_key=CASE WHEN excluded.group_root_public_key != '' THEN excluded.group_root_public_key ELSE groups.group_root_public_key END, bound_lan_hint=excluded.bound_lan_hint",
          arrayOf<Any?>(id, value.getString("groupName"), value.getString("groupType"), value.getLong("groupEpoch"), value.optString("groupRootPublicKey"), value.optString("boundLanHint").takeUnless { it.isBlank() || it == "null" }, value.getLong("createdAt"), value.getLong("joinedAt")))
      }
      val members = root.optJSONArray("groupMembers") ?: org.json.JSONArray()
      for (i in 0 until members.length()) {
        val value = members.getJSONObject(i); val groupId = value.getString("groupId").trim(); val id = value.getString("identityId").trim()
        require(groupId.isNotBlank() && id.isNotBlank() && value.getString("nickname").isNotBlank())
        db.execSQL("INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key=excluded.public_key, grant_public_key=CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_members.grant_public_key END, enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_members.enc_public_key END, nickname=CASE WHEN group_members.nickname_is_custom=1 THEN group_members.nickname ELSE excluded.nickname END",
          arrayOf<Any?>(groupId, id, value.optString("publicKey"), value.optString("grantPublicKey"), value.optString("encPublicKey"), value.getString("nickname"), value.getLong("joinedAt")))
      }
      val conversations = root.optJSONArray("conversations") ?: org.json.JSONArray()
      for (i in 0 until conversations.length()) {
        val value = conversations.getJSONObject(i); val id = value.getString("conversationId").trim(); val kind = value.getString("kind")
        require(id.isNotBlank() && kind in listOf("p2p", "group"))
        db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id=excluded.peer_identity_id, group_id=excluded.group_id, kind=excluded.kind, updated_at=excluded.updated_at, last_message_preview=excluded.last_message_preview, unread_count=excluded.unread_count",
          arrayOf<Any?>(id, value.optString("peerIdentityId").takeUnless { it.isBlank() || it == "null" }, value.optString("groupId").takeUnless { it.isBlank() || it == "null" }, kind, value.getLong("updatedAt"), value.optString("lastMessagePreview").takeUnless { it == "null" }, value.optInt("unreadCount")))
      }
      val cryptoRows = root.optJSONArray("groupCryptoMeta") ?: org.json.JSONArray()
      for (i in 0 until cryptoRows.length()) {
        val value = cryptoRows.getJSONObject(i); val groupId = value.getString("group_id").trim(); val generation = value.getString("committed_generation_id").trim()
        require(groupId.isNotBlank() && generation.isNotBlank())
        db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, ?, NULL, ?) ON CONFLICT(group_id) DO UPDATE SET committed_generation_id=excluded.committed_generation_id, group_mergle_root=COALESCE(excluded.group_mergle_root, group_crypto_meta.group_mergle_root)", arrayOf<Any?>(groupId, generation, value.optString("group_mergle_root").takeUnless { it.isBlank() || it == "null" }))
      }
      val viewRows = root.optJSONArray("groupViewRecords") ?: org.json.JSONArray()
      for (i in 0 until viewRows.length()) {
        val value = viewRows.getJSONObject(i); val groupId = value.getString("group_id").trim(); val memberId = value.getString("member_id").trim(); val status = value.getString("status"); val eventTime = value.getLong("event_time")
        require(groupId.isNotBlank() && memberId.isNotBlank() && status in listOf("active", "left") && eventTime > 0)
        db.execSQL("INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(group_id, member_id) DO UPDATE SET status=excluded.status, grant_chain_digest=excluded.grant_chain_digest, grant_chain_json=CASE WHEN excluded.grant_chain_json != '' THEN excluded.grant_chain_json ELSE group_view_records.grant_chain_json END, leave_tombstone_fp=CASE WHEN excluded.status='left' THEN COALESCE(excluded.leave_tombstone_fp, group_view_records.leave_tombstone_fp) ELSE NULL END, event_time=MAX(group_view_records.event_time, excluded.event_time), signature=excluded.signature, signer_identity=excluded.signer_identity WHERE group_view_records.status=excluded.status OR (excluded.status='left' AND excluded.event_time>=group_view_records.event_time) OR (excluded.status!='left' AND excluded.event_time>group_view_records.event_time)", arrayOf<Any?>(groupId, memberId, status, value.optString("grant_chain_digest"), value.optString("grant_chain_json"), value.optString("leave_tombstone_fp").takeUnless { it.isBlank() || it == "null" }, eventTime, value.optString("signature"), value.optString("signer_identity")))
      }
      val files = root.optJSONArray("files") ?: org.json.JSONArray()
      for (i in 0 until files.length()) {
        val value = files.getJSONObject(i); val fileId = value.getString("fileId").trim(); val status = value.getString("status")
        require(fileId.isNotBlank() && status in listOf("announced", "downloading", "completed", "expired", "failed"))
        db.execSQL("INSERT INTO file_announcements (file_id,file_name,file_size,file_hash,expired_at,sender_identity_id,file_ticket,local_uri,conversation_id,group_id,status,created_at,pull_host,pull_port,pull_quic_port,pull_quic_cert_fp) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(file_id) DO UPDATE SET status=excluded.status,local_uri=excluded.local_uri,file_ticket=excluded.file_ticket,expired_at=excluded.expired_at,pull_host=COALESCE(excluded.pull_host,pull_host),pull_port=COALESCE(excluded.pull_port,pull_port),pull_quic_port=COALESCE(excluded.pull_quic_port,pull_quic_port),pull_quic_cert_fp=COALESCE(excluded.pull_quic_cert_fp,pull_quic_cert_fp)", arrayOf<Any?>(fileId,value.getString("fileName"),value.getLong("fileSize"),value.getString("fileHash"),value.getLong("expiredAt"),value.getString("senderIdentityId"),value.getString("fileTicket"),value.optString("localUri").takeUnless { it.isBlank() || it == "null" },value.optString("conversationId").takeUnless { it.isBlank() || it == "null" },value.optString("groupId").takeUnless { it.isBlank() || it == "null" },status,value.getLong("createdAt"),value.optString("pullHost").takeUnless { it.isBlank() || it == "null" },value.optInt("pullPort").takeIf { value.has("pullPort") && !value.isNull("pullPort") },value.optInt("pullQuicPort").takeIf { value.has("pullQuicPort") && !value.isNull("pullQuicPort") },value.optString("pullQuicCertFp").takeUnless { it.isBlank() || it == "null" }))
      }
      val transfers = root.optJSONArray("fileTransfers") ?: org.json.JSONArray()
      for (i in 0 until transfers.length()) {
        val value = transfers.getJSONObject(i); val fileId = value.getString("fileId").trim(); val direction = value.getString("direction"); val status = value.getString("status")
        require(fileId.isNotBlank() && direction in listOf("incoming", "outgoing") && status in listOf("descriptor_pending", "descriptor_sent", "transferring", "completed", "failed"))
        db.execSQL("INSERT INTO file_transfers (file_id,message_id,file_name,file_size,file_hash,mime,local_uri,bytes_transferred,status,direction,peer_identity_id,group_id,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(file_id) DO UPDATE SET local_uri=excluded.local_uri,bytes_transferred=excluded.bytes_transferred,status=excluded.status,updated_at=excluded.updated_at", arrayOf<Any?>(fileId,value.getString("messageId"),value.getString("fileName"),value.getLong("fileSize"),value.getString("fileHash"),value.optString("mime","application/octet-stream"),value.optString("localUri").takeUnless { it.isBlank() || it == "null" },value.optLong("bytesTransferred"),status,direction,value.optString("peerIdentityId").takeUnless { it.isBlank() || it == "null" },value.optString("groupId").takeUnless { it.isBlank() || it == "null" },value.getLong("createdAt"),value.getLong("updatedAt")))
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  private fun requireNoIndependentMigrationHistory(db: SQLiteDatabase, scope: JSONObject) {
    val messageIds = scope.optJSONArray("messageIds") ?: error("Migration message scope is missing")
    val groupIds = scope.optJSONArray("groupIds") ?: error("Migration group scope is missing")
    val subscriptions = scope.optJSONArray("plazaSubscriptions") ?: error("Migration Plaza scope is missing")
    val plazaMessages = scope.optJSONArray("plazaMessages") ?: error("Migration Plaza message scope is missing")
    require(messageIds.length() <= 200_000 && groupIds.length() <= 200_000 &&
      subscriptions.length() <= 200_000 && plazaMessages.length() <= 200_000) {
      "Migration history scope is too large"
    }
    db.execSQL("CREATE TEMP TABLE IF NOT EXISTS __migration_scope (kind INTEGER NOT NULL, a TEXT NOT NULL, b TEXT NOT NULL DEFAULT '', c TEXT NOT NULL DEFAULT '', PRIMARY KEY(kind, a, b, c))")
    db.execSQL("DELETE FROM temp.__migration_scope")
    val insert = db.compileStatement("INSERT OR IGNORE INTO temp.__migration_scope(kind, a, b, c) VALUES (?, ?, ?, ?)")
    try {
      fun addIds(kind: Int, values: JSONArray) {
        for (index in 0 until values.length()) {
          val id = values.getString(index).trim()
          require(id.isNotBlank()) { "Migration history ID is invalid" }
          insert.clearBindings(); insert.bindLong(1, kind.toLong()); insert.bindString(2, id)
          insert.bindString(3, ""); insert.bindString(4, ""); insert.executeInsert()
        }
      }
      fun addKeys(kind: Int, values: JSONArray, arity: Int) {
        for (index in 0 until values.length()) {
          val key = values.getJSONArray(index)
          require(key.length() == arity) { "Migration history key is invalid" }
          val parts = (0 until arity).map { key.getString(it).trim() }
          require(parts.all { it.isNotBlank() }) { "Migration history key is invalid" }
          insert.clearBindings(); insert.bindLong(1, kind.toLong())
          insert.bindString(2, parts[0]); insert.bindString(3, parts.getOrElse(1) { "" })
          insert.bindString(4, parts.getOrElse(2) { "" }); insert.executeInsert()
        }
      }
      addIds(1, messageIds); addIds(2, groupIds); addKeys(3, subscriptions, 2); addKeys(4, plazaMessages, 3)
      val conflict = db.rawQuery(
        "SELECT " +
          "EXISTS(SELECT 1 FROM messages t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind=1 AND s.a=t.message_id)) OR " +
          "EXISTS(SELECT 1 FROM groups t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind=2 AND s.a=t.group_id)) OR " +
          "EXISTS(SELECT 1 FROM plaza_subscriptions t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind=3 AND s.a=t.owner_id AND s.b=t.plaza_id)) OR " +
          "EXISTS(SELECT 1 FROM plaza_messages t WHERE NOT EXISTS (SELECT 1 FROM temp.__migration_scope s WHERE s.kind=4 AND s.a=t.owner_id AND s.b=t.plaza_id AND s.c=t.message_id))",
        null,
      ).use { it.moveToFirst() && it.getInt(0) != 0 }
      require(!conflict) {
        "This device already has independent chats or groups. Use a fresh target device; migration cannot merge two histories safely."
      }
    } finally {
      insert.close()
      db.execSQL("DELETE FROM temp.__migration_scope")
    }
  }

  fun createAndActivateIdentity(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val id = value.getString("identityId").trim()
    require(id.isNotBlank() && value.getString("status") == "active")
    db.beginTransaction()
    try {
      db.execSQL("INSERT INTO identities (identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status) VALUES (?, ?, ?, ?, ?, ?, 'active') ON CONFLICT(identity_id) DO UPDATE SET public_key = excluded.public_key, enc_public_key = excluded.enc_public_key, nickname = excluded.nickname, avatar_id = excluded.avatar_id, status = 'active'",
        arrayOf<Any?>(id, value.getString("publicKey"), value.optString("encPublicKey"), value.getString("nickname"), value.optInt("avatarId", 1).let { if (it == 2 || it == 3) it else 1 }, value.getLong("createdAt")))
      db.execSQL("INSERT INTO settings(key, value) VALUES ('activeIdentityId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf(id))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
    NativeChatFilePullQueue.setOwner(id)
    NativePlazaReadingState.set(id, null)
    NativeLanTransportDispatch.syncPlazaSubscriptions()
  }

  /** Generate both identity keypairs, persist them in the native vault, and activate the row in one Android operation. */
  fun createIdentityAndActivateNative(
    context: Context,
    nicknameRaw: String,
    avatarRaw: Int,
    createdAt: Long,
    migrationBootstrap: Boolean = false,
    activate: Boolean = true,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      var identityId: String? = null
      val result = runCatching {
        val app = context.applicationContext
        val nickname = nicknameRaw.trim().ifBlank { "Anonymous" }
        require(createdAt > 0L) { "Identity creation time is invalid" }
        val (signingPrivate, signingPublic) = NativeMessageCrypto.ed25519Pair()
        val (encryptionPrivate, encryptionPublic) = NativeMessageCrypto.x25519Pair()
        val id = NativeMessageCrypto.sha256(signingPublic).take(32)
        identityId = id
        val vault = NativeIdentityKeyVault(app)
        try {
          vault.write("identity.private.$id", signingPrivate)
          vault.write("identity.enc.private.$id", encryptionPrivate)
          val avatar = if (avatarRaw == 2 || avatarRaw == 3) avatarRaw else 1
          val persist: (SQLiteDatabase, String?) -> String = { db, previous ->
            db.beginTransaction()
            try {
              val transactionOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
                .use { if (it.moveToFirst()) it.getString(0).trim().takeIf(String::isNotBlank) else null }
              check(transactionOwner == previous) { "Active identity changed during creation" }
              db.execSQL(
                "INSERT INTO identities (identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status) VALUES (?, ?, ?, ?, ?, ?, 'active')",
                arrayOf<Any?>(id, signingPublic, encryptionPublic, nickname, avatar, createdAt),
              )
              if (activate) db.execSQL("INSERT INTO settings(key, value) VALUES ('activeIdentityId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf(id))
              if (migrationBootstrap) {
                db.execSQL("INSERT INTO settings(key, value) VALUES ('migrationBootstrapIdentityId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf(id))
              }
              db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            runCatching { NativeChatFilePullQueue.setOwner(id) }
            runCatching { NativePlazaReadingState.set(id, null) }
            JSONObject()
              .put("identity", JSONObject().put("identityId", id).put("publicKey", signingPublic).put("encPublicKey", encryptionPublic)
                .put("nickname", nickname).put("avatarId", avatar).put("createdAt", createdAt).put("status", "active"))
              .put("previousIdentityId", if (activate) previous ?: JSONObject.NULL else JSONObject.NULL)
              .toString()
          }
          val raw = if (activate) {
            withActiveIdentityDiscoveryHandoff(app, id) { db, previous -> persist(db, previous) }
          } else {
            val db = database(app)
            val previous = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
              .use { if (it.moveToFirst()) it.getString(0).trim().takeIf(String::isNotBlank) else null }
            persist(db, previous)
          }
          if (activate) NativeLanTransportDispatch.syncPlazaSubscriptions()
          NativeChatChanges.signal()
          raw
        } catch (error: Throwable) {
          vault.delete("identity.private.$id")
          vault.delete("identity.enc.private.$id")
          throw error
        }
      }
      val error = result.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result.getOrNull(), error) }
    }
  }

  /** Keep the native LAN owner aligned with the active-identity SQLite transaction. */
  private inline fun <T> withActiveIdentityDiscoveryHandoff(
    context: Context,
    nextOwner: String,
    resumeDiscoveryOnSuccess: Boolean = true,
    block: (SQLiteDatabase, String?) -> T,
  ): T {
    val app = context.applicationContext
    val db = database(app)
    val previousOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
      .use { if (it.moveToFirst()) it.getString(0).trim().takeIf(String::isNotBlank) else null }
    val needsHandoff = previousOwner != nextOwner && NativeDiscoverySnapshot.isRunning()
    var stopped = false
    try {
      if (needsHandoff) {
        stopped = true
        val stopError = NativeLanTransportDispatch.stopDiscoveryAndWait()
        check(stopError == null) { "Could not stop the previous LAN identity session: ${stopError?.message ?: "native lifecycle unavailable"}" }
      }
      val result = block(db, previousOwner)
      if (stopped && resumeDiscoveryOnSuccess) {
        NativeLanTransportDispatch.startActiveDiscoveryAndWait()?.let {
          Log.w("NativeIdentity", "Could not start LAN discovery for the active identity", it)
        }
      }
      return result
    } catch (error: Throwable) {
      if (stopped) {
        NativeLanTransportDispatch.startActiveDiscoveryAndWait()?.let {
          Log.w("NativeIdentity", "Could not restore active LAN discovery after identity operation failed", it)
        }
      }
      throw error
    }
  }

  fun activateIdentity(context: Context, identityId: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val result = runCatching {
        val id = identityId.trim()
        require(id.isNotBlank())
        val db = database(context.applicationContext)
        val isAvailable = db.rawQuery(
          "SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1",
          arrayOf(id),
        ).use { it.moveToFirst() }
        check(isAvailable) { "Identity is not available on this device" }
        withActiveIdentityDiscoveryHandoff(context, id) { db, previousOwner ->
          db.beginTransaction()
          try {
            val stillAvailable = db.rawQuery(
              "SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1",
              arrayOf(id),
            ).use { it.moveToFirst() }
            check(stillAvailable) { "Identity is not available on this device" }
            val transactionOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
              .use { if (it.moveToFirst()) it.getString(0).trim().takeIf(String::isNotBlank) else null }
            check(transactionOwner == previousOwner) { "Active identity changed during switch" }
            db.execSQL(
              "INSERT INTO settings(key, value) VALUES ('activeIdentityId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value",
              arrayOf(id),
            )
            db.setTransactionSuccessful()
          } finally { db.endTransaction() }
          if (previousOwner != id) {
            NativeChatFilePullQueue.setOwner(id)
            NativePlazaReadingState.set(id, null)
          }
          JSONObject().put("previousIdentityId", previousOwner ?: JSONObject.NULL).toString()
        }
      }
      val error = result.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null) {
        NativeLanTransportDispatch.syncPlazaSubscriptions()
        NativeChatChanges.signal()
      }
      main.post { complete(result.getOrNull(), error) }
    }
  }

  fun updateIdentity(context: Context, id: String, field: String, value: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(id.isNotBlank())
    when (field) {
      "nickname" -> { require(value.isNotBlank()); db.execSQL("UPDATE identities SET nickname = ? WHERE identity_id = ?", arrayOf(value, id)) }
      "avatar" -> { val avatar = value.toIntOrNull() ?: 1; val normalized: Int = if (avatar == 2 || avatar == 3) avatar else 1; db.execSQL("UPDATE identities SET avatar_id = ? WHERE identity_id = ?", arrayOf<Any?>(normalized, id)) }
      "status" -> { require(value in listOf("active", "archived")); db.execSQL("UPDATE identities SET status = ? WHERE identity_id = ?", arrayOf(value, id)) }
      else -> error("Unsupported identity field")
    }
  }

  /** Validate, update and return one active identity in a single native transaction. */
  fun updateIdentityProfile(context: Context, id: String, field: String, value: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      val error = runCatching {
        val identityId = id.trim()
        require(identityId.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).trim() else "" }
          val exists = db.rawQuery(
            "SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1",
            arrayOf(identityId),
          ).use { it.moveToFirst() }
          check(exists) { "Identity not found" }
          when (field) {
            "nickname" -> {
              val nickname = value.trim()
              require(nickname.isNotBlank())
              db.execSQL("UPDATE identities SET nickname = ? WHERE identity_id = ?", arrayOf(nickname, identityId))
              db.execSQL("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0", arrayOf(nickname, identityId))
            }
            "avatar" -> {
              val avatar = value.toIntOrNull() ?: 1
              val normalized = if (avatar == 2 || avatar == 3) avatar else 1
              db.execSQL("UPDATE identities SET avatar_id = ? WHERE identity_id = ?", arrayOf<Any?>(normalized, identityId))
            }
            else -> error("Unsupported identity profile field")
          }
          result = db.rawQuery(
            "SELECT identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status FROM identities WHERE identity_id = ? LIMIT 1",
            arrayOf(identityId),
          ).use { cursor ->
            check(cursor.moveToFirst()) { "Identity disappeared during profile update" }
            JSONObject()
              .put("identity_id", cursor.getString(0))
              .put("public_key", cursor.getString(1))
              .put("enc_public_key", cursor.getString(2))
              .put("nickname", cursor.getString(3))
              .put("avatar_id", cursor.getInt(4))
              .put("created_at", cursor.getLong(5))
              .put("status", cursor.getString(6))
              .put("is_active_owner", activeOwner == identityId)
              .toString()
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (error == null) NativeChatChanges.signal()
      main.post { complete(result, error) }
    }
  }

  fun renameIdentityAndGroupMembers(context: Context, identityId: String, nickname: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(identityId.isNotBlank() && nickname.isNotBlank())
    db.beginTransaction()
    try {
      db.execSQL("UPDATE identities SET nickname = ? WHERE identity_id = ? AND status = 'active'", arrayOf(nickname, identityId))
      check(db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) == 1 }) { "Identity not found" }
      db.execSQL("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0", arrayOf(nickname, identityId))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Atomically activate the imported account and retire only the temporary bootstrap identity. */
  fun completeMigrationTakeover(context: Context, raw: String, complete: (Throwable?) -> Unit) {
    worker.execute {
      var archivedBootstrapId: String? = null
      val error = runCatching {
        val value = JSONObject(raw)
        val targetId = value.getString("targetIdentityId").trim()
        val bootstrapId = value.optString("bootstrapIdentityId").trim().takeUnless { it.isBlank() || it == "null" }
        val imported = value.optJSONArray("importedIdentityIds") ?: JSONArray()
        require(targetId.isNotBlank())
        val importedIds = (0 until imported.length()).map { imported.optString(it).trim() }.toSet()
        withActiveIdentityDiscoveryHandoff(context.applicationContext, targetId) { db, previousOwner ->
          db.beginTransaction()
          try {
            val transactionOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
              .use { if (it.moveToFirst()) it.getString(0).trim().ifBlank { "" } else "" }
            check(transactionOwner == previousOwner.orEmpty()) { "Active identity changed during migration takeover" }
            val targetActive = db.rawQuery("SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(targetId)).use { it.moveToFirst() }
            require(targetActive) { "Imported identity is unavailable" }
            db.execSQL("INSERT INTO settings(key, value) VALUES ('activeIdentityId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf(targetId))
            if (bootstrapId != null && bootstrapId != targetId && bootstrapId !in importedIds) {
              db.execSQL("UPDATE identities SET status = 'archived' WHERE identity_id = ? AND status = 'active'", arrayOf(bootstrapId))
              db.execSQL("INSERT INTO settings(key, value) VALUES ('migrationBootstrapIdentityId', '') ON CONFLICT(key) DO UPDATE SET value = ''")
              archivedBootstrapId = bootstrapId
            }
            db.setTransactionSuccessful()
          } finally { db.endTransaction() }
          if (previousOwner != targetId) {
            NativeChatFilePullQueue.setOwner(targetId)
            NativePlazaReadingState.set(targetId, null)
          }
        }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null) {
        archivedBootstrapId?.let { archivedId ->
          runCatching {
            NativeIdentityKeyVault(context.applicationContext).apply {
              delete("identity.private.$archivedId")
              delete("identity.enc.private.$archivedId")
            }
          }
          runCatching { NativeLegacySecureStoreSecret.delete(context.applicationContext, "identity.private.$archivedId") }
          runCatching { NativeLegacySecureStoreSecret.delete(context.applicationContext, "identity.enc.private.$archivedId") }
        }
        NativeLanTransportDispatch.syncPlazaSubscriptions()
        NativeChatChanges.signal()
      }
      main.post { complete(error) }
    }
  }

  /** Retire every exported source identity and clear the active owner in one SQLite commit. */
  fun retireMigratedSource(context: Context, rawIdentityIds: String, complete: (Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val error = runCatching {
        val idsJson = JSONArray(rawIdentityIds)
        val ids = (0 until idsJson.length()).map { idsJson.optString(it).trim().lowercase() }
        require(ids.isNotEmpty() && ids.size <= 512 && ids.distinct().size == ids.size)
        require(ids.all { it.matches(Regex("^[a-f0-9]{32}$")) }) { "Invalid exported identity list" }
        withActiveIdentityDiscoveryHandoff(context.applicationContext, "", resumeDiscoveryOnSuccess = false) { db, previousOwner ->
          db.beginTransaction()
          try {
            val activeId = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
              .use { if (it.moveToFirst()) it.getString(0).trim() else "" }
            check(activeId == previousOwner.orEmpty()) { "Active identity changed during source retirement" }
            val statuses = ids.mapNotNull { id ->
              db.rawQuery("SELECT status FROM identities WHERE identity_id = ? LIMIT 1", arrayOf(id)).use {
                if (it.moveToFirst()) id to it.getString(0).trim() else null
              }
            }.toMap()
            require(statuses.size == ids.size) { "An exported source identity is missing" }
            if (activeId.isBlank()) {
              require(ids.all { statuses[it] == "archived" }) { "Source identity state changed during migration" }
            } else {
              require(activeId in ids) { "Source identity changed during migration" }
              require(ids.all { statuses[it] == "active" || statuses[it] == "archived" }) { "Exported identity state changed during migration" }
              for (id in ids) db.execSQL("UPDATE identities SET status = 'archived' WHERE identity_id = ?", arrayOf(id))
              db.execSQL("INSERT INTO settings(key, value) VALUES ('activeIdentityId', '') ON CONFLICT(key) DO UPDATE SET value = ''")
              changed = true
            }
            db.setTransactionSuccessful()
          } finally { db.endTransaction() }
          if (changed) {
            NativeChatFilePullQueue.setOwner("")
            NativePlazaReadingState.set("", null)
          }
        }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && changed) {
        NativeLanTransportDispatch.syncPlazaSubscriptions()
        NativeChatChanges.signal()
      }
      main.post { complete(error) }
    }
  }

  fun archiveIdentity(context: Context, identityId: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var nextActive: String? = null
      val result = runCatching {
        require(identityId.isNotBlank())
        val app = context.applicationContext
        val db = database(app)
        val targetActive = db.rawQuery("SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(identityId)).use { it.moveToFirst() }
        require(targetActive) { "Identity not found" }
        val activeCount = db.rawQuery("SELECT COUNT(*) FROM identities WHERE status = 'active'", null).use { it.moveToFirst(); it.getInt(0) }
        require(activeCount > 1) { "Keep at least one identity" }
        val currentActive = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
        nextActive = if (currentActive == identityId) {
          db.rawQuery("SELECT identity_id FROM identities WHERE status = 'active' AND identity_id <> ? ORDER BY created_at ASC LIMIT 1", arrayOf(identityId)).use { if (it.moveToFirst()) it.getString(0) else null }
        } else currentActive
        require(!nextActive.isNullOrBlank()) { "No active identity available" }
        withActiveIdentityDiscoveryHandoff(app, nextActive!!) { txDb, _ ->
          txDb.beginTransaction()
          try {
            val stillActive = txDb.rawQuery("SELECT 1 FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(identityId)).use { it.moveToFirst() }
            check(stillActive) { "Identity not found" }
            val remaining = txDb.rawQuery("SELECT COUNT(*) FROM identities WHERE status = 'active'", null).use { it.moveToFirst(); it.getInt(0) }
            check(remaining > 1) { "Keep at least one identity" }
            val activeOwner = txDb.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else null }
            check(activeOwner == currentActive) { "Active identity changed during archival" }
            if (activeOwner == identityId) {
              val replacement = txDb.rawQuery("SELECT identity_id FROM identities WHERE status = 'active' AND identity_id <> ? ORDER BY created_at ASC LIMIT 1", arrayOf(identityId)).use { if (it.moveToFirst()) it.getString(0) else null }
              check(replacement == nextActive) { "Active identity changed during archival" }
              txDb.execSQL("INSERT INTO settings(key, value) VALUES ('activeIdentityId', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", arrayOf(replacement))
            }
            txDb.execSQL("UPDATE identities SET status = 'archived' WHERE identity_id = ?", arrayOf(identityId))
            txDb.setTransactionSuccessful()
          } finally { txDb.endTransaction() }
          if (currentActive == identityId) {
            NativeChatFilePullQueue.setOwner(nextActive.orEmpty())
            NativePlazaReadingState.set(nextActive.orEmpty(), null)
          }
        }
      }
      val error = result.exceptionOrNull()
      if (error == null) {
        runCatching {
          NativeIdentityKeyVault(context.applicationContext).apply {
            delete("identity.private.$identityId")
            delete("identity.enc.private.$identityId")
          }
        }
        runCatching { NativeLegacySecureStoreSecret.delete(context.applicationContext, "identity.private.$identityId") }
        runCatching { NativeLegacySecureStoreSecret.delete(context.applicationContext, "identity.enc.private.$identityId") }
        NativeLanTransportDispatch.syncPlazaSubscriptions()
        NativeChatChanges.signal()
      }
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) nextActive else null, error) }
    }
  }

  fun upsertAppInstance(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val installationId = value.getString("installationId").trim()
    require(installationId.isNotBlank())
    db.execSQL("INSERT INTO app_instance (installation_id, instance_name, current_lan_session_id, current_ip, app_version) VALUES (?, ?, ?, ?, ?) ON CONFLICT(installation_id) DO UPDATE SET instance_name = excluded.instance_name, current_lan_session_id = excluded.current_lan_session_id, current_ip = excluded.current_ip, app_version = excluded.app_version",
      arrayOf<Any?>(installationId, value.getString("instanceName"), value.optString("currentLanSessionId").takeUnless { it == "null" || it.isBlank() }, value.optString("currentIp").takeUnless { it == "null" || it.isBlank() }, value.getString("appVersion")))
  }

  fun ensureAppInstance(context: Context, appVersion: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val appContext = context.applicationContext
      val outcome = runCatching { ensureAppInstanceOnDb(appContext, database(appContext), appVersion) }
      val error = outcome.exceptionOrNull()
      if (error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(outcome.getOrNull(), error) }
    }
  }

  private fun ensureAppInstanceOnDb(context: Context, db: SQLiteDatabase, appVersion: String): String {
    val wifiIp = LanWifiNetwork.wifiIpv4(context)?.trim()?.takeIf { it.isNotBlank() }
    db.beginTransaction()
    try {
      val result = db.rawQuery("SELECT installation_id, instance_name, current_lan_session_id, current_ip, app_version FROM app_instance LIMIT 1", null).use { cursor ->
        if (cursor.moveToFirst()) {
          val storedIp = if (cursor.isNull(3)) null else cursor.getString(3)
          val currentIp = wifiIp ?: storedIp
          if (wifiIp != null && wifiIp != storedIp) {
            db.execSQL("UPDATE app_instance SET current_ip = ? WHERE installation_id = ?", arrayOf(wifiIp, cursor.getString(0)))
          }
          JSONObject().put("installation_id", cursor.getString(0)).put("instance_name", cursor.getString(1))
            .put("current_lan_session_id", if (cursor.isNull(2)) JSONObject.NULL else cursor.getString(2))
            .put("current_ip", currentIp ?: JSONObject.NULL).put("app_version", cursor.getString(4)).toString()
        } else {
          val bytes = ByteArray(16).also(SecureRandom()::nextBytes)
          val installationId = bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
          val version = appVersion.ifBlank { "1.0.0" }
          db.execSQL("INSERT INTO app_instance (installation_id, instance_name, current_lan_session_id, current_ip, app_version) VALUES (?, 'This device', NULL, ?, ?)", arrayOf(installationId, wifiIp, version))
          JSONObject().put("installation_id", installationId).put("instance_name", "This device")
            .put("current_lan_session_id", JSONObject.NULL).put("current_ip", wifiIp ?: JSONObject.NULL).put("app_version", version).toString()
        }
      }
      db.setTransactionSuccessful()
      return result
    } finally { db.endTransaction() }
  }

  fun expireIncomingFriendRequests(context: Context, cutoff: Long, now: Long, complete: (Int, Throwable?) -> Unit) {
    worker.execute {
      var expired = 0
      val error = runCatching {
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          expired = db.rawQuery(
            "SELECT identity_id FROM contacts WHERE status = 'incoming' AND COALESCE(NULLIF(updated_at, 0), created_at, 0) < ?",
            arrayOf(cutoff.toString()),
          ).use { cursor ->
            val ids = mutableListOf<String>()
            while (cursor.moveToNext()) ids.add(cursor.getString(0))
            if (ids.isNotEmpty()) {
              db.execSQL("UPDATE contacts SET status = 'discovered', updated_at = CASE WHEN updated_at = 0 THEN ? ELSE updated_at END WHERE status = 'incoming' AND identity_id IN (${ids.joinToString(",") { "?" }})",
                arrayOf<Any?>(now, *ids.toTypedArray()))
              ids.forEach { id -> db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE id = ? AND dismissed_at IS NULL", arrayOf<Any?>(now, "friend_incoming:$id")) }
            }
            ids.size
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && expired > 0) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) expired else 0, error) }
    }
  }

  fun mergeMessageLayoutMeta(context: Context, messageId: String, patchRaw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val id = messageId.trim()
    require(id.isNotBlank())
    val patch = JSONObject(patchRaw)
    require(patch.optInt("v", 1) == 1)
    db.beginTransaction()
    try {
      val current = db.rawQuery("SELECT layout_meta FROM messages WHERE message_id = ? LIMIT 1", arrayOf(id)).use { cursor ->
        if (cursor.moveToFirst()) true to if (cursor.isNull(0)) null else cursor.getString(0) else false to null
      }
      if (current.first) {
        val merged = current.second?.let { runCatching { JSONObject(it) }.getOrElse { JSONObject() } } ?: JSONObject()
        if (merged.optInt("v") != 1) merged.keys().asSequence().toList().forEach(merged::remove)
        merged.put("v", 1)
        listOf("h", "w", "ih").forEach { key ->
          if (patch.has(key) && !patch.isNull(key)) {
            val value = patch.optDouble(key, Double.NaN)
            require(value.isFinite() && value > 0 && value <= 4000)
            merged.put(key, value)
          }
        }
        patch.optString("sig").takeIf { it.isNotBlank() && it.length <= 256 }?.let { merged.put("sig", it) }
        val mergedRaw = merged.toString()
        if (current.second != mergedRaw) db.execSQL("UPDATE messages SET layout_meta = ? WHERE message_id = ?", arrayOf(mergedRaw, id))
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun upsertGroupJoinRequest(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("groupId").trim()
    val requester = value.getString("requesterIdentityId").trim()
    val publicKey = value.getString("publicKey").trim()
    val nickname = value.getString("nickname").trim()
    val installationId = value.getString("installationId").trim()
    require(groupId.isNotBlank() && requester.isNotBlank() && publicKey.isNotBlank() && nickname.isNotBlank() && installationId.isNotBlank())
    val grant = value.optString("grantPublicKey")
    val enc = value.optString("encPublicKey")
    val host = value.optString("replyHost").takeUnless { it.isBlank() || it == "null" }
    val port = value.optInt("replyPort").takeIf { it > 0 }
    db.execSQL("""
      INSERT INTO group_join_requests (group_id, requester_identity_id, public_key, grant_public_key, enc_public_key, nickname, installation_id, created_at, reply_host, reply_port)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(group_id, requester_identity_id) DO UPDATE SET
        public_key = excluded.public_key,
        grant_public_key = CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_join_requests.grant_public_key END,
        enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_join_requests.enc_public_key END,
        nickname = excluded.nickname, installation_id = excluded.installation_id,
        reply_host = COALESCE(excluded.reply_host, group_join_requests.reply_host),
        reply_port = COALESCE(excluded.reply_port, group_join_requests.reply_port)
    """.trimIndent(), arrayOf<Any?>(groupId, requester, publicKey, grant, enc, nickname, installationId, value.getLong("createdAt"), host, port))
  }

  /** Validate an inbound group-join notice and persist it without an RN roster read. */
  fun processInboundGroupJoinPending(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      var stored = false
      val error = runCatching {
        val value = JSONObject(raw)
        val owner = value.getString("ownerIdentityId").trim()
        val groupId = value.getString("groupId").trim()
        val requester = value.getString("requesterIdentityId").trim()
        val publicKey = value.optString("publicKey").trim()
        val encPublicKey = value.optString("encPublicKey").trim()
        val grantPublicKey = value.optString("grantPublicKey").trim()
        val nickname = value.optString("nickname").trim().ifBlank { requester.take(8) }
        val installationId = value.optString("installationId").trim()
        val createdAt = value.getLong("createdAt")
        require(owner.isNotBlank() && groupId.isNotBlank() && requester.isNotBlank() && nickname.isNotBlank() && createdAt > 0)
        val replyHost = value.optString("replyHost").trim().takeIf { it.isNotBlank() && it != "null" }
        val replyPort = value.optInt("replyPort").takeIf { it in 1..65535 }
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "processing a group join notice")
          val eligible = db.rawQuery(
            "SELECT 1 FROM groups g JOIN group_members m ON m.group_id = g.group_id " +
              "WHERE g.group_id = ? AND m.identity_id = ? LIMIT 1",
            arrayOf(groupId, owner),
          ).use { it.moveToFirst() }
          if (!eligible) {
            result = JSONObject().put("status", "ignored").put("groupId", groupId).toString()
          } else {
            db.execSQL("""
              INSERT INTO group_join_requests
                (group_id, requester_identity_id, public_key, grant_public_key, enc_public_key, nickname, installation_id, created_at, reply_host, reply_port)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
              ON CONFLICT(group_id, requester_identity_id) DO UPDATE SET
                public_key = excluded.public_key,
                grant_public_key = CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_join_requests.grant_public_key END,
                enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_join_requests.enc_public_key END,
                nickname = excluded.nickname, installation_id = excluded.installation_id,
                reply_host = COALESCE(excluded.reply_host, group_join_requests.reply_host),
                reply_port = COALESCE(excluded.reply_port, group_join_requests.reply_port)
            """.trimIndent(), arrayOf<Any?>(groupId, requester, publicKey, grantPublicKey, encPublicKey, nickname, installationId, createdAt, replyHost, replyPort))
            val groupName = db.rawQuery("SELECT group_name FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
              if (it.moveToFirst()) it.getString(0).orEmpty() else groupId.take(8)
            }
            db.execSQL(
              "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, 'group_join_incoming', 'groups', ?, 'Open Members to approve or deny.', ?, ?, ?, NULL) " +
                "ON CONFLICT(id) DO UPDATE SET title=excluded.title, body=excluded.body, peer_identity_id=excluded.peer_identity_id, group_id=excluded.group_id, created_at=excluded.created_at, dismissed_at=NULL",
              arrayOf<Any?>("group_join_incoming:$groupId:$requester", "$nickname wants to join “$groupName”", requester, groupId, createdAt),
            )
            db.setTransactionSuccessful()
            stored = true
            result = JSONObject().put("status", "stored").put("groupId", groupId).toString()
          }
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && stored) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }

  /** Approve or deny a pending group join from the active native identity. */
  fun resolveGroupJoinRequest(
    context: Context,
    groupIdRaw: String,
    requesterRaw: String,
    decisionRaw: String,
    complete: (Throwable?) -> Unit,
  ) {
    val app = context.applicationContext
    val groupId = groupIdRaw.trim().lowercase()
    val requester = requesterRaw.trim().lowercase()
    val decision = decisionRaw.trim().lowercase()
    if (!groupId.matches(Regex("[a-f0-9]{32}")) || !requester.matches(Regex("[a-f0-9]{32}")) ||
      decision !in setOf("approved", "denied")) {
      complete(IllegalArgumentException("Invalid group-join decision")); return
    }
    worker.execute {
      val prepared = runCatching {
        val db = database(app)
        val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
          .use { if (it.moveToFirst()) it.getString(0).trim().lowercase() else "" }
        require(owner.matches(Regex("[a-f0-9]{32}"))) { "Active identity is unavailable" }
        requireActiveOwner(db, owner, "resolving a group join request")
        db.beginTransaction()
        try {
          require(db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { it.moveToFirst() }) {
            "Active identity is not a member of this group"
          }
          val group = db.rawQuery(
            "SELECT group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint FROM groups WHERE group_id = ? LIMIT 1",
            arrayOf(groupId),
          ).use { cursor ->
            require(cursor.moveToFirst()) { "Group not found" }
            JSONObject().put("groupId", groupId).put("groupName", cursor.getString(0))
              .put("groupType", cursor.getString(1)).put("groupEpoch", cursor.getLong(2))
              .put("groupRootPublicKey", cursor.getString(3))
              .put("boundLanHint", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4))
          }
          val pending = db.rawQuery(
            "SELECT public_key, grant_public_key, enc_public_key, nickname, installation_id, created_at, reply_host, reply_port " +
              "FROM group_join_requests WHERE group_id = ? AND requester_identity_id = ? LIMIT 1",
            arrayOf(groupId, requester),
          ).use { cursor ->
            require(cursor.moveToFirst()) { "Join request not found" }
            JSONObject().put("publicKey", cursor.getString(0)).put("grantPublicKey", cursor.getString(1))
              .put("encPublicKey", cursor.getString(2)).put("nickname", cursor.getString(3))
              .put("installationId", cursor.getString(4)).put("createdAt", cursor.getLong(5))
              .put("replyHost", if (cursor.isNull(6)) JSONObject.NULL else cursor.getString(6))
              .put("replyPort", if (cursor.isNull(7)) JSONObject.NULL else cursor.getInt(7))
          }
          val identity = db.rawQuery(
            "SELECT public_key, enc_public_key, nickname FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1",
            arrayOf(owner),
          ).use { cursor ->
            require(cursor.moveToFirst()) { "Active identity is unavailable" }
            JSONObject().put("publicKey", cursor.getString(0)).put("encPublicKey", cursor.getString(1)).put("nickname", cursor.getString(2))
          }
          val members = JSONArray()
          db.rawQuery(
            "SELECT identity_id, public_key, grant_public_key, enc_public_key, nickname FROM group_members WHERE group_id = ? ORDER BY joined_at, identity_id",
            arrayOf(groupId),
          ).use { cursor ->
            while (cursor.moveToNext()) members.put(JSONObject().put("identityId", cursor.getString(0))
              .put("publicKey", cursor.getString(1)).put("grantPublicKey", cursor.getString(2))
              .put("encPublicKey", cursor.getString(3)).put("nickname", cursor.getString(4)))
          }
          val others = JSONArray()
          db.rawQuery("SELECT identity_id FROM group_members WHERE group_id = ? AND identity_id != ? AND identity_id != ?", arrayOf(groupId, owner, requester)).use { cursor ->
            while (cursor.moveToNext()) others.put(cursor.getString(0))
          }
          val installation = JSONObject(NativeAppRepository.appInstance(app) ?: error("App installation identity unavailable"))
            .optString("installation_id").trim()
          require(installation.isNotBlank()) { "App installation identity unavailable" }
          val chainJson = db.rawQuery(
            "SELECT grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ? AND status = 'active' LIMIT 1",
            arrayOf(groupId, owner),
          ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else "" }
          group.put("groupRootPublicKey", restoreMissingGroupRoot(db, app, groupId, group.optString("groupRootPublicKey"), chainJson))
          val replyHost = pending.optString("replyHost").takeIf { it.isNotBlank() && it != "null" }
          val replyPort = pending.optInt("replyPort", 0).takeIf { it in 1..65535 }
          JSONObject().put("owner", owner).put("group", group).put("pending", pending).put("identity", identity)
            .put("members", members).put("others", others).put("installationId", installation)
            .put("chainJson", chainJson).put("replyHost", replyHost ?: JSONObject.NULL)
            .put("replyPort", replyPort ?: JSONObject.NULL)
        } finally { db.endTransaction() }
      }
      val readError = prepared.exceptionOrNull()
      if (readError != null) { main.post { complete(readError) }; return@execute }
      val data = prepared.getOrThrow()
      val owner = data.getString("owner")
      val pending = data.getJSONObject("pending")
      val now = System.currentTimeMillis()

      fun sendResolution(peer: String, outcome: String, host: String?, port: Int?, onDone: (Throwable?) -> Unit) {
        val request = JSONObject().put("selfIdentityId", owner).put("selfInstallationId", data.getString("installationId"))
          .put("peerIdentityId", peer).put("prefix", "qc:group_join_resolved:")
          .put("body", JSONObject().put("groupId", groupId).put("requesterIdentityId", requester).put("decision", outcome))
        if (!host.isNullOrBlank() && port != null) request.put("host", host).put("port", port)
        NativeLanTransportDispatch.sendSystemMessage(request.toString(), onDone)
      }

      if (decision == "denied") {
        worker.execute {
          val commitError = runCatching {
            val db = database(app)
            requireActiveOwner(db, owner, "denying a group join request")
            db.beginTransaction()
            try {
              db.delete("group_join_requests", "group_id = ? AND requester_identity_id = ?", arrayOf(groupId, requester))
              db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE id = ? AND dismissed_at IS NULL", arrayOf<Any?>(now, "group_join_incoming:$groupId:$requester"))
              db.setTransactionSuccessful()
            } finally { db.endTransaction() }
          }.exceptionOrNull()
          if (commitError != null) {
            main.post { complete(commitError) }
            return@execute
          }
          NativeChatChanges.signal()
          val host = data.optString("replyHost").takeIf { it.isNotBlank() && it != "null" }
          val port = data.optInt("replyPort", 0).takeIf { it in 1..65535 }
          sendResolution(requester, "denied", host, port) { sendError ->
            if (sendError != null) Log.w("NativeChatMutations", "group-join denial dispatch failed", sendError)
          }
          val others = data.getJSONArray("others")
          for (index in 0 until others.length()) sendResolution(others.getString(index), "denied", null, null) { sendError ->
            if (sendError != null) Log.w("NativeChatMutations", "group-join denial fanout failed", sendError)
          }
          main.post { complete(null) }
        }
        return@execute
      }

      val publicKey = pending.optString("publicKey").trim().lowercase()
      val grantPublic = pending.optString("grantPublicKey").trim().lowercase()
      if (!publicKey.matches(Regex("[a-f0-9]{64}")) || LanSign.deriveIdentityId(publicKey) != requester) {
        main.post { complete(IllegalStateException("Join request is missing a valid applicant public key")) }
        return@execute
      }
      if (!grantPublic.matches(Regex("[a-f0-9]{64}"))) {
        main.post { complete(IllegalStateException("Join request is missing the applicant group grant key")) }
        return@execute
      }
      val pairAndChain = runCatching {
        val rootPublic = data.getJSONObject("group").optString("groupRootPublicKey").trim().lowercase()
        val chain = JSONArray(data.optString("chainJson"))
        require(chain.length() in 1..255 && NativeMessageCrypto.verifyGrantChain(chain.toString(), rootPublic, groupId)) {
          "Approver membership grant chain is unavailable or invalid"
        }
        val links = (0 until chain.length()).map { chain.getJSONObject(it) }.sortedBy { it.optInt("sequence", -1) }
        val pair = NativeGroupGrantKeyStore.existingKeyPair(app, groupId) ?: error("Approver group grant key unavailable")
        val signerPublic = pair.second.trim().lowercase()
        val holder = links.last().optString("granteePub").ifBlank { links.last().optString("granteeIdentityPub") }.trim().lowercase()
        require(holder == signerPublic) { "Approver grant key is not the active chain holder" }
        val sequence = links.last().optInt("sequence", -1) + 1
        val signaturePayload = "$groupId|$sequence|$signerPublic|$grantPublic"
        chain.put(JSONObject().put("groupId", groupId).put("sequence", sequence).put("grantorPub", signerPublic)
          .put("granteePub", grantPublic).put("signature", NativeMessageCrypto.sign(signaturePayload, pair.first)))
        chain
      }
      val chainError = pairAndChain.exceptionOrNull()
      if (chainError != null) { main.post { complete(chainError) }; return@execute }
      val chain = pairAndChain.getOrThrow()
      val digest = NativeMessageCrypto.sha256((0 until chain.length()).map { index ->
        val link = chain.getJSONObject(index)
        val grantor = link.optString("grantorPub").ifBlank { link.optString("grantorIdentityPub") }
        val grantee = link.optString("granteePub").ifBlank { link.optString("granteeIdentityPub") }
        "${link.optString("groupId")}|${link.optInt("sequence")}|$grantor|$grantee|${link.optString("signature")}"
      }.joinToString("\n"))
      val lastLink = chain.getJSONObject(chain.length() - 1)
      val invite = data.getJSONObject("group").let { group ->
        JSONObject().put("kind", "group_invite").put("groupId", groupId).put("groupName", group.optString("groupName"))
          .put("groupType", group.optString("groupType")).put("groupEpoch", group.optLong("groupEpoch"))
          .put("groupRootPublicKey", group.optString("groupRootPublicKey")).put("grantChain", chain)
          .put("joinToken", NativeMessageCrypto.hex(ByteArray(16).also(SecureRandom()::nextBytes)))
          .put("expiredAt", now + 24L * 60L * 60L * 1000L).put("inviterIdentityId", owner)
          .put("inviterPublicKey", data.getJSONObject("identity").optString("publicKey"))
          .put("inviterNickname", data.getJSONObject("identity").optString("nickname"))
          .put("members", data.getJSONArray("members")).put("boundLanHint", group.opt("boundLanHint"))
      }
      val recordError = runCatching {
        val db = database(app)
        requireActiveOwner(db, owner, "recording the pending member's grant")
        db.beginTransaction()
        try {
          db.execSQL("""INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
            VALUES (?, ?, 'active', ?, ?, NULL, ?, ?, ?)
            ON CONFLICT(group_id, member_id) DO UPDATE SET status='active', grant_chain_digest=excluded.grant_chain_digest,
              grant_chain_json=excluded.grant_chain_json, leave_tombstone_fp=NULL, event_time=MAX(group_view_records.event_time, excluded.event_time),
              signature=excluded.signature, signer_identity=excluded.signer_identity
            WHERE group_view_records.status!='left' OR excluded.event_time>group_view_records.event_time""".trimIndent(),
            arrayOf<Any?>(groupId, requester, digest, chain.toString(), now, lastLink.optString("signature"), requester))
          val root = NativeAppRepository.groupViewRoot(db, groupId)
          val meta = db.rawQuery("SELECT committed_generation_id, held_generation_id FROM group_crypto_meta WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0).ifBlank { "0" } to if (cursor.isNull(1)) null else cursor.getString(1) else "0" to null
          }
          db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, ?, ?, ?) ON CONFLICT(group_id) DO UPDATE SET group_mergle_root=excluded.group_mergle_root",
            arrayOf<Any?>(groupId, meta.first, meta.second, root))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (recordError != null) { main.post { complete(recordError) }; return@execute }

      val host = data.optString("replyHost").takeIf { it.isNotBlank() && it != "null" }
      val port = data.optInt("replyPort", 0).takeIf { it in 1..65535 }
      val inviteRequest = JSONObject().put("selfIdentityId", owner).put("selfInstallationId", data.getString("installationId"))
        .put("peerIdentityId", requester).put("prefix", "qc:group_invite:").put("body", invite)
      if (!host.isNullOrBlank() && port != null) inviteRequest.put("host", host).put("port", port)
      NativeLanTransportDispatch.sendSystemMessage(inviteRequest.toString()) { sendError ->
        if (sendError != null) {
          Log.w("NativeChatMutations", "group invite approval dispatch failed", sendError)
          main.post { complete(sendError) }
          return@sendSystemMessage
        }
        sendResolution(requester, "approved", host, port) { resolutionError ->
          if (resolutionError != null) Log.w("NativeChatMutations", "group invite resolution dispatch failed", resolutionError)
        }
        worker.execute {
          val commitError = runCatching {
            val db = database(app)
            requireActiveOwner(db, owner, "committing an approved group member")
            db.beginTransaction()
            try {
              db.execSQL("""INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key=excluded.public_key, grant_public_key=excluded.grant_public_key,
                  enc_public_key=excluded.enc_public_key, nickname=CASE WHEN group_members.nickname_is_custom=1 THEN group_members.nickname ELSE excluded.nickname END""".trimIndent(),
                arrayOf<Any?>(groupId, requester, publicKey, grantPublic, pending.optString("encPublicKey"),
                  pending.optString("nickname").ifBlank { requester.take(8) }, now))
              db.delete("group_join_requests", "group_id = ? AND requester_identity_id = ?", arrayOf(groupId, requester))
              db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE id = ? AND dismissed_at IS NULL", arrayOf<Any?>(now, "group_join_incoming:$groupId:$requester"))
              val root = NativeAppRepository.groupViewRoot(db, groupId)
              db.execSQL("UPDATE group_crypto_meta SET group_mergle_root = ? WHERE group_id = ?", arrayOf(root, groupId))
              db.setTransactionSuccessful()
            } finally { db.endTransaction() }
          }.exceptionOrNull()
          if (commitError == null) {
            NativeChatChanges.signal()
            NativeGroupPeerHelloDispatch.request(owner, requester, groupId)
            broadcastGroupSyncFromDatabase(app, owner, groupId, "join", null) { syncError ->
              if (syncError != null) Log.w("NativeChatMutations", "approved group roster sync failed", syncError)
            }
            val others = data.getJSONArray("others")
            for (index in 0 until others.length()) sendResolution(others.getString(index), "approved", null, null) { fanoutError ->
              if (fanoutError != null) Log.w("NativeChatMutations", "approved group join fanout failed", fanoutError)
            }
          }
          main.post { complete(commitError) }
        }
      }
    }
  }

  /** Process an authenticated group-join request, including same-grant recovery and native fanout. */
  fun processInboundGroupJoinRequest(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val value = runCatching { JSONObject(raw) }.getOrElse { complete(null, it); return }
    val owner = value.optString("ownerIdentityId").trim().lowercase()
    val sender = value.optString("senderIdentityId").trim().lowercase()
    val groupId = value.optString("groupId").trim().lowercase()
    val publicKey = value.optString("publicKey").trim().lowercase()
    val encPublicKey = value.optString("encPublicKey").trim().lowercase()
    val incomingGrant = value.optString("grantPublicKey").trim().lowercase()
    val nickname = value.optString("nickname").trim().take(40)
    val installationId = value.optString("installationId").trim()
    val replyHost = value.optString("replyHost").trim().takeIf { it.isNotBlank() && it != "null" }
    val replyPort = value.optInt("replyPort", 0).takeIf { it in 1..65535 }
    val now = value.optLong("now", 0L)
    if (!Regex("[a-f0-9]{32}").matches(owner) || !Regex("[a-f0-9]{32}").matches(sender) ||
      !Regex("[a-f0-9]{32}").matches(groupId) || now <= 0L ||
      (publicKey.isNotBlank() && (!Regex("[a-f0-9]{64}").matches(publicKey) || LanSign.deriveIdentityId(publicKey) != sender)) ||
      (encPublicKey.isNotBlank() && !Regex("[a-f0-9]{64}").matches(encPublicKey)) ||
      (incomingGrant.isNotBlank() && !Regex("[a-f0-9]{64}").matches(incomingGrant))) {
      complete(JSONObject().put("status", "ignored").toString(), null); return
    }
    worker.execute {
      val output = runCatching {
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "processing a group-join request")
        var autoInvite: JSONObject? = null
        var fanout = JSONArray()
        val requestBody = JSONObject()
        var status = "ignored"
        db.beginTransaction()
        try {
          val group = db.rawQuery(
            "SELECT group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint FROM groups WHERE group_id = ? LIMIT 1",
            arrayOf(groupId),
          ).use { cursor ->
            if (!cursor.moveToFirst()) null else JSONObject()
              .put("groupName", cursor.getString(0)).put("groupType", cursor.getString(1))
              .put("groupEpoch", cursor.getLong(2)).put("groupRootPublicKey", cursor.getString(3))
              .put("boundLanHint", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4))
          }
          val ownerMember = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { it.moveToFirst() }
          if (group != null && ownerMember) {
            val contact = db.rawQuery("SELECT public_key, enc_public_key, nickname, installation_id, remark FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(sender)).use { cursor ->
              if (!cursor.moveToFirst()) JSONObject() else JSONObject()
                .put("publicKey", cursor.getString(0)).put("encPublicKey", cursor.getString(1))
                .put("nickname", cursor.getString(2)).put("installationId", cursor.getString(3))
                .put("remark", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4))
            }
            val existingGrant = db.rawQuery("SELECT grant_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, sender)).use { if (it.moveToFirst()) it.getString(0).orEmpty().trim().lowercase() else "" }
            val viewStatus = db.rawQuery("SELECT status FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(groupId, sender)).use { if (it.moveToFirst()) it.getString(0) else null }
            val sameActiveGrant = incomingGrant.isNotBlank() && incomingGrant == existingGrant && viewStatus != "left"
            val resolvedNickname = nickname.ifBlank { contact.optString("remark").ifBlank { contact.optString("nickname") }.ifBlank { sender.take(8) } }
            val resolvedPublic = publicKey.ifBlank { contact.optString("publicKey") }
            val resolvedEnc = encPublicKey.ifBlank { contact.optString("encPublicKey") }
            val resolvedInstall = installationId.ifBlank { contact.optString("installationId") }
            if (sameActiveGrant) {
              val inviter = db.rawQuery("SELECT public_key, enc_public_key, nickname FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(owner)).use { cursor ->
                require(cursor.moveToFirst()) { "Active identity is unavailable" }
                JSONObject().put("publicKey", cursor.getString(0)).put("encPublicKey", cursor.getString(1)).put("nickname", cursor.getString(2))
              }
              val chainJson = db.rawQuery("SELECT grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ? AND status = 'active' LIMIT 1", arrayOf(groupId, owner)).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else "" }
              group.put("groupRootPublicKey", restoreMissingGroupRoot(db, context.applicationContext, groupId, group.optString("groupRootPublicKey"), chainJson))
              val chain = JSONArray(chainJson)
              require(chain.length() > 0 && NativeMessageCrypto.verifyGrantChain(chain.toString(), group.optString("groupRootPublicKey"), groupId)) { "Approver grant chain is unavailable or invalid" }
              val grantPair = NativeGroupGrantKeyStore.existingKeyPair(context.applicationContext, groupId)
                ?: error("Approver group grant key unavailable")
              val grantPrivate = grantPair.first
              val grantPublic = grantPair.second.trim().lowercase()
              val keyChallenge = "group-grant-self-check|$groupId"
              require(NativeMessageCrypto.verify(keyChallenge, NativeMessageCrypto.sign(keyChallenge, grantPrivate), grantPublic)) {
                "Approver group grant keypair is invalid"
              }
              require(grantPublic.isNotBlank() && chain.getJSONObject(chain.length() - 1).optString("granteePub").ifBlank { chain.getJSONObject(chain.length() - 1).optString("granteeIdentityPub") }.equals(grantPublic, true)) { "Approver grant key does not hold the active chain" }
              val sequence = (0 until chain.length()).maxOf { chain.getJSONObject(it).optInt("sequence", -1) } + 1
              val payload = listOf(groupId, sequence.toString(), grantPublic, incomingGrant).joinToString("|")
              chain.put(JSONObject().put("groupId", groupId).put("sequence", sequence).put("grantorPub", grantPublic)
                .put("granteePub", incomingGrant).put("signature", NativeMessageCrypto.sign(payload, grantPrivate)))
              val members = JSONArray()
              db.rawQuery("SELECT identity_id, public_key, grant_public_key, enc_public_key, nickname FROM group_members WHERE group_id = ? ORDER BY joined_at, identity_id", arrayOf(groupId)).use { cursor ->
                while (cursor.moveToNext()) members.put(JSONObject().put("identityId", cursor.getString(0)).put("publicKey", cursor.getString(1))
                  .put("grantPublicKey", cursor.getString(2)).put("encPublicKey", cursor.getString(3)).put("nickname", cursor.getString(4)))
              }
              autoInvite = JSONObject().put("kind", "group_invite").put("groupId", groupId)
                .put("groupName", group.optString("groupName")).put("groupType", group.optString("groupType"))
                .put("groupEpoch", group.optLong("groupEpoch")).put("groupRootPublicKey", group.optString("groupRootPublicKey"))
                .put("grantChain", chain).put("joinToken", NativeMessageCrypto.hex(ByteArray(16).also(SecureRandom()::nextBytes)))
                .put("expiredAt", now + 24L * 60L * 60L * 1000L).put("inviterIdentityId", owner)
                .put("inviterPublicKey", inviter.optString("publicKey")).put("inviterNickname", inviter.optString("nickname"))
                .put("members", members).put("boundLanHint", group.opt("boundLanHint"))
              status = "auto_invite"
            } else {
              db.execSQL("""INSERT INTO group_join_requests
                (group_id, requester_identity_id, public_key, grant_public_key, enc_public_key, nickname, installation_id, created_at, reply_host, reply_port)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(group_id, requester_identity_id) DO UPDATE SET public_key=excluded.public_key,
                  grant_public_key=CASE WHEN excluded.grant_public_key!='' THEN excluded.grant_public_key ELSE group_join_requests.grant_public_key END,
                  enc_public_key=CASE WHEN excluded.enc_public_key!='' THEN excluded.enc_public_key ELSE group_join_requests.enc_public_key END,
                  nickname=excluded.nickname, installation_id=excluded.installation_id,
                  reply_host=COALESCE(excluded.reply_host, group_join_requests.reply_host), reply_port=COALESCE(excluded.reply_port, group_join_requests.reply_port)""".trimIndent(),
                arrayOf<Any?>(groupId, sender, resolvedPublic, incomingGrant, resolvedEnc, resolvedNickname, resolvedInstall, now, replyHost, replyPort))
              db.execSQL(
                "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) " +
                  "VALUES (?, 'group_join_incoming', 'groups', ?, 'Open Members to approve or deny.', ?, ?, ?, NULL) " +
                  "ON CONFLICT(id) DO UPDATE SET title=excluded.title, body=excluded.body, peer_identity_id=excluded.peer_identity_id, " +
                  "group_id=excluded.group_id, created_at=excluded.created_at, dismissed_at=NULL",
                arrayOf<Any?>(
                  "group_join_incoming:$groupId:$sender",
                  "$resolvedNickname wants to join “${group.optString("groupName", groupId.take(8))}”",
                  sender,
                  groupId,
                  now,
                ),
              )
              db.rawQuery("SELECT identity_id FROM group_members WHERE group_id = ? AND identity_id != ? AND identity_id != ?", arrayOf(groupId, owner, sender)).use { cursor -> while (cursor.moveToNext()) fanout.put(cursor.getString(0)) }
              requestBody.put("groupId", groupId).put("requesterIdentityId", sender).put("publicKey", resolvedPublic)
                .put("encPublicKey", resolvedEnc).put("grantPublicKey", incomingGrant).put("nickname", resolvedNickname)
                .put("installationId", resolvedInstall)
                .put("replyHost", replyHost ?: JSONObject.NULL).put("replyPort", replyPort ?: JSONObject.NULL)
              status = "stored"
            }
            db.setTransactionSuccessful()
          }
        } finally { db.endTransaction() }
        JSONObject().put("status", status).put("groupId", groupId).put("senderIdentityId", sender)
          .put("requestBody", requestBody).put("fanout", fanout).put("invite", autoInvite ?: JSONObject.NULL)
          .put("replyHost", replyHost ?: JSONObject.NULL).put("replyPort", replyPort ?: JSONObject.NULL).toString()
      }
      val error = output.exceptionOrNull()
      val result = output.getOrNull()
      if (error != null) {
        if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
        main.post { complete(null, error) }; return@execute
      }
      val response = JSONObject(result.orEmpty())
      val groupId = response.optString("groupId")
      val sender = response.optString("senderIdentityId")
      when (response.optString("status")) {
        "stored" -> {
          NativeChatChanges.signal()
          val body = response.getJSONObject("requestBody")
          val targets = response.getJSONArray("fanout")
          val sends = (0 until targets.length()).map { index ->
            JSONObject().put("selfIdentityId", owner).put("peerIdentityId", targets.getString(index))
              .put("prefix", "qc:group_join_pending:").put("body", body)
          }
          sendGroupJoinRequestFanout(sends, 0) { main.post { complete(response.toString(), null) } }
        }
        "auto_invite" -> {
          val inviteRequest = JSONObject().put("selfIdentityId", owner).put("peerIdentityId", sender)
            .put("prefix", "qc:group_invite:").put("body", response.getJSONObject("invite"))
          if (!response.isNull("replyHost")) inviteRequest.put("host", response.optString("replyHost"))
          if (!response.isNull("replyPort")) inviteRequest.put("port", response.optInt("replyPort"))
          NativeLanTransportDispatch.sendSystemMessage(inviteRequest.toString()) { inviteError ->
            if (inviteError != null) Log.w("NativeChatMutations", "automatic group invite send failed", inviteError)
            val resolved = JSONObject().put("selfIdentityId", owner).put("peerIdentityId", sender)
              .put("prefix", "qc:group_join_resolved:").put("body", JSONObject()
                .put("groupId", groupId).put("requesterIdentityId", sender).put("decision", "approved"))
            if (!response.isNull("replyHost")) resolved.put("host", response.optString("replyHost"))
            if (!response.isNull("replyPort")) resolved.put("port", response.optInt("replyPort"))
            NativeLanTransportDispatch.sendSystemMessage(resolved.toString()) { resolvedError ->
              if (resolvedError != null) Log.w("NativeChatMutations", "automatic group resolution send failed", resolvedError)
              worker.execute {
                val cleanupError = runCatching {
                  val db = database(context.applicationContext)
                  db.beginTransaction()
                  try {
                    db.delete("group_join_requests", "group_id = ? AND requester_identity_id = ?", arrayOf(groupId, sender))
                    db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE id = ?", arrayOf<Any?>(now, "group_join_incoming:$groupId:$sender"))
                    db.setTransactionSuccessful()
                  } finally { db.endTransaction() }
                }.exceptionOrNull()
                if (cleanupError != null) Log.w("NativeChatMutations", "automatic group request cleanup failed", cleanupError)
                else NativeChatChanges.signal()
                main.post { complete(JSONObject().put("status", "auto_invite").put("groupId", groupId).toString(), null) }
              }
            }
          }
        }
        else -> main.post { complete(response.toString(), null) }
      }
    }
  }

  private fun sendGroupJoinRequestFanout(requests: List<JSONObject>, index: Int, complete: () -> Unit) {
    if (index >= requests.size) { complete(); return }
    NativeLanTransportDispatch.sendSystemMessage(requests[index].toString()) { error ->
      if (error != null) Log.w("NativeChatMutations", "group join request fanout failed", error)
      sendGroupJoinRequestFanout(requests, index + 1, complete)
    }
  }

  /** Apply a resolved group-join control message and its pending-action acknowledgement atomically. */
  fun processInboundGroupJoinResolved(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val value = runCatching { JSONObject(raw) }.getOrElse { complete(null, it); return }
    val owner = value.optString("ownerIdentityId").trim()
    val groupId = value.optString("groupId").trim()
    val requester = value.optString("requesterIdentityId").trim()
    val decision = value.optString("decision", "approved").trim().ifBlank { "approved" }
    val now = value.optLong("now", 0L)
    if (owner.isBlank() || groupId.isBlank() || requester.isBlank() || decision !in setOf("approved", "denied") || now <= 0L) {
      complete(null, IllegalArgumentException("Invalid resolved group-join control")); return
    }
    worker.execute {
      var result: String? = null
      var changed = false
      val error = runCatching {
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "processing a resolved group join")
        db.beginTransaction()
        try {
          db.delete("group_join_requests", "group_id = ? AND requester_identity_id = ?", arrayOf(groupId, requester))
          changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          val shouldAck = requester == owner && (decision == "denied" || db.rawQuery(
            "SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner),
          ).use { it.moveToFirst() })
          if (shouldAck) {
            db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE kind = 'group_join_request' AND group_id = ? AND acked_at IS NULL", arrayOf<Any?>(now, groupId))
            db.rawQuery("SELECT changes()", null).use { changed = changed || (it.moveToFirst() && it.getInt(0) > 0) }
          }
          db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE id = ? AND dismissed_at IS NULL", arrayOf<Any?>(now, "group_join_incoming:$groupId:$requester"))
          db.rawQuery("SELECT changes()", null).use { changed = changed || (it.moveToFirst() && it.getInt(0) > 0) }
          result = JSONObject().put("status", "processed").put("acked", shouldAck).toString()
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }

  /** Validate a group-sync request, refresh the authenticated sender's member row and broadcast the native roster. */
  fun processInboundGroupSyncRequest(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    val value = runCatching { JSONObject(raw) }.getOrElse { complete(null, it); return }
    val owner = value.optString("ownerIdentityId").trim()
    val groupId = value.optString("groupId").trim()
    val sender = value.optString("senderIdentityId").trim()
    val now = value.optLong("now", 0L)
    if (!Regex("[a-f0-9]{32}").matches(owner) || !Regex("[a-f0-9]{32}").matches(groupId) ||
      !Regex("[a-f0-9]{32}").matches(sender) || now <= 0L) {
      complete(null, IllegalArgumentException("Invalid group-sync request")); return
    }
    worker.execute {
      var eligible = false
      val error = runCatching {
        val db = database(context.applicationContext)
        requireActiveOwner(db, owner, "processing a group-sync request")
        db.beginTransaction()
        try {
          val localMember = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { it.moveToFirst() }
          val groupExists = db.rawQuery("SELECT 1 FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { it.moveToFirst() }
          if (groupExists && localMember) {
            val contact = db.rawQuery("SELECT public_key, nickname, remark FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(sender)).use { cursor ->
              if (cursor.moveToFirst()) Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2)) else Triple("", "", "")
            }
            val nickname = (contact.third.trim().ifBlank { contact.second.trim() }).ifBlank { sender.take(8) }
            db.execSQL("""INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
              VALUES (?, ?, ?, '', '', ?, ?) ON CONFLICT(group_id, identity_id) DO UPDATE SET
              public_key = excluded.public_key,
              nickname = CASE WHEN group_members.nickname_is_custom = 1 THEN group_members.nickname ELSE excluded.nickname END""".trimIndent(),
              arrayOf<Any?>(groupId, sender, contact.first, nickname, now))
            eligible = true
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error != null) { main.post { complete(null, error) }; return@execute }
      if (!eligible) { main.post { complete(JSONObject().put("status", "ignored").toString(), null) }; return@execute }
      NativeChatChanges.signal()
      broadcastGroupSyncFromDatabase(context, owner, groupId, "bootstrap", null) { broadcastError ->
        main.post { complete(if (broadcastError == null) JSONObject().put("status", "sent").toString() else null, broadcastError) }
      }
    }
  }

  /** Apply a signature-verified member leave, project its tombstone and refresh the anti-entropy root atomically. */
  fun applyVerifiedGroupMemberLeave(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) = mutate(context, { error -> complete(error == null, error) }) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("groupId").trim()
    val memberId = value.getString("memberId").trim()
    val fingerprint = value.getString("leaveTombstoneFp").trim()
    val signature = value.optString("signature")
    val grantPublicKey = value.optString("grantPublicKey").trim()
    val signer = value.getString("signerIdentity").trim()
    val expectedSender = value.optString("expectedSenderIdentityId").trim()
    val now = value.optLong("eventTime", System.currentTimeMillis())
    require(groupId.isNotBlank() && memberId.isNotBlank() && fingerprint.isNotBlank() && signer == memberId && now > 0L)
    if (expectedSender.isNotBlank()) {
      require(expectedSender == memberId && signature.isNotBlank()) { "Group leave sender mismatch" }
      val candidates = linkedSetOf<String>()
      if (grantPublicKey.isNotBlank()) candidates.add(grantPublicKey)
      db.rawQuery("SELECT grant_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, memberId)).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0)?.trim()?.takeIf { it.isNotBlank() }?.let(candidates::add)
      }
      db.rawQuery("SELECT grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(groupId, memberId)).use { cursor ->
        if (cursor.moveToFirst()) {
          val chainJson = cursor.getString(0).orEmpty()
          runCatching {
            val chainObject = JSONObject(chainJson)
            chainObject.optString("leaveGrantPub").trim().takeIf { it.isNotBlank() }?.let(candidates::add)
          }
          runCatching {
            val chain = JSONArray(chainJson)
            if (chain.length() > 0) {
              val last = chain.getJSONObject(chain.length() - 1)
              (last.optString("granteePub").ifBlank { last.optString("granteeIdentityPub") })
                .trim().takeIf { it.isNotBlank() }?.let(candidates::add)
            }
          }
        }
      }
      require(candidates.any { NativeMessageCrypto.verify(fingerprint, signature, it) }) { "Invalid group leave signature" }
    }
    db.beginTransaction()
    try {
      val grantChainJson = if (grantPublicKey.isNotBlank()) JSONObject().put("leaveGrantPub", grantPublicKey).toString() else ""
      db.execSQL("""INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
        VALUES (?, ?, 'left', '', ?, ?, ?, ?, ?)
        ON CONFLICT(group_id, member_id) DO UPDATE SET status = 'left', grant_chain_digest = '',
          grant_chain_json = CASE WHEN excluded.grant_chain_json != '' THEN excluded.grant_chain_json ELSE group_view_records.grant_chain_json END,
          leave_tombstone_fp = COALESCE(excluded.leave_tombstone_fp, group_view_records.leave_tombstone_fp),
          event_time = MAX(group_view_records.event_time, excluded.event_time), signature = excluded.signature, signer_identity = excluded.signer_identity
        WHERE group_view_records.status = 'left' OR excluded.event_time >= group_view_records.event_time""".trimIndent(),
        arrayOf<Any?>(groupId, memberId, grantChainJson, fingerprint, now, signature, signer))
      val effectiveLeft = db.rawQuery("SELECT status FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(groupId, memberId)).use { it.moveToFirst() && it.getString(0) == "left" }
      if (effectiveLeft) db.delete("group_members", "group_id = ? AND identity_id = ?", arrayOf(groupId, memberId))
      val root = NativeAppRepository.groupViewRoot(db, groupId)
      val meta = db.rawQuery("SELECT committed_generation_id, held_generation_id FROM group_crypto_meta WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0).ifBlank { "0" } to if (cursor.isNull(1)) null else cursor.getString(1) else "0" to null
      }
      db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, ?, ?, ?) ON CONFLICT(group_id) DO UPDATE SET group_mergle_root = excluded.group_mergle_root",
        arrayOf<Any?>(groupId, meta.first, meta.second, root))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Persist a signature-verified friend deletion and reset the native P2P session in one operation. */
  fun processVerifiedFriendDelete(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var sessionCleared = false
      var actionStatus = "invalid"
      val error = runCatching {
        val value = JSONObject(raw)
        val owner = value.getString("ownerIdentityId").trim()
        val peer = value.getString("peerIdentityId").trim()
        val expectedSender = value.optString("expectedSenderIdentityId").trim()
        val deletedAtRaw = value.opt("deletedAt")
        val deletedAt = (deletedAtRaw as? Number)?.toLong() ?: 0L
        val signerPublicKey = value.optString("publicKey").trim().lowercase()
        val signature = value.optString("signature").trim()
        val now = value.optLong("now", System.currentTimeMillis())
        require(owner.matches(Regex("[a-f0-9]{32}")) && peer.matches(Regex("[a-f0-9]{32}")) && owner != peer &&
          (expectedSender.isBlank() || expectedSender == peer))
        require(now > 0 && deletedAt > 0 &&
          deletedAtRaw is Number && deletedAtRaw.toDouble().isFinite() && deletedAtRaw.toDouble() == deletedAt.toDouble())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "processing a friend deletion")
          val contact = db.rawQuery("SELECT public_key, status, updated_at FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { cursor ->
            if (!cursor.moveToFirst()) null else Triple(cursor.getString(0).orEmpty(), cursor.getString(1).orEmpty(), cursor.getLong(2))
          }
          if (contact?.second == "accepted" && contact.third > deletedAt) {
            actionStatus = "stale"
          } else {
            val publicKey = signerPublicKey.ifBlank { contact?.first.orEmpty().trim().lowercase() }
            val signed = NativeMessageCrypto.verify(
              "friend_delete|$peer|$deletedAt", signature, publicKey,
            ) && LanSign.deriveIdentityId(publicKey) == peer
            if (signed) {
              var salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use {
                if (it.moveToFirst()) it.getString(0).orEmpty().trim() else ""
              }
              if (salt.isBlank()) {
                salt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                db.execSQL("INSERT INTO settings (key, value) VALUES ('relationStubSalt', ?) ON CONFLICT(key) DO NOTHING", arrayOf(salt))
                salt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use { cursor ->
                  require(cursor.moveToFirst()) { "Could not initialize relation tombstone salt" }
                  cursor.getString(0).trim()
                }
              }
              val stubHash = NativeMessageCrypto.sha256("$owner|$peer|$salt|friend")
              db.execSQL("INSERT OR REPLACE INTO relation_stubs (stub_hash, relation_type, peer_or_group_id, created_at) VALUES (?, 'friend', ?, ?)", arrayOf<Any?>(stubHash, peer, now))
              db.execSQL("UPDATE contacts SET status = 'discovered', updated_at = ? WHERE identity_id = ?", arrayOf<Any?>(now, peer))
              db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE kind = 'friend_incoming' AND peer_identity_id = ? AND dismissed_at IS NULL", arrayOf<Any?>(now, peer))
              db.execSQL("DELETE FROM p2p_session_meta WHERE peer_identity_id = ?", arrayOf(peer))
              db.execSQL("DELETE FROM pending_lan_actions WHERE peer_identity_id = ?", arrayOf(peer))
              db.setTransactionSuccessful()
              actionStatus = "applied"
            }
          }
        } finally { db.endTransaction() }
        if (actionStatus == "applied") sessionCleared = runCatching { NativeLanTransportDispatch.clearP2pSession(owner, peer) }.getOrDefault(false)
      }.exceptionOrNull()
      if (error == null && actionStatus == "applied") NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      val result = when {
        error != null -> null
        actionStatus != "applied" -> actionStatus
        sessionCleared -> "applied"
        else -> "applied_session_pending"
      }
      main.post { complete(result, error) }
    }
  }

  fun deleteGroupJoinRequest(context: Context, groupId: String, requesterIdentityId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank() && requesterIdentityId.isNotBlank())
    db.execSQL("DELETE FROM group_join_requests WHERE group_id = ? AND requester_identity_id = ?", arrayOf(groupId, requesterIdentityId))
  }

  fun upsertGroup(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val id = value.getString("groupId").trim()
    require(id.isNotBlank() && value.getString("groupName").isNotBlank())
    db.execSQL("""INSERT INTO groups (group_id, group_name, group_type, group_epoch, group_key, group_root_public_key, bound_lan_hint, created_at, joined_at)
      VALUES (?, ?, ?, ?, '', ?, ?, ?, ?)
      ON CONFLICT(group_id) DO UPDATE SET group_name = excluded.group_name, group_type = excluded.group_type, group_epoch = excluded.group_epoch,
      group_root_public_key = CASE WHEN excluded.group_root_public_key != '' THEN excluded.group_root_public_key ELSE groups.group_root_public_key END,
      bound_lan_hint = excluded.bound_lan_hint""".trimIndent(), arrayOf<Any?>(id, value.getString("groupName"), value.getString("groupType"), value.getLong("groupEpoch"), value.optString("groupRootPublicKey"), value.optString("boundLanHint").takeUnless { it.isBlank() || it == "null" }, value.getLong("createdAt"), value.getLong("joinedAt")))
  }

  fun upsertGroupMember(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val groupId = value.getString("groupId").trim(); val identityId = value.getString("identityId").trim()
    require(groupId.isNotBlank() && identityId.isNotBlank() && value.getString("nickname").isNotBlank())
    db.execSQL("""INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
      VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key = excluded.public_key,
      grant_public_key = CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_members.grant_public_key END,
      enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_members.enc_public_key END,
      nickname = CASE WHEN group_members.nickname_is_custom = 1 THEN group_members.nickname ELSE excluded.nickname END""".trimIndent(),
      arrayOf(value.getString("groupId"), value.getString("identityId"), value.getString("publicKey"), value.optString("grantPublicKey"), value.optString("encPublicKey"), value.getString("nickname"), value.getLong("joinedAt")))
  }

  fun setGroupMemberGrantPublicKey(context: Context, groupId: String, identityId: String, grantPublicKey: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank() && identityId.isNotBlank() && grantPublicKey.isNotBlank())
    db.execSQL("UPDATE group_members SET grant_public_key = ? WHERE group_id = ? AND identity_id = ?", arrayOf(grantPublicKey.trim(), groupId, identityId))
  }

  fun mergeSyncedGroupMembers(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var added = org.json.JSONArray()
      val error = runCatching {
        val value = JSONObject(raw)
        val groupId = value.getString("groupId").trim()
        val joinedAt = value.getLong("joinedAt")
        val members = value.getJSONArray("members")
        require(groupId.isNotBlank() && joinedAt > 0)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val left = mutableSetOf<String>()
          db.rawQuery("SELECT member_id FROM group_view_records WHERE group_id = ? AND status = 'left'", arrayOf(groupId)).use { cursor ->
            while (cursor.moveToNext()) left.add(cursor.getString(0))
          }
          for (index in 0 until members.length()) {
            val member = members.getJSONObject(index)
            val identityId = member.optString("identityId").trim()
            if (identityId.isBlank() || identityId in left) continue
            val existed = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, identityId)).use { it.moveToFirst() }
            val nickname = member.optString("nickname").trim()
            require(nickname.isNotBlank())
            db.execSQL("""INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
              VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key = excluded.public_key,
              grant_public_key = CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_members.grant_public_key END,
              enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_members.enc_public_key END,
              nickname = CASE WHEN group_members.nickname_is_custom = 1 THEN group_members.nickname ELSE excluded.nickname END""".trimIndent(),
              arrayOf<Any?>(groupId, identityId, member.optString("publicKey"), member.optString("grantPublicKey"), member.optString("encPublicKey"), nickname, joinedAt))
            if (!existed) added.put(identityId)
          }
          db.setTransactionSuccessful()
        } finally {
          db.endTransaction()
        }
        added.toString()
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (error == null) NativeChatChanges.signal()
      main.post { complete(if (error == null) added.toString() else null, error) }
    }
  }

  /** Apply Android group anti-entropy state in one SQLite transaction. */
  fun applyGroupSync(context: Context, raw: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      val error = runCatching {
        val request = JSONObject(raw)
        val self = request.getString("selfIdentityId").trim()
        val sync = request.getJSONObject("sync")
        val groupId = sync.getString("groupId").trim()
        val groupName = sync.getString("groupName").trim()
        val groupType = sync.getString("groupType").trim()
        val epoch = sync.getInt("groupEpoch")
        val reason = sync.getString("reason").trim()
        val initiatedBy = sync.optString("initiatedBy").trim()
        val members = sync.getJSONArray("members")
        require(self.isNotBlank() && groupId.isNotBlank() && groupName.isNotBlank() && epoch >= 0)
        require(groupType == "lan_bound" || groupType == "lan_unbound")
        require(reason in setOf("join", "leave", "rotate", "bootstrap"))
        require(initiatedBy.isNotBlank())
        val selfInMembers = (0 until members.length()).any { members.getJSONObject(it).optString("identityId").trim() == self }
        val incomingMemberIds = (0 until members.length()).map { members.getJSONObject(it).optString("identityId").trim().lowercase() }.filter { it.isNotBlank() }.toSet()
        val db = database(context.applicationContext)
        var action = "ignored"
        var localExisted = false
        var previousEpoch = -1
        val newMemberIds = org.json.JSONArray()
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0).trim() else ""
          }
          require(activeOwner == self) { "Group sync identity is no longer active" }
          val local = db.rawQuery(
            "SELECT group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint, created_at, joined_at FROM groups WHERE group_id = ? LIMIT 1",
            arrayOf(groupId),
          ).use { cursor ->
            if (!cursor.moveToFirst()) null else JSONObject()
              .put("name", cursor.getString(0))
              .put("type", cursor.getString(1))
              .put("epoch", cursor.getInt(2))
              .put("root", if (cursor.isNull(3)) "" else cursor.getString(3))
              .put("hint", if (cursor.isNull(4)) JSONObject.NULL else cursor.getString(4))
              .put("createdAt", cursor.getLong(5))
              .put("joinedAt", cursor.getLong(6))
          }
          localExisted = local != null
          previousEpoch = local?.optInt("epoch", -1) ?: -1
          val shouldIgnore = (reason == "leave" && sync.optString("leaveIdentityId").isNotBlank()) ||
            (local == null && !selfInMembers)
          val now = System.currentTimeMillis()
          if (!shouldIgnore) {
            action = when {
              local == null -> "adopt"
              reason == "join" -> "merge"
              epoch > previousEpoch -> "adopt"
              else -> "merge"
            }
            if (action == "adopt") {
              val root = sync.optString("groupRootPublicKey").takeIf { it.isNotBlank() } ?: local?.optString("root").orEmpty()
              val hint = sync.optString("boundLanHint").takeIf { it.isNotBlank() && it != "null" }
                ?: local?.optString("hint")?.takeUnless { it.isBlank() || it == "null" }
              db.execSQL(
                "INSERT INTO groups (group_id, group_name, group_type, group_epoch, group_key, group_root_public_key, bound_lan_hint, created_at, joined_at) VALUES (?, ?, ?, ?, '', ?, ?, ?, ?) ON CONFLICT(group_id) DO UPDATE SET group_name=excluded.group_name, group_type=excluded.group_type, group_epoch=excluded.group_epoch, group_root_public_key=CASE WHEN excluded.group_root_public_key != '' THEN excluded.group_root_public_key ELSE groups.group_root_public_key END, bound_lan_hint=excluded.bound_lan_hint",
                arrayOf<Any?>(groupId, groupName, groupType, epoch, root, hint, local?.optLong("createdAt") ?: now, local?.optLong("joinedAt") ?: now),
              )
            } else if (local != null && reason != "join") {
              val hint = sync.optString("boundLanHint").takeIf { it.isNotBlank() && it != "null" }
              val root = sync.optString("groupRootPublicKey").takeIf { it.isNotBlank() }
              val name = sync.optString("groupName").takeIf { it.isNotBlank() && it != local.optString("name") }
              if ((hint != null && local.isNull("hint")) || (root != null && local.optString("root").isBlank()) || name != null) {
                db.execSQL(
                  "UPDATE groups SET group_name = COALESCE(?, group_name), group_root_public_key = COALESCE(NULLIF(group_root_public_key, ''), ?), bound_lan_hint = COALESCE(NULLIF(bound_lan_hint, ''), ?) WHERE group_id = ?",
                  arrayOf(name, root, hint, groupId),
                )
              }
            }
            val left = mutableSetOf<String>()
            db.rawQuery("SELECT member_id FROM group_view_records WHERE group_id = ? AND status = 'left'", arrayOf(groupId)).use { cursor ->
              while (cursor.moveToNext()) left.add(cursor.getString(0))
            }
            for (index in 0 until members.length()) {
              val member = members.getJSONObject(index)
              val identityId = member.optString("identityId").trim()
              if (identityId.isBlank() || identityId in left) continue
              val nickname = member.optString("nickname").trim()
              require(nickname.isNotBlank())
              val existed = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, identityId)).use { it.moveToFirst() }
              db.execSQL(
                "INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key=excluded.public_key, grant_public_key=CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_members.grant_public_key END, enc_public_key=CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_members.enc_public_key END, nickname=CASE WHEN group_members.nickname_is_custom = 1 THEN group_members.nickname ELSE excluded.nickname END",
                arrayOf<Any?>(groupId, identityId, member.optString("publicKey"), member.optString("grantPublicKey"), member.optString("encPublicKey"), nickname, now),
              )
              if (!existed) newMemberIds.put(identityId)
            }
          }
          val rosterHasExtras = action != "ignored" && db.rawQuery(
            "SELECT identity_id FROM group_members WHERE group_id = ?",
            arrayOf(groupId),
          ).use { cursor ->
            var extras = false
            while (cursor.moveToNext()) if (cursor.getString(0).trim().lowercase() !in incomingMemberIds) { extras = true; break }
            extras
          }
          // Keep the member-history enqueue in this same transaction. The RN
          // bridge only needs the compact sync result; newly learned member
          // IDs and delivery rows never have to cross it.
          if (action != "ignored") {
            val ownMemberId = self.trim().lowercase()
            val rows = mutableListOf<Pair<String, Long>>()
            db.rawQuery(
              "SELECT message_id, created_at FROM messages WHERE group_id = ? AND sender_identity_id = ? AND is_outgoing = 1 AND COALESCE(ciphertext, '') != '' AND created_at >= ? ORDER BY created_at DESC LIMIT 100",
              arrayOf(groupId, self, now.toString()),
            ).use { cursor -> while (cursor.moveToNext()) rows.add(cursor.getString(0) to cursor.getLong(1)) }
            for (index in 0 until newMemberIds.length()) {
              val memberId = newMemberIds.optString(index).trim().lowercase()
              if (memberId.isBlank() || memberId == ownMemberId) continue
              for ((messageId, createdAt) in rows) {
                db.execSQL(
                  "INSERT OR IGNORE INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 1, NULL, NULL, ?)",
                  arrayOf<Any?>(messageId, memberId, createdAt),
                )
              }
            }
          }
          result = JSONObject()
            .put("action", action)
            .put("localExisted", localExisted)
            .put("previousEpoch", previousEpoch)
            .put("selfInMembers", selfInMembers)
            .put("rosterHasExtras", rosterHasExtras)
            .toString()
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        result
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null && result?.let { JSONObject(it).optString("action") != "ignored" } == true) NativeChatChanges.signal()
      main.post { complete(if (error == null) result else null, error) }
    }
  }

  fun insertGroupMemberIfMissing(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("groupId").trim()
    val identityId = value.getString("identityId").trim()
    require(groupId.isNotBlank() && identityId.isNotBlank() && value.getString("nickname").isNotBlank())
    db.execSQL("INSERT OR IGNORE INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
      arrayOf<Any?>(groupId, identityId, value.optString("publicKey"), value.optString("grantPublicKey"), value.optString("encPublicKey"), value.getString("nickname"), value.getLong("joinedAt")))
  }

  fun upsertGroupViewRecord(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("groupId").trim()
    val memberId = value.getString("memberId").trim()
    val status = value.getString("status")
    val eventTime = value.getLong("eventTime")
    require(groupId.isNotBlank() && memberId.isNotBlank() && status in listOf("active", "left") && eventTime > 0)
    val chainJson = value.optString("grantChainJson")
    val leaveFingerprint = value.optString("leaveTombstoneFp").takeUnless { it.isBlank() || it == "null" }
    db.execSQL("""
      INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON CONFLICT(group_id, member_id) DO UPDATE SET
        status = excluded.status,
        grant_chain_digest = excluded.grant_chain_digest,
        grant_chain_json = CASE WHEN excluded.grant_chain_json != '' THEN excluded.grant_chain_json ELSE group_view_records.grant_chain_json END,
        leave_tombstone_fp = CASE WHEN excluded.status = 'left' THEN COALESCE(excluded.leave_tombstone_fp, group_view_records.leave_tombstone_fp) ELSE NULL END,
        event_time = MAX(group_view_records.event_time, excluded.event_time),
        signature = excluded.signature,
        signer_identity = excluded.signer_identity
      WHERE group_view_records.status = excluded.status
        OR (excluded.status = 'left' AND excluded.event_time >= group_view_records.event_time)
        OR (excluded.status != 'left' AND excluded.event_time > group_view_records.event_time)
    """.trimIndent(), arrayOf<Any?>(groupId, memberId, status, value.optString("grantChainDigest"), chainJson, leaveFingerprint, eventTime, value.optString("signature"), value.optString("signerIdentity")))
  }

  /** Extend a verified group grant chain natively and send it to the authenticated grantee. */
  fun processInboundGroupGrantRequest(context: Context, raw: String, complete: (Throwable?) -> Unit) {
    worker.execute {
      val app = context.applicationContext
      val result = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim().lowercase()
        val sender = request.getString("senderIdentityId").trim().lowercase()
        val groupId = request.getString("groupId").trim().lowercase()
        val grantee = request.getString("granteeIdentityId").trim().lowercase()
        val granteePublic = request.optString("granteeGrantPub").ifBlank { request.optString("granteeIdentityPub") }.trim().lowercase()
        require(owner.matches(Regex("[a-f0-9]{32}")) && groupId.matches(Regex("[a-f0-9]{32}")) &&
          sender.matches(Regex("[a-f0-9]{32}")) && sender == grantee && granteePublic.matches(Regex("[a-f0-9]{64}")))
        val db = database(app)
        val chainJson: String
        val rootPublic: String
        db.beginTransaction()
        try {
          val active = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).trim().lowercase() else "" }
          require(active == owner) { "Active identity changed during group grant request" }
          fun isMember(id: String) = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, id)).use { it.moveToFirst() }
          require(isMember(owner) && isMember(sender)) { "Grant requester is not a current group member" }
          val groupRow = db.rawQuery("SELECT group_root_public_key FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
          }
          require(groupRow.matches(Regex("[a-f0-9]{64}"))) { "Group root key is unavailable" }
          rootPublic = groupRow
          chainJson = db.rawQuery("SELECT grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ? AND status = 'active' LIMIT 1", arrayOf(groupId, owner)).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
          }
          require(chainJson.isNotBlank()) { "Local grant chain is unavailable" }
          val priorGrant = db.rawQuery("SELECT grant_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, sender)).use {
            if (it.moveToFirst()) it.getString(0).orEmpty().trim().lowercase() else ""
          }
          require(priorGrant.isBlank() || priorGrant == granteePublic) { "Requester grant key does not match its roster entry" }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val pair = NativeGroupGrantKeyStore.existingKeyPair(app, groupId) ?: error("Local group grant key is unavailable")
        val chain = JSONArray(chainJson)
        require(chain.length() in 1..255 && NativeMessageCrypto.verifyGrantChain(chain.toString(), rootPublic, groupId)) {
          "Local grant chain is invalid"
        }
        val links = (0 until chain.length()).map { chain.getJSONObject(it) }
          .sortedBy { it.optInt("sequence", -1) }
        val last = links.last()
        val holder = last.optString("granteePub").ifBlank { last.optString("granteeIdentityPub") }.trim().lowercase()
        require(holder == pair.second.lowercase()) { "Local grant key is not the chain holder" }
        val sequence = links.size
        val unsigned = JSONObject().put("groupId", groupId).put("sequence", sequence)
          .put("grantorPub", pair.second.lowercase()).put("granteePub", granteePublic)
        val signedPayload = listOf(groupId, sequence.toString(), pair.second.lowercase(), granteePublic).joinToString("|")
        chain.put(JSONObject(unsigned.toString()).put("signature", NativeMessageCrypto.sign(signedPayload, pair.first)))
        val installation = JSONObject(NativeAppRepository.appInstance(app) ?: error("App installation identity unavailable"))
          .optString("installation_id").trim()
        require(installation.isNotBlank()) { "App installation identity unavailable" }
        val wire = JSONObject().put("selfIdentityId", owner).put("selfInstallationId", installation)
          .put("peerIdentityId", sender).put("prefix", "qc:group_grant_response:")
          .put("bodyJson", JSONObject().put("groupId", groupId).put("grantChain", chain).toString()).toString()
        NativeLanTransportDispatch.sendSystemMessage(wire) { sendError ->
          if (sendError != null) {
            Log.w("NativeGroupGrant", "Could not send extended grant chain", sendError)
            main.post { complete(sendError) }
          } else {
            worker.execute {
              val updateError = runCatching {
                val targetDb = database(app)
                requireActiveOwner(targetDb, owner, "saving the granted member key")
                targetDb.execSQL("UPDATE group_members SET grant_public_key = ? WHERE group_id = ? AND identity_id = ?", arrayOf(granteePublic, groupId, sender))
              }.exceptionOrNull()
              if (updateError == null) NativeChatChanges.signal()
              main.post { complete(updateError) }
            }
          }
        }
      }
      if (result.isFailure) {
        val failure = result.exceptionOrNull()
        if (failure is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
        main.post { complete(failure) }
      }
    }
  }

  /** Verify a grant response for the active identity and merge it into its native group view. */
  fun processInboundGroupGrantResponse(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val app = context.applicationContext
      val error = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim().lowercase()
        val sender = request.getString("senderIdentityId").trim().lowercase()
        val groupId = request.getString("groupId").trim().lowercase()
        val chain = request.getJSONArray("grantChain")
        require(owner.matches(Regex("[a-f0-9]{32}")) && sender.matches(Regex("[a-f0-9]{32}")) &&
          groupId.matches(Regex("[a-f0-9]{32}")) && chain.length() in 1..256)
        val pair = NativeGroupGrantKeyStore.existingKeyPair(app, groupId)
          ?: error("Local group grant key is unavailable")
        val db = database(app)
        db.beginTransaction()
        try {
          val active = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).trim().lowercase() else "" }
          require(active == owner) { "Active identity changed during group grant response" }
          val rootPublic = db.rawQuery("SELECT group_root_public_key FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
          }
          require(rootPublic.isNotBlank() && NativeMessageCrypto.verifyGrantChain(chain.toString(), rootPublic, groupId)) {
            "Group grant response chain is invalid"
          }
          val currentMember = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { it.moveToFirst() }
          require(currentMember) { "Active identity is not a member of this group" }
          val issuerMember = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, sender)).use { it.moveToFirst() }
          require(issuerMember) { "Grant issuer is not a current group member" }
          val last = (0 until chain.length()).map { chain.getJSONObject(it) }.maxByOrNull { it.optInt("sequence", -1) }
            ?: error("Group grant chain is empty")
          val holder = last.optString("granteePub").ifBlank { last.optString("granteeIdentityPub") }.trim().lowercase()
          require(holder == pair.second.lowercase()) { "Grant chain does not grant membership to this device" }
          val digest = NativeMessageCrypto.sha256((0 until chain.length()).map { chain.getJSONObject(it) }
            .sortedBy { it.optInt("sequence", -1) }.joinToString("\n") { link ->
              val grantor = link.optString("grantorPub").ifBlank { link.optString("grantorIdentityPub") }
              val grantee = link.optString("granteePub").ifBlank { link.optString("granteeIdentityPub") }
              listOf(groupId, link.optInt("sequence").toString(), grantor, grantee).joinToString("|") + "|" + link.optString("signature")
            })
          val now = System.currentTimeMillis()
          val existing = db.rawQuery("SELECT status, event_time FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(groupId, owner)).use {
            if (it.moveToFirst()) it.getString(0) to it.getLong(1) else null
          }
          val wins = existing == null || existing.first == "active" || now > existing.second
          if (wins) {
            db.execSQL("""
              INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
              VALUES (?, ?, 'active', ?, ?, NULL, ?, ?, ?)
              ON CONFLICT(group_id, member_id) DO UPDATE SET status='active', grant_chain_digest=excluded.grant_chain_digest,
                grant_chain_json=excluded.grant_chain_json, leave_tombstone_fp=NULL, event_time=MAX(group_view_records.event_time, excluded.event_time),
                signature=excluded.signature, signer_identity=excluded.signer_identity
              WHERE group_view_records.status!='left' OR excluded.event_time>group_view_records.event_time
            """.trimIndent(), arrayOf<Any?>(groupId, owner, digest, chain.toString(), now, last.optString("signature"), owner))
            val memberGrant = last.optString("granteePub").ifBlank { last.optString("granteeIdentityPub") }.trim().lowercase()
            db.execSQL("UPDATE group_members SET grant_public_key = ? WHERE group_id = ? AND identity_id = ?", arrayOf(memberGrant, groupId, owner))
            val rootAfter = NativeAppRepository.groupViewRoot(db, groupId)
            db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, '0', NULL, ?) ON CONFLICT(group_id) DO UPDATE SET group_mergle_root=excluded.group_mergle_root", arrayOf(groupId, rootAfter))
            changed = true
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  /** Native-only BD key recovery; group init material never crosses the RN bridge. */
  fun processInboundGroupKeyControl(
    context: Context,
    raw: String,
    complete: (Throwable?) -> Unit,
  ) {
    worker.execute {
      val app = context.applicationContext
      val request = runCatching { JSONObject(raw) }.getOrNull()
      val owner = request?.optString("ownerIdentityId").orEmpty().trim().lowercase()
      val sender = request?.optString("senderIdentityId").orEmpty().trim().lowercase()
      val prefix = request?.optString("prefix").orEmpty()
      val body = request?.optJSONObject("body")
      val groupId = body?.optString("groupId").orEmpty().trim().lowercase()
      val generation = body?.optString("generationId").orEmpty().trim()
      val challengeKey = "$groupId|$sender"
      val appVault = NativeIdentityKeyVault(app)

      fun send(target: String, responsePrefix: String, response: JSONObject, onDone: (Throwable?) -> Unit) {
        val installation = runCatching { JSONObject(NativeAppRepository.appInstance(app).orEmpty()).optString("installation_id").trim() }
          .getOrDefault("")
        if (installation.isBlank()) { onDone(IllegalStateException("App installation identity unavailable")); return }
        NativeLanTransportDispatch.sendSystemMessage(JSONObject()
          .put("selfIdentityId", owner).put("selfInstallationId", installation)
          .put("peerIdentityId", target).put("prefix", responsePrefix)
          .put("bodyJson", response.toString()).toString(), onDone)
      }

      fun memberPublic(group: String, member: String): String? {
        val db = database(app)
        val groupData = db.rawQuery("SELECT group_root_public_key FROM groups WHERE group_id = ? LIMIT 1", arrayOf(group)).use {
          if (it.moveToFirst()) it.getString(0).orEmpty().trim().lowercase() else return null
        }
        if (!groupData.matches(Regex("[a-f0-9]{64}"))) return null
        val record = db.rawQuery("SELECT status, grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(group, member)).use {
          if (it.moveToFirst()) (it.getString(0).orEmpty() to it.getString(1).orEmpty()) else null
        }
        if (record != null && record.first != "active") return null
        val memberRow = db.rawQuery("SELECT public_key, grant_public_key, enc_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(group, member)).use {
          if (it.moveToFirst()) Triple(it.getString(0).orEmpty(), it.getString(1).orEmpty().trim().lowercase(), it.getString(2).orEmpty().trim().lowercase()) else null
        } ?: return null
        if (!memberRow.first.trim().lowercase().matches(Regex("[a-f0-9]{64}"))) return null
        val chainJson = record?.second.orEmpty()
        if (chainJson.isNotBlank()) {
          val chain = JSONArray(chainJson)
          if (chain.length() > 0) {
            if (!NativeMessageCrypto.verifyGrantChain(chain.toString(), groupData, group)) return null
            val last = chain.getJSONObject(chain.length() - 1)
            val holder = last.optString("granteePub").ifBlank { last.optString("granteeIdentityPub") }.trim().lowercase()
            if (memberRow.second.isBlank() || holder != memberRow.second) return null
          }
        }
        return memberRow.first
      }

      fun eligiblePair(group: String, peer: String): Boolean {
        val db = database(app)
        val active = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
          if (it.moveToFirst()) it.getString(0).trim().lowercase() else ""
        }
        return active == owner && memberPublic(group, owner) != null && memberPublic(group, peer) != null
      }

      fun loadInitKey(group: String): JSONObject? {
        val name = "group.init.$group"
        val stored = appVault.read(name) ?: NativeLegacySecureStoreSecret.read(app, name)?.also {
          appVault.write(name, it)
          runCatching { NativeLegacySecureStoreSecret.delete(app, name) }
        } ?: return null
        return runCatching {
          JSONObject(stored).also { init ->
            require(init.optString("generationId").isNotBlank() && init.optString("initKeyHex").matches(Regex("[a-fA-F0-9]{64}")))
          }
        }.getOrNull()
      }

      fun readIdentitySecret(name: String): String? {
        appVault.read(name)?.let { value ->
          runCatching { NativeLegacySecureStoreSecret.delete(app, name) }
          return value
        }
        val legacy = NativeLegacySecureStoreSecret.read(app, name) ?: return null
        appVault.write(name, legacy)
        check(NativeLegacySecureStoreSecret.delete(app, name)) { "Could not remove adopted legacy identity key" }
        return legacy
      }

      fun completeOnMain(error: Throwable?) { main.post { complete(error) } }
      if (request == null || !owner.matches(Regex("[a-f0-9]{32}")) || !sender.matches(Regex("[a-f0-9]{32}")) ||
        !groupId.matches(Regex("[a-f0-9]{32}")) || generation.isBlank()) {
        completeOnMain(null)
        return@execute
      }

      val outcome = runCatching {
        when (prefix) {
          "qc:key_restore_request:" -> {
            if (!eligiblePair(groupId, sender)) return@runCatching null
            val init = loadInitKey(groupId) ?: return@runCatching null
            if (init.optString("generationId") != generation) return@runCatching null
            val now = System.currentTimeMillis()
            pendingGroupKeyChallenges.entries.removeIf { it.value.expiresAt < now }
            require(pendingGroupKeyChallenges.size < 2_048 || pendingGroupKeyChallenges.containsKey(challengeKey)) { "Too many pending group key challenges" }
            val nonceBytes = ByteArray(16).also(challengeRandom::nextBytes)
            val nonce = NativeMessageCrypto.hex(nonceBytes)
            pendingGroupKeyChallenges[challengeKey] = PendingGroupKeyChallenge(nonce, generation, now + 120_000L)
            send(sender, "qc:hold_key_challenge:", JSONObject().put("groupId", groupId).put("generationId", generation).put("nonce", nonce)) { error ->
              if (error != null) pendingGroupKeyChallenges.remove(challengeKey)
              completeOnMain(error)
            }
            return@runCatching "dispatched"
          }
          "qc:hold_key_challenge:" -> {
            val nonce = body?.optString("nonce").orEmpty().trim()
            if (!nonce.matches(Regex("[a-fA-F0-9]{32}")) || !eligiblePair(groupId, sender)) return@runCatching null
            val privateKey = readIdentitySecret("identity.private.$owner") ?: return@runCatching null
            val signature = NativeMessageCrypto.sign(nonce, privateKey)
            send(sender, "qc:hold_key_response:", JSONObject().put("groupId", groupId).put("generationId", generation).put("nonce", nonce).put("signature", signature)) { completeOnMain(it) }
            return@runCatching "dispatched"
          }
          "qc:hold_key_response:" -> {
            val nonce = body?.optString("nonce").orEmpty().trim()
            val signature = body?.optString("signature").orEmpty().trim()
            val pending = pendingGroupKeyChallenges[challengeKey]
            if (pending == null || pending.nonce != nonce || pending.generationId != generation || pending.expiresAt < System.currentTimeMillis()) return@runCatching null
            pendingGroupKeyChallenges.remove(challengeKey, pending)
            if (!eligiblePair(groupId, sender)) return@runCatching null
            val publicKey = memberPublic(groupId, sender).orEmpty()
            if (publicKey.isBlank() || !NativeMessageCrypto.verify(nonce, signature, publicKey)) return@runCatching null
            val init = loadInitKey(groupId) ?: return@runCatching null
            if (init.optString("generationId") != generation) return@runCatching null
            val db = database(app)
            val encPublic = db.rawQuery("SELECT COALESCE(NULLIF(enc_public_key,''), (SELECT enc_public_key FROM contacts WHERE identity_id = ? LIMIT 1)) FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(sender, groupId, sender)).use {
              if (it.moveToFirst()) it.getString(0).orEmpty().trim().lowercase() else ""
            }
            require(encPublic.matches(Regex("[a-f0-9]{64}"))) { "Requester encryption key unavailable" }
            val sealed = NativeMessageCrypto.sealPrekey(encPublic, init.getString("initKeyHex").lowercase(), "$groupId|$generation")
            send(sender, "qc:key_restore_response:", JSONObject().put("groupId", groupId).put("generationId", generation)
              .put("ephPublicKey", sealed.getValue("ephPublicKey")).put("sealedInitKey", sealed.getValue("sealed"))) { completeOnMain(it) }
            return@runCatching "dispatched"
          }
          "qc:key_restore_response:" -> {
            val ephemeral = body?.optString("ephPublicKey").orEmpty().trim()
            val sealed = body?.optString("sealedInitKey").orEmpty().trim()
            if (ephemeral.isBlank() || sealed.isBlank() || !eligiblePair(groupId, sender)) return@runCatching null
            val privateKey = readIdentitySecret("identity.enc.private.$owner") ?: return@runCatching null
            val initHex = NativeMessageCrypto.openPrekey(privateKey, ephemeral, sealed, "$groupId|$generation").trim().lowercase()
            require(initHex.matches(Regex("[a-f0-9]{64}"))) { "Restored group key is invalid" }
            val db = database(app)
            db.beginTransaction()
            try {
              requireActiveOwner(db, owner, "committing restored group key")
              require(eligiblePair(groupId, sender)) { "Group membership changed during key restore" }
              appVault.write("group.init.$groupId", JSONObject().put("generationId", generation).put("initKeyHex", initHex).toString())
              db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, ?, ?, NULL) ON CONFLICT(group_id) DO UPDATE SET committed_generation_id=excluded.committed_generation_id, held_generation_id=excluded.held_generation_id", arrayOf(groupId, generation, generation))
              db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            NativeChatChanges.signal()
            null
          }
          else -> null
        }
      }
      val error = outcome.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (outcome.getOrNull() != "dispatched") completeOnMain(error)
    }
  }

  /** Merge anti-entropy view rows only after native grant/tombstone verification. */
  fun mergeRemoteGroupViewRecords(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val app = context.applicationContext
      val error = runCatching {
        val request = JSONObject(raw)
        val owner = request.getString("ownerIdentityId").trim().lowercase()
        val sender = request.getString("senderIdentityId").trim().lowercase()
        val groupId = request.getString("groupId").trim().lowercase()
        val records = request.getJSONArray("records")
        require(owner.matches(Regex("[a-f0-9]{32}")) && sender.matches(Regex("[a-f0-9]{32}")) &&
          groupId.matches(Regex("[a-f0-9]{32}")) && records.length() <= 512)
        val db = database(app)
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).trim().lowercase() else "" }
          require(activeOwner == owner) { "Active identity changed before group-view merge" }
          fun isMember(identity: String) = db.rawQuery(
            "SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, identity),
          ).use { it.moveToFirst() }
          require(isMember(owner) && isMember(sender)) { "Group-view sender or owner is not a member" }
          val rootKey = db.rawQuery("SELECT group_root_public_key FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId))
            .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
          require(rootKey.isNotBlank()) { "Unknown group" }
          fun knownGrant(identity: String): String {
            val row = db.rawQuery("SELECT grant_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, identity))
              .use { if (it.moveToFirst()) it.getString(0).orEmpty().trim() else "" }
            if (row.isNotBlank()) return row
            val chainJson = db.rawQuery("SELECT grant_chain_json FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(groupId, identity))
              .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
            return runCatching {
              val chain = JSONArray(chainJson)
              if (chain.length() == 0) "" else chain.getJSONObject(chain.length() - 1)
                .optString("granteePub").ifBlank { chain.getJSONObject(chain.length() - 1).optString("granteeIdentityPub") }.trim()
            }.getOrDefault("")
          }
          fun chainHolder(rawChain: String): String {
            val chain = JSONArray(rawChain)
            if (chain.length() == 0) return ""
            val last = chain.getJSONObject(chain.length() - 1)
            return last.optString("granteePub").ifBlank { last.optString("granteeIdentityPub") }.trim().lowercase()
          }
          val now = System.currentTimeMillis()
          for (index in 0 until records.length()) {
            val item = records.optJSONObject(index) ?: continue
            val recordGroup = item.optString("groupId").trim().lowercase()
            val member = item.optString("memberId").trim().lowercase()
            val status = item.optString("status")
            val eventTime = item.optLong("eventTime", 0L)
            val chainJson = item.optString("grantChainJson")
            val fingerprint = item.optString("leaveTombstoneFp").trim()
            val signature = item.optString("signature").trim()
            val signer = item.optString("signerIdentity").trim().lowercase()
            if (recordGroup != groupId || !member.matches(Regex("[a-f0-9]{32}")) || eventTime <= 0L) continue
            val verified = when (status) {
              "active" -> {
                val chainValid = chainJson.isNotBlank() && NativeMessageCrypto.verifyGrantChain(chainJson, rootKey, groupId)
                val holder = if (chainValid) runCatching { chainHolder(chainJson) }.getOrDefault("") else ""
                val known = knownGrant(member).lowercase()
                chainValid && holder == member.let { if (known.isBlank()) holder else known }
              }
              "left" -> {
                if (fingerprint.isBlank() || signature.isBlank() || signer != member) false else {
                  val candidates = linkedSetOf(knownGrant(signer).lowercase())
                  runCatching {
                    val chainOrTombstone = JSONObject(chainJson)
                    val leavePub = chainOrTombstone.optString("leaveGrantPub").trim().lowercase()
                    if (leavePub.isNotBlank()) candidates.add(leavePub)
                    else if (chainJson.startsWith("[")) candidates.add(chainHolder(chainJson))
                  }
                  candidates.filter { it.isNotBlank() }.any { NativeMessageCrypto.verify(fingerprint, signature, it) }
                }
              }
              else -> false
            }
            if (!verified) continue
            val previous = db.rawQuery("SELECT status, event_time FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(groupId, member))
              .use { if (it.moveToFirst()) it.getString(0) to it.getLong(1) else null }
            val wins = previous == null || previous.first == status ||
              (status == "left" && eventTime >= previous.second) || (status == "active" && eventTime > previous.second)
            if (!wins) continue
            db.execSQL("""
              INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
              ON CONFLICT(group_id, member_id) DO UPDATE SET status=excluded.status,
                grant_chain_digest=excluded.grant_chain_digest,
                grant_chain_json=CASE WHEN excluded.grant_chain_json!='' THEN excluded.grant_chain_json ELSE group_view_records.grant_chain_json END,
                leave_tombstone_fp=CASE WHEN excluded.status='left' THEN COALESCE(excluded.leave_tombstone_fp, group_view_records.leave_tombstone_fp) ELSE NULL END,
                event_time=MAX(group_view_records.event_time, excluded.event_time), signature=excluded.signature, signer_identity=excluded.signer_identity
            """.trimIndent(), arrayOf<Any?>(groupId, member, status, item.optString("grantChainDigest"), chainJson,
              fingerprint.takeIf { status == "left" && it.isNotBlank() }, eventTime, signature, signer))
            val effective = db.rawQuery("SELECT status, grant_chain_json, event_time FROM group_view_records WHERE group_id = ? AND member_id = ? LIMIT 1", arrayOf(groupId, member))
              .use { if (it.moveToFirst()) Triple(it.getString(0), it.getString(1).orEmpty(), it.getLong(2)) else Triple(status, chainJson, eventTime) }
            if (effective.first == "left") {
              db.execSQL("DELETE FROM group_members WHERE group_id = ? AND identity_id = ?", arrayOf(groupId, member))
            } else {
              val exists = isMember(member)
              if (!exists) {
                val contact = db.rawQuery("SELECT public_key, grant_public_key, enc_public_key, nickname FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(member)).use { c ->
                  if (c.moveToFirst()) arrayOf(c.getString(0).orEmpty(), c.getString(1).orEmpty(), c.getString(2).orEmpty(), c.getString(3).orEmpty()) else emptyArray()
                }
                val holder = runCatching { chainHolder(effective.second) }.getOrDefault("")
                val nickname = contact.getOrNull(3).orEmpty().ifBlank { member.take(8) }
                val joinedAt = effective.third
                db.execSQL("INSERT OR IGNORE INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                  arrayOf<Any?>(groupId, member, contact.getOrNull(0).orEmpty(), contact.getOrNull(1).orEmpty().ifBlank { holder }, contact.getOrNull(2).orEmpty(), nickname, joinedAt))
                val history = mutableListOf<Pair<String, Long>>()
                db.rawQuery("SELECT message_id, created_at FROM messages WHERE group_id = ? AND sender_identity_id = ? AND is_outgoing = 1 AND COALESCE(ciphertext, '') != '' AND created_at >= ? ORDER BY created_at DESC LIMIT 100",
                  arrayOf(groupId, owner, joinedAt.toString())).use { c -> while (c.moveToNext()) history.add(c.getString(0) to c.getLong(1)) }
                history.forEach { (messageId, createdAt) ->
                  db.execSQL("INSERT OR IGNORE INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 1, NULL, NULL, ?)", arrayOf<Any?>(messageId, member, createdAt))
                }
              }
            }
            changed = true
          }
          val root = NativeAppRepository.groupViewRoot(db, groupId)
          db.execSQL("INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root) VALUES (?, '0', NULL, ?) ON CONFLICT(group_id) DO UPDATE SET group_mergle_root=excluded.group_mergle_root", arrayOf(groupId, root))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  fun upsertGroupCryptoMeta(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val groupId = value.getString("groupId").trim()
    val committedGeneration = value.getString("committedGenerationId").trim()
    require(groupId.isNotBlank() && committedGeneration.isNotBlank())
    val heldGeneration = value.optString("heldGenerationId").takeUnless { it.isBlank() || it == "null" }
    val root = value.optString("groupMergleRoot").takeUnless { it.isBlank() || it == "null" }
    db.execSQL("""
      INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root)
      VALUES (?, ?, ?, ?)
      ON CONFLICT(group_id) DO UPDATE SET
        committed_generation_id = excluded.committed_generation_id,
        held_generation_id = COALESCE(excluded.held_generation_id, group_crypto_meta.held_generation_id),
        group_mergle_root = COALESCE(excluded.group_mergle_root, group_crypto_meta.group_mergle_root)
    """.trimIndent(), arrayOf<Any?>(groupId, committedGeneration, heldGeneration, root))
  }

  fun setGroupMemberNickname(context: Context, groupId: String, identityId: String, nickname: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank() && identityId.isNotBlank() && nickname.isNotBlank())
    db.execSQL("UPDATE group_members SET nickname = ?, nickname_is_custom = 1 WHERE group_id = ? AND identity_id = ?", arrayOf(nickname, groupId, identityId))
  }

  fun setOwnGroupMemberNickname(context: Context, groupId: String, nickname: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      val update = runCatching {
        require(groupId.isNotBlank() && nickname.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val owner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else ""
          }
          require(owner.isNotBlank()) { "No active identity" }
          val isMember = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { it.moveToFirst() }
          require(isMember) { "Active identity is not a member of this group" }
          db.execSQL("UPDATE group_members SET nickname = ?, nickname_is_custom = 1 WHERE group_id = ? AND identity_id = ?", arrayOf(nickname, groupId, owner))
          val changed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          require(changed) { "Group member nickname was not updated" }
          db.setTransactionSuccessful()
          owner
        } finally { db.endTransaction() }
      }
      val failure = update.exceptionOrNull()
      if (failure != null) {
        complete(null, failure)
        return@execute
      }
      NativeChatChanges.signal()
      val owner = update.getOrThrow()
      val snapshot = runCatching {
        JSONObject()
          .put("ownerId", owner)
          .put("members", JSONArray(NativeAppRepository.groupMembers(context.applicationContext, groupId)))
          .toString()
      }
      complete(snapshot.getOrNull(), snapshot.exceptionOrNull())
    }
  }

  fun setDefaultGroupMemberNicknames(context: Context, identityId: String, nickname: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(identityId.isNotBlank() && nickname.isNotBlank())
    db.execSQL("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0", arrayOf(nickname, identityId))
  }

  fun refreshGroupMemberPeerMetadata(context: Context, identityId: String, nickname: String?, stubNickname: String, publicKey: String?, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(identityId.isNotBlank() && stubNickname.isNotBlank())
    if (!nickname.isNullOrBlank()) {
      if (nickname == stubNickname || nickname == identityId) {
        db.execSQL("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0 AND (nickname IS NULL OR nickname = '' OR nickname = ? OR nickname = ?)", arrayOf(nickname, identityId, stubNickname, identityId))
      } else {
        db.execSQL("UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0", arrayOf(nickname, identityId))
      }
    }
    if (!publicKey.isNullOrBlank()) {
      db.execSQL("UPDATE group_members SET public_key = ? WHERE identity_id = ? AND (public_key IS NULL OR public_key = '')", arrayOf(publicKey, identityId))
    }
  }

  /** Re-key stale group roster rows onto the discovered identity atomically. */
  fun reconcileGroupMembersForPeer(context: Context, identityId: String, nickname: String?, stubNickname: String, publicKey: String?, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var changed = false
      val error = runCatching {
        val db = database(context.applicationContext)
        val id = identityId.trim()
        val pk = publicKey?.trim().orEmpty()
        val nick = nickname?.trim().orEmpty()
        require(id.isNotBlank() && stubNickname.isNotBlank())
        data class Member(val groupId: String, val identityId: String, val publicKey: String, val nickname: String, val joinedAt: Long)
        fun members(sql: String, args: Array<String>): List<Member> = db.rawQuery(sql, args).use { cursor ->
          buildList {
            while (cursor.moveToNext()) add(Member(cursor.getString(0), cursor.getString(1), cursor.getString(2) ?: "", cursor.getString(3) ?: "", cursor.getLong(4)))
          }
        }
        fun migrate(row: Member) {
          if (row.identityId == id) return
          val resolvedPublicKey = if (pk.isNotBlank()) pk else row.publicKey
          val resolvedNickname = if (nick.isNotBlank()) nick else row.nickname
          db.execSQL("""INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
            VALUES (?, ?, ?, '', '', ?, ?) ON CONFLICT(group_id, identity_id) DO UPDATE SET public_key = excluded.public_key,
            grant_public_key = CASE WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key ELSE group_members.grant_public_key END,
            enc_public_key = CASE WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key ELSE group_members.enc_public_key END,
            nickname = CASE WHEN group_members.nickname_is_custom = 1 THEN group_members.nickname ELSE excluded.nickname END""".trimIndent(),
            arrayOf<Any?>(row.groupId, id, resolvedPublicKey, resolvedNickname, row.joinedAt))
          db.delete("group_members", "group_id = ? AND identity_id = ?", arrayOf(row.groupId, row.identityId))
          changed = true
        }
        db.beginTransaction()
        try {
          if (pk.isNotBlank()) {
            members("SELECT group_id, identity_id, public_key, nickname, joined_at FROM group_members WHERE public_key = ? AND identity_id != ?", arrayOf(pk, id)).forEach(::migrate)
          }
          if (nick.isNotBlank() && nick != stubNickname) {
            members("SELECT group_id, identity_id, public_key, nickname, joined_at FROM group_members WHERE lower(nickname) = lower(?) AND identity_id != ?", arrayOf(nick, id)).forEach { row ->
              val count = db.rawQuery("SELECT COUNT(*) FROM group_members WHERE group_id = ? AND lower(nickname) = lower(?)", arrayOf(row.groupId, nick)).use { cursor -> cursor.moveToFirst(); cursor.getInt(0) }
              if (count != 1) return@forEach
              val stalePk = row.publicKey.trim()
              if (stalePk.isNotBlank() && pk.isNotBlank() && stalePk != pk) return@forEach
              migrate(row)
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && changed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(changed, error) }
    }
  }

  fun deleteGroupMember(context: Context, groupId: String, identityId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank() && identityId.isNotBlank())
    db.execSQL("DELETE FROM group_members WHERE group_id = ? AND identity_id = ?", arrayOf(groupId, identityId))
  }

  fun replaceGroupMembers(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val groupId = value.getString("groupId").trim(); val members = value.getJSONArray("members")
    require(groupId.isNotBlank())
    db.beginTransaction()
    try {
      val custom = mutableMapOf<String, String>()
      db.rawQuery("SELECT identity_id, nickname FROM group_members WHERE group_id = ? AND nickname_is_custom = 1", arrayOf(groupId)).use { cursor -> while (cursor.moveToNext()) custom[cursor.getString(0)] = cursor.getString(1) }
      db.execSQL("DELETE FROM group_members WHERE group_id = ?", arrayOf(groupId))
      for (index in 0 until members.length()) {
        val member = members.getJSONObject(index); val identityId = member.getString("identityId")
        db.execSQL("INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at, nickname_is_custom) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
          arrayOf<Any?>(member.getString("groupId"), identityId, member.getString("publicKey"), member.optString("grantPublicKey"), member.optString("encPublicKey"), custom[identityId] ?: member.getString("nickname"), member.getLong("joinedAt"), if (custom.containsKey(identityId)) 1 else 0))
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun deleteGroup(context: Context, groupId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank())
    db.beginTransaction()
    try {
      db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE group_id = ?)", arrayOf(groupId))
      db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE group_id = ?)", arrayOf(groupId))
      db.execSQL("DELETE FROM messages WHERE group_id = ?", arrayOf(groupId))
      db.execSQL("DELETE FROM file_announcements WHERE group_id = ?", arrayOf(groupId))
      db.execSQL("DELETE FROM drafts WHERE draft_key = ?", arrayOf("group:$groupId"))
      db.execSQL("DELETE FROM group_members WHERE group_id = ?", arrayOf(groupId))
      db.execSQL("DELETE FROM conversations WHERE group_id = ? OR conversation_id = ?", arrayOf(groupId, "group:$groupId"))
      db.execSQL("DELETE FROM groups WHERE group_id = ?", arrayOf(groupId))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Atomically snapshot and remove a locally left group while preserving its leave tombstone. */
  fun leaveGroupLocally(context: Context, raw: String, compactResult: Boolean = false, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      val leaveGroupId = runCatching { JSONObject(raw).optString("groupId").trim().lowercase() }.getOrDefault("")
      val error = runCatching {
        val value = JSONObject(raw)
        val owner = value.getString("ownerIdentityId").trim().lowercase()
        val groupId = value.getString("groupId").trim().lowercase()
        val now = value.optLong("now", System.currentTimeMillis())
        require(owner.matches(Regex("[a-f0-9]{32}")) && groupId.matches(Regex("[a-f0-9]{32}")))
        require(now > 0L)
        val fingerprint = MessageDigest.getInstance("SHA-256").digest("leave|$groupId|$owner|$now".toByteArray(Charsets.UTF_8))
          .joinToString("") { "%02x".format(it.toInt() and 255) }
        val groupGrantPair = runCatching { NativeGroupGrantKeyStore.existingKeyPair(context.applicationContext, groupId) }.getOrNull()
        var signature = groupGrantPair?.let { runCatching { NativeMessageCrypto.sign(fingerprint, it.first) }.getOrNull() }.orEmpty()
        var grantPublicKey = groupGrantPair?.second.orEmpty()
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          requireActiveOwner(db, owner, "leaving a group")
          var stubSalt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use {
            if (it.moveToFirst()) it.getString(0).orEmpty().trim() else ""
          }
          if (stubSalt.isBlank()) {
            stubSalt = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            db.execSQL("INSERT INTO settings (key, value) VALUES ('relationStubSalt', ?) ON CONFLICT(key) DO NOTHING", arrayOf(stubSalt))
            stubSalt = db.rawQuery("SELECT value FROM settings WHERE key = 'relationStubSalt' LIMIT 1", null).use { cursor ->
              require(cursor.moveToFirst()) { "Could not initialize relation tombstone salt" }
              cursor.getString(0).trim()
            }
          }
          val stubHash = NativeMessageCrypto.sha256("$owner|$groupId|$stubSalt|group")
          val group = db.rawQuery("SELECT group_id, group_name, group_type, group_epoch, group_root_public_key, bound_lan_hint, created_at, joined_at FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { cursor ->
            if (!cursor.moveToFirst()) null else JSONObject()
              .put("group_id", cursor.getString(0)).put("group_name", cursor.getString(1)).put("group_type", cursor.getString(2))
              .put("group_epoch", cursor.getInt(3)).put("group_root_public_key", if (cursor.isNull(4)) "" else cursor.getString(4))
              .put("bound_lan_hint", if (cursor.isNull(5)) JSONObject.NULL else cursor.getString(5))
              .put("created_at", cursor.getLong(6)).put("joined_at", cursor.getLong(7))
          }
          val members = JSONArray()
          db.rawQuery("SELECT group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at FROM group_members WHERE group_id = ? ORDER BY joined_at ASC, identity_id ASC", arrayOf(groupId)).use { cursor ->
            while (cursor.moveToNext()) {
              val identityId = cursor.getString(1)
              if (identityId.equals(owner, true)) continue
              members.put(JSONObject().put("group_id", cursor.getString(0)).put("identity_id", identityId)
                .put("public_key", cursor.getString(2)).put("grant_public_key", if (cursor.isNull(3)) "" else cursor.getString(3))
                .put("enc_public_key", if (cursor.isNull(4)) "" else cursor.getString(4)).put("nickname", cursor.getString(5))
                .put("joined_at", cursor.getLong(6)))
            }
          }
          if (group != null) {
            if (grantPublicKey.isBlank()) {
              grantPublicKey = db.rawQuery("SELECT grant_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, owner)).use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0).trim() else ""
              }
            }
            val chain = if (grantPublicKey.isNotBlank()) JSONObject().put("leaveGrantPub", grantPublicKey).toString() else ""
            db.execSQL("""INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
              VALUES (?, ?, 'left', '', ?, ?, ?, ?, ?)
              ON CONFLICT(group_id, member_id) DO UPDATE SET status = 'left', grant_chain_digest = '',
                grant_chain_json = CASE WHEN excluded.grant_chain_json != '' THEN excluded.grant_chain_json ELSE group_view_records.grant_chain_json END,
                leave_tombstone_fp = excluded.leave_tombstone_fp, event_time = MAX(group_view_records.event_time, excluded.event_time),
                signature = excluded.signature, signer_identity = excluded.signer_identity""".trimIndent(),
              arrayOf<Any?>(groupId, owner, chain, fingerprint, now, signature, owner))
          }
          db.execSQL("INSERT OR REPLACE INTO relation_stubs (stub_hash, relation_type, peer_or_group_id, created_at) VALUES (?, 'group', ?, ?)", arrayOf<Any?>(stubHash, groupId, now))
          db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE group_id = ? AND dismissed_at IS NULL", arrayOf<Any?>(now, groupId))
          db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE group_id = ? AND kind = 'group_join_request' AND acked_at IS NULL", arrayOf<Any?>(now, groupId))
          db.execSQL("DELETE FROM group_members WHERE group_id = ? AND identity_id = ?", arrayOf(groupId, owner))
          db.execSQL("DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE group_id = ?)", arrayOf(groupId))
          db.execSQL("DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE group_id = ?)", arrayOf(groupId))
          db.execSQL("DELETE FROM messages WHERE group_id = ?", arrayOf(groupId))
          db.execSQL("DELETE FROM file_announcements WHERE group_id = ?", arrayOf(groupId))
          db.execSQL("DELETE FROM drafts WHERE draft_key = ?", arrayOf("group:$groupId"))
          db.execSQL("DELETE FROM group_members WHERE group_id = ?", arrayOf(groupId))
          db.execSQL("DELETE FROM conversations WHERE group_id = ? OR conversation_id = ?", arrayOf(groupId, "group:$groupId"))
          db.execSQL("DELETE FROM groups WHERE group_id = ?", arrayOf(groupId))
          result = JSONObject().put("group", group ?: JSONObject.NULL).put("members", members)
            .put("leaveTombstoneFp", fingerprint).put("signature", signature).put("grantPublicKey", grantPublicKey).toString()
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      if (error == null) {
        val appContext = context.applicationContext
        val vault = NativeIdentityKeyVault(appContext)
        listOf("group.init.$leaveGroupId", "group.root.private.$leaveGroupId", "group.grant.private.$leaveGroupId", "group.grant.public.$leaveGroupId").forEach { keyName ->
          runCatching { vault.delete(keyName) }
          runCatching { NativeLegacySecureStoreSecret.delete(appContext, keyName) }
        }
        // The local leave is authoritative and already committed. Fan out the
        // roster change and signed leave control from native using the captured
        // pre-delete snapshot; failures remain best-effort and never roll back
        // the local leave.
        runCatching {
          val snapshot = JSONObject(checkNotNull(result))
          val group = snapshot.optJSONObject("group") ?: return@runCatching
          val members = snapshot.optJSONArray("members") ?: JSONArray()
          val leaveFingerprint = snapshot.optString("leaveTombstoneFp")
          val signature = snapshot.optString("signature")
          val grantPublicKey = snapshot.optString("grantPublicKey")
          val owner = JSONObject(raw).getString("ownerIdentityId").trim().lowercase()
          val groupId = group.optString("group_id").trim().lowercase()
          val memberRows = JSONArray()
          for (index in 0 until members.length()) {
            val member = members.optJSONObject(index) ?: continue
            memberRows.put(JSONObject()
              .put("identityId", member.optString("identity_id"))
              .put("publicKey", member.optString("public_key"))
              .put("grantPublicKey", member.optString("grant_public_key").takeIf(String::isNotBlank) ?: JSONObject.NULL)
              .put("encPublicKey", member.optString("enc_public_key").takeIf(String::isNotBlank) ?: JSONObject.NULL)
              .put("nickname", member.optString("nickname")))
          }
          NativeLanTransportDispatch.sendGroupSync(JSONObject()
            .put("groupId", groupId)
            .put("groupName", group.optString("group_name"))
            .put("groupType", group.optString("group_type"))
            .put("groupEpoch", group.optInt("group_epoch"))
            .put("groupRootPublicKey", group.optString("group_root_public_key"))
            .put("members", memberRows)
            .put("reason", "leave")
            .put("initiatedBy", owner)
            .put("leaveIdentityId", owner)
            .put("createdAt", System.currentTimeMillis())
            .put("boundLanHint", group.opt("bound_lan_hint"))
            .toString()) { sendError ->
            if (sendError != null) android.util.Log.w("NativeGroupLeave", "Roster sync dispatch failed", sendError)
          }
          if (signature.isNotBlank()) {
            val leaveBody = JSONObject()
              .put("groupId", groupId)
              .put("leaveIdentityId", owner)
              .put("leaveTombstoneFp", leaveFingerprint)
              .put("signature", signature)
              .put("grantPublicKey", grantPublicKey)
            for (index in 0 until members.length()) {
              val memberId = members.optJSONObject(index)?.optString("identity_id")?.trim().orEmpty()
              if (memberId.isBlank()) continue
              NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                .put("selfIdentityId", owner)
                .put("peerIdentityId", memberId)
                .put("prefix", "qc:group_leave:")
                .put("body", leaveBody)
                .toString()) { sendError ->
                if (sendError != null) android.util.Log.w("NativeGroupLeave", "Leave notice dispatch failed", sendError)
              }
            }
          }
        }.onFailure { android.util.Log.w("NativeGroupLeave", "Post-leave native dispatch failed", it) }
      }
      if (error == null) NativeChatChanges.signal()
      val completion = if (error == null && compactResult) JSONObject().put("nativeCommitted", true).toString() else result
      main.post { complete(completion, error) }
    }
  }

  fun upsertPendingLanAction(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val id = value.getString("id").trim(); val kind = value.getString("kind").trim()
    val peer = value.getString("peerIdentityId").trim(); val payload = value.getString("payloadJson")
    require(id.isNotBlank() && kind.isNotBlank() && peer.isNotBlank() && payload.isNotBlank())
    val resetCreatedAt = value.optBoolean("resetCreatedAt")
    if (resetCreatedAt) db.beginTransaction()
    try {
      if (resetCreatedAt) db.execSQL("DELETE FROM pending_lan_actions WHERE id = ?", arrayOf(id))
      db.execSQL("""INSERT INTO pending_lan_actions (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
        ON CONFLICT(id) DO UPDATE SET payload_json = excluded.payload_json, created_at = pending_lan_actions.created_at,
        last_attempt_at = excluded.last_attempt_at, acked_at = excluded.acked_at""".trimIndent(),
        arrayOf<Any?>(id, kind, peer, value.optString("groupId").takeUnless { it.isBlank() || it == "null" }, payload, value.getLong("createdAt"), if (value.has("lastAttemptAt") && !value.isNull("lastAttemptAt")) value.getLong("lastAttemptAt") else null, if (value.has("ackedAt") && !value.isNull("ackedAt")) value.getLong("ackedAt") else null))
      if (resetCreatedAt) db.setTransactionSuccessful()
    } finally { if (resetCreatedAt) db.endTransaction() }
  }

  fun completePendingLanAction(context: Context, id: String, now: Long, acknowledge: Boolean, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(id.isNotBlank() && now > 0)
    db.execSQL(
      "UPDATE pending_lan_actions SET last_attempt_at = ?, acked_at = CASE WHEN ? = 1 THEN ? ELSE acked_at END WHERE id = ?",
      arrayOf<Any?>(now, if (acknowledge) 1 else 0, now, id),
    )
  }

  fun claimPendingLanAction(context: Context, id: String, expectedLastAttemptAt: Long?, now: Long, cooldown: Long, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var claimed = false
      val error = runCatching {
        require(id.isNotBlank() && now > 0 && cooldown >= 0)
        val db = database(context.applicationContext)
        val expectedIsNull = expectedLastAttemptAt == null
        val expected = expectedLastAttemptAt ?: 0L
        db.execSQL(
          "UPDATE pending_lan_actions SET last_attempt_at = ? WHERE id = ? AND acked_at IS NULL AND ((? = 1 AND last_attempt_at IS NULL) OR (? = 0 AND last_attempt_at = ?)) AND (last_attempt_at IS NULL OR last_attempt_at <= ?)",
          arrayOf<Any?>(now, id, if (expectedIsNull) 1 else 0, if (expectedIsNull) 1 else 0, expected, now - cooldown),
        )
        claimed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
      }.exceptionOrNull()
      if (error == null && claimed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(claimed, error) }
    }
  }

  /** Select routable due control actions from native discovery and claim them atomically. */
  fun claimRoutablePendingLanActions(
    context: Context,
    ownerIdentityId: String,
    now: Long,
    cooldown: Long,
    friendTtl: Long,
    groupJoinTtl: Long,
    discoveryWindow: Long,
    inboundWindow: Long,
    excludedIdsJson: String,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      val result = JSONArray()
      val error = runCatching {
        val owner = ownerIdentityId.trim()
        require(owner.isNotBlank() && now > 0 && cooldown >= 0 && friendTtl > 0 && groupJoinTtl > 0)
        val excludedIds = runCatching { JSONArray(excludedIdsJson) }.getOrElse { JSONArray() }
          .let { rows -> (0 until rows.length()).mapNotNull { rows.optString(it).trim().takeIf(String::isNotBlank) }.toSet() }
        val livePeers = JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, discoveryWindow, inboundWindow))
        val endpoints = (0 until livePeers.length()).associate { index ->
          val peer = livePeers.getJSONObject(index)
          peer.optString("identityId").trim().lowercase() to peer
        }
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
          require(activeOwner == owner) { "Pending action owner is not the active identity" }
          val activePublicKey = db.rawQuery("SELECT public_key FROM identities WHERE identity_id = ? AND status = 'active' LIMIT 1", arrayOf(owner))
            .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
          require(activePublicKey.isNotBlank()) { "Active identity key is unavailable" }
          val installationId = db.rawQuery("SELECT installation_id FROM app_instance LIMIT 1", null)
            .use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
          require(installationId.isNotBlank()) { "App installation id is unavailable" }
          db.rawQuery(
            "SELECT id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at FROM pending_lan_actions " +
              "WHERE acked_at IS NULL AND (last_attempt_at IS NULL OR last_attempt_at <= ?) " +
              "AND (kind != 'friend_request' OR created_at >= ?) AND (kind != 'group_join_request' OR created_at >= ?) " +
              "ORDER BY created_at ASC LIMIT 512",
            arrayOf((now - cooldown).toString(), (now - friendTtl).toString(), (now - groupJoinTtl).toString()),
          ).use { cursor ->
            while (cursor.moveToNext() && result.length() < 256) {
              val id = cursor.getString(0)
              if (id in excludedIds) continue
              val kind = cursor.getString(1)
              val peerId = cursor.getString(2).trim()
              val prefix = when (kind) {
                "friend_request" -> "qc:friend_request:"
                "friend_accept" -> "qc:friend_accept:"
                "friend_reject" -> "qc:friend_reject:"
                "friend_delete" -> "qc:friend_delete:"
                "group_join_request" -> "qc:group_join_request:"
                else -> continue
              }
              val payloadJson = cursor.getString(4)
              val body = runCatching { JSONObject(payloadJson) }.getOrNull() ?: continue
              val payloadOwner = body.optString("identityId").trim()
              val payloadPublicKey = body.optString("publicKey").trim()
              val belongsToOwner = if (payloadOwner.isNotBlank()) {
                payloadOwner == owner && (payloadPublicKey.isBlank() || payloadPublicKey.equals(activePublicKey, ignoreCase = true))
              } else {
                kind == "group_join_request" && payloadPublicKey.equals(activePublicKey, ignoreCase = true)
              }
              if (!belongsToOwner) {
                Log.w("NativePendingLan", "skip kind=$kind: action owner does not match active identity")
                continue
              }
              val live = endpoints[peerId.lowercase()]
              val liveHost = live?.optString("host")?.trim().orEmpty()
              val livePort = live?.optInt("port", 0) ?: 0
              val storedHost = body.optString("peerHost").trim()
              val storedPort = body.optInt("peerPort", 0)
              val host = liveHost.takeIf { it.isNotBlank() } ?: storedHost.takeIf { it.isNotBlank() }
              val port = livePort.takeIf { it in 1..65535 } ?: storedPort.takeIf { it in 1..65535 }
              val online = NativeDiscoverySnapshot.isPeerRecentlyLive(peerId, now, discoveryWindow, inboundWindow)
              if (!online && (host == null || port == null)) {
                Log.d("NativePendingLan", "waiting kind=$kind: peer route unavailable")
                continue
              }
              db.execSQL(
                "UPDATE pending_lan_actions SET last_attempt_at = ? WHERE id = ? AND acked_at IS NULL AND (last_attempt_at IS NULL OR last_attempt_at <= ?)",
                arrayOf<Any?>(now, id, now - cooldown),
              )
              val claimed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
              if (!claimed) continue
              result.put(JSONObject().put("id", id).put("kind", kind).put("peerIdentityId", peerId)
                .put("groupId", if (cursor.isNull(3)) JSONObject.NULL else cursor.getString(3))
                .put("payloadJson", payloadJson).put("createdAt", cursor.getLong(5))
                .put("lastAttemptAt", if (cursor.isNull(6)) JSONObject.NULL else cursor.getLong(6))
                .put("installationId", installationId)
                .put("prefix", prefix).put("host", host ?: JSONObject.NULL).put("port", port ?: JSONObject.NULL)
                .put("claimedAt", now))
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && result.length() > 0) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(if (error == null) result.toString() else null, error) }
    }
  }

  /** Claim a set of due control actions in one SQLite transaction and bridge call. */
  fun claimPendingLanActions(context: Context, raw: String, now: Long, cooldown: Long, complete: (List<String>, Throwable?) -> Unit) {
    worker.execute {
      val claimed = mutableListOf<String>()
      val error = runCatching {
        require(now > 0 && cooldown >= 0)
        val rows = org.json.JSONArray(raw)
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            val id = row.getString("id").trim()
            if (id.isBlank()) continue
            val hasAttempt = row.has("lastAttemptAt") && !row.isNull("lastAttemptAt")
            val expected = if (hasAttempt) row.getLong("lastAttemptAt") else 0L
            db.execSQL(
              "UPDATE pending_lan_actions SET last_attempt_at = ? WHERE id = ? AND acked_at IS NULL AND ((? = 1 AND last_attempt_at IS NULL) OR (? = 0 AND last_attempt_at = ?)) AND (last_attempt_at IS NULL OR last_attempt_at <= ?)",
              arrayOf<Any?>(now, id, if (hasAttempt) 0 else 1, if (hasAttempt) 0 else 1, expected, now - cooldown),
            )
            val didClaim = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (didClaim) claimed += id
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && claimed.isNotEmpty()) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(claimed, error) }
    }
  }

  /** Apply send outcomes for a batch of claimed control actions with one commit. */
  fun completePendingLanActions(context: Context, raw: String, now: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(now > 0)
    val rows = org.json.JSONArray(raw)
    db.beginTransaction()
    try {
      for (index in 0 until rows.length()) {
        val row = rows.getJSONObject(index)
        val id = row.getString("id").trim()
        if (id.isBlank()) continue
        db.execSQL(
          "UPDATE pending_lan_actions SET last_attempt_at = ?, acked_at = CASE WHEN ? = 1 THEN ? ELSE acked_at END WHERE id = ? AND last_attempt_at = ? AND acked_at IS NULL",
          arrayOf<Any?>(now, if (row.optBoolean("acknowledge")) 1 else 0, now, id, now),
        )
      }
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun ackPendingLanAction(context: Context, id: String, now: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(id.isNotBlank())
    db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE id = ?", arrayOf<Any?>(now, id))
  }

  fun ackPendingLanByKindPeer(context: Context, kind: String, peerIdentityId: String, now: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(kind.isNotBlank() && peerIdentityId.isNotBlank())
    db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE kind = ? AND peer_identity_id = ? AND acked_at IS NULL", arrayOf<Any?>(now, kind, peerIdentityId))
  }

  fun expirePendingGroupJoinRequests(context: Context, groupId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank())
    db.delete("pending_lan_actions", "kind = ? AND group_id = ? AND acked_at IS NULL", arrayOf("group_join_request", groupId))
  }

  fun ackPendingGroupJoinRequests(context: Context, groupId: String, now: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank())
    db.execSQL("UPDATE pending_lan_actions SET acked_at = ? WHERE kind = 'group_join_request' AND group_id = ? AND acked_at IS NULL", arrayOf<Any?>(now, groupId))
  }

  fun deletePendingGroupJoinRequestsExcept(context: Context, groupId: String, actionId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(groupId.isNotBlank() && actionId.isNotBlank())
    db.delete("pending_lan_actions", "kind = ? AND group_id = ? AND id != ?", arrayOf("group_join_request", groupId, actionId))
  }

  fun upsertActivityNotice(context: Context, raw: String, resurrect: Boolean, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw); val id = value.getString("id").trim(); val kind = value.getString("kind"); val tab = value.getString("tab")
    require(id.isNotBlank() && kind in listOf("friend_incoming", "friend_accepted", "group_join_incoming", "group_joined") && tab in listOf("contacts", "groups"))
    val peer = value.optString("peerIdentityId").takeUnless { it == "null" || it.isBlank() }
    val group = value.optString("groupId").takeUnless { it == "null" || it.isBlank() }
    if (!resurrect) {
      db.execSQL("INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL) ON CONFLICT(id) DO NOTHING", arrayOf<Any?>(id, kind, tab, value.getString("title"), value.getString("body"), peer, group, value.getLong("createdAt")))
    } else {
      db.execSQL("INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL) ON CONFLICT(id) DO UPDATE SET title = excluded.title, body = excluded.body, peer_identity_id = excluded.peer_identity_id, group_id = excluded.group_id, created_at = excluded.created_at, dismissed_at = NULL", arrayOf<Any?>(id, kind, tab, value.getString("title"), value.getString("body"), peer, group, value.getLong("createdAt")))
    }
  }

  /** Build all actionable join-request notices from the committed roster in one native write transaction. */
  fun syncGroupJoinIncomingNotices(context: Context, groupId: String, now: Long, complete: (Int, Throwable?) -> Unit) {
    worker.execute {
      var written = 0
      val error = runCatching {
        require(groupId.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val groupName = db.rawQuery("SELECT group_name FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
            if (it.moveToFirst()) it.getString(0).orEmpty() else groupId.take(8)
          }
          db.rawQuery("SELECT requester_identity_id, nickname FROM group_join_requests WHERE group_id = ? ORDER BY created_at ASC", arrayOf(groupId)).use { cursor ->
            while (cursor.moveToNext()) {
              val requesterId = cursor.getString(0).orEmpty()
              val nickname = cursor.getString(1).orEmpty()
              if (requesterId.isBlank()) continue
              val title = "$nickname wants to join “$groupName”"
              val id = "group_join_incoming:$groupId:$requesterId"
              db.execSQL(
                "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, 'group_join_incoming', 'groups', ?, 'Open Members to approve or deny.', ?, ?, ?, NULL) " +
                  "ON CONFLICT(id) DO UPDATE SET title = excluded.title, body = excluded.body, peer_identity_id = excluded.peer_identity_id, group_id = excluded.group_id, created_at = excluded.created_at, dismissed_at = NULL",
                arrayOf<Any?>(id, title, requesterId, groupId, now),
              )
              written += 1
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (error == null && written > 0) NativeChatChanges.signal()
      main.post { complete(written, error) }
    }
  }

  /** Resolve the current local contact label and persist its notice atomically. */
  fun syncFriendActivityNotice(context: Context, kind: String, peerIdentityId: String, now: Long, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(kind in listOf("friend_incoming", "friend_accepted") && peerIdentityId.isNotBlank())
    db.beginTransaction()
    try {
      val nickname = db.rawQuery("SELECT nickname, remark FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peerIdentityId)).use { cursor ->
        if (!cursor.moveToFirst()) peerIdentityId.take(8)
        else cursor.getString(1)?.trim()?.takeIf { it.isNotEmpty() }
          ?: cursor.getString(0)?.trim()?.takeIf { it.isNotEmpty() }
          ?: peerIdentityId.take(8)
      }
      val title = if (kind == "friend_incoming") "$nickname wants to be friends"
        else "$nickname accepted your friend request"
      val body = if (kind == "friend_incoming") "Accept or reject in Contacts." else "Tap to start chatting."
      db.execSQL(
        "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, ?, 'contacts', ?, ?, ?, NULL, ?, NULL) " +
          "ON CONFLICT(id) DO UPDATE SET title = excluded.title, body = excluded.body, peer_identity_id = excluded.peer_identity_id, created_at = excluded.created_at, dismissed_at = NULL",
        arrayOf<Any?>("$kind:$peerIdentityId", kind, title, body, peerIdentityId, now),
      )
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Persist the one-shot notice from the committed group join instance. */
  fun recordGroupJoinedActivityNotice(context: Context, groupId: String, now: Long, complete: (Long, Throwable?) -> Unit) {
    worker.execute {
      var joinedAt = now
      val error = runCatching {
        require(groupId.isNotBlank())
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          val groupName = db.rawQuery("SELECT group_name, joined_at FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use { cursor ->
            if (cursor.moveToFirst()) {
              joinedAt = if (cursor.isNull(1)) now else cursor.getLong(1)
              cursor.getString(0).orEmpty()
            } else groupId.take(8)
          }
          val instanceKey = "$groupId:$joinedAt"
          db.execSQL(
            "INSERT INTO activity_notices (id, kind, tab, title, body, peer_identity_id, group_id, created_at, dismissed_at) VALUES (?, 'group_joined', 'groups', ?, 'Tap to open the group chat.', NULL, ?, ?, NULL) ON CONFLICT(id) DO NOTHING",
            arrayOf<Any?>("group_joined:$instanceKey", "You joined “$groupName”", groupId, now),
          )
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }; database = null; identity = null
      }
      if (error == null) NativeChatChanges.signal()
      main.post { complete(joinedAt, error) }
    }
  }

  fun dismissActivityNotice(context: Context, id: String, groupId: String?, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(id.isNotBlank() || !groupId.isNullOrBlank())
    if (!groupId.isNullOrBlank()) db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE group_id = ? AND dismissed_at IS NULL", arrayOf<Any?>(System.currentTimeMillis(), groupId))
    else db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE id = ?", arrayOf<Any?>(System.currentTimeMillis(), id))
  }

  fun dismissActivityNoticeAndGetSnapshot(
    context: Context,
    id: String,
    groupId: String? = null,
    expectedOwnerId: String? = null,
    complete: (String?, Throwable?) -> Unit,
  ) {
    worker.execute {
      val appContext = context.applicationContext
      val db = database(appContext)
      val result = runCatching {
        require(id.isNotBlank() || !groupId.isNullOrBlank())
        db.beginTransaction()
        try {
          expectedOwnerId?.let { requireActiveOwner(db, it, "dismiss activity notice") }
          if (!groupId.isNullOrBlank()) {
            db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE group_id = ? AND dismissed_at IS NULL", arrayOf<Any?>(System.currentTimeMillis(), groupId))
          } else {
            db.execSQL("UPDATE activity_notices SET dismissed_at = ? WHERE id = ? AND dismissed_at IS NULL", arrayOf<Any?>(System.currentTimeMillis(), id))
          }
          val snapshot = NativeActivityNoticeRepository.snapshot(db, includeNotices = false)
          db.setTransactionSuccessful()
          snapshot
        } finally { db.endTransaction() }
      }
      val error = result.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) {
        runCatching { database?.close() }
        database = null
        identity = null
      }
      if (error == null) NativeChatChanges.signal()
      main.post { complete(result.getOrNull(), error) }
    }
  }

  /** Atomically commit an authenticated inbound message and its conversation preview/unread delta. */
  fun persistInboundChatMessage(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var inserted = false
      val error = runCatching {
        val value = JSONObject(raw)
        val message = value.getJSONObject("message")
        val conversation = value.getJSONObject("conversation")
        val messageId = message.getString("messageId").trim()
        val conversationId = conversation.getString("conversationId").trim()
        val kind = conversation.getString("kind")
        require(messageId.isNotBlank() && conversationId.isNotBlank() && kind in listOf("p2p", "group"))
        val ownerIdentityId = value.optString("ownerIdentityId").trim()
        require(ownerIdentityId.isNotBlank()) { "Inbound message owner is required" }
        val messageType = message.getString("messageType")
        val inboundFile = if (messageType == "file") runCatching {
          val plaintext = message.optString("plaintext")
          if (!plaintext.startsWith("{\"v\":1")) null else JSONObject(plaintext).takeIf {
            it.optInt("v") == 1 && it.optString("fileId").isNotBlank() && it.optString("fileName").isNotBlank()
          }
        }.getOrNull() else null
        val messageLayout = message.optJSONObject("layoutMeta") ?: inboundFile?.let { descriptor ->
          val width = descriptor.optInt("w", 0)
          val height = descriptor.optInt("h", 0)
          if (width > 0 && height > 0) JSONObject().put("v", 1).put("w", width).put("ih", height) else null
        }
        val filePreview = if (messageType == "file") {
          val mime = inboundFile?.optString("mime", "application/octet-stream").orEmpty()
          val name = inboundFile?.optString("fileName")?.takeIf { it.isNotBlank() } ?: "File"
          val lower = name.lowercase()
          val label = when {
            mime.startsWith("image/") || lower.matches(Regex(".*\\.(jpe?g|png|gif|webp|heic|bmp)$")) -> "Photo"
            mime.startsWith("video/") || lower.matches(Regex(".*\\.(mp4|mov|m4v|webm|mkv)$")) -> "Video"
            mime.startsWith("audio/") || lower.matches(Regex(".*\\.(mp3|m4a|aac|wav|ogg|flac)$")) -> "Audio"
            mime == "application/pdf" || lower.endsWith(".pdf") -> "PDF"
            mime.contains("zip") || mime.contains("compressed") || lower.matches(Regex(".*\\.(zip|rar|7z|tar|gz)$")) -> "Archive"
            mime.startsWith("text/") || lower.matches(Regex(".*\\.(txt|md|csv|json|log)$")) -> "Text"
            else -> "File"
          }
          "$label · $name"
        } else null
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          requireActiveOwner(db, ownerIdentityId, "committing an inbound message")
          val unreadIncrement = if (NativeChatSessionStore.isConversationForegroundActive(ownerIdentityId, conversationId)) 0 else 1
          val layout = messageLayout?.toString()
          db.execSQL("INSERT OR IGNORE INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)", arrayOf<Any?>(messageId, conversationId, message.optString("groupId").takeUnless { it == "null" || it.isBlank() }, message.opt("groupEpoch")?.takeUnless { it == JSONObject.NULL }, message.getString("orderId"), message.getString("messageType"), message.getString("messageFrom"), message.optString("messageTo").takeUnless { it == "null" || it.isBlank() }, message.getString("senderIdentityId"), message.getString("senderInstallationId"), message.optString("plaintext"), message.optString("ciphertext"), message.getLong("createdAt"), message.getString("deliveryStatus"), layout))
          inserted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
          if (inserted) {
            db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = excluded.group_id, kind = excluded.kind, updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count + excluded.unread_count", arrayOf<Any?>(conversationId, conversation.optString("peerIdentityId").takeUnless { it == "null" || it.isBlank() }, conversation.optString("groupId").takeUnless { it == "null" || it.isBlank() }, kind, conversation.getLong("updatedAt"), if (messageType == "file") filePreview else conversation.optString("lastMessagePreview").takeUnless { it == "null" }, unreadIncrement))
            val member = conversation.optJSONObject("inboundGroupMember")
            if (member != null) {
              val groupId = member.optString("groupId").trim()
              val memberId = member.optString("identityId").trim()
              val publicKey = member.optString("publicKey").trim()
              val nickname = member.optString("nickname").trim().ifBlank { memberId.take(8) }
              if (kind == "group" && groupId.isNotBlank() && groupId == message.optString("groupId") &&
                memberId == message.optString("senderIdentityId") && nickname.length <= 80) {
                db.execSQL(
                  "INSERT OR IGNORE INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at) VALUES (?, ?, ?, '', '', ?, ?)",
                  arrayOf<Any?>(groupId, memberId, publicKey, nickname, member.optLong("joinedAt", System.currentTimeMillis())),
                )
              }
            }
            if (inboundFile != null) {
              val file = inboundFile
              val fileId = file.optString("fileId").trim()
              val fileName = file.optString("fileName").trim()
              val fileSize = file.optLong("fileSize", 0L).coerceAtLeast(0L)
              val fileHash = file.optString("fileHash").trim()
              val mime = file.optString("mime", "application/octet-stream").trim().ifBlank { "application/octet-stream" }
              val validFile = fileId.isNotBlank() && fileName.isNotBlank()
              if (validFile) {
                val groupId = message.optString("groupId").takeUnless { it == "null" || it.isBlank() }
                val senderId = message.getString("senderIdentityId").trim()
                val now = System.currentTimeMillis()
                db.execSQL(
                  "INSERT OR IGNORE INTO file_transfers (file_id, message_id, file_name, file_size, file_hash, mime, local_uri, bytes_transferred, status, direction, peer_identity_id, group_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, NULL, 0, 'descriptor_sent', 'incoming', ?, ?, ?, ?)",
                  arrayOf<Any?>(fileId, messageId, fileName, fileSize, fileHash, mime, senderId, groupId, now, now),
                )
              }
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null) {
        // This method is reached only after the inbox has authenticated and
        // opened the payload. Keep liveness state with the native commit
        // instead of making RN issue a second transport-state bridge call.
        runCatching {
          val message = JSONObject(raw).getJSONObject("message")
          NativeDiscoverySnapshot.recordPeerTraffic(
            message.getString("senderIdentityId"),
            message.optLong("createdAt", System.currentTimeMillis()),
          )
        }
        runCatching {
          val value = JSONObject(raw)
          val message = value.getJSONObject("message")
          val messageId = message.getString("messageId").trim()
          val senderId = message.getString("senderIdentityId").trim()
          val ownerId = value.optString("ownerIdentityId").trim()
          if (messageId.isNotBlank() && senderId.isNotBlank() && ownerId.isNotBlank()) {
            val db = database(context.applicationContext)
            val activeOwner = db.rawQuery(
              "SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null,
            ).use { if (it.moveToFirst()) it.getString(0).orEmpty() else "" }
            val stored = db.rawQuery(
              "SELECT ciphertext, sender_identity_id, group_id, message_type, is_outgoing FROM messages WHERE message_id = ? LIMIT 1",
              arrayOf(messageId),
            ).use { cursor ->
              if (!cursor.moveToFirst()) null else arrayOf(
                if (cursor.isNull(0)) "" else cursor.getString(0),
                cursor.getString(1).orEmpty(),
                if (cursor.isNull(2)) "" else cursor.getString(2),
                cursor.getString(3).orEmpty(),
                cursor.getInt(4).toString(),
              )
            }
            if (activeOwner == ownerId && stored != null && stored[1] == senderId && stored[4] == "0" && stored[0].isNotBlank()) {
              val isFile = stored[3] == "file"
              val hasIncomingTransfer = !isFile || db.rawQuery(
                "SELECT 1 FROM file_transfers WHERE message_id = ? AND direction = 'incoming' LIMIT 1",
                arrayOf(messageId),
              ).use { it.moveToFirst() }
              if (isFile && hasIncomingTransfer && NativeLanTransportDispatch.hasChatFilePuller()) {
                // The durable row is the queue payload source; no descriptor or
                // routing directory has to return to JS on Android.
                NativeChatSessionStore.recoverPendingChatFilePullJobs(context.applicationContext, ownerId)
              }
              if (hasIncomingTransfer) {
                val ackType = when {
                  isFile -> "descriptor_received"
                  stored[2].isNotBlank() -> "received"
                  else -> "delivered"
                }
                NativeLanTransportDispatch.sendMessageReceipt(ownerId, messageId, ackType, senderId) { receiptError ->
                  if (receiptError != null) Log.w("NativeInbox", "Could not send message receipt", receiptError)
                }
              }
            }
          }
        }
      }
      if (error == null && inserted) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(inserted, error) }
    }
  }

  fun persistVerifiedInboundAck(context: Context, raw: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var inserted = false
      val error = runCatching {
        val value = JSONObject(raw)
        val messageId = value.getString("messageId").trim(); val self = value.getString("selfIdentityId").trim()
        val recipient = value.getString("recipientIdentityId").trim(); val ackId = value.getString("ackId").trim()
        val ackType = value.getString("ackType"); val ackTo = value.getString("ackTo").trim()
        val status = value.getString("deliveryStatus"); val group = value.getBoolean("group")
        val createdAt = value.getLong("createdAt")
        require(messageId.isNotBlank() && self.isNotBlank() && recipient.isNotBlank() && ackId.isNotBlank() && ackTo == self)
        require(ackType in listOf("descriptor_received", "delivered", "received"))
        require(status in listOf("descriptor_received", "delivered", "received"))
        require((ackType == "descriptor_received" && status == "descriptor_received") || (ackType != "descriptor_received" && status == if (group) "received" else "delivered"))
        val db = database(context.applicationContext)
        db.beginTransaction()
        try {
          // rawQuery binds selectionArgs as text. Cast flags explicitly when
          // comparing expression results, which have no column affinity.
          val messageOk = db.rawQuery("SELECT 1 FROM messages WHERE message_id = ? AND is_outgoing = 1 AND sender_identity_id = ? AND (group_id IS NOT NULL) = CAST(? AS INTEGER) AND (CAST(? AS INTEGER) = 1 OR message_to = ?) LIMIT 1", arrayOf(messageId, self, if (group) "1" else "0", if (group) "1" else "0", recipient)).use { it.moveToFirst() }
          val deliveryExists = db.rawQuery("SELECT 1 FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { it.moveToFirst() }
          val duplicate = db.rawQuery("SELECT 1 FROM message_acks WHERE ack_id = ? LIMIT 1", arrayOf(ackId)).use { it.moveToFirst() }
          if (messageOk && deliveryExists && !duplicate) {
            val now = System.currentTimeMillis()
            val nextAt = if (status == "descriptor_received") now + 30_000L else null
            db.execSQL("UPDATE message_deliveries SET status = ?, last_attempt_at = ?, next_attempt_at = ?, attempt_count = attempt_count + CASE WHEN ? IN ('sent','pending') THEN 1 ELSE 0 END WHERE message_id = ? AND recipient_identity_id = ? AND (? <> 'descriptor_received' OR status NOT IN ('received','delivered','rejected'))", arrayOf<Any?>(status, now, nextAt, status, messageId, recipient, status))
            if (!group && ackType == "delivered") db.execSQL("UPDATE messages SET delivery_status = 'delivered' WHERE message_id = ? AND is_outgoing = 1 AND sender_identity_id = ?", arrayOf(messageId, self))
            db.execSQL("INSERT OR IGNORE INTO message_acks (ack_id, target_message_id, ack_type, ack_from, ack_to, created_at) VALUES (?, ?, ?, ?, ?, ?)", arrayOf(ackId, messageId, ackType, recipient, self, createdAt))
            inserted = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (group) {
              refreshGroupDeliveryStatus(db, messageId)
              refreshGroupReceivedCount(db, messageId)
            }
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
      }.exceptionOrNull()
      if (error == null && inserted) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(inserted, error) }
    }
  }

  /** Validate the wire ACK against local message/delivery/key state and commit it atomically. */
  fun processInboundAck(context: Context, raw: String, selfIdentityId: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var committed = false
      val error = runCatching {
        val ack = JSONObject(raw)
        val traceId = ack.optString("targetMessageId").take(8)
        fun ignored(reason: String) {
          Log.w("NativeInboundAck", "ACK ignored reason=$reason message=$traceId")
        }
        val signature = ack.optString("ackSignature").trim()
        val type = ack.optString("ackType")
        if (signature.isBlank() || type !in listOf("descriptor_received", "delivered", "received")) { ignored("invalid-type-or-signature"); return@runCatching }
        val version = if (ack.has("ackVersion")) ack.getInt("ackVersion") else 1
        if (version !in listOf(1, 2, 3)) { ignored("unsupported-version"); return@runCatching }

        val db = database(context.applicationContext)
        var messageId: String
        var recipient: String
        var ackId: String
        var createdAt: Long
        val digest: String
        if (version == 3) {
          val token = ack.optString("receiptToken").trim().lowercase()
          if (!token.matches(Regex("^[0-9a-f]{64}$"))) return@runCatching
          val receipt = db.rawQuery("SELECT message_id, recipient_identity_id FROM message_deliveries WHERE receipt_token = ? LIMIT 1", arrayOf(token)).use {
            if (!it.moveToFirst()) null else it.getString(0) to it.getString(1)
          } ?: run {
            Log.w("NativeInboundAck", "ACK ignored: receipt token has no matching delivery")
            return@runCatching
          }
          messageId = receipt.first
          recipient = receipt.second
          ackId = NativeMessageCrypto.sha256("qc-ack-record-v3|$token|$type")
          createdAt = System.currentTimeMillis()
          digest = "qc-ack-v3|$token|$type"
        } else {
          messageId = ack.optString("targetMessageId").trim()
          recipient = ack.optString("ackFrom").trim()
          val ackTo = ack.optString("ackTo").trim()
          ackId = ack.optString("ackId").trim()
          if (messageId.isBlank() || recipient.isBlank() || ackId.isBlank() || ackTo != selfIdentityId || !ack.has("createdAt")) { ignored("invalid-fields-or-owner"); return@runCatching }
          createdAt = ack.getLong("createdAt")
          if (version == 2) {
            digest = listOf("qc-ack-v2", ackId, messageId, type, recipient, ackTo, createdAt.toString()).joinToString("|")
          } else {
            if (type != "delivered") return@runCatching
            digest = "$ackId|$messageId|delivered|$createdAt"
          }
        }

        val message = db.rawQuery("SELECT sender_identity_id, message_to, group_id, message_type, is_outgoing FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use {
          if (!it.moveToFirst()) null else arrayOf(
            it.getString(0), if (it.isNull(1)) null else it.getString(1),
            if (it.isNull(2)) null else it.getString(2), it.getString(3), it.getInt(4).toString()
          )
        } ?: run { ignored("message-missing"); return@runCatching }
        val group = message[2] != null
        if (message[4] != "1" || message[0] != selfIdentityId || (!group && message[1] != recipient)) { ignored("message-owner-or-recipient"); return@runCatching }
        if (version == 1 && (group || type != "delivered")) return@runCatching
        val expectedType = if (group) "received" else "delivered"
        if ((version == 2 || version == 3) && type != expectedType && !(message[3] == "file" && type == "descriptor_received")) return@runCatching
        if (type == "descriptor_received" && message[3] != "file") return@runCatching
        val hasDelivery = db.rawQuery("SELECT 1 FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1", arrayOf(messageId, recipient)).use { it.moveToFirst() }
        if (!hasDelivery) { ignored("delivery-missing"); return@runCatching }

        // Some imported group memberships have an empty public key even
        // though the verified contact already holds it. Require membership
        // and bind the fallback key to the same identity before accepting it.
        val groupReceiptKeyQuery = "SELECT COALESCE(NULLIF(TRIM(m.public_key), ''), " +
          "(SELECT NULLIF(TRIM(c.public_key), '') FROM contacts c WHERE c.identity_id = m.identity_id LIMIT 1)) " +
          "FROM group_members m WHERE m.group_id = ? AND m.identity_id = ? LIMIT 1"
        val publicKey = db.rawQuery(
          if (group) groupReceiptKeyQuery
          else "SELECT public_key FROM contacts WHERE identity_id = ? LIMIT 1",
          if (group) arrayOf(message[2], recipient) else arrayOf(recipient)
        ).use { if (!it.moveToFirst() || it.isNull(0)) null else it.getString(0).trim() }
        if (publicKey.isNullOrBlank()) {
          Log.w("NativeInboundAck", "ACK ignored: receipt signer key unavailable group=$group")
          return@runCatching
        }
        val identity = MessageDigest.getInstance("SHA-256").digest(publicKey.toByteArray(Charsets.UTF_8))
          .take(16).joinToString("") { "%02x".format(it.toInt() and 255) }
        if (identity != recipient || !NativeMessageCrypto.verify(digest, signature, publicKey)) {
          Log.w("NativeInboundAck", "ACK ignored: signer identity or signature mismatch group=$group")
          return@runCatching
        }

        db.beginTransaction()
        try {
          val bindingStillValid = db.rawQuery(
            "SELECT 1 FROM messages WHERE message_id = ? AND sender_identity_id = ? AND is_outgoing = 1 AND (group_id IS NOT NULL) = CAST(? AS INTEGER) AND (CAST(? AS INTEGER) = 1 OR message_to = ?) LIMIT 1",
            arrayOf(messageId, selfIdentityId, if (group) "1" else "0", if (group) "1" else "0", recipient)
          ).use { it.moveToFirst() }
          val deliveryStillExists = db.rawQuery(
            "SELECT 1 FROM message_deliveries WHERE message_id = ? AND recipient_identity_id = ? LIMIT 1",
            arrayOf(messageId, recipient)
          ).use { it.moveToFirst() }
          val keyStillMatches = db.rawQuery(
            if (group) groupReceiptKeyQuery
            else "SELECT public_key FROM contacts WHERE identity_id = ? LIMIT 1",
            if (group) arrayOf(message[2], recipient) else arrayOf(recipient)
          ).use { cursor ->
            cursor.moveToFirst() && !cursor.isNull(0) && cursor.getString(0).trim() == publicKey
          }
          if (!bindingStillValid || !deliveryStillExists || !keyStillMatches || !NativeMessageCrypto.verify(digest, signature, publicKey)) {
            ignored("transaction-binding"); return@runCatching
          }
          val duplicate = db.rawQuery("SELECT 1 FROM message_acks WHERE ack_id = ? LIMIT 1", arrayOf(ackId)).use { it.moveToFirst() }
          if (!duplicate) {
            val status = if (type == "descriptor_received") "descriptor_received" else if (group) "received" else "delivered"
            val now = System.currentTimeMillis()
            db.execSQL(
              "UPDATE message_deliveries SET status = ?, last_attempt_at = ?, next_attempt_at = ?, attempt_count = attempt_count + CASE WHEN status IN ('sent','pending') THEN 1 ELSE 0 END WHERE message_id = ? AND recipient_identity_id = ? AND (? <> 'descriptor_received' OR status NOT IN ('received','delivered','rejected'))",
              arrayOf<Any?>(status, now, if (status == "descriptor_received") now + 30_000L else null, messageId, recipient, status)
            )
            if (group) refreshGroupDeliveryStatus(db, messageId)
            if (!group && type == "delivered") {
              db.execSQL("UPDATE messages SET delivery_status = 'delivered' WHERE message_id = ? AND is_outgoing = 1 AND sender_identity_id = ?", arrayOf(messageId, selfIdentityId))
            }
            db.execSQL("INSERT OR IGNORE INTO message_acks (ack_id, target_message_id, ack_type, ack_from, ack_to, created_at) VALUES (?, ?, ?, ?, ?, ?)", arrayOf(ackId, messageId, type, recipient, selfIdentityId, createdAt))
            committed = db.rawQuery("SELECT changes()", null).use { it.moveToFirst() && it.getInt(0) > 0 }
            if (group) refreshGroupReceivedCount(db, messageId)
          }
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (committed) Log.i("NativeInboundAck", "ACK committed message=$traceId type=$type")
      }.exceptionOrNull()
      if (error == null && committed) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(committed, error) }
    }
  }

  /** Persist an already encrypted/signed P2P text row and its retry record atomically. */
  fun persistOutgoingP2pText(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val conversation = value.getString("conversationId").trim()
    val self = value.getString("selfIdentityId").trim()
    val peer = value.getString("peerIdentityId").trim()
    val selfInstallation = value.getString("selfInstallationId").trim()
    val orderId = value.getString("orderId")
    val plaintext = value.getString("plaintext")
    val ciphertext = value.getString("ciphertext")
    val preview = value.getString("preview")
    val receiptToken = value.getString("receiptToken")
    val createdAt = value.getLong("createdAt")
    require(messageId.isNotBlank() && self.isNotBlank() && peer.isNotBlank() && self != peer && selfInstallation.isNotBlank())
    require(conversation == "p2p:${listOf(self, peer).sorted().joinToString(":")}")
    require(orderId.isNotBlank() && plaintext.isNotEmpty() && ciphertext.isNotEmpty() && receiptToken.isNotBlank())
    val accepted = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? AND status = 'accepted' LIMIT 1", arrayOf(peer)).use { it.moveToFirst() }
    require(accepted) { "Formal P2P messages require an accepted contact" }
    val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }
    require(!blocked) { "This person is blocked" }

    db.beginTransaction()
    try {
      db.execSQL(
        "INSERT OR IGNORE INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, NULL, NULL, ?, 'text', ?, ?, ?, ?, ?, ?, ?, 'pending', 1, NULL)",
        arrayOf(messageId, conversation, orderId, self, peer, self, selfInstallation, plaintext, ciphertext, createdAt),
      )
      db.execSQL(
        "INSERT INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 0, NULL, ?, ?) ON CONFLICT(message_id, recipient_identity_id) DO UPDATE SET status = CASE WHEN message_deliveries.status IN ('received','delivered','rejected') THEN message_deliveries.status WHEN message_deliveries.status = 'descriptor_received' THEN message_deliveries.status ELSE 'pending' END, reason_code = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.reason_code ELSE NULL END, attempt_count = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.attempt_count ELSE 0 END, last_attempt_at = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.last_attempt_at ELSE NULL END, next_attempt_at = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.next_attempt_at ELSE NULL END, backfill = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.backfill ELSE 0 END, sealed_ciphertext = COALESCE(message_deliveries.sealed_ciphertext, excluded.sealed_ciphertext), receipt_token = COALESCE(message_deliveries.receipt_token, excluded.receipt_token)",
        arrayOf(messageId, peer, receiptToken, createdAt),
      )
      db.execSQL(
        "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, NULL, 'p2p', ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = NULL, kind = 'p2p', updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count",
        arrayOf(conversation, peer, createdAt, preview),
      )
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  /** Native Android composer command: resolve identity/contact, seal/sign, persist, and start a live send. */
  fun sendP2pTextFromNativeSession(context: Context, conversationId: String, plaintext: String, replyToJson: String?, complete: (String?, Throwable?) -> Unit) {
    sendP2pTextFromNativeSessionForOwner(context, null, conversationId, plaintext, replyToJson, complete)
  }

  fun sendP2pTextFromNativeSessionForOwner(context: Context, expectedOwnerIdentityId: String?, conversationId: String, plaintext: String, replyToJson: String?, complete: (String?, Throwable?) -> Unit, requestedMessageId: String? = null) {
    worker.execute {
      var messageId: String? = null
      val error = runCatching {
        require(conversationId.startsWith("p2p:") && plaintext.isNotBlank())
        val body = encodeNativeReplyText(plaintext, replyToJson)
        val parts = conversationId.removePrefix("p2p:").split(":")
        require(parts.size == 2 && parts.all { it.isNotBlank() }) { "Invalid P2P conversation" }
        val db = database(context.applicationContext)
        val now = System.currentTimeMillis()
        val self = db.rawQuery("SELECT i.identity_id FROM settings s JOIN identities i ON i.identity_id = s.value AND i.status = 'active' WHERE s.key = 'activeIdentityId' LIMIT 1", null).use {
          require(it.moveToFirst()) { "Active identity unavailable" }; it.getString(0).trim()
        }
        NativeOwnerFence.requireExpectedOwner(expectedOwnerIdentityId, self)
        val peer = parts.firstOrNull { it != self } ?: self
        require(parts.contains(self)) { "Conversation does not belong to the active identity" }
        if (peer == self) {
          val id = requestedMessageId?.also { require(it.matches(Regex("[0-9a-f]{32}"))) }
            ?: ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
          val installation = db.rawQuery("SELECT installation_id FROM app_instance LIMIT 1", null).use {
            require(it.moveToFirst()); it.getString(0).trim()
          }
          val order = nextP2pOrderId(db, conversationId, now, self, id)
          db.beginTransaction()
          try {
            val active = db.rawQuery("SELECT value FROM settings WHERE key='activeIdentityId' LIMIT 1", null).use {
              if (it.moveToFirst()) it.getString(0).trim() else ""
            }
            NativeOwnerFence.requireExpectedOwner(self, active)
            db.execSQL("INSERT INTO messages (message_id,conversation_id,group_id,group_epoch,order_id,message_type,message_from,message_to,sender_identity_id,sender_installation_id,plaintext,ciphertext,created_at,delivery_status,is_outgoing,layout_meta) VALUES (?,?,NULL,NULL,?,'text',?,?,?,?,?,?,?,'delivered',1,NULL)",
              arrayOf<Any?>(id, conversationId, order, self, self, self, installation, body, "local:$id", now))
            val preview = if (body.startsWith("qc:chat_reply:")) runCatching { JSONObject(body.removePrefix("qc:chat_reply:")).optString("text", body) }.getOrDefault(body) else body
            db.execSQL("INSERT INTO conversations (conversation_id,peer_identity_id,group_id,kind,updated_at,last_message_preview,unread_count) VALUES (?,?,NULL,'p2p',?,?,0) ON CONFLICT(conversation_id) DO UPDATE SET updated_at=excluded.updated_at,last_message_preview=excluded.last_message_preview",
              arrayOf<Any?>(conversationId, self, now, preview))
            db.setTransactionSuccessful()
          } finally { db.endTransaction() }
          messageId = id
          return@runCatching id
        }
        val selfInstallation = db.rawQuery("SELECT installation_id FROM app_instance LIMIT 1", null).use {
          require(it.moveToFirst()) { "App installation identity unavailable" }; it.getString(0).trim()
        }
        val contact = db.rawQuery(
          "SELECT status, public_key, enc_public_key FROM contacts WHERE identity_id = ? LIMIT 1",
          arrayOf(peer),
        ).use { cursor ->
          require(cursor.moveToFirst() && cursor.getString(0) == "accepted") { "Formal P2P messages require an accepted contact" }
          Triple(cursor.getString(0), cursor.getString(1).orEmpty().trim().lowercase(), if (cursor.isNull(2)) "" else cursor.getString(2).trim().lowercase())
        }
        require(selfInstallation.isNotBlank()) { "App installation identity unavailable" }
        val blocked = db.rawQuery(
          "SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1",
          arrayOf(self, peer),
        ).use { it.moveToFirst() }
        require(!blocked) { "This person is blocked. Unblock them before sending messages." }

        val id = requestedMessageId?.also { require(it.matches(Regex("[0-9a-f]{32}"))) }
          ?: ByteArray(16).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val orderId = nextP2pOrderId(db, conversationId, now, self, id)
        val sealed = NativeLanTransportDispatch.prepareP2pText(
          JSONObject()
            .put("selfIdentityId", self)
            .put("peerIdentityId", peer)
            .put("conversationId", conversationId)
            .put("messageId", id)
            .put("orderId", orderId)
            .put("senderInstallationId", selfInstallation)
            .put("createdAt", now)
            .put("plaintext", body)
            .put("peerEncPublicKey", contact.third)
            .toString(),
        ) ?: throw IllegalStateException("Native P2P text sender is unavailable")
        val prepared = JSONObject(sealed)
        val ciphertext = prepared.getString("ciphertext")
        val protocolVersion = prepared.getInt("protocolVersion")
        val payload = prepared.getJSONObject("payload").toString()
        val receiptToken = MessageDigest.getInstance("SHA-256")
          .digest("qc-receipt-v3|$ciphertext".toByteArray(Charsets.UTF_8))
          .joinToString("") { "%02x".format(it.toInt() and 255) }
        val preview = if (body.startsWith("qc:chat_reply:")) {
          runCatching { JSONObject(body.removePrefix("qc:chat_reply:")).optString("text", body) }.getOrDefault(body)
        } else body
        val livePeer = if (!LanWifiNetwork.isLanWifiAvailable(context)) null else runCatching {
          val rows = org.json.JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L))
          (0 until rows.length()).asSequence().map { rows.getJSONObject(it) }.firstOrNull { row ->
            row.optString("identityId").equals(peer, ignoreCase = true) ||
              contact.second.isNotBlank() && row.optString("publicKey").equals(contact.second, ignoreCase = true)
          }
        }.getOrNull()
        val immediateAttempt = if (livePeer == null) 0 else 1
        val nextAttemptAt: Long? = if (livePeer == null) null else now + 4_000L

        db.beginTransaction()
        try {
          if (!expectedOwnerIdentityId.isNullOrBlank()) {
            val transactionOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
            NativeOwnerFence.requireExpectedOwner(expectedOwnerIdentityId, transactionOwner)
          }
          val stillAccepted = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? AND status = 'accepted' LIMIT 1", arrayOf(peer)).use { it.moveToFirst() }
          val becameBlocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }
          require(stillAccepted && !becameBlocked) { "Contact state changed before sending" }
          db.execSQL(
            "INSERT INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, NULL, NULL, ?, 'text', ?, ?, ?, ?, ?, ?, ?, 'pending', 1, NULL)",
            arrayOf(id, conversationId, orderId, self, peer, self, selfInstallation, body, ciphertext, now),
          )
          db.execSQL(
            "INSERT INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, ?, ?, ?, 0, NULL, ?, ?)",
            arrayOf<Any?>(id, peer, immediateAttempt, if (immediateAttempt == 0) null else now, nextAttemptAt, receiptToken, now),
          )
          db.execSQL(
            "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, NULL, 'p2p', ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = NULL, kind = 'p2p', updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count",
            arrayOf(conversationId, peer, now, preview),
          )
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        messageId = id

        if (livePeer != null) {
          val host = livePeer.optString("host").trim()
          val port = livePeer.optInt("port")
          NativeLanTransportDispatch.sendP2pMessage(peer, host, port, payload) { sendError ->
            if (sendError == null) {
              commitP2pSendSuccess(context.applicationContext, id, peer, 1, System.currentTimeMillis()) { _, _ -> }
            } else {
              NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
              NativeChatChanges.signal()
            }
          }
        }
        // Keep protocolVersion referenced while making the input validation explicit.
        require(protocolVersion in 1..2)
        id
      }.exceptionOrNull()
      if (error == null) {
        NativeChatChanges.signal(conversationId, messageId)
        NativeChatOutboxScheduler.requestImmediateFlush(context) { }
      }
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(messageId, error) }
    }
  }

  /** Seal an outgoing P2P file descriptor with the same native ratchet owner as text sends. */
  fun sealP2pFileDescriptorFromNativeSession(context: Context, conversationId: String, messageId: String, orderId: String, createdAt: Long, plaintext: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      var result: String? = null
      val error = runCatching {
        require(conversationId.startsWith("p2p:") && messageId.isNotBlank() && orderId.isNotBlank() && createdAt > 0 && plaintext.isNotBlank())
        val parts = conversationId.removePrefix("p2p:").split(":")
        require(parts.size == 2 && parts.all { it.isNotBlank() }) { "Invalid P2P conversation" }
        val db = database(context.applicationContext)
        val self = db.rawQuery("SELECT i.identity_id FROM settings s JOIN identities i ON i.identity_id = s.value AND i.status = 'active' WHERE s.key = 'activeIdentityId' LIMIT 1", null).use {
          require(it.moveToFirst()) { "Active identity unavailable" }; it.getString(0).trim()
        }
        val peer = parts.firstOrNull { it != self } ?: throw IllegalArgumentException("Conversation peer is invalid")
        require(parts.contains(self)) { "Conversation does not belong to the active identity" }
        val target = db.rawQuery("SELECT status, enc_public_key FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { cursor ->
          require(cursor.moveToFirst() && cursor.getString(0) == "accepted") { "Formal P2P messages require an accepted contact" }
          cursor.getString(1).orEmpty().trim().lowercase()
        }
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }
        require(!blocked) { "This person is blocked" }
        val installation = db.rawQuery("SELECT installation_id FROM app_instance LIMIT 1", null).use {
          require(it.moveToFirst()) { "App installation identity unavailable" }; it.getString(0).trim()
        }
        val sealed = NativeLanTransportDispatch.prepareP2pText(
          JSONObject().put("selfIdentityId", self).put("peerIdentityId", peer).put("conversationId", conversationId)
            .put("messageId", messageId).put("orderId", orderId).put("senderInstallationId", installation)
            .put("createdAt", createdAt).put("plaintext", plaintext).put("peerEncPublicKey", target).toString(),
        ) ?: throw IllegalStateException("Native P2P descriptor sealer is unavailable")
        val prepared = JSONObject(sealed)
        result = JSONObject().put("ciphertext", prepared.getString("ciphertext")).put("protocolVersion", prepared.getInt("protocolVersion")).toString()
      }.exceptionOrNull()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(result, error) }
    }
  }

  /** Native Android composer command: commit group text and fan it out without RN orchestration. */
  fun sendGroupTextFromNativeSession(context: Context, conversationId: String, plaintext: String, replyToJson: String?, complete: (String?, Throwable?) -> Unit) {
    sendGroupTextFromNativeSessionForOwner(context, null, conversationId, plaintext, replyToJson, complete)
  }

  fun sendGroupTextFromNativeSessionForOwner(context: Context, expectedOwnerIdentityId: String?, conversationId: String, plaintext: String, replyToJson: String?, complete: (String?, Throwable?) -> Unit, requestedMessageId: String? = null) {
    worker.execute {
      var messageId: String? = null
      var stage = "validate"
      val error = runCatching {
        require(conversationId.startsWith("group:") && plaintext.isNotBlank()) { "Invalid group conversation" }
        val body = encodeNativeReplyText(plaintext, replyToJson)
        val groupId = conversationId.removePrefix("group:").trim()
        require(groupId.isNotBlank()) { "Invalid group conversation" }
        stage = "open-database"
        val db = database(context.applicationContext)
        val now = System.currentTimeMillis()
        stage = "resolve-active-identity"
        val self = db.rawQuery("SELECT i.identity_id FROM settings s JOIN identities i ON i.identity_id = s.value AND i.status = 'active' WHERE s.key = 'activeIdentityId' LIMIT 1", null).use {
          require(it.moveToFirst()) { "Active identity unavailable" }; it.getString(0).trim()
        }
        NativeOwnerFence.requireExpectedOwner(expectedOwnerIdentityId, self)
        stage = "resolve-installation"
        val installAndIp = db.rawQuery("SELECT installation_id, current_ip FROM app_instance LIMIT 1", null).use {
          require(it.moveToFirst()) { "App installation identity unavailable" }
          Pair(it.getString(0).trim(), if (it.isNull(1)) "" else it.getString(1).trim())
        }
        require(installAndIp.first.isNotBlank()) { "App installation identity unavailable" }
        stage = "resolve-group"
        val epochAndMembers = db.rawQuery("SELECT group_epoch FROM groups WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
          require(it.moveToFirst()) { "Group is unavailable" }; it.getInt(0)
        }
        require(epochAndMembers > 0) { "Group epoch is invalid" }
        val isMember = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(groupId, self)).use { it.moveToFirst() }
        require(isMember) { "Not a group member" }
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'group' AND target_id = ? LIMIT 1", arrayOf(self, groupId)).use { it.moveToFirst() }
        require(!blocked) { "This group is blocked" }

        val recipients = mutableListOf<Pair<String, String>>()
        db.rawQuery("SELECT identity_id, public_key FROM group_members WHERE group_id = ? AND identity_id != ?", arrayOf(groupId, self)).use { cursor ->
          while (cursor.moveToNext()) recipients += cursor.getString(0).trim() to (if (cursor.isNull(1)) "" else cursor.getString(1).trim().lowercase())
        }
        val channelOnline = groupChannelOnline(db, context, groupId)
        val liveRows = if (!channelOnline) JSONArray() else runCatching { JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L)) }.getOrElse { JSONArray() }
        val liveByRecipient = linkedMapOf<String, JSONObject>()
        recipients.forEach { (recipient, publicKey) ->
          for (index in 0 until liveRows.length()) {
            val row = liveRows.getJSONObject(index)
            if (row.optString("identityId").equals(recipient, true) || publicKey.isNotBlank() && row.optString("publicKey").equals(publicKey, true)) {
              val host = row.optString("host").trim(); val port = row.optInt("port")
              if (host.isNotBlank() && port in 1..65535) { liveByRecipient[recipient] = row; break }
            }
          }
        }
        val id = requestedMessageId?.also { require(it.matches(Regex("[0-9a-f]{32}"))) }
          ?: ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
        val sequence = nativeGroupTextSequence.incrementAndGet() % 100_000_000L
        val nodeId = runCatching {
          val parts = installAndIp.second.split('.').map { it.toInt() }
          if (parts.size != 4 || parts.any { it !in 0..255 }) "0000"
          else {
            val host = ((parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]) and 0xff
            host.toString(16).padStart(2, '0')
          }
        }.getOrDefault("0000")
        val orderId = nextGroupOrderId(db, groupId, epochAndMembers, now, nodeId, sequence)
        val preview = if (body.startsWith("qc:chat_reply:")) runCatching {
          JSONObject(body.removePrefix("qc:chat_reply:")).optString("text", body)
        }.getOrDefault(body) else body
        stage = "persist-local-message"
        db.beginTransaction()
        try {
          if (!expectedOwnerIdentityId.isNullOrBlank()) {
            val transactionOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
            NativeOwnerFence.requireExpectedOwner(expectedOwnerIdentityId, transactionOwner)
          }
          val stillMember = db.rawQuery("SELECT 1 FROM groups WHERE group_id = ? AND group_epoch = ? AND EXISTS (SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ?)", arrayOf(groupId, epochAndMembers.toString(), groupId, self)).use { it.moveToFirst() }
          val becameBlocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'group' AND target_id = ? LIMIT 1", arrayOf(self, groupId)).use { it.moveToFirst() }
          require(stillMember && !becameBlocked) { "Group state changed before sending" }
          db.execSQL("INSERT INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, ?, ?, ?, 'text', ?, NULL, ?, ?, ?, ?, ?, ?, 1, NULL)", arrayOf<Any?>(id, conversationId, groupId, epochAndMembers, orderId, self, self, installAndIp.first, body, "gpeer:pending:$id", now, if (channelOnline) "sent" else "pending"))
          recipients.forEach { (recipient, _) ->
            val live = liveByRecipient.containsKey(recipient)
            val ready = live && NativeLanTransportDispatch.hasGroupPeerSession(self, recipient, groupId)
            db.execSQL("INSERT INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, ?, ?, ?, 0, NULL, NULL, ?)", arrayOf<Any?>(id, recipient, if (ready) 1 else 0, if (ready) now else null, if (ready) now + 30_000L else null, now))
          }
          if (recipients.isEmpty() && channelOnline) refreshGroupDeliveryStatus(db, id)
          db.execSQL("INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, NULL, ?, 'group', ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = NULL, group_id = excluded.group_id, kind = 'group', updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count", arrayOf(conversationId, groupId, now, preview))
          db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        messageId = id
        stage = "queue-fanout"
        if (liveByRecipient.isNotEmpty()) fanOutNativeGroupText(context.applicationContext, id, groupId, epochAndMembers, self, installAndIp.first, orderId, body, now, recipients, liveByRecipient)
        id
      }.exceptionOrNull()
      if (error != null) android.util.Log.e("LLCHAT_SEND", "group text failed stage=$stage conv=${conversationId.take(10)} error=${error.javaClass.simpleName}: ${error.message}", error)
      else android.util.Log.i("LLCHAT_SEND", "group text committed conv=${conversationId.take(10)} message=${messageId?.take(8)}")
      if (error == null) {
        NativeChatChanges.signal(conversationId, messageId)
        // Wake the outbox even when the peer was online before enqueueing.
        NativeChatOutboxScheduler.requestImmediateFlush(context) { }
      }
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(messageId, error) }
    }
  }

  private fun fanOutNativeGroupText(context: Context, messageId: String, groupId: String, epoch: Int, self: String, installation: String, orderId: String, plaintext: String, createdAt: Long, recipients: List<Pair<String, String>>, livePeers: Map<String, JSONObject>, messageType: String = "text") {
    groupTextFanout.execute {
      recipients.forEach { (peer, _) ->
        val endpoint = livePeers[peer] ?: return@forEach
        if (!NativeLanTransportDispatch.hasGroupPeerSession(self, peer, groupId)) {
          NativeGroupPeerHelloDispatch.request(self, peer, groupId)
          return@forEach
        }
        val raw = JSONObject().put("selfIdentityId", self).put("peerIdentityId", peer).put("groupId", groupId)
          .put("messageId", messageId).put("plaintext", plaintext).put("groupEpoch", epoch).put("createdAt", createdAt)
          .put("orderId", orderId).put("messageType", messageType).put("messageFrom", self)
          .put("senderInstallationId", installation).put("conversationId", "group:$groupId").put("sealedCiphertext", JSONObject.NULL).toString()
        val prepared = runCatching { NativeLanTransportDispatch.prepareGroupDeliveryEnvelope(raw)?.let(::JSONObject) }.getOrNull()
        if (prepared == null) {
          android.util.Log.w("LLCHAT_SEND", "Group envelope unavailable; leaving delivery queued for retry")
          worker.execute {
            runCatching {
              database(context).execSQL("UPDATE message_deliveries SET next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status IN ('pending','paused')",
                arrayOf<Any>(System.currentTimeMillis() + 4_000L, messageId, peer))
            }
          }
          return@forEach
        }
        val wire = prepared.optString("wire").takeIf { it.isNotBlank() } ?: return@forEach
        val payload = prepared.optJSONObject("payload")?.toString() ?: return@forEach
        worker.execute {
          val persisted = runCatching {
            val db = database(context)
            val token = MessageDigest.getInstance("SHA-256").digest("qc-receipt-v3|$wire".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
            db.execSQL("UPDATE message_deliveries SET sealed_ciphertext = ?, receipt_token = ? WHERE message_id = ? AND recipient_identity_id = ? AND status NOT IN ('received','delivered','rejected','descriptor_received')", arrayOf(wire, token, messageId, peer))
          }.isSuccess
          if (!persisted) return@execute
          NativeLanTransportDispatch.sendP2pMessage(peer, endpoint.optString("host"), endpoint.optInt("port"), payload) { sendError ->
            if (sendError == null) {
              commitGroupDeliverySendSuccess(context, messageId, peer, System.currentTimeMillis()) { _, _ -> }
            } else {
              NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
              worker.execute {
                runCatching { database(context).execSQL("UPDATE message_deliveries SET status = 'pending', next_attempt_at = ?, last_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status NOT IN ('received','delivered','rejected','descriptor_received')", arrayOf<Any?>(System.currentTimeMillis() + 4_000L, System.currentTimeMillis(), messageId, peer)) }
                NativeChatChanges.signal()
              }
            }
          }
        }
      }
    }
  }

  /** Dispatch an already persisted P2P file descriptor using the native live-peer snapshot and signer. */
  fun dispatchP2pFileFromNativeSession(context: Context, messageId: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var queued = false
      val error = runCatching {
        require(messageId.isNotBlank())
        val db = database(context.applicationContext)
        val self = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
          require(it.moveToFirst()) { "Active identity unavailable" }; it.getString(0).trim()
        }
        val message = db.rawQuery("SELECT conversation_id, message_to, order_id, message_from, sender_identity_id, sender_installation_id, ciphertext, created_at, message_type, is_outgoing FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use { cursor ->
          require(cursor.moveToFirst() && cursor.getInt(9) == 1 && cursor.getString(8) == "file") { "Outgoing P2P file is unavailable" }
          require(cursor.getString(4) == self && cursor.getString(3) == self) { "File message is not owned by the active identity" }
          arrayOf(cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(5), cursor.getString(6), cursor.getLong(7).toString())
        }
        val conversation = message[0].orEmpty(); val peer = message[1].orEmpty().trim(); val orderId = message[2].orEmpty()
        val installation = message[3].orEmpty().trim(); val ciphertext = message[4].orEmpty(); val createdAt = message[5]?.toLongOrNull() ?: 0L
        require(conversation == "p2p:${listOf(self, peer).sorted().joinToString(":")}" && peer.isNotBlank() && orderId.isNotBlank() && installation.isNotBlank() && ciphertext.isNotBlank() && createdAt > 0)
        val contact = db.rawQuery("SELECT public_key, status FROM contacts WHERE identity_id = ? LIMIT 1", arrayOf(peer)).use { cursor ->
          require(cursor.moveToFirst() && cursor.getString(1) == "accepted") { "Formal P2P messages require an accepted contact" }
          cursor.getString(0).orEmpty().trim().lowercase()
        }
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }
        require(!blocked) { "This person is blocked" }
        val fileReady = db.rawQuery("SELECT 1 FROM file_transfers WHERE message_id = ? AND peer_identity_id = ? AND direction = 'outgoing' AND local_uri IS NOT NULL LIMIT 1", arrayOf(messageId, peer)).use { it.moveToFirst() }
        require(fileReady) { "Outgoing P2P file is not ready for delivery" }
        val now = System.currentTimeMillis()
        val candidates = if (LanWifiNetwork.isLanWifiAvailable(context)) JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L)) else JSONArray()
        val endpoint = (0 until candidates.length()).asSequence().map { candidates.getJSONObject(it) }.firstOrNull { row ->
          row.optString("identityId").equals(peer, true) || contact.isNotBlank() && row.optString("publicKey").equals(contact, true)
        }?.takeIf { it.optString("host").isNotBlank() && it.optInt("port") in 1..65535 }
        if (endpoint != null) {
          val protocolVersion = if (ciphertext.startsWith("{")) 2 else 1
          val raw = JSONObject().put("selfIdentityId", self).put("peerIdentityId", peer).put("conversationId", conversation)
            .put("messageId", messageId).put("orderId", orderId).put("messageType", "file").put("messageFrom", self)
            .put("senderInstallationId", installation).put("createdAt", createdAt).put("ciphertext", ciphertext)
            .put("protocolVersion", protocolVersion).toString()
          val payload = NativeLanTransportDispatch.prepareP2pDeliveryEnvelope(raw)?.let(::JSONObject)?.toString()
            ?: throw IllegalStateException("Native P2P file envelope signer is unavailable")
          val db = database(context.applicationContext)
          val token = MessageDigest.getInstance("SHA-256").digest("qc-receipt-v3|$ciphertext".toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
          db.execSQL("UPDATE message_deliveries SET sealed_ciphertext = COALESCE(sealed_ciphertext, ?), receipt_token = COALESCE(receipt_token, ?), attempt_count = MAX(attempt_count, 1), last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status NOT IN ('received','delivered','rejected','descriptor_received')", arrayOf<Any?>(ciphertext, token, now, now + 30_000L, messageId, peer))
          NativeLanTransportDispatch.sendP2pMessage(peer, endpoint.optString("host"), endpoint.optInt("port"), payload) { sendError ->
            if (sendError == null) {
              commitP2pSendSuccess(context.applicationContext, messageId, peer, 1, System.currentTimeMillis()) { _, _ -> }
            } else {
              NativeDiscoverySnapshot.markPeerDead(peer, System.currentTimeMillis() + 60_000L)
              worker.execute {
                runCatching { database(context.applicationContext).execSQL("UPDATE message_deliveries SET status = 'pending', next_attempt_at = ?, last_attempt_at = ? WHERE message_id = ? AND recipient_identity_id = ? AND status NOT IN ('received','delivered','rejected','descriptor_received')", arrayOf<Any?>(System.currentTimeMillis() + 4_000L, System.currentTimeMillis(), messageId, peer)) }
                NativeChatChanges.signal()
              }
            }
          }
        }
        queued = true
      }.exceptionOrNull()
      if (error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(queued, error) }
    }
  }

  /** Queue the immediate native QUIC fan-out after an outgoing group file is fully persisted and announced. */
  fun dispatchGroupFileFromNativeSession(context: Context, messageId: String, complete: (Boolean, Throwable?) -> Unit) {
    worker.execute {
      var queued = false
      val now = System.currentTimeMillis()
      val error = runCatching {
        require(messageId.isNotBlank())
        val db = database(context.applicationContext)
        val self = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
          require(it.moveToFirst()) { "Active identity unavailable" }; it.getString(0).trim()
        }
        val message = db.rawQuery("SELECT group_id, group_epoch, order_id, message_from, sender_identity_id, sender_installation_id, plaintext, created_at, message_type, is_outgoing FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use { cursor ->
          require(cursor.moveToFirst() && cursor.getInt(9) == 1 && cursor.getString(8) == "file") { "Outgoing group file is unavailable" }
          require(cursor.getString(4) == self && cursor.getString(3) == self) { "File message is not owned by the active identity" }
          arrayOf(cursor.getString(0), cursor.getInt(1).toString(), cursor.getString(2), cursor.getString(5), cursor.getString(6), cursor.getLong(7).toString())
        }
        val group = message[0]?.trim().orEmpty(); val epoch = message[1]?.toIntOrNull() ?: 0
        val orderId = message[2]?.trim().orEmpty(); val installation = message[3]?.trim().orEmpty()
        val plaintext = message[4].orEmpty(); val createdAt = message[5]?.toLongOrNull() ?: 0L
        require(group.isNotBlank() && epoch > 0 && orderId.isNotBlank() && installation.isNotBlank() && plaintext.isNotBlank())
        val transferReady = db.rawQuery("SELECT 1 FROM file_transfers WHERE message_id = ? AND direction = 'outgoing' AND group_id = ? AND local_uri IS NOT NULL AND status IN ('descriptor_pending','completed') LIMIT 1", arrayOf(messageId, group)).use { it.moveToFirst() }
        require(transferReady) { "Outgoing group file is not ready for delivery" }
        val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'group' AND target_id = ? LIMIT 1", arrayOf(self, group)).use { it.moveToFirst() }
        require(!blocked) { "This group is blocked" }
        val recipients = mutableListOf<Pair<String, String>>()
        db.rawQuery("SELECT identity_id, public_key FROM group_members WHERE group_id = ? AND identity_id != ?", arrayOf(group, self)).use { cursor ->
          while (cursor.moveToNext()) recipients += cursor.getString(0).trim() to (if (cursor.isNull(1)) "" else cursor.getString(1).trim().lowercase())
        }
        val liveRows = if (groupChannelOnline(db, context, group)) JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, 5_000L, 8_000L)) else JSONArray()
        val live = linkedMapOf<String, JSONObject>()
        recipients.forEach { (recipient, publicKey) ->
          for (index in 0 until liveRows.length()) {
            val endpoint = liveRows.getJSONObject(index)
            if (endpoint.optString("identityId").equals(recipient, true) || publicKey.isNotBlank() && endpoint.optString("publicKey").equals(publicKey, true)) {
              if (endpoint.optString("host").isNotBlank() && endpoint.optInt("port") in 1..65535) { live[recipient] = endpoint; break }
            }
          }
        }
        if (live.isNotEmpty()) {
          db.beginTransaction()
          try {
            db.execSQL("UPDATE message_deliveries SET attempt_count = MAX(attempt_count, 1), last_attempt_at = ?, next_attempt_at = ? WHERE message_id = ? AND recipient_identity_id IN (${live.keys.joinToString(",") { "?" }}) AND status NOT IN ('received','delivered','rejected','descriptor_received')", arrayOf<Any?>(now, now + 30_000L, messageId, *live.keys.toTypedArray()))
            db.setTransactionSuccessful()
          } finally { db.endTransaction() }
          fanOutNativeGroupText(context.applicationContext, messageId, group, epoch, self, installation, orderId, plaintext, createdAt, recipients, live, "file")
        }
        queued = true
      }.exceptionOrNull()
      if (error == null) NativeChatChanges.signal()
      if (error is android.database.sqlite.SQLiteException) { runCatching { database?.close() }; database = null; identity = null }
      main.post { complete(queued, error) }
    }
  }

  /** Atomically persist a group text, its per-member outbox rows and conversation preview. */
  fun persistOutgoingGroupText(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val conversation = value.getString("conversationId").trim()
    val self = value.getString("selfIdentityId").trim()
    val group = value.getString("groupId").trim()
    val epoch = value.getInt("groupEpoch")
    val installation = value.getString("selfInstallationId").trim()
    val orderId = value.getString("orderId").trim()
    val plaintext = value.getString("plaintext")
    val ciphertext = value.getString("ciphertext")
    val preview = value.getString("preview")
    val createdAt = value.getLong("createdAt")
    val accepted = value.optBoolean("accepted", false)
    require(messageId.isNotBlank() && group.isNotBlank() && self.isNotBlank() && installation.isNotBlank())
    require(conversation == "group:$group" && epoch > 0 && orderId.isNotBlank() && plaintext.isNotEmpty() && ciphertext.isNotEmpty())
    val validGroup = db.rawQuery("SELECT 1 FROM groups WHERE group_id = ? AND group_epoch = ? LIMIT 1", arrayOf(group, epoch.toString())).use { it.moveToFirst() }
    require(validGroup) { "Group is unavailable or its epoch changed" }
    val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(group, self)).use { it.moveToFirst() }
    require(member) { "Not a group member" }
    val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'group' AND target_id = ? LIMIT 1", arrayOf(self, group)).use { it.moveToFirst() }
    require(!blocked) { "This group is blocked" }

    db.beginTransaction()
    try {
      db.execSQL(
        "INSERT OR IGNORE INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, ?, ?, ?, 'text', ?, NULL, ?, ?, ?, ?, ?, ?, 1, NULL)",
        arrayOf(messageId, conversation, group, epoch, orderId, self, self, installation, plaintext, ciphertext, createdAt, if (accepted) "delivered" else "pending")
      )
      db.rawQuery("SELECT identity_id FROM group_members WHERE group_id = ? AND identity_id != ?", arrayOf(group, self)).use { cursor ->
        while (cursor.moveToNext()) {
          val recipient = cursor.getString(0)
          db.execSQL("INSERT OR IGNORE INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 0, NULL, NULL, ?)", arrayOf(messageId, recipient, createdAt))
        }
      }
      db.execSQL(
        "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, NULL, ?, 'group', ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = NULL, group_id = excluded.group_id, kind = 'group', updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count",
        arrayOf(conversation, group, createdAt, preview)
      )
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Atomically persist a prepared P2P file descriptor and its transfer/outbox rows. */
  fun persistOutgoingChatFileDraft(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val message = value.getJSONObject("message")
    val file = value.getJSONObject("transfer")
    val messageId = message.getString("messageId").trim()
    val fileId = file.getString("fileId").trim()
    val conversation = message.getString("conversationId").trim()
    val self = message.getString("senderIdentityId").trim()
    val installation = message.getString("senderInstallationId").trim()
    val group = message.optString("groupId").takeUnless { it.isBlank() || it == "null" }
    val peer = message.optString("messageTo").takeUnless { it.isBlank() || it == "null" }
    val epoch = if (message.isNull("groupEpoch")) null else message.optInt("groupEpoch")
    val orderId = message.getString("orderId").trim()
    val plaintext = message.getString("plaintext")
    val preview = value.getString("preview")
    val createdAt = message.getLong("createdAt")
    require(messageId.isNotBlank() && fileId.isNotBlank() && conversation.isNotBlank() && self.isNotBlank() && installation.isNotBlank())
    require(message.getString("messageType") == "file" && message.optBoolean("isOutgoing") && orderId.isNotBlank())
    require(message.optString("ciphertext").isEmpty() && plaintext.isNotBlank())
    require(file.getString("messageId") == messageId && file.getString("direction") == "outgoing")
    val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
    require(activeOwner == self) { "Active identity changed before the attachment draft was committed" }
    require(file.getLong("fileSize") >= 0L && file.getString("fileHash").matches(Regex("[0-9a-fA-F]{64}")))
    require(file.getString("status") == "descriptor_pending" && file.optLong("bytesTransferred") == 0L)
    if (group == null) {
      require(peer != null && self != peer && conversation == "p2p:${listOf(self, peer).sorted().joinToString(":")}")
      val accepted = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? AND status = 'accepted' LIMIT 1", arrayOf(peer)).use { it.moveToFirst() }
      require(accepted) { "Formal P2P messages require an accepted contact" }
      val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }
      require(!blocked) { "This person is blocked" }
    } else {
      require(peer == null && conversation == "group:$group" && epoch != null && epoch > 0)
      val validGroup = db.rawQuery("SELECT 1 FROM groups WHERE group_id = ? AND group_epoch = ? LIMIT 1", arrayOf(group, epoch.toString())).use { it.moveToFirst() }
      require(validGroup) { "Group is unavailable or its epoch changed" }
      val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(group, self)).use { it.moveToFirst() }
      require(member) { "Not a group member" }
      val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'group' AND target_id = ? LIMIT 1", arrayOf(self, group)).use { it.moveToFirst() }
      require(!blocked) { "This group is blocked" }
    }
    db.beginTransaction()
    try {
      db.execSQL(
        "INSERT INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, ?, ?, ?, 'file', ?, ?, ?, ?, ?, '', ?, 'pending', 1, ?)",
        arrayOf<Any?>(messageId, conversation, group, epoch, orderId, self, peer, self, installation, plaintext, createdAt, message.optString("layoutMeta").takeIf { it.isNotBlank() && it != "null" }),
      )
      db.execSQL(
        "INSERT INTO file_transfers (file_id, message_id, file_name, file_size, file_hash, mime, local_uri, bytes_transferred, status, direction, peer_identity_id, group_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, NULL, 0, 'descriptor_pending', 'outgoing', ?, ?, ?, ?)",
        arrayOf<Any?>(fileId, messageId, file.getString("fileName"), file.getLong("fileSize"), file.getString("fileHash"), file.optString("mime", "application/octet-stream"), peer, group, createdAt, createdAt),
      )
      db.execSQL(
        "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, ?, ?, ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview",
        arrayOf<Any?>(conversation, peer, group, if (group == null) "p2p" else "group", createdAt, preview),
      )
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
    NativeChatChanges.signal(conversation, messageId)
  }

  fun recoverInterruptedOutgoingChatFileDrafts(context: Context, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    recoverInterruptedOutgoingChatFileDrafts(db)
  }

  fun failOutgoingChatFileDraft(context: Context, messageId: String, fileId: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(messageId.isNotBlank() && fileId.isNotBlank())
    db.beginTransaction()
    try {
      db.execSQL("UPDATE messages SET delivery_status = 'failed' WHERE message_id = ? AND is_outgoing = 1 AND message_type = 'file' AND ciphertext = '' AND delivery_status IN ('pending','delivering')", arrayOf(messageId))
      db.execSQL("UPDATE file_transfers SET status = 'failed', updated_at = ? WHERE file_id = ? AND message_id = ? AND direction = 'outgoing' AND local_uri IS NULL AND status = 'descriptor_pending'", arrayOf<Any?>(System.currentTimeMillis(), fileId, messageId))
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  fun persistOutgoingP2pFile(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val fileId = value.getString("fileId").trim()
    val conversation = value.getString("conversationId").trim()
    val self = value.getString("selfIdentityId").trim()
    val peer = value.getString("peerIdentityId").trim()
    val installation = value.getString("selfInstallationId").trim()
    val orderId = value.getString("orderId").trim()
    val plaintext = value.getString("plaintext")
    val ciphertext = value.getString("ciphertext")
    val preview = value.getString("preview")
    val receiptToken = value.getString("receiptToken").trim()
    val createdAt = value.getLong("createdAt")
    val deliveryStatus = value.optString("deliveryStatus", "pending")
    require(messageId.isNotBlank() && fileId.isNotBlank() && self.isNotBlank() && peer.isNotBlank() && self != peer && installation.isNotBlank())
    require(conversation == "p2p:${listOf(self, peer).sorted().joinToString(":")}")
    require(orderId.isNotBlank() && plaintext.isNotEmpty() && ciphertext.isNotEmpty() && receiptToken.isNotBlank())
    require(deliveryStatus in listOf("pending", "delivering"))
    val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
    require(activeOwner == self) { "Active identity changed before the attachment was finalized" }
    val accepted = db.rawQuery("SELECT 1 FROM contacts WHERE identity_id = ? AND status = 'accepted' LIMIT 1", arrayOf(peer)).use { it.moveToFirst() }
    require(accepted) { "Formal P2P messages require an accepted contact" }
    val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'peer' AND target_id = ? LIMIT 1", arrayOf(self, peer)).use { it.moveToFirst() }
    require(!blocked) { "This person is blocked" }
    val file = value.getJSONObject("transfer")
    require(file.getString("fileId") == fileId && file.getString("messageId") == messageId)

    db.beginTransaction()
    try {
      val draftExists = db.rawQuery("SELECT conversation_id, sender_identity_id, message_to, ciphertext, message_type, is_outgoing FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use { cursor ->
        if (!cursor.moveToFirst()) false else {
          require(cursor.getString(0) == conversation && cursor.getString(1) == self && cursor.getString(2) == peer && cursor.getString(3).isEmpty() && cursor.getString(4) == "file" && cursor.getInt(5) == 1) { "Outgoing file draft cannot be finalized" }
          true
        }
      }
      if (draftExists) {
        db.execSQL("UPDATE messages SET plaintext = ?, ciphertext = ?, created_at = ?, delivery_status = ?, layout_meta = ? WHERE message_id = ? AND ciphertext = ''", arrayOf<Any?>(plaintext, ciphertext, createdAt, deliveryStatus, value.optString("layoutMeta").takeIf { it.isNotBlank() && it != "null" }, messageId))
      } else {
        db.execSQL(
          "INSERT OR IGNORE INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, NULL, NULL, ?, 'file', ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)",
          arrayOf<Any?>(messageId, conversation, orderId, self, peer, self, installation, plaintext, ciphertext, createdAt, deliveryStatus, value.optString("layoutMeta").takeIf { it.isNotBlank() && it != "null" }),
        )
      }
      insertOutgoingFileTransfer(db, file)
      db.execSQL(
        "INSERT INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 0, NULL, ?, ?) ON CONFLICT(message_id, recipient_identity_id) DO UPDATE SET status = CASE WHEN message_deliveries.status IN ('received','delivered','rejected','descriptor_received') THEN message_deliveries.status ELSE 'pending' END, receipt_token = COALESCE(message_deliveries.receipt_token, excluded.receipt_token)",
        arrayOf<Any?>(messageId, peer, receiptToken, createdAt),
      )
      db.execSQL(
        "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, ?, NULL, 'p2p', ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = excluded.peer_identity_id, group_id = NULL, kind = 'p2p', updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count",
        arrayOf<Any?>(conversation, peer, createdAt, preview),
      )
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  /** Atomically persist a prepared group file descriptor, transfer and recipient outbox rows. */
  fun persistOutgoingGroupFile(context: Context, raw: String, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    val value = JSONObject(raw)
    val messageId = value.getString("messageId").trim()
    val fileId = value.getString("fileId").trim()
    val conversation = value.getString("conversationId").trim()
    val self = value.getString("selfIdentityId").trim()
    val group = value.getString("groupId").trim()
    val epoch = value.getInt("groupEpoch")
    val installation = value.getString("selfInstallationId").trim()
    val orderId = value.getString("orderId").trim()
    val plaintext = value.getString("plaintext")
    val ciphertext = value.getString("ciphertext")
    val preview = value.getString("preview")
    val createdAt = value.getLong("createdAt")
    val deliveryStatus = value.optString("deliveryStatus", "pending")
    require(messageId.isNotBlank() && fileId.isNotBlank() && group.isNotBlank() && self.isNotBlank() && installation.isNotBlank())
    require(conversation == "group:$group" && epoch > 0 && orderId.isNotBlank() && plaintext.isNotEmpty() && ciphertext.isNotEmpty())
    require(deliveryStatus in listOf("pending", "delivering"))
    val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0).trim() else "" }
    require(activeOwner == self) { "Active identity changed before the group attachment was finalized" }
    val validGroup = db.rawQuery("SELECT 1 FROM groups WHERE group_id = ? AND group_epoch = ? LIMIT 1", arrayOf(group, epoch.toString())).use { it.moveToFirst() }
    require(validGroup) { "Group is unavailable or its epoch changed" }
    val member = db.rawQuery("SELECT 1 FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1", arrayOf(group, self)).use { it.moveToFirst() }
    require(member) { "Not a group member" }
    val blocked = db.rawQuery("SELECT 1 FROM blocked_chats WHERE owner_id = ? AND target_type = 'group' AND target_id = ? LIMIT 1", arrayOf(self, group)).use { it.moveToFirst() }
    require(!blocked) { "This group is blocked" }
    val file = value.getJSONObject("transfer")
    require(file.getString("fileId") == fileId && file.getString("messageId") == messageId)

    db.beginTransaction()
    try {
      val draftExists = db.rawQuery("SELECT conversation_id, sender_identity_id, group_id, group_epoch, ciphertext, message_type, is_outgoing FROM messages WHERE message_id = ? LIMIT 1", arrayOf(messageId)).use { cursor ->
        if (!cursor.moveToFirst()) false else {
          require(cursor.getString(0) == conversation && cursor.getString(1) == self && cursor.getString(2) == group && cursor.getInt(3) == epoch && cursor.getString(4).isEmpty() && cursor.getString(5) == "file" && cursor.getInt(6) == 1) { "Outgoing group file draft cannot be finalized" }
          true
        }
      }
      if (draftExists) {
        db.execSQL("UPDATE messages SET plaintext = ?, ciphertext = ?, created_at = ?, delivery_status = ?, layout_meta = ? WHERE message_id = ? AND ciphertext = ''", arrayOf<Any?>(plaintext, ciphertext, createdAt, deliveryStatus, value.optString("layoutMeta").takeIf { it.isNotBlank() && it != "null" }, messageId))
      } else {
        db.execSQL(
          "INSERT OR IGNORE INTO messages (message_id, conversation_id, group_id, group_epoch, order_id, message_type, message_from, message_to, sender_identity_id, sender_installation_id, plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta) VALUES (?, ?, ?, ?, ?, 'file', ?, NULL, ?, ?, ?, ?, ?, ?, 1, ?)",
          arrayOf<Any?>(messageId, conversation, group, epoch, orderId, self, self, installation, plaintext, ciphertext, createdAt, deliveryStatus, value.optString("layoutMeta").takeIf { it.isNotBlank() && it != "null" }),
        )
      }
      insertOutgoingFileTransfer(db, file)
      db.rawQuery("SELECT identity_id FROM group_members WHERE group_id = ? AND identity_id != ?", arrayOf(group, self)).use { cursor ->
        while (cursor.moveToNext()) {
          db.execSQL("INSERT OR IGNORE INTO message_deliveries (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, next_attempt_at, backfill, sealed_ciphertext, receipt_token, created_at) VALUES (?, ?, 'pending', NULL, 0, NULL, NULL, 0, NULL, NULL, ?)", arrayOf<Any?>(messageId, cursor.getString(0), createdAt))
        }
      }
      db.execSQL(
        "INSERT INTO conversations (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count) VALUES (?, NULL, ?, 'group', ?, ?, 0) ON CONFLICT(conversation_id) DO UPDATE SET peer_identity_id = NULL, group_id = excluded.group_id, kind = 'group', updated_at = excluded.updated_at, last_message_preview = excluded.last_message_preview, unread_count = conversations.unread_count",
        arrayOf<Any?>(conversation, group, createdAt, preview),
      )
      db.setTransactionSuccessful()
    } finally { db.endTransaction() }
  }

  private fun insertOutgoingFileTransfer(db: SQLiteDatabase, file: JSONObject) {
    val fileId = file.getString("fileId").trim()
    val messageId = file.getString("messageId").trim()
    require(fileId.isNotBlank() && messageId.isNotBlank() && file.getLong("fileSize") >= 0L)
    require(file.getString("fileHash").matches(Regex("[0-9a-fA-F]{64}")))
    require(file.getString("direction") == "outgoing" && file.getString("status") == "descriptor_pending")
    db.execSQL(
      "INSERT INTO file_transfers (file_id, message_id, file_name, file_size, file_hash, mime, local_uri, bytes_transferred, status, direction, peer_identity_id, group_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'outgoing', ?, ?, ?, ?) ON CONFLICT(file_id) DO UPDATE SET local_uri = excluded.local_uri, bytes_transferred = excluded.bytes_transferred, status = excluded.status, updated_at = excluded.updated_at",
      arrayOf<Any?>(fileId, messageId, file.getString("fileName"), file.getLong("fileSize"), file.getString("fileHash"), file.optString("mime", "application/octet-stream"), file.optString("localUri").takeIf { it.isNotBlank() && it != "null" }, file.getLong("bytesTransferred"), file.getString("status"), file.optString("peerIdentityId").takeIf { it.isNotBlank() && it != "null" }, file.optString("groupId").takeIf { it.isNotBlank() && it != "null" }, file.getLong("createdAt"), file.getLong("updatedAt")),
    )
  }

  fun setBlocked(context: Context, owner: String, type: String, target: String, blocked: Boolean, complete: (Throwable?) -> Unit) = mutate(context, complete) { db ->
    require(owner.isNotBlank() && target.isNotBlank() && type in listOf("peer", "group", "plaza"))
    requireActiveOwner(db, owner, "updating block state")
    if (blocked) db.execSQL("INSERT OR IGNORE INTO blocked_chats(owner_id, target_type, target_id, created_at) VALUES (?, ?, ?, ?)",
      arrayOf<Any?>(owner, type, target, System.currentTimeMillis()))
    else db.execSQL("DELETE FROM blocked_chats WHERE owner_id = ? AND target_type = ? AND target_id = ?", arrayOf(owner, type, target))
  }
}
