package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch

/** Routes Android receipt ACKs directly to native validation and the SQLite transaction. */
internal fun ModuleDefinitionBuilder.registerNativeInboundAckDispatch(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit,
) {
  ChatOnCreate {
    val context = contextForCall().applicationContext
    NativeLanTransportDispatch.attachInboundAckReceiver { raw ->
      val owner = runCatching { NativeAppRepository.setting(context, "activeIdentityId") }.getOrNull().orEmpty()
      // Consume receipts while there is no selected owner. Forwarding them to
      // RN could apply an ACK using a stale provider identity during a switch.
      if (owner.isBlank()) return@attachInboundAckReceiver true
      NativeChatMutations.processInboundAck(context, raw, owner) { committed, error ->
        if (error != null) {
          android.util.Log.w("NativeInboundAck", "ACK processing failed", error)
        } else if (committed) {
          emit("onNativeAckCommitted", mapOf("ownerIdentityId" to owner))
        }
      }
      true
    }
  }
  ChatOnDestroy { NativeLanTransportDispatch.attachInboundAckReceiver(null) }
}
