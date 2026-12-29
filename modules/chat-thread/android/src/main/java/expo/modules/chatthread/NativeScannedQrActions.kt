package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeRoomPresentation
import expo.modules.lantransport.NativeScannedQrPayloads
import org.json.JSONObject

/** Dispatches QR confirmations to native owners; migration and Plaza remain native-owned route handoffs. */
internal fun ModuleDefinitionBuilder.registerNativeScannedQrActions(contextForCall: () -> Context) {
  AsyncFunction("confirmScannedQrActionNative") { kind: String, token: String?, identityJson: String?, promise: Promise ->
    val context = contextForCall().applicationContext
    when (kind) {
      "identity" -> {
        val identity = runCatching { JSONObject(identityJson ?: "{}") }.getOrElse {
          promise.reject("E_QR_IDENTITY", "Scanned identity is invalid", it); return@AsyncFunction
        }
        val peer = identity.optString("identityId").trim().lowercase()
        if (!peer.matches(Regex("[a-f0-9]{32}"))) {
          promise.reject("E_QR_IDENTITY", "Scanned identity is incomplete", null); return@AsyncFunction
        }
        dispatchNativeProfileFriendRequest(
          context,
          expectedOwnerIdentityId = "",
          peerIdentityId = peer,
          publicKey = identity.optString("publicKey"),
          encPublicKey = identity.optString("encPublicKey"),
          nickname = identity.optString("nickname"),
        ) { sent, error ->
          if (error != null) promise.reject("E_QR_IDENTITY_SEND", error.message, error)
          else promise.resolve(sent)
        }
      }
      "group_discover", "group_invite" -> {
        val qrToken = token?.trim().orEmpty()
        if (qrToken.isBlank()) {
          promise.reject("E_QR_GROUP_TOKEN", "Scanned group QR is unavailable", null); return@AsyncFunction
        }
        NativeChatMutations.requestGroupJoinFromQr(context, JSONObject().put("scanToken", qrToken).toString()) { accepted, error ->
          if (error != null) promise.reject("E_QR_GROUP_JOIN", error.message, error)
          else promise.resolve(accepted)
        }
      }
      "file_ticket" -> rememberScannedFileTicketNative(context, token?.trim().orEmpty()) { error ->
        if (error != null) promise.reject("E_QR_FILE_IMPORT", error.message, error)
        else promise.resolve(true)
      }
      "room_passphrase" -> {
        val qrToken = token?.trim().orEmpty()
        if (qrToken.isBlank()) {
          promise.reject("E_QR_ROOM_TOKEN", "Scanned Room QR is unavailable", null); return@AsyncFunction
        }
        NativeRoomPresentation.importScannedQr(qrToken) { imported, message ->
          if (!imported) promise.reject("E_QR_ROOM_IMPORT", message ?: "Could not import Room QR", null)
          else promise.resolve(true)
        }
      }
      // These kinds are deliberately route-only. Migration handshake and Plaza
      // membership each have their own native session owners and route lifecycle.
      "migration", "plaza" -> promise.resolve(true)
      else -> promise.reject("E_QR_ACTION_KIND", "Unsupported scanned QR action", null)
    }
  }.runOnQueue(Queues.MAIN)
}

internal fun rememberScannedFileTicketNative(context: Context, token: String, complete: (Throwable?) -> Unit) {
  val raw = token.trim().takeIf { it.isNotEmpty() }?.let(NativeScannedQrPayloads::consumeFileTicketPayload)
  if (raw == null) {
    complete(IllegalArgumentException("Scanned file ticket expired or was already used"))
    return
  }
  runCatching {
    val qr = JSONObject(raw)
    val announcement = JSONObject()
      .put("fileId", qr.getString("fileId"))
      .put("fileName", qr.getString("fileName"))
      .put("fileSize", qr.getLong("fileSize"))
      .put("fileHash", qr.getString("fileHash"))
      .put("expiredAt", qr.getLong("expiredAt"))
      .put("senderIdentityId", qr.getString("senderIdentityId"))
      .put("fileTicket", qr.getString("fileTicket"))
      .put("localUri", JSONObject.NULL)
      .put("conversationId", JSONObject.NULL)
      .put("groupId", JSONObject.NULL)
      .put("status", "announced")
      .put("createdAt", System.currentTimeMillis())
      .put("pullHost", qr.optString("host").takeIf { it.isNotBlank() } ?: JSONObject.NULL)
      .put("pullPort", if (qr.has("port") && !qr.isNull("port")) qr.getInt("port") else JSONObject.NULL)
      .put("pullQuicPort", if (qr.has("quicPort") && !qr.isNull("quicPort")) qr.getInt("quicPort") else JSONObject.NULL)
      .put("pullQuicCertFp", qr.optString("quicCertFp").takeIf { it.isNotBlank() } ?: JSONObject.NULL)
    JSONObject().put("announcement", announcement)
      .put("contentKey", qr.optString("contentKey").takeIf { it.isNotBlank() } ?: JSONObject.NULL).toString()
  }.onSuccess { payload ->
    NativeChatMutations.rememberRemoteFileTicket(context, payload) { error ->
      complete(error)
    }
  }.onFailure(complete)
}
