package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

/** High-level Android chat sends executed by the native session rather than RN's hidden controller. */
internal fun ModuleDefinitionBuilder.registerNativeChatSendFunctions(contextForCall: () -> Context) {
  AsyncFunction("sendP2pTextFromNativeSession") { conversationId: String, plaintext: String, replyToJson: String?, promise: Promise ->
    NativeChatMutations.sendP2pTextFromNativeSession(contextForCall(), conversationId, plaintext, replyToJson) { messageId, error ->
      if (error != null) promise.reject("E_NATIVE_P2P_TEXT_SEND", error.message, error)
      else promise.resolve(messageId)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sealP2pFileDescriptorFromNativeSession") { conversationId: String, messageId: String, orderId: String, createdAt: Double, plaintext: String, promise: Promise ->
    NativeChatMutations.sealP2pFileDescriptorFromNativeSession(contextForCall(), conversationId, messageId, orderId, createdAt.toLong(), plaintext) { sealed, error ->
      if (error != null) promise.reject("E_NATIVE_P2P_FILE_SEAL", error.message, error)
      else promise.resolve(sealed)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sendGroupTextFromNativeSession") { conversationId: String, plaintext: String, replyToJson: String?, promise: Promise ->
    NativeChatMutations.sendGroupTextFromNativeSession(contextForCall(), conversationId, plaintext, replyToJson) { messageId, error ->
      if (error != null) promise.reject("E_NATIVE_GROUP_TEXT_SEND", error.message, error)
      else promise.resolve(messageId)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("dispatchGroupFileFromNativeSession") { messageId: String, promise: Promise ->
    NativeChatMutations.dispatchGroupFileFromNativeSession(contextForCall(), messageId) { queued, error ->
      if (error != null) promise.reject("E_NATIVE_GROUP_FILE_DISPATCH", error.message, error)
      else promise.resolve(queued)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("dispatchP2pFileFromNativeSession") { messageId: String, promise: Promise ->
    NativeChatMutations.dispatchP2pFileFromNativeSession(contextForCall(), messageId) { queued, error ->
      if (error != null) promise.reject("E_NATIVE_P2P_FILE_DISPATCH", error.message, error)
      else promise.resolve(queued)
    }
  }.runOnQueue(Queues.MAIN)
}
