package expo.modules.chatthread

import android.content.Context
import android.net.Uri
import expo.modules.lantransport.NativeIdentityKeyVault
import expo.modules.lantransport.NativeLegacySecureStoreSecret
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Builds the Android migration JSON without returning chat history or private keys over the RN bridge. */
internal object NativeMigrationBundleExport {
  private const val DRAFT_TTL_MS = 60L * 60L * 1000L
  private const val MAX_DRAFTS = 8
  private data class Draft(
    val file: File,
    val createdAt: Long,
    @Volatile var mediaTicketsJson: String? = null,
    @Volatile var sending: Boolean = false,
  )
  private val drafts = ConcurrentHashMap<String, Draft>()
  private val mediaExecutor = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(2),
    { task -> Thread(task, "NativeMigrationMedia") }).apply { allowCoreThreadTimeOut(true) }

  private fun purgeExpiredDraftsLocked(now: Long) {
    for ((token, draft) in drafts.entries) {
      if (!draft.sending && now - draft.createdAt > DRAFT_TTL_MS && drafts.remove(token, draft)) {
        draft.mediaTicketsJson?.let(NativeLanTransportDispatch::removeMigrationMedia)
        runCatching { draft.file.delete() }
      }
    }
  }

  fun create(context: Context, sourceInstallationId: String, sessionId: String? = null): String {
    require(sourceInstallationId.isNotBlank()) { "Source installation ID is required" }
    if (sessionId != null) require(sessionId.matches(Regex("^[a-fA-F0-9]{16}$"))) { "Invalid migration session ID" }
    val snapshot = JSONObject(NativeAppRepository.migrationBundleSnapshot(context))
    val identities = snapshot.getJSONArray("identities")
    val groups = snapshot.getJSONArray("groups")
    val files = snapshot.getJSONArray("files")
    val secrets = snapshot.optJSONObject("secrets") ?: JSONObject()
    val vault = NativeIdentityKeyVault(context)
    fun secret(name: String): String? {
      secrets.optString(name).takeIf { it.isNotBlank() && it != "null" }?.let { return it }
      val legacy = NativeLegacySecureStoreSecret.read(context, name) ?: return null
      vault.write(name, legacy)
      NativeLegacySecureStoreSecret.delete(context, name)
      secrets.put(name, legacy)
      return legacy
    }

    val exportedIdentities = JSONArray()
    val exportedIdentityIds = JSONArray()
    for (index in 0 until identities.length()) {
      val row = identities.getJSONObject(index)
      val id = row.optString("identity_id").trim()
      val privateKey = secret("identity.private.$id")
        ?: throw IllegalStateException("Identity key missing: ${row.optString("nickname")}")
      val encPrivateKey = secret("identity.enc.private.$id")
      val encPublicKey = row.optString("enc_public_key")
      if (encPublicKey.isNotBlank() && encPrivateKey == null) {
        throw IllegalStateException("Encryption key missing: ${row.optString("nickname")}")
      }
      exportedIdentities.put(JSONObject()
        .put("identityId", id)
        .put("publicKey", row.optString("public_key"))
        .put("encPublicKey", encPublicKey)
        .put("nickname", row.optString("nickname"))
        .put("avatarId", row.optInt("avatar_id", 1).takeIf { it == 2 || it == 3 } ?: 1)
        .put("createdAt", row.optLong("created_at"))
        .put("status", row.optString("status"))
        .put("privateKey", privateKey)
        .apply { if (encPrivateKey != null) put("encPrivateKey", encPrivateKey) })
      exportedIdentityIds.put(id)
    }
    require(exportedIdentities.length() > 0) { "No identities are available to migrate" }

    val groupSecrets = JSONArray()
    for (index in 0 until groups.length()) {
      val groupId = groups.getJSONObject(index).optString("group_id").trim()
      val initKey = secret("group.init.$groupId")?.let { raw ->
        runCatching {
          val parsed = JSONObject(raw)
          val generation = parsed.optString("generationId")
          val key = parsed.optString("initKeyHex")
          if (generation.isBlank() || key.isBlank()) null else JSONObject().put("generationId", generation).put("initKeyHex", key)
        }.getOrNull()
      }
      groupSecrets.put(JSONObject()
        .put("groupId", groupId)
        .put("rootPrivateKey", secret("group.root.private.$groupId") ?: JSONObject.NULL)
        .put("grantPrivateKey", secret("group.grant.private.$groupId") ?: JSONObject.NULL)
        .put("grantPublicKey", secret("group.grant.public.$groupId") ?: JSONObject.NULL)
        .put("initKey", initKey ?: JSONObject.NULL))
    }

    val fileContentKeys = JSONArray()
    for (index in 0 until files.length()) {
      val fileId = files.getJSONObject(index).optString("file_id").trim()
      secret("file.content.$fileId")?.let { key -> fileContentKeys.put(JSONObject().put("fileId", fileId).put("contentKey", key)) }
    }

    val ownerIds = (0 until exportedIdentities.length()).map { exportedIdentities.getJSONObject(it).getString("identityId") }.toSet()
    val plazaSubscriptions = snapshot.getJSONArray("plazaSubscriptions").filterObjects { it.optString("owner_id") in ownerIds }
    val plazaMessagesSource = snapshot.getJSONArray("plazaMessages").filterObjects { it.optString("owner_id") in ownerIds }
    val plazaLikes = snapshot.getJSONArray("plazaLikes").filterObjects { it.optString("owner_id") in ownerIds }
    val plazaMediaUris = snapshot.getJSONArray("plazaMediaUris")
    val plazaMediaUriByKey = HashMap<String, String>()
    for (index in 0 until plazaMediaUris.length()) {
      val row = plazaMediaUris.getJSONObject(index)
      val uri = row.optString("local_uri").takeUnless { it.isBlank() || it == "null" } ?: continue
      plazaMediaUriByKey[plazaMediaKey(row)] = uri
    }

    val mediaEntries = JSONArray()
    val transfers = snapshot.getJSONArray("fileTransfers")
    val publicFiles = JSONArray()
    val sourceFiles = JSONArray()
    for (index in 0 until files.length()) {
      val row = files.getJSONObject(index)
      val uri = row.optString("local_uri").takeUnless { it.isBlank() || it == "null" }
      if (uri != null) mediaEntries.put(mediaEntry("shared", row.optString("file_id"), uri,
        row.optString("file_name"), row.optLong("file_size"), row.optString("file_hash")))
      sourceFiles.put(fileAnnouncement(row))
      publicFiles.put(fileAnnouncement(row, stripLocalUri = true, completedStatus = "announced"))
    }
    val publicTransfers = JSONArray()
    for (index in 0 until transfers.length()) {
      val row = transfers.getJSONObject(index)
      val uri = row.optString("local_uri").takeUnless { it.isBlank() || it == "null" }
      if (row.optString("status") == "completed" && uri == null) {
        throw IllegalStateException("Completed chat attachment is missing: ${row.optString("file_name")}")
      }
      if (row.optString("status") == "completed" && uri != null) mediaEntries.put(mediaEntry("chat", row.optString("file_id"), uri,
        row.optString("file_name"), row.optLong("file_size"), row.optString("file_hash")))
      publicTransfers.put(fileTransfer(row, stripLocalUri = true, completedStatus = "failed"))
    }
    for (index in 0 until plazaMessagesSource.length()) {
      val row = plazaMessagesSource.getJSONObject(index)
      val packet = runCatching { JSONObject(row.optString("envelope")) }.getOrNull() ?: continue
      val file = packet.optJSONObject("file") ?: continue
      val key = plazaMediaKey(row)
      val uri = plazaMediaUriByKey[key] ?: throw IllegalStateException("Plaza attachment is missing: ${file.optString("name")}")
      mediaEntries.put(mediaEntry("plaza", key, uri, file.optString("name"), file.optLong("size"), file.optString("hash")))
    }
    val plazaMessages = JSONArray()
    for (index in 0 until plazaMessagesSource.length()) {
      val row = plazaMessagesSource.getJSONObject(index)
      row.put("local_uri", JSONObject.NULL)
      if (row.optString("status") == "sending") row.put("status", "failed")
      plazaMessages.put(row)
    }

    val bundle = JSONObject()
      .put("version", 2)
      .put("exportedAt", System.currentTimeMillis())
      .put("sourceInstallationId", sourceInstallationId)
      .put("sourceActiveIdentityId", snapshot.optString("activeIdentityId").takeUnless { it.isBlank() || it == "null" } ?: JSONObject.NULL)
      .put("identities", exportedIdentities)
      .put("contacts", snapshot.getJSONArray("contacts").mapObjects(::contact))
      .put("groups", groups.mapObjects(::group))
      .put("groupMembers", snapshot.getJSONArray("groupMembers").mapObjects(::groupMember))
      .put("conversations", snapshot.getJSONArray("conversations").mapObjects(::conversation))
      .put("messages", snapshot.getJSONArray("messages").mapObjects(::message))
      .put("files", publicFiles)
      .put("fileTransfers", publicTransfers)
      .put("groupSecrets", groupSecrets)
      .put("fileContentKeys", fileContentKeys)
      .put("groupCryptoMeta", snapshot.getJSONArray("groupCryptoMeta"))
      .put("groupViewRecords", snapshot.getJSONArray("groupViewRecords"))
      .put("messageDeliveries", snapshot.getJSONArray("messageDeliveries"))
      .put("plazaSubscriptions", plazaSubscriptions)
      .put("plazaMessages", plazaMessages)
      .put("plazaLikes", plazaLikes)
      // Held only in the private native staging file; attachMediaTickets strips
      // this list before the migration bundle is finalized or transferred.
      .put("__nativeMigrationMediaEntries", mediaEntries)

    val token = UUID.randomUUID().toString()
    val directory = File(context.cacheDir, "migration-export").apply { mkdirs() }
    val staleBefore = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
    directory.listFiles().orEmpty().filter { it.isFile && it.lastModified() < staleBefore && drafts.values.none { draft -> draft.file == it } }
      .forEach { runCatching { it.delete() } }
    val file = File(directory, "$token.json")
    FileOutputStream(file).use { output -> output.write(bundle.toString().toByteArray(Charsets.UTF_8)); output.fd.sync() }
    val createdAt = System.currentTimeMillis()
    try {
      synchronized(drafts) {
        purgeExpiredDraftsLocked(createdAt)
        require(drafts.size < MAX_DRAFTS) { "Too many migration exports are already active" }
        drafts[token] = Draft(file, createdAt)
      }
    } catch (error: Throwable) {
      runCatching { file.delete() }
      throw error
    }
    if (sessionId != null) {
      NativeMigrationImportSession.setExportedIdentityIds(sessionId, exportedIdentityIds.toString())
      return JSONObject().put("token", token).toString()
    }
    return JSONObject().put("token", token).put("identityIds", exportedIdentityIds).toString()
  }

  private fun attachMediaTicketsNow(context: Context, token: String): String {
    require(token.matches(Regex("^[0-9a-fA-F-]{36}$"))) { "Invalid migration export token" }
    val draft = drafts[token] ?: throw IllegalStateException("Migration export draft expired")
    require(System.currentTimeMillis() - draft.createdAt <= DRAFT_TTL_MS) { "Migration export draft expired" }
    val file = draft.file
    val root = File(context.cacheDir, "migration-export").canonicalFile
    require(file.canonicalFile.parentFile == root && file.isFile) { "Migration export draft is unavailable" }
    synchronized(draft) {
      draft.mediaTicketsJson?.let { return Uri.fromFile(file).toString() }
      val bundle = JSONObject(file.readText(Charsets.UTF_8))
      val entries = bundle.optJSONArray("__nativeMigrationMediaEntries") ?: JSONArray()
      bundle.remove("__nativeMigrationMediaEntries")
      val ticketsJson = NativeLanTransportDispatch.prepareMigrationMedia(entries.toString())
        ?: throw IllegalStateException("Native migration media announcer is unavailable")
      try {
        val tickets = JSONArray(ticketsJson)
        require(tickets.length() <= 20_000) { "Too many migration media tickets" }
        bundle.put("mediaTickets", tickets)
        FileOutputStream(file, false).use { output -> output.write(bundle.toString().toByteArray(Charsets.UTF_8)); output.fd.sync() }
        draft.mediaTicketsJson = ticketsJson
        return Uri.fromFile(file).toString()
      } catch (error: Exception) {
        NativeLanTransportDispatch.removeMigrationMedia(ticketsJson)
        throw error
      }
    }
  }

  fun send(
    context: Context,
    token: String,
    options: Map<String, Any?>,
    complete: (Throwable?) -> Unit,
  ) {
    val completed = java.util.concurrent.atomic.AtomicBoolean(false)
    fun finish(error: Throwable?) {
      if (completed.compareAndSet(false, true)) complete(error)
    }
    try {
      mediaExecutor.execute {
        val draft = drafts[token]
        if (draft == null) {
          finish(IllegalStateException("Migration export draft expired"))
          return@execute
        }
        val alreadySending = synchronized(draft) {
          if (draft.sending) true else { draft.sending = true; false }
        }
        if (alreadySending) {
          finish(IllegalStateException("Migration export is already being sent"))
          return@execute
        }
        val stagedUri = try {
          attachMediaTicketsNow(context, token)
        } catch (error: Throwable) {
          synchronized(draft) { draft.sending = false }
          finish(error)
          return@execute
        }
        val sendOptions = options + ("inputUri" to stagedUri)
        val accepted = NativeLanTransportDispatch.sendMigrationBundle(sendOptions) { error ->
          drafts.remove(token, draft)
          runCatching { draft.file.delete() }
          if (error != null) draft.mediaTicketsJson?.let(NativeLanTransportDispatch::removeMigrationMedia)
          finish(error)
        }
        if (!accepted) {
          drafts.remove(token, draft)
          runCatching { draft.file.delete() }
          draft.mediaTicketsJson?.let(NativeLanTransportDispatch::removeMigrationMedia)
          finish(IllegalStateException("Native migration sender is unavailable"))
        }
      }
    } catch (error: Throwable) {
      finish(error)
    }
  }

  fun discard(token: String) {
    val draft = drafts[token] ?: return
    val removed = synchronized(draft) {
      if (draft.sending) false else drafts.remove(token, draft)
    }
    if (removed) {
      draft.mediaTicketsJson?.let(NativeLanTransportDispatch::removeMigrationMedia)
      runCatching { draft.file.delete() }
    }
  }

  private fun plazaMediaKey(row: JSONObject): String {
    val value = "${row.optString("owner_id")}\u0000${row.optString("plaza_id")}\u0000${row.optString("message_id")}".toByteArray(Charsets.UTF_8)
    return MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
  }

  private fun mediaEntry(target: String, id: String, uri: String, name: String, size: Long, hash: String) = JSONObject()
    .put("target", target).put("targetFileId", id).put("localUri", uri).put("fileName", name).put("fileSize", size).put("fileHash", hash)

  private fun fileAnnouncement(row: JSONObject, stripLocalUri: Boolean = false, completedStatus: String? = null) = JSONObject()
    .put("fileId", row.optString("file_id")).put("fileName", row.optString("file_name"))
    .put("fileSize", row.optLong("file_size")).put("fileHash", row.optString("file_hash"))
    .put("expiredAt", row.optLong("expired_at")).put("senderIdentityId", row.optString("sender_identity_id"))
    .put("fileTicket", row.optString("file_ticket"))
    .put("localUri", if (stripLocalUri) JSONObject.NULL else row.opt("local_uri"))
    .put("conversationId", row.opt("conversation_id")).put("groupId", row.opt("group_id"))
    .put("status", if (completedStatus != null && row.optString("status") == "completed") completedStatus else row.optString("status"))
    .put("createdAt", row.optLong("created_at")).put("pullHost", row.opt("pull_host"))
    .put("pullPort", row.opt("pull_port")).put("pullQuicPort", row.opt("pull_quic_port"))
    .put("pullQuicCertFp", row.opt("pull_quic_cert_fp"))

  private fun fileTransfer(row: JSONObject, stripLocalUri: Boolean, completedStatus: String) = JSONObject()
    .put("fileId", row.optString("file_id")).put("messageId", row.optString("message_id"))
    .put("fileName", row.optString("file_name")).put("fileSize", row.optLong("file_size"))
    .put("fileHash", row.optString("file_hash")).put("mime", row.optString("mime").ifBlank { "application/octet-stream" })
    .put("localUri", if (stripLocalUri) JSONObject.NULL else row.opt("local_uri"))
    .put("bytesTransferred", if (row.optString("status") == "completed") 0 else row.optLong("bytes_transferred"))
    .put("status", if (row.optString("status") == "completed") completedStatus else row.optString("status"))
    .put("direction", row.optString("direction")).put("peerIdentityId", row.opt("peer_identity_id"))
    .put("groupId", row.opt("group_id")).put("createdAt", row.optLong("created_at")).put("updatedAt", row.optLong("updated_at"))

  private fun contact(row: JSONObject) = JSONObject().put("identityId", row.optString("identity_id"))
    .put("publicKey", row.optString("public_key")).put("encPublicKey", row.optString("enc_public_key"))
    .put("nickname", row.optString("nickname")).put("remark", row.opt("remark")).put("status", row.optString("status"))
    .put("installationId", row.opt("installation_id")).put("lastSeenAt", row.opt("last_seen_at"))
    .put("createdAt", row.optLong("created_at")).put("updatedAt", row.optLong("updated_at"))

  private fun group(row: JSONObject) = JSONObject().put("groupId", row.optString("group_id"))
    .put("groupName", row.optString("group_name")).put("groupType", row.optString("group_type"))
    .put("groupEpoch", row.optLong("group_epoch")).put("groupRootPublicKey", row.optString("group_root_public_key"))
    .put("boundLanHint", row.opt("bound_lan_hint")).put("createdAt", row.optLong("created_at")).put("joinedAt", row.optLong("joined_at"))

  private fun groupMember(row: JSONObject) = JSONObject().put("groupId", row.optString("group_id"))
    .put("identityId", row.optString("identity_id")).put("publicKey", row.optString("public_key"))
    .put("grantPublicKey", row.optString("grant_public_key")).put("encPublicKey", row.optString("enc_public_key"))
    .put("nickname", row.optString("nickname")).put("joinedAt", row.optLong("joined_at"))

  private fun conversation(row: JSONObject) = JSONObject().put("conversationId", row.optString("conversation_id"))
    .put("kind", row.optString("kind")).put("peerIdentityId", row.opt("peer_identity_id"))
    .put("groupId", row.opt("group_id")).put("updatedAt", row.optLong("updated_at"))
    .put("lastMessagePreview", row.opt("last_message_preview")).put("unreadCount", row.optInt("unread_count"))

  private fun message(row: JSONObject): JSONObject {
    val meta = row.optString("layout_meta").takeIf { it.isNotBlank() }?.let { raw ->
      runCatching { JSONObject(raw).takeIf { it.optInt("v") == 1 } }.getOrNull()
    }
    return JSONObject().put("messageId", row.optString("message_id")).put("conversationId", row.opt("conversation_id"))
      .put("groupId", row.opt("group_id")).put("groupEpoch", row.opt("group_epoch"))
      .put("orderId", row.optString("order_id")).put("messageType", row.optString("message_type"))
      .put("messageFrom", row.optString("message_from")).put("messageTo", row.opt("message_to"))
      .put("senderIdentityId", row.optString("sender_identity_id")).put("senderInstallationId", row.optString("sender_installation_id"))
      .put("plaintext", row.opt("plaintext")).put("ciphertext", row.opt("ciphertext"))
      .put("createdAt", row.optLong("created_at")).put("deliveryStatus", row.optString("delivery_status"))
      .put("isOutgoing", row.optInt("is_outgoing") != 0).put("receivedCount", row.optInt("received_count"))
      .put("layoutMeta", meta ?: JSONObject.NULL)
  }

  private fun JSONArray.filterObjects(predicate: (JSONObject) -> Boolean): JSONArray {
    val result = JSONArray()
    for (index in 0 until length()) getJSONObject(index).takeIf(predicate)?.let(result::put)
    return result
  }

  private fun JSONArray.mapObjects(transform: (JSONObject) -> JSONObject): JSONArray {
    val result = JSONArray()
    for (index in 0 until length()) result.put(transform(getJSONObject(index)))
    return result
  }
}
