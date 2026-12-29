package expo.modules.lantransport

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Foreground QUIC identity/group heartbeat owner. Reads the local app database,
 * derives the same group view fingerprints as the JS implementation, signs with
 * the Keystore identity key, and writes directly to verified links. */
internal object NativeQuicHeartbeatScheduler {
  private const val DISCOVERY_LIVE_MS = 5_000L
  private const val INBOUND_LIVE_MS = 8_000L
  private const val GROUP_HEARTBEAT_LIVE_MS = 8_000L
  private const val VIEW_BUCKETS = 16

  private data class GroupState(
    val id: String, val name: String, val type: String, val epoch: Long,
    val root: String, val viewCode: String, val generation: String,
  )
  private data class Member(val id: String, val publicKey: String, val nickname: String)
  private data class Contact(val id: String, val publicKey: String, val nickname: String)

  fun push(context: Context, engine: LanEngine, owner: String, vault: NativeIdentityKeyVault) {
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database unavailable" }
    val db = SQLiteDatabase.openDatabase(file.canonicalPath, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    try {
      db.rawQuery("PRAGMA busy_timeout = 1200", null).use { it.moveToFirst() }
      val identity = db.rawQuery("SELECT public_key, nickname, status FROM identities WHERE identity_id = ? LIMIT 1", arrayOf(owner)).use { cursor ->
        if (!cursor.moveToFirst() || cursor.getString(2) != "active") return
        Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
      }
      val identityPub = identity.first
      val nickname = identity.second
      val installation = db.rawQuery("SELECT installation_id FROM app_instance LIMIT 1", null).use { if (it.moveToFirst()) it.getString(0) else "" }
      if (identityPub.isBlank() || nickname.isBlank() || installation.isBlank()) return
      val privateKey = vault.read("identity.private.$owner") ?: return
      val contacts = readContacts(db)
      val groups = mutableListOf<GroupState>()
      db.rawQuery("SELECT g.group_id, g.group_name, g.group_type, g.group_epoch FROM groups g INNER JOIN group_members gm ON gm.group_id = g.group_id WHERE gm.identity_id = ? ORDER BY g.group_id", arrayOf(owner)).use { cursor ->
        while (cursor.moveToNext()) {
          val id = cursor.getString(0)
          val root = groupRoot(db, id)
          val viewCode = groupViewCode(db, id, owner, contacts)
          val generation = db.rawQuery("SELECT committed_generation_id FROM group_crypto_meta WHERE group_id = ? LIMIT 1", arrayOf(id)).use { if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) ?: "0" else "0" }
          groups.add(GroupState(id, cursor.getString(1), cursor.getString(2), cursor.getLong(3), root, viewCode, generation))
        }
      }
      val host = engine.getLocalIpv4().orEmpty()
      val port = engine.getLocalPort()
      val quicPort = engine.getLocalQuicPort()
      for (target in engine.listQuicLinkTargets()) {
        if (target.peerIdentityId == owner || !target.admitted) continue
        val finger = target.quicFinger.trim().lowercase()
        if (finger.isBlank()) continue
        try {
        val identityTs = System.currentTimeMillis()
        val idDigest = QuicLinkHeartbeat.identityCanonical(identityPub, nickname, installation, finger, identityTs)
        engine.sendQuicHeartbeatOnConnection(target.connectionId, LanProtocol.TYPE_IDENTITY_HB, JSONObject()
          .put("identityPub", identityPub).put("nickname", nickname).put("installationId", installation)
          .put("quicFinger", finger).put("ts", identityTs).put("sig", NativeMessageCrypto.sign(idDigest, privateKey)))
        for (group in groups) {
          val ts = System.currentTimeMillis()
          val digest = QuicLinkHeartbeat.groupCanonical(group.id, group.root, group.viewCode, group.generation, identityPub, finger, ts)
          engine.sendQuicHeartbeatOnConnection(target.connectionId, LanProtocol.TYPE_GROUP_HB, JSONObject()
            .put("groupId", group.id).put("mergleRoot", group.root).put("viewCode", group.viewCode)
            .put("committedGenerationId", group.generation).put("identityPub", identityPub)
            .put("quicFinger", finger).put("ts", ts).put("sig", NativeMessageCrypto.sign(digest, privateKey)))
          if (group.name.isNotBlank() && host.isNotBlank() && port > 0) {
            val advDigest = QuicLinkHeartbeat.groupAdvertiseCanonical(group.id, group.name, group.type, group.epoch, owner, finger, ts)
            engine.sendQuicHeartbeatOnConnection(target.connectionId, LanProtocol.TYPE_GROUP_ADV, JSONObject()
              .put("groupId", group.id).put("groupName", group.name).put("groupType", group.type)
              .put("groupEpoch", group.epoch).put("identityId", owner).put("identityPub", identityPub)
              .put("quicFinger", finger).put("ts", ts).put("sig", NativeMessageCrypto.sign(advDigest, privateKey))
              .put("host", host).put("port", port).put("quicPort", if (quicPort > 0) quicPort else port))
          }
        }
        } catch (error: Exception) {
          android.util.Log.w("NativeQuicHeartbeat", "Heartbeat failed conn=${target.connectionId.take(8)}", error)
        }
      }
    } finally { db.close() }
  }

  private fun readContacts(db: SQLiteDatabase): List<Contact> {
    val out = mutableListOf<Contact>()
    db.rawQuery("SELECT identity_id, public_key, nickname FROM contacts", null).use { cursor ->
      while (cursor.moveToNext()) out.add(Contact(cursor.getString(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty()))
    }
    return out
  }

  private fun groupViewCode(db: SQLiteDatabase, groupId: String, owner: String, contacts: List<Contact>): String {
    val records = mutableListOf<Member>()
    var hasRecords = false
    db.rawQuery("SELECT member_id FROM group_view_records WHERE group_id = ? ORDER BY member_id", arrayOf(groupId)).use { cursor ->
      while (cursor.moveToNext()) { hasRecords = true; records.add(Member(cursor.getString(0), "", "")) }
    }
    val activeIds = if (hasRecords) {
      db.rawQuery("SELECT member_id FROM group_view_records WHERE group_id = ? AND status = 'active' ORDER BY member_id", arrayOf(groupId)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    } else {
      db.rawQuery("SELECT identity_id FROM group_members WHERE group_id = ? ORDER BY identity_id", arrayOf(groupId)).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
    }
    val members = mutableMapOf<String, Member>()
    db.rawQuery("SELECT identity_id, public_key, nickname FROM group_members WHERE group_id = ?", arrayOf(groupId)).use { cursor ->
      while (cursor.moveToNext()) members[cursor.getString(0)] = Member(cursor.getString(0), cursor.getString(1).orEmpty(), cursor.getString(2).orEmpty())
    }
    val now = System.currentTimeMillis()
    val online = activeIds.filter { id ->
      if (id == owner) return@filter true
      val member = members[id] ?: Member(id, "", id.take(8))
      val byPublicKey = member.publicKey.takeIf(String::isNotBlank)?.let { pk -> contacts.firstOrNull { it.publicKey.equals(pk, true) } }
      val nickMatches = member.nickname.trim().takeIf { it.length > 1 }?.let { nick -> contacts.filter { it.nickname.trim().equals(nick, true) } }.orEmpty()
      NativeDiscoverySnapshot.isPeerRecentlyLive(id, now, DISCOVERY_LIVE_MS, INBOUND_LIVE_MS) ||
        (member.publicKey.isNotBlank() && NativeDiscoverySnapshot.isPublicKeyRecentlyLive(member.publicKey, now, DISCOVERY_LIVE_MS, INBOUND_LIVE_MS)) ||
        (byPublicKey != null && NativeDiscoverySnapshot.isPeerRecentlyLive(byPublicKey.id, now, DISCOVERY_LIVE_MS, INBOUND_LIVE_MS)) ||
        (nickMatches.size == 1 && NativeDiscoverySnapshot.isPeerRecentlyLive(nickMatches[0].id, now, DISCOVERY_LIVE_MS, INBOUND_LIVE_MS) && !NativeDiscoverySnapshot.isPeerDead(nickMatches[0].id, now)) ||
        NativeDiscoverySnapshot.isGroupHeartbeatFresh(groupId, id, now, GROUP_HEARTBEAT_LIVE_MS)
    }
    return sha256Hex("${online.distinct().sorted().joinToString("|")}|$groupId")
  }

  private fun groupRoot(db: SQLiteDatabase, groupId: String): String {
    val stored = db.rawQuery("SELECT group_mergle_root FROM group_crypto_meta WHERE group_id = ? LIMIT 1", arrayOf(groupId)).use {
      if (it.moveToFirst()) it.getString(0)?.takeIf(String::isNotBlank) else null
    }
    if (stored != null) return stored
    val buckets = Array(VIEW_BUCKETS) { mutableListOf<Pair<String, String>>() }
    db.rawQuery("SELECT member_id, status, grant_chain_digest, leave_tombstone_fp, event_time FROM group_view_records WHERE group_id = ? ORDER BY member_id ASC", arrayOf(groupId)).use { cursor ->
      while (cursor.moveToNext()) {
        val member = cursor.getString(0)
        val bucket = sha256Hex(member).substring(0, 4).toInt(16) % VIEW_BUCKETS
        val canonical = listOf(member, cursor.getString(1), cursor.getString(2), if (cursor.isNull(3)) "" else cursor.getString(3), cursor.getLong(4).toString()).joinToString("|")
        buckets[bucket].add(member to canonical)
      }
    }
    val roots = buckets.map { rows -> sha256Hex(rows.sortedBy { it.first }.joinToString("\n") { it.second }) }
    return sha256Hex(roots.joinToString("|"))
  }

  private fun sha256Hex(value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    val alphabet = "0123456789abcdef"
    return buildString(bytes.size * 2) { bytes.forEach { b -> val v = b.toInt() and 0xff; append(alphabet[v ushr 4]); append(alphabet[v and 0x0f]) } }
  }
}
