package expo.modules.chatthread

import android.content.Context
import android.util.Log
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONObject

/** Commits inbound Android Plaza packets in the native storage lane before notifying the UI. */
internal fun ModuleDefinitionBuilder.registerNativePlazaPacketDispatch(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit,
) {
  AsyncFunction("sendPlazaMessageNative") { ownerId: String, plazaId: String, text: String, quoteJson: String?, fileJson: String?, localUri: String?, promise: Promise ->
    NativeChatMutations.sendPlazaMessageNative(contextForCall(), ownerId, plazaId, text, quoteJson, fileJson, localUri,
      complete = { result, error ->
        if (error != null) promise.reject("E_CHAT_PLAZA_SEND", error.message, error)
        else promise.resolve(result)
      },
    )
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sendPlazaAttachmentNative") { ownerId: String, plazaId: String, requestJson: String, promise: Promise ->
    val request = runCatching { JSONObject(requestJson) }.getOrElse {
      promise.reject("E_CHAT_PLAZA_ATTACHMENT_SEND", it.message, it)
      return@AsyncFunction
    }
    NativeChatMutations.sendPlazaAttachmentNative(
      contextForCall(), ownerId, plazaId, request.optString("text"),
      if (request.isNull("quoteJson")) null else request.optString("quoteJson").takeIf { it.isNotBlank() },
      request.optString("sourceUri"), request.optString("fileName"), request.optString("mimeType"),
      request.optDouble("width").takeIf { request.has("width") && !request.isNull("width") },
      request.optDouble("height").takeIf { request.has("height") && !request.isNull("height") },
      complete = { result, error ->
        if (error != null) promise.reject("E_CHAT_PLAZA_ATTACHMENT_SEND", error.message, error) else promise.resolve(result)
      },
    )
  }.runOnQueue(Queues.MAIN)
  ChatOnCreate {
    val context = contextForCall().applicationContext
    NativeLanTransportDispatch.attachPlazaPacketReceiver { packetJson, uri ->
      val owner = runCatching { NativeAppRepository.setting(context, "activeIdentityId") }.getOrNull().orEmpty()
      NativeChatMutations.processIncomingPlazaPacket(
        context,
        owner,
        packetJson,
        uri,
      ) { rawResult, error ->
        if (error != null || rawResult == null) {
          if (error != null) Log.e("LLCHAT_PLAZA", "Inbound Plaza packet commit failed", error)
          if (uri != null) NativeLanTransportDispatch.removePlazaFiles(listOf(uri))
          emit("onNativePlazaPacketError", mapOf("message" to (error?.message ?: "Plaza packet could not be committed")))
          return@processIncomingPlazaPacket
        }
        val result = runCatching { JSONObject(rawResult) }.getOrNull()
        if (result == null) {
          if (uri != null) NativeLanTransportDispatch.removePlazaFiles(listOf(uri))
          emit("onNativePlazaPacketError", mapOf("message" to "Native Plaza result was invalid"))
          return@processIncomingPlazaPacket
        }
        if (result.optBoolean("discardUri") && uri != null) {
          NativeLanTransportDispatch.removePlazaFiles(listOf(uri))
        }
        if (result.optString("kind") == "inserted") {
          // Current Android surfaces query SQLite natively; send only the
          // invalidation key and compact badge/notice snapshot, not room data.
          val activitySnapshot = runCatching {
            NativeActivityNoticeRepository.snapshot(NativeChatSessionStore.readDatabase(context), includeNotices = false)
          }.getOrNull()
          emit("onNativePlazaPacketCommitted", mapOf(
            "ownerId" to owner,
            "plazaId" to result.optString("plazaId"),
            "activitySnapshot" to activitySnapshot,
          ))
        }
      }
    }
  }
  ChatOnDestroy {
    NativeLanTransportDispatch.attachPlazaPacketReceiver(null)
    NativePlazaReadingState.set("", null)
  }
}
