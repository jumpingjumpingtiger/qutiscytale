package expo.modules.chatthread

import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

/** Keep file-queue registrations out of ChatThreadModule.definition's JVM method. */
internal fun ModuleDefinitionBuilder.registerNativeChatFilePullQueueFunctions(contextForCall: () -> android.content.Context) {
  AsyncFunction("setChatFilePullOwner") { identityId: String -> NativeChatFilePullQueue.setOwner(identityId) }
    .runOnQueue(Queues.MAIN)
  AsyncFunction("enqueueChatFilePull") { raw: String -> NativeChatFilePullQueue.enqueueAndRun(contextForCall(), raw) }
    .runOnQueue(Queues.MAIN)
  AsyncFunction("enqueueChatFilePullBatch") { raw: String -> NativeChatFilePullQueue.enqueueBatchAndRun(contextForCall(), raw) }
    .runOnQueue(Queues.MAIN)
  AsyncFunction("completeChatFilePull") { fileId: String -> NativeChatFilePullQueue.complete(fileId) }
    .runOnQueue(Queues.MAIN)
}
