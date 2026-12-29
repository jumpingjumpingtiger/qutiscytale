package expo.modules.chatthread

import android.util.Log
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import java.util.WeakHashMap

/**
 * Expo stores one listener per event in ModuleDefinitionBuilder. Collect our
 * independent registrations before installing the single listener for each event.
 */
private class ChatLifecycle {
  val create = mutableListOf<() -> Unit>()
  val destroy = mutableListOf<() -> Unit>()
  val foreground = mutableListOf<() -> Unit>()
  val background = mutableListOf<() -> Unit>()
}

private val chatLifecycles = WeakHashMap<ModuleDefinitionBuilder, ChatLifecycle>()
private fun ModuleDefinitionBuilder.lifecycle(): ChatLifecycle =
  synchronized(chatLifecycles) { chatLifecycles.getOrPut(this) { ChatLifecycle() } }

internal fun ModuleDefinitionBuilder.ChatOnCreate(body: () -> Unit) { lifecycle().create.add(body) }
internal fun ModuleDefinitionBuilder.ChatOnDestroy(body: () -> Unit) { lifecycle().destroy.add(body) }
internal fun ModuleDefinitionBuilder.ChatOnActivityEntersForeground(body: () -> Unit) { lifecycle().foreground.add(body) }
internal fun ModuleDefinitionBuilder.ChatOnActivityEntersBackground(body: () -> Unit) { lifecycle().background.add(body) }

internal fun ModuleDefinitionBuilder.installChatLifecycle() {
  val callbacks = synchronized(chatLifecycles) { chatLifecycles.remove(this) } ?: return
  fun runCallbacks(event: String, handlers: List<() -> Unit>) {
    handlers.forEach { handler ->
      try { handler() } catch (error: Exception) {
        Log.e("LLCHAT_LIFECYCLE", "Chat lifecycle callback failed: $event", error)
      }
    }
  }
  OnCreate { runCallbacks("create", callbacks.create) }
  OnDestroy { runCallbacks("destroy", callbacks.destroy.asReversed()) }
  OnActivityEntersForeground { runCallbacks("foreground", callbacks.foreground) }
  OnActivityEntersBackground { runCallbacks("background", callbacks.background.asReversed()) }
}
