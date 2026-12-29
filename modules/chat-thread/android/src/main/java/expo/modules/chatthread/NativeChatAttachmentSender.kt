package expo.modules.chatthread

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONObject
import java.io.File

/** Native attachment draft, copy/hash, finalization and transport dispatch lane. */
internal object NativeChatAttachmentSender {
  fun start(
    context: Context,
    raw: String,
    emit: (String, Map<String, Any?>) -> Unit = { _, _ -> },
    onDraftCreated: (String) -> Unit = {},
    complete: (String?, Throwable?) -> Unit,
  ) {
    val request = JSONObject(raw)
    val sourceUri = request.getString("sourceUri").trim()
    val fileName = request.optString("fileName", "attachment").trim().ifBlank { "attachment" }
    NativeChatMutations.createOutgoingChatFileDraft(context, raw) { draftJson, draftError ->
      if (draftError != null || draftJson.isNullOrBlank()) {
        complete(null, draftError ?: IllegalStateException("Could not create attachment draft"))
        return@createOutgoingChatFileDraft
      }
      val draft = JSONObject(draftJson)
      val transfer = draft.getJSONObject("transfer")
      val fileId = transfer.getString("fileId")
      val messageId = transfer.getString("messageId")
      runCatching { onDraftCreated(draftJson) }
      val safeName = fileName.replace(Regex("[^\\w.\\-]+"), "_").take(80).ifBlank { "file.bin" }
      val destination = File(context.filesDir, "LanLocalChat/chat-files/$fileId-$safeName")
      val destinationUri = Uri.fromFile(destination).toString()
      NativeAttachmentTasks.enqueue(context, sourceUri, destinationUri, fileId,
        { progress ->
          val bytes = (progress["bytes"] as? Number)?.toLong() ?: 0L
          val total = (progress["total"] as? Number)?.toLong() ?: 0L
          NativeChatMutations.updateChatFileProgress(context, fileId, bytes, total) { error ->
            if (error != null) Log.w("ChatThread", "Could not persist native chat attachment progress", error)
          }
          runCatching { emit("onChatFileCopyProgress", progress) }
        }, { prepared ->
          prepared.fold(onSuccess = { file ->
            val finalize = JSONObject().put("fileId", fileId).put("localUri", file["localUri"])
              .put("fileSize", file["fileSize"]).put("fileHash", file["fileHash"])
            var width = request.optDouble("width", 0.0)
            var height = request.optDouble("height", 0.0)
            if ((width <= 0.0 || height <= 0.0) && request.optString("mime").startsWith("image/")) {
              val path = Uri.parse(file["localUri"] as? String ?: "").path
              if (!path.isNullOrBlank()) {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, options)
                if (options.outWidth > 0 && options.outHeight > 0) {
                  width = options.outWidth.toDouble()
                  height = options.outHeight.toDouble()
                }
              }
            }
            if (width.isFinite() && height.isFinite() && width > 0 && height > 0) {
              finalize.put("width", width).put("height", height)
            }
            NativeChatMutations.finalizeOutgoingChatFileDraft(context, finalize.toString()) { result, error ->
              if (error != null || result.isNullOrBlank()) {
                NativeChatMutations.failOutgoingChatFileDraft(context, messageId, fileId) { }
                complete(null, error ?: IllegalStateException("Could not finish attachment"))
              } else {
                val completed = JSONObject(result)
                val completedMessage = completed.optJSONObject("message")
                val completedTransfer = completed.optJSONObject("transfer")
                if (!completed.optBoolean("nativeAnnounced") && completedMessage != null && completedTransfer != null) {
                  val announced = NativeLanTransportDispatch.announceChatFile(mapOf(
                    "fileId" to fileId,
                    "fileTicket" to fileId,
                    "localUri" to completedTransfer.optString("localUri"),
                    "fileName" to completedTransfer.optString("fileName"),
                    "fileSize" to completedTransfer.optLong("fileSize"),
                    "fileHash" to completedTransfer.optString("fileHash"),
                    "expiredAt" to System.currentTimeMillis() + NativeDeliveryRetention.FILE_MAX_TTL,
                  ))
                  if (announced) {
                    if (completedMessage.isNull("groupId")) {
                      NativeChatMutations.dispatchP2pFileFromNativeSession(context, messageId) { _, _ -> }
                    } else {
                      NativeChatMutations.dispatchGroupFileFromNativeSession(context, messageId) { _, _ -> }
                    }
                  }
                }
                complete(result, null)
              }
            }
          }, onFailure = { error ->
            NativeChatMutations.failOutgoingChatFileDraft(context, messageId, fileId) {
              complete(null, error)
            }
          })
        })
    }
  }
}
