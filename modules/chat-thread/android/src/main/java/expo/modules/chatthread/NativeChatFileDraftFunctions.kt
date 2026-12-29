package expo.modules.chatthread

import android.content.Context
import org.json.JSONObject
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

internal fun ModuleDefinitionBuilder.registerNativeChatFileDraftFunctions(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit,
) {
  AsyncFunction("sendChatAttachmentFromNative") { raw: String, promise: Promise ->
    NativeChatAttachmentSender.start(contextForCall(), raw, emit) { result, error ->
      if (error != null) promise.reject("E_CHAT_FILE_SEND", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("createOutgoingChatFileDraft") { raw: String, promise: Promise ->
    NativeChatMutations.createOutgoingChatFileDraft(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_CHAT_FILE_DRAFT_CREATE", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("finalizeOutgoingChatFileDraft") { raw: String, promise: Promise ->
    NativeChatMutations.finalizeOutgoingChatFileDraft(contextForCall(), raw) { result, error ->
      if (error != null) promise.reject("E_CHAT_FILE_DRAFT_FINALIZE", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("buildOutgoingChatFileDescriptor") { raw: String ->
    val value = JSONObject(raw)
    val fileId = value.getString("fileId").trim()
    val fileName = value.getString("fileName").trim()
    val fileSize = value.getLong("fileSize")
    val fileHash = value.getString("fileHash").lowercase()
    val mime = value.optString("mime", "application/octet-stream").trim().lowercase()
    require(fileId.matches(Regex("[a-f0-9]{32}")) && fileName.isNotBlank())
    require(fileSize >= 0L && fileHash.matches(Regex("[a-f0-9]{64}")) && mime.isNotBlank())
    val descriptor = JSONObject()
      .put("v", 1).put("fileId", fileId).put("fileName", fileName)
      .put("fileSize", fileSize).put("fileHash", fileHash)
      .put("hashAlg", "sha256").put("mime", mime)
    val width = value.optDouble("width", 0.0)
    val height = value.optDouble("height", 0.0)
    if (width.isFinite() && height.isFinite() && width > 0.0 && height > 0.0) {
      descriptor.put("w", width).put("h", height)
    }
    val replyTo = value.optJSONObject("replyTo")
    if (replyTo != null) descriptor.put("replyTo", replyTo)
    val icon = when {
      mime.startsWith("image/") -> "🖼"
      mime.startsWith("video/") -> "🎬"
      else -> "📎"
    }
    JSONObject().put("descriptor", descriptor.toString())
      .put("preview", "$icon $fileName").toString()
  }

  AsyncFunction("persistOutgoingChatFileDraft") { raw: String, promise: Promise ->
    NativeChatMutations.persistOutgoingChatFileDraft(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_CHAT_FILE_DRAFT", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("recoverInterruptedOutgoingChatFileDrafts") { promise: Promise ->
    NativeChatMutations.recoverInterruptedOutgoingChatFileDrafts(contextForCall()) { error ->
      if (error != null) promise.reject("E_CHAT_FILE_DRAFT_RECOVERY", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("failOutgoingChatFileDraft") { messageId: String, fileId: String, promise: Promise ->
    NativeChatMutations.failOutgoingChatFileDraft(contextForCall(), messageId, fileId) { error ->
      if (error != null) promise.reject("E_CHAT_FILE_DRAFT_FAIL", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("updateChatFileProgress") { fileId: String, bytes: Double, total: Double, promise: Promise ->
    NativeChatMutations.updateChatFileProgress(contextForCall(), fileId, bytes.toLong(), total.toLong()) { error ->
      if (error != null) promise.reject("E_CHAT_FILE_PROGRESS", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("updateChatFileProgressBatch") { raw: String, promise: Promise ->
    NativeChatMutations.updateChatFileProgressBatch(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_CHAT_FILE_PROGRESS", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("completeOutgoingChatFileTransfer") { fileId: String, fileSize: Double, updatedAt: Double, promise: Promise ->
    NativeChatMutations.completeOutgoingChatFileTransfer(contextForCall(), fileId, fileSize.toLong(), updatedAt.toLong()) { error ->
      if (error != null) promise.reject("E_CHAT_FILE_COMPLETE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}
