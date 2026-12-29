package expo.modules.chatthread

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import expo.modules.lantransport.NativeIdentityKeyVault
import expo.modules.lantransport.NativeLegacySecureStoreSecret
import expo.modules.lantransport.NativeMessageCrypto
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Reads the decrypted migration file and coordinates Android imports without returning the bundle to RN. */
internal object NativeMigrationBundleImport {
  private const val MESSAGE_BATCH_SIZE = 100
  private val worker = Executors.newSingleThreadExecutor { Thread(it, "NativeMigrationImport") }
  private val main = Handler(Looper.getMainLooper())

  fun inspectFile(context: Context, fileUri: String, complete: (String?, Throwable?) -> Unit) {
    worker.execute {
      runCatching { inspectFileNow(context.applicationContext, fileUri) }
        .onSuccess { result -> main.post { complete(result, null) } }
        .onFailure { error -> main.post { complete(null, error) } }
    }
  }

  private fun inspectFileNow(context: Context, fileUri: String): String {
    val root = readBundleRoot(context, fileUri)
    require(root.optInt("version") == 2) { "Unsupported migration bundle version" }
    fun rows(name: String, maximum: Int = 200_000): JSONArray {
      val value = root.optJSONArray(name) ?: JSONArray()
      require(value.length() <= maximum) { "Migration $name count is invalid" }
      return value
    }
    listOf(
      "contacts", "groups", "groupMembers", "conversations", "messages", "files", "fileTransfers",
      "groupSecrets", "fileContentKeys", "groupCryptoMeta", "groupViewRecords", "messageDeliveries",
      "plazaSubscriptions", "plazaMessages", "plazaLikes",
    ).forEach { rows(it) }
    val identities = root.optJSONArray("identities") ?: error("Migration identities are missing")
    require(identities.length() in 1..512) { "Migration identity count is invalid" }
    val compactIdentities = JSONArray()
    for (index in 0 until identities.length()) {
      val identity = identities.getJSONObject(index)
      val id = identity.optString("identityId").trim()
      require(id.isNotBlank() && identity.optString("status") in listOf("active", "archived")) {
        "Migration identity row is invalid"
      }
      compactIdentities.put(JSONObject()
        .put("identityId", id)
        .put("nickname", identity.optString("nickname"))
        .put("status", identity.optString("status")))
    }
    val groups = JSONArray()
    val sourceGroups = rows("groups")
    for (index in 0 until sourceGroups.length()) {
      val id = sourceGroups.getJSONObject(index).optString("groupId").trim()
      require(id.isNotBlank()) { "Migration group row is invalid" }
      groups.put(id)
    }
    val messageIds = JSONArray()
    val sourceMessages = rows("messages")
    for (index in 0 until sourceMessages.length()) {
      val id = sourceMessages.getJSONObject(index).optString("messageId").trim()
      require(id.isNotBlank()) { "Migration message row is invalid" }
      messageIds.put(id)
    }
    val plazaSubscriptions = rows("plazaSubscriptions")
    for (index in 0 until plazaSubscriptions.length()) {
      val row = plazaSubscriptions.getJSONObject(index)
      require(row.optString("owner_id").isNotBlank() && row.optString("plaza_id").isNotBlank()) {
        "Migration Plaza subscription is invalid"
      }
    }
    val plazaMessages = JSONArray()
    val sourcePlazaMessages = rows("plazaMessages")
    for (index in 0 until sourcePlazaMessages.length()) {
      val row = sourcePlazaMessages.getJSONObject(index)
      val owner = row.optString("owner_id").trim()
      val plaza = row.optString("plaza_id").trim()
      val message = row.optString("message_id").trim()
      require(owner.isNotBlank() && plaza.isNotBlank() && message.isNotBlank()) {
        "Migration Plaza message key is invalid"
      }
      plazaMessages.put(JSONArray()
        .put(owner)
        .put(plaza)
        .put(message))
    }
    val hasIndependentHistory = hasIndependentHistory(context, messageIds, groups, plazaSubscriptions, sourcePlazaMessages)
    require(!hasIndependentHistory) {
      "This device already has independent chats or groups. Use a fresh target device; migration cannot merge two histories safely."
    }
    val tickets = root.optJSONArray("mediaTickets") ?: error("Migration media tickets are missing")
    require(tickets.length() <= 200_000) { "Migration media ticket count is invalid" }
    for (index in 0 until tickets.length()) {
      val ticket = tickets.getJSONObject(index)
      require(ticket.optString("target") in listOf("chat", "shared", "plaza") &&
        ticket.optString("targetFileId").isNotBlank() && ticket.optString("fileId").isNotBlank() &&
        ticket.optString("fileTicket").isNotBlank() && ticket.optString("fileName").isNotBlank() &&
        ticket.optLong("fileSize", -1L) >= 0L &&
        ticket.optString("fileHash").matches(Regex("(?i)[0-9a-f]{64}")) &&
        ticket.optString("contentKey").matches(Regex("(?i)[0-9a-f]{64}")) &&
        ticket.optLong("expiredAt", 0L) > 0L) { "Migration media ticket is invalid" }
    }
    return JSONObject()
      .put("version", 2)
      .put("sourceActiveIdentityId", root.opt("sourceActiveIdentityId") ?: JSONObject.NULL)
      .put("identities", compactIdentities)
      .put("groupIds", groups)
      .put("messageIds", messageIds)
      .put("plazaSubscriptions", plazaSubscriptions)
      .put("plazaMessages", plazaMessages)
      .put("hasIndependentHistory", hasIndependentHistory)
      .put("mediaTicketCount", tickets.length())
      .toString()
  }

  fun importFile(
    context: Context,
    fileUri: String,
    localUrisJson: String,
    progress: (Int, Int) -> Unit,
    complete: (String?, Throwable?) -> Unit,
  ) {
    val app = context.applicationContext
    worker.execute {
      val prepared = runCatching { prepare(app, fileUri, localUrisJson) }
      prepared.onFailure { error -> main.post { complete(null, error) } }
      prepared.onSuccess { plan ->
        NativeChatMutations.importMigrationCoreBatch(app, plan.core.toString()) { coreError ->
          if (coreError != null) {
            complete(null, coreError)
            return@importMigrationCoreBatch
          }
          worker.execute {
            val secretError = runCatching { persistSecrets(app, plan.secrets) }.exceptionOrNull()
            if (secretError != null) {
              main.post { complete(null, secretError) }
              return@execute
            }
            progress(plan.coreRows, plan.totalRows)
            importMessageBatch(app, plan, 0, plan.coreRows, progress) { messageError, afterMessages ->
              if (messageError != null) {
                complete(null, messageError)
              } else {
                importPlaza(app, plan, afterMessages, progress) { plazaError, afterPlaza ->
                  if (plazaError != null) complete(null, plazaError)
                  else finish(app, plan, afterPlaza, progress, complete)
                }
              }
            }
          }
        }
      }
    }
  }

  private data class Plan(
    val core: JSONObject,
    val messages: JSONArray,
    val deliveries: JSONArray,
    val plaza: JSONObject,
    val secrets: Map<String, String>,
    val previousOwner: String,
    val preferredOwner: String?,
    val coreRows: Int,
    val totalRows: Int,
  )

  private fun prepare(context: Context, fileUri: String, localUrisJson: String): Plan {
    val root = readBundleRoot(context, fileUri)
    require(root.optInt("version") == 2) { "Unsupported migration bundle version" }
    // Recheck the target immediately before any import writes. The early inspect
    // result avoids downloading media for a conflicting target, but the final
    // import must not rely on that earlier UI-side decision.
    val historyScope = migrationHistoryScope(root)
    require(!hasIndependentHistory(context, historyScope)) {
      "This device already has independent chats or groups. Use a fresh target device; migration cannot merge two histories safely."
    }
    val identities = root.optJSONArray("identities") ?: error("Migration identities are missing")
    require(identities.length() in 1..512) { "Migration identity count is invalid" }
    val localUris = JSONObject(localUrisJson)

    fun importedUri(target: String, id: String): String? =
      localUris.optString("$target:$id").takeIf { it.isNotBlank() && it != "null" }

    val exportedOwnerIds = JSONArray()
    var preferredOwner: String? = null
    val requestedPreferred = root.optString("sourceActiveIdentityId")
    for (index in 0 until identities.length()) {
      val identity = identities.getJSONObject(index)
      val id = identity.optString("identityId").trim()
      require(id.isNotBlank() && identity.optString("status") in listOf("active", "archived")) {
        "Migration identity row is invalid"
      }
      exportedOwnerIds.put(id)
      if (identity.optString("status") == "active") {
        if (preferredOwner == null) preferredOwner = id
        if (id == requestedPreferred) preferredOwner = id
      }
    }

    val core = JSONObject()
    val identityRows = JSONArray()
    for (index in 0 until identities.length()) {
      val input = identities.getJSONObject(index)
      identityRows.put(JSONObject(input.toString()).apply {
        remove("privateKey")
        remove("encPrivateKey")
      })
    }
    core.put("migrationHistoryScope", historyScope)
      .put("identities", identityRows)
      .put("contacts", root.optJSONArray("contacts") ?: JSONArray())
      .put("groups", root.optJSONArray("groups") ?: JSONArray())
      .put("groupMembers", root.optJSONArray("groupMembers") ?: JSONArray())
      .put("groupCryptoMeta", root.optJSONArray("groupCryptoMeta") ?: JSONArray())
      .put("groupViewRecords", root.optJSONArray("groupViewRecords") ?: JSONArray())

    val conversationRows = JSONArray()
    val inputConversations = root.optJSONArray("conversations") ?: JSONArray()
    for (index in 0 until inputConversations.length()) {
      val input = inputConversations.getJSONObject(index)
      conversationRows.put(JSONObject()
        .put("conversationId", input.optString("conversationId"))
        .put("kind", input.optString("kind").ifBlank { if (input.optString("groupId").isNotBlank()) "group" else "p2p" })
        .put("peerIdentityId", input.opt("peerIdentityId") ?: JSONObject.NULL)
        .put("groupId", input.opt("groupId") ?: JSONObject.NULL)
        .put("updatedAt", input.optLong("updatedAt"))
        .put("lastMessagePreview", input.opt("lastMessagePreview") ?: JSONObject.NULL)
        .put("unreadCount", input.optInt("unreadCount")))
    }
    core.put("conversations", conversationRows)

    val files = JSONArray()
    val inputFiles = root.optJSONArray("files") ?: JSONArray()
    for (index in 0 until inputFiles.length()) {
      val input = inputFiles.getJSONObject(index)
      val uri = importedUri("shared", input.optString("fileId"))
      val status = when {
        uri != null -> "completed"
        input.optString("status") == "completed" -> "announced"
        else -> input.optString("status")
      }
      files.put(JSONObject(input.toString()).put("localUri", uri ?: JSONObject.NULL).put("status", status))
    }
    core.put("files", files)

    val transfers = JSONArray()
    val inputTransfers = root.optJSONArray("fileTransfers") ?: JSONArray()
    for (index in 0 until inputTransfers.length()) {
      val input = inputTransfers.getJSONObject(index)
      val uri = importedUri("chat", input.optString("fileId"))
      transfers.put(JSONObject(input.toString())
        .put("localUri", uri ?: JSONObject.NULL)
        .put("bytesTransferred", if (uri != null) input.optLong("fileSize") else 0L)
        .put("status", if (uri != null) "completed" else "failed"))
    }
    core.put("fileTransfers", transfers)

    val messages = root.optJSONArray("messages") ?: JSONArray()
    val deliveries = root.optJSONArray("messageDeliveries") ?: JSONArray()
    val subscriptions = root.optJSONArray("plazaSubscriptions") ?: JSONArray()
    val plazaMessages = JSONArray()
    val inputPlazaMessages = root.optJSONArray("plazaMessages") ?: JSONArray()
    for (index in 0 until inputPlazaMessages.length()) {
      val input = inputPlazaMessages.getJSONObject(index)
      val key = NativeMessageCrypto.sha256("${input.optString("owner_id")}\u0000${input.optString("plaza_id")}\u0000${input.optString("message_id")}")
      val uri = importedUri("plaza", key)
      plazaMessages.put(JSONObject(input.toString())
        .put("local_uri", uri ?: JSONObject.NULL)
        .put("status", if (input.optString("status") == "sending") "failed" else input.optString("status")))
    }
    val plaza = JSONObject()
      .put("owners", exportedOwnerIds)
      .put("plazaSubscriptions", subscriptions)
      .put("plazaMessages", plazaMessages)
      .put("plazaLikes", root.optJSONArray("plazaLikes") ?: JSONArray())

    val secrets = LinkedHashMap<String, String>()
    for (index in 0 until identities.length()) {
      val identity = identities.getJSONObject(index)
      val id = identity.optString("identityId")
      identity.optString("privateKey").takeIf(String::isNotBlank)?.let { secrets["identity.private.$id"] = it }
      identity.optString("encPrivateKey").takeIf(String::isNotBlank)?.let { secrets["identity.enc.private.$id"] = it }
    }
    val groupSecrets = root.optJSONArray("groupSecrets") ?: JSONArray()
    for (index in 0 until groupSecrets.length()) {
      val group = groupSecrets.getJSONObject(index)
      val id = group.optString("groupId")
      group.optString("rootPrivateKey").takeIf { it.isNotBlank() && it != "null" }?.let { secrets["group.root.private.$id"] = it }
      val grantPrivate = group.optString("grantPrivateKey").takeIf { it.isNotBlank() && it != "null" }
      val grantPublic = group.optString("grantPublicKey").takeIf { it.isNotBlank() && it != "null" }
      if (grantPrivate != null && grantPublic != null) {
        secrets["group.grant.private.$id"] = grantPrivate
        secrets["group.grant.public.$id"] = grantPublic
      }
      val init = group.optJSONObject("initKey")
      if (init != null) secrets["group.init.$id"] = init.toString()
    }
    val fileKeys = root.optJSONArray("fileContentKeys") ?: JSONArray()
    for (index in 0 until fileKeys.length()) {
      val item = fileKeys.getJSONObject(index)
      val id = item.optString("fileId")
      val key = item.optString("contentKey")
      if (id.isNotBlank() && key.isNotBlank()) secrets["file.content.$id"] = key
    }

    val coreRows = identityRows.length() + (core.optJSONArray("contacts")?.length() ?: 0) +
      (core.optJSONArray("groups")?.length() ?: 0) + (core.optJSONArray("groupMembers")?.length() ?: 0) +
      conversationRows.length() + (core.optJSONArray("groupCryptoMeta")?.length() ?: 0) +
      (core.optJSONArray("groupViewRecords")?.length() ?: 0) + files.length() + transfers.length()
    val totalRows = coreRows + messages.length() + deliveries.length() + subscriptions.length() +
      plazaMessages.length() + (plaza.optJSONArray("plazaLikes")?.length() ?: 0)
    return Plan(core, messages, deliveries, plaza, secrets, NativeAppRepository.activeIdentityId(context).orEmpty(), preferredOwner, coreRows, totalRows.coerceAtLeast(1))
  }

  private fun hasIndependentHistory(context: Context, scope: JSONObject): Boolean {
    val conflicts = JSONObject(NativeAppRepository.migrationHistoryConflicts(
      context,
      scope.getJSONArray("messageIds").toString(),
      scope.getJSONArray("groupIds").toString(),
      scope.getJSONArray("plazaSubscriptions").toString(),
      scope.getJSONArray("plazaMessages").toString(),
    ))
    return conflicts.optBoolean("messages") || conflicts.optBoolean("groups") ||
      conflicts.optBoolean("plazaSubscriptions") || conflicts.optBoolean("plazaMessages")
  }

  private fun migrationHistoryScope(root: JSONObject): JSONObject {
    val sourceMessages = root.optJSONArray("messages") ?: JSONArray()
    val sourceGroups = root.optJSONArray("groups") ?: JSONArray()
    val sourcePlazaSubscriptions = root.optJSONArray("plazaSubscriptions") ?: JSONArray()
    val sourcePlazaMessages = root.optJSONArray("plazaMessages") ?: JSONArray()
    require(sourceMessages.length() <= 200_000 && sourceGroups.length() <= 200_000 &&
      sourcePlazaSubscriptions.length() <= 200_000 && sourcePlazaMessages.length() <= 200_000) {
      "Migration history scope is too large"
    }
    val messageIds = JSONArray()
    for (index in 0 until sourceMessages.length()) {
      val id = sourceMessages.getJSONObject(index).optString("messageId").trim()
      require(id.isNotBlank()) { "Migration message ID is invalid" }
      messageIds.put(id)
    }
    val groupIds = JSONArray()
    for (index in 0 until sourceGroups.length()) {
      val id = sourceGroups.getJSONObject(index).optString("groupId").trim()
      require(id.isNotBlank()) { "Migration group ID is invalid" }
      groupIds.put(id)
    }
    val subscriptionKeys = JSONArray()
    for (index in 0 until sourcePlazaSubscriptions.length()) {
      val row = sourcePlazaSubscriptions.getJSONObject(index)
      val owner = row.optString("owner_id").trim()
      val plaza = row.optString("plaza_id").trim()
      require(owner.isNotBlank() && plaza.isNotBlank()) { "Migration Plaza subscription is invalid" }
      subscriptionKeys.put(JSONArray().put(owner).put(plaza))
    }
    val messageKeys = JSONArray()
    for (index in 0 until sourcePlazaMessages.length()) {
      val row = sourcePlazaMessages.getJSONObject(index)
      val owner = row.optString("owner_id").trim()
      val plaza = row.optString("plaza_id").trim()
      val message = row.optString("message_id").trim()
      require(owner.isNotBlank() && plaza.isNotBlank() && message.isNotBlank()) { "Migration Plaza message key is invalid" }
      messageKeys.put(JSONArray().put(owner).put(plaza).put(message))
    }
    return JSONObject().put("messageIds", messageIds).put("groupIds", groupIds)
      .put("plazaSubscriptions", subscriptionKeys).put("plazaMessages", messageKeys)
  }

  private fun hasIndependentHistory(
    context: Context,
    messageIds: JSONArray,
    groupIds: JSONArray,
    plazaSubscriptions: JSONArray,
    plazaMessages: JSONArray,
  ): Boolean {
    require(messageIds.length() <= 200_000 && groupIds.length() <= 200_000 &&
      plazaSubscriptions.length() <= 200_000 && plazaMessages.length() <= 200_000) {
      "Migration history scope is too large"
    }
    val subscriptionKeys = JSONArray()
    for (index in 0 until plazaSubscriptions.length()) {
      val row = plazaSubscriptions.optJSONObject(index) ?: error("Migration Plaza subscription is invalid")
      val owner = row.optString("owner_id").trim()
      val plaza = row.optString("plaza_id").trim()
      require(owner.isNotBlank() && plaza.isNotBlank()) { "Migration Plaza subscription is invalid" }
      subscriptionKeys.put(JSONArray().put(owner).put(plaza))
    }
    val messageKeys = JSONArray()
    for (index in 0 until plazaMessages.length()) {
      val row = plazaMessages.optJSONObject(index) ?: error("Migration Plaza message is invalid")
      val owner = row.optString("owner_id").trim()
      val plaza = row.optString("plaza_id").trim()
      val message = row.optString("message_id").trim()
      require(owner.isNotBlank() && plaza.isNotBlank() && message.isNotBlank()) {
        "Migration Plaza message key is invalid"
      }
      messageKeys.put(JSONArray().put(owner).put(plaza).put(message))
    }
    val conflicts = JSONObject(NativeAppRepository.migrationHistoryConflicts(
      context, messageIds.toString(), groupIds.toString(), subscriptionKeys.toString(), messageKeys.toString(),
    ))
    return conflicts.optBoolean("messages") || conflicts.optBoolean("groups") ||
      conflicts.optBoolean("plazaSubscriptions") || conflicts.optBoolean("plazaMessages")
  }

  private fun readBundleRoot(context: Context, fileUri: String): JSONObject {
    val path = Uri.parse(fileUri).path?.takeIf(String::isNotBlank)
      ?: error("Migration plaintext file URI is invalid")
    val file = File(path).canonicalFile
    val cache = context.cacheDir.canonicalFile
    require(file.isFile && file.path.startsWith(cache.path + File.separator)) {
      "Migration plaintext file is outside the app cache"
    }
    return JSONObject(file.readText(Charsets.UTF_8))
  }

  private fun persistSecrets(context: Context, entries: Map<String, String>) {
    if (entries.isEmpty()) return
    NativeIdentityKeyVault(context).writeMany(entries)
    entries.keys.forEach { NativeLegacySecureStoreSecret.delete(context, it) }
  }

  private fun importMessageBatch(
    context: Context,
    plan: Plan,
    offset: Int,
    completedRows: Int,
    progress: (Int, Int) -> Unit,
    complete: (Throwable?, Int) -> Unit,
  ) {
    val count = maxOf(plan.messages.length(), plan.deliveries.length())
    if (offset >= count) {
      complete(null, completedRows)
      return
    }
    val batchMessages = JSONArray()
    val batchDeliveries = JSONArray()
    for (i in offset until minOf(offset + MESSAGE_BATCH_SIZE, plan.messages.length())) batchMessages.put(plan.messages.getJSONObject(i))
    for (i in offset until minOf(offset + MESSAGE_BATCH_SIZE, plan.deliveries.length())) batchDeliveries.put(plan.deliveries.getJSONObject(i))
    val batchRows = batchMessages.length() + batchDeliveries.length()
    NativeChatMutations.importMigrationMessageBatch(context, JSONObject()
      .put("messages", batchMessages).put("deliveries", batchDeliveries).toString()) { error ->
      if (error != null) complete(error, completedRows)
      else {
        val next = completedRows + batchRows
        progress(next, plan.totalRows)
        importMessageBatch(context, plan, offset + MESSAGE_BATCH_SIZE, next, progress, complete)
      }
    }
  }

  private fun importPlaza(
    context: Context,
    plan: Plan,
    completedRows: Int,
    progress: (Int, Int) -> Unit,
    complete: (Throwable?, Int) -> Unit,
  ) {
    val rows = (plan.plaza.optJSONArray("plazaSubscriptions")?.length() ?: 0) +
      (plan.plaza.optJSONArray("plazaMessages")?.length() ?: 0) +
      (plan.plaza.optJSONArray("plazaLikes")?.length() ?: 0)
    if (rows == 0) {
      complete(null, completedRows)
      return
    }
    NativeChatMutations.importPlazaMigration(context, plan.plaza.toString()) { error ->
      if (error == null) {
        val next = completedRows + rows
        progress(next, plan.totalRows)
        complete(null, next)
      } else complete(error, completedRows)
    }
  }

  private fun finish(
    context: Context,
    plan: Plan,
    completedRows: Int,
    progress: (Int, Int) -> Unit,
    complete: (String?, Throwable?) -> Unit,
  ) {
    if (plan.previousOwner.isNotBlank() || plan.preferredOwner.isNullOrBlank()) {
      progress(plan.totalRows, plan.totalRows)
      complete(migrationOutcome(context, plan), null)
      return
    }
    NativeChatMutations.activateIdentity(context, plan.preferredOwner) { _, error ->
      if (error == null) progress(plan.totalRows, plan.totalRows)
      complete(if (error == null) migrationOutcome(context, plan) else null, error)
    }
  }

  private fun migrationOutcome(context: Context, plan: Plan): String {
    val identities = plan.core.optJSONArray("identities") ?: JSONArray()
    val importedIds = JSONArray()
    val importedNicknames = JSONArray()
    for (index in 0 until identities.length()) {
      val identity = identities.getJSONObject(index)
      importedIds.put(identity.optString("identityId"))
      importedNicknames.put(identity.optString("nickname"))
    }
    val activeId = NativeAppRepository.activeIdentityId(context)?.takeIf { it.isNotBlank() }
    val activeNickname = activeId?.let { id ->
      NativeAppRepository.identity(context, id)?.let { raw -> JSONObject(raw).optString("nickname").takeIf(String::isNotBlank) }
    }
    val plazaMessages = plan.plaza.optJSONArray("plazaMessages")?.length() ?: 0
    return JSONObject()
      .put("identityCount", identities.length())
      .put("messageCount", plan.messages.length() + plazaMessages)
      .put("activeIdentityId", activeId ?: JSONObject.NULL)
      .put("activeNickname", activeNickname ?: JSONObject.NULL)
      .put("importedIdentityIds", importedIds)
      .put("importedNicknames", importedNicknames)
      .put("preferredImportedIdentityId", plan.preferredOwner ?: JSONObject.NULL)
      .toString()
  }
}
