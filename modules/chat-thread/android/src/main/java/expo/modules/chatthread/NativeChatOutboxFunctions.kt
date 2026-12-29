package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch

/** Keep outbox control-message registrations out of ChatThreadModule.definition. */
internal fun ModuleDefinitionBuilder.registerNativeChatOutboxFunctions(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit,
) {
  ChatOnCreate {
    NativeLanTransportDispatch.attachPeerDiscoveredReceiver { peer -> NativeChatOutboxScheduler.onPeerDiscovered(contextForCall(), peer) }
    NativeLanTransportDispatch.attachPeerMetadataReceiver { peerJson ->
      NativeChatOutboxScheduler.syncDiscoveredPeerMetadata(contextForCall(), peerJson) { owner, result ->
        emit("onNativePeerMetadataSynced", mapOf("ownerIdentityId" to owner, "result" to result))
      }
    }
    NativeLanTransportDispatch.attachDiscoveryStartedReceiver { NativeChatOutboxScheduler.onDiscoveryStarted(contextForCall()) }
    NativeLanTransportDispatch.attachLanStateReceiver { available ->
      NativeChatOutboxScheduler.onLanStateChanged(contextForCall(), available)
    }
    NativeChatOutboxScheduler.setForeground(contextForCall(), true)
  }
  ChatOnActivityEntersForeground { NativeChatOutboxScheduler.setForeground(contextForCall(), true) }
  ChatOnActivityEntersBackground { NativeChatOutboxScheduler.setForeground(contextForCall(), false) }
  ChatOnDestroy {
    NativeLanTransportDispatch.attachPeerDiscoveredReceiver(null)
    NativeLanTransportDispatch.attachPeerMetadataReceiver(null)
    NativeLanTransportDispatch.attachDiscoveryStartedReceiver(null)
    NativeLanTransportDispatch.attachLanStateReceiver(null)
    NativeChatOutboxScheduler.setForeground(contextForCall(), false)
  }

  AsyncFunction("flushNativeOutbox") { self: String, installation: String, now: Double, discoveryWindowMs: Double, inboundWindowMs: Double, perPeerLimit: Int, globalLimit: Int, promise: Promise ->
    NativeChatOutboxRuntime.flush(contextForCall(), self, installation, now.toLong(), discoveryWindowMs.toLong(), inboundWindowMs.toLong(), perPeerLimit, globalLimit) { result, error ->
      if (error != null) promise.reject("E_CHAT_OUTBOX_FLUSH", error.message, error) else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("flushNativeChatOutboxNow") { promise: Promise ->
    NativeChatOutboxScheduler.requestImmediateFlush(contextForCall()) { count -> promise.resolve(count) }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("sendAckRequestNative") { self: String, installation: String, peer: String, host: String, port: Int, targetMessageId: String, promise: Promise ->
    NativeChatMutations.sendAckRequestNative(self, installation, peer, host, port, targetMessageId) { error ->
      if (error != null) promise.reject("E_CHAT_ACK_REQUEST", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("sendAckRequestsNative") { self: String, installation: String, peer: String, host: String, port: Int, targetMessageIdsJson: String, promise: Promise ->
    NativeChatMutations.sendAckRequestsNative(self, installation, peer, host, port, targetMessageIdsJson) { error ->
      if (error != null) promise.reject("E_CHAT_ACK_REQUEST_BATCH", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}
