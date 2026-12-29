package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** Native Android owner for claiming, dispatching, and completing queued LAN actions. */
internal object NativePendingLanActionDispatcher {
  private val main = Handler(Looper.getMainLooper())
  private val worker = Executors.newSingleThreadExecutor { Thread(it, "NativePendingLanActions") }

  fun flush(
    context: Context,
    ownerIdentityId: String,
    now: Long,
    cooldown: Long,
    friendTtl: Long,
    groupJoinTtl: Long,
    discoveryWindow: Long,
    inboundWindow: Long,
    complete: (Int, Throwable?) -> Unit,
  ) {
    NativeChatMutations.claimRoutablePendingLanActions(
      context,
      ownerIdentityId,
      now,
      cooldown,
      friendTtl,
      groupJoinTtl,
      discoveryWindow,
      inboundWindow,
      "[]",
    ) { raw, error ->
      if (error != null) {
        Log.w("NativePendingLan", "claim failed: ${error.javaClass.simpleName}", error)
        complete(0, error)
        return@claimRoutablePendingLanActions
      }
      worker.execute {
        val rows = runCatching { JSONArray(raw ?: "[]") }.getOrElse {
          main.post { complete(0, it) }
          return@execute
        }
        val acknowledgements = JSONArray()
        var sent = 0

        fun finish() {
          if (acknowledgements.length() == 0) {
            main.post { complete(sent, null) }
            return
          }
          NativeChatMutations.completePendingLanActions(context, acknowledgements.toString(), now) { writeError ->
            complete(sent, writeError)
          }
        }

        fun sendAt(index: Int) {
          if (index >= rows.length()) {
            finish()
            return
          }
          val row = runCatching { rows.getJSONObject(index) }.getOrElse {
            worker.execute { sendAt(index + 1) }
            return
          }
          val id = row.optString("id").trim()
          val peerId = row.optString("peerIdentityId").trim()
          val prefix = row.optString("prefix").trim()
          val payload = runCatching { JSONObject(row.getString("payloadJson")) }.getOrNull()
          if (id.isBlank() || peerId.isBlank() || prefix.isBlank() || payload == null) {
            worker.execute { sendAt(index + 1) }
            return
          }

          // Endpoint routing hints are local-only and must never be included in the wire body.
          payload.remove("peerHost")
          payload.remove("peerPort")
          val host = row.optString("host").trim().takeIf { it.isNotBlank() && it != "null" }.orEmpty()
          val port = row.optInt("port", 0).takeIf { it in 1..65535 } ?: 0
          val sendRequest = JSONObject()
            .put("selfIdentityId", ownerIdentityId)
            .put("selfInstallationId", row.optString("installationId"))
            .put("peerIdentityId", peerId)
            .put("prefix", prefix)
            .put("bodyJson", payload.toString())
            .put("host", host)
            .put("port", port)
            .toString()

          expo.modules.lantransport.NativeLanTransportDispatch.sendSystemMessage(sendRequest) { sendError ->
            worker.execute {
              if (sendError == null) {
                sent += 1
                val kind = row.optString("kind")
                val acknowledge = kind != "friend_accept" && kind != "friend_request" && kind != "group_join_request"
                acknowledgements.put(JSONObject().put("id", id).put("acknowledge", acknowledge))
                Log.i("NativePendingLan", "sent kind=${row.optString("kind")}")
              } else {
                Log.w("NativePendingLan", "send failed kind=${row.optString("kind")} error=${sendError.javaClass.simpleName}: ${sendError.message}")
              }
              sendAt(index + 1)
            }
          }
        }

        if (rows.length() == 0) main.post { complete(0, null) } else sendAt(0)
      }
    }
  }
}
