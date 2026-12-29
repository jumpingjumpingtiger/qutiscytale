package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import org.json.JSONObject
import org.json.JSONArray
import expo.modules.lantransport.NativeIdentityKeyVault
import expo.modules.lantransport.NativeLanTransportDispatch

internal object NativeFileTicketQrPayload {
  fun build(context: Context, fileIdRaw: String): JSONObject {
    val fileId = fileIdRaw.trim().lowercase()
    require(Regex("^[a-f0-9]{32}$").matches(fileId)) { "File ticket is invalid" }
    val owner = NativeAppRepository.setting(context, "activeIdentityId").orEmpty().trim().lowercase()
    require(Regex("^[a-f0-9]{32}$").matches(owner)) { "Active identity unavailable" }
    val rows = JSONArray(NativeChatSessionStore.fileAnnouncements(context))
    val file = (0 until rows.length()).asSequence().map(rows::getJSONObject).firstOrNull { it.optString("file_id") == fileId }
      ?: throw IllegalStateException("File ticket not found")
    require(file.optString("sender_identity_id") == owner) { "Only the active identity can share this file" }
    require(!file.isNull("local_uri") && file.optString("local_uri").isNotBlank() && file.optLong("expired_at") > System.currentTimeMillis()) { "File ticket is unavailable or expired" }
    val contentKey = NativeIdentityKeyVault(context.applicationContext).read("file.content.$fileId")
      ?.trim()?.lowercase()?.takeIf { Regex("^[a-f0-9]{64}$").matches(it) }
      ?: throw IllegalStateException("File content key is unavailable")
    val payload = JSONObject()
      .put("kind", "file_ticket")
      .put("fileId", fileId)
      .put("fileTicket", file.getString("file_ticket"))
      .put("fileName", file.getString("file_name"))
      .put("fileSize", file.getLong("file_size"))
      .put("fileHash", file.getString("file_hash"))
      .put("expiredAt", file.getLong("expired_at"))
      .put("senderIdentityId", owner)
      .put("contentKey", contentKey)
    val endpoint = NativeLanTransportDispatch.localEndpoint()
    val host = endpoint?.get("host") as? String
    val port = (endpoint?.get("port") as? Number)?.toInt() ?: 0
    val quicPort = (endpoint?.get("quicPort") as? Number)?.toInt() ?: 0
    val cert = (endpoint?.get("quicCertFp") as? String)?.trim()?.lowercase().orEmpty()
    if (!host.isNullOrBlank() && port in 1..65535 && quicPort in 1..65535 && Regex("^[a-f0-9]{64}$").matches(cert)) {
      payload.put("host", host).put("port", port).put("quicPort", quicPort).put("quicCertFp", cert)
    }
    return payload
  }
}

/** Keep Me/Files picker processing behind the native file task and SQLite owners. */
internal fun ModuleDefinitionBuilder.registerNativeFileAnnouncementFunctions(contextForCall: () -> Context) {
  AsyncFunction("announcePickedFileNative") { requestJson: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.announcePickedFile(context, requestJson) { result, error ->
      if (error != null) promise.reject("E_FILE_ANNOUNCEMENT_CREATE", error.message, error)
      else promise.resolve(result ?: JSONObject().toString())
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("refreshLocalFileTicketNative") { fileId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.refreshLocalFileTicket(context, fileId) { result, error ->
      if (error != null) promise.reject("E_FILE_TICKET_REFRESH", error.message, error)
      else promise.resolve(result ?: JSONObject().toString())
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("deleteFileAnnouncementNative") { fileId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.deleteFileAnnouncementNative(context, fileId) { error ->
      if (error != null) promise.reject("E_FILE_ANNOUNCEMENT_DELETE", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("completeFileDownloadNative") { requestJson: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.completeFileDownloadNative(context, requestJson) { result, error ->
      if (error != null) promise.reject("E_FILE_DOWNLOAD_VERIFY", error.message, error)
      else promise.resolve(result ?: JSONObject().toString())
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("beginFileDownloadNative") { fileId: String, ticket: String, sender: String, expectedOwner: String, expectedSize: Long, expectedHash: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.beginFileDownloadNative(context, fileId, ticket, sender, expectedOwner, expectedSize, expectedHash) { error ->
      if (error != null) promise.reject("E_FILE_DOWNLOAD_START", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("failFileDownloadNative") { fileId: String, ticket: String, sender: String, expectedOwner: String, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.failFileDownloadNative(context, fileId, ticket, sender, expectedOwner) { error ->
      if (error != null) promise.reject("E_FILE_DOWNLOAD_FAIL", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("expireFileTicketNative") { fileId: String, ticket: String, sender: String, expectedOwner: String, now: Long, promise: Promise ->
    val context = contextForCall()
    NativeChatMutations.expireFileTicketNative(context, fileId, ticket, sender, expectedOwner, now) { error ->
      if (error != null) promise.reject("E_FILE_TICKET_EXPIRE", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}
