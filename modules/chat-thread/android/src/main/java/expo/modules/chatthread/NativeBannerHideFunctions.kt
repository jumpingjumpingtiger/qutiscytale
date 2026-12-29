package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import java.util.Calendar

/** Android owns the local-day rewarded-banner hide policy and persisted deadline. */
internal fun ModuleDefinitionBuilder.registerNativeBannerHideFunctions(contextForCall: () -> Context) {
  AsyncFunction("getMeBannerHideUntilMs") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute {
      val raw = runCatching { NativeAppRepository.setting(context, "qc.meBannerHideUntil.v1") }.getOrNull()
      val until = raw?.toLongOrNull()
      if (raw != null && (until == null || until <= System.currentTimeMillis())) {
        NativeChatMutations.writeSetting(context, "qc.meBannerHideUntil.v1", "0") { error ->
          if (error != null) promise.reject("E_BANNER_HIDE_READ", error.message, error)
          else promise.resolve(null)
        }
      } else {
        promise.resolve(until)
      }
    }
  }.runOnQueue(Queues.MAIN)

  AsyncFunction("grantMeBannerHideUntilEndOfLocalDay") { promise: Promise ->
    val calendar = Calendar.getInstance().apply {
      set(Calendar.HOUR_OF_DAY, 23)
      set(Calendar.MINUTE, 59)
      set(Calendar.SECOND, 59)
      set(Calendar.MILLISECOND, 999)
    }
    val until = calendar.timeInMillis
    NativeChatMutations.writeSetting(contextForCall(), "qc.meBannerHideUntil.v1", until.toString()) { error ->
      if (error != null) promise.reject("E_BANNER_HIDE_WRITE", error.message, error)
      else promise.resolve(until)
    }
  }.runOnQueue(Queues.MAIN)
}
