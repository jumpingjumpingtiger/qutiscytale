package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder

/** Keep activity-notice reads and their app-shell snapshot out of the main module definition. */
internal fun ModuleDefinitionBuilder.registerNativeActivityNoticeReadFunctions(contextForCall: () -> Context) {
  AsyncFunction("listOpenActivityNotices") { tab: String?, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeActivityNoticeRepository.open(context, tab) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_ACTIVITY_NOTICE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("countOpenActivityNotices") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeActivityNoticeRepository.counts(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_ACTIVITY_NOTICE_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getActivityNoticeSnapshot") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeActivityNoticeRepository.snapshot(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_ACTIVITY_NOTICE_SNAPSHOT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getActivityBadgeSnapshot") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativeActivityNoticeRepository.badgeSnapshot(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_ACTIVITY_BADGE_SNAPSHOT", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
}
