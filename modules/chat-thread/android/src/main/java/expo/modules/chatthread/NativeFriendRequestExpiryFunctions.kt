package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

/** Keep the maintenance API registration out of ChatThreadModule.definition's JVM method. */
internal fun ModuleDefinitionBuilder.registerNativeFriendRequestExpiryFunctions(
  contextForCall: () -> Context,
  expiry: NativeFriendRequestExpiry,
  onModuleDestroy: () -> Unit,
) {
  AsyncFunction("setFriendRequestExpiryActive") { enabled: Boolean ->
    expiry.setActive(contextForCall(), enabled)
  }.runOnQueue(Queues.MAIN)
  ChatOnActivityEntersForeground { expiry.setForeground(true) }
  ChatOnActivityEntersBackground { expiry.setForeground(false) }
  ChatOnDestroy {
    expiry.close()
    onModuleDestroy()
  }
}
