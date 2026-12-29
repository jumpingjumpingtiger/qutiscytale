package expo.modules.chatthread

import android.content.Context
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch

/** Clear Plaza rows/files and return only the badge projection consumed by the route. */
internal object NativePlazaHistoryActions {
  fun clearAndSnapshot(context: Context, ownerId: String, plazaId: String, complete: (String?, Throwable?) -> Unit) {
    NativeChatMutations.clearPlaza(context, ownerId, plazaId) { rawUris, error ->
      if (error != null) {
        complete(null, error)
      } else {
        NativeChatSessionStore.execute {
          runCatching {
            val uris = org.json.JSONArray(rawUris ?: "[]")
            runCatching {
              NativeLanTransportDispatch.removePlazaFiles((0 until uris.length()).mapNotNull { index ->
                uris.optString(index).takeIf(String::isNotBlank)
              })
            }.onFailure { failure -> android.util.Log.w("ChatThread", "Could not remove cleared Plaza media", failure) }
            val database = NativeChatSessionStore.readDatabase(context)
            org.json.JSONObject()
              .put("activitySnapshot", org.json.JSONObject(NativeActivityNoticeRepository.snapshot(database, includeNotices = false)))
              .toString()
          }.onSuccess { complete(it, null) }
            .onFailure { failure -> complete(null, failure) }
        }
      }
    }
  }
}

/** Keep Plaza read API registrations out of ChatThreadModule.definition's JVM method. */
internal fun ModuleDefinitionBuilder.registerNativePlazaReadFunctions(contextForCall: () -> Context) {
  AsyncFunction("getPlazaAttachments") { ownerId: String, plazaId: String, promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativePlazaRepository.attachments(context, ownerId, plazaId) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)

}
