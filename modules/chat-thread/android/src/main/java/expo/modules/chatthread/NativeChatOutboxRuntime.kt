package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.LanWifiNetwork

/** Android coordinator for the scheduled delivery retry pass. */
internal object NativeChatOutboxRuntime {
  private val main = Handler(Looper.getMainLooper())

  fun flush(
    context: Context,
    senderIdentityId: String,
    installationId: String,
    now: Long,
    discoveryWindowMs: Long,
    inboundWindowMs: Long,
    perPeerLimit: Int,
    globalLimit: Int,
    complete: (String?, Throwable?) -> Unit,
  ) {
    if (senderIdentityId.isBlank() || installationId.isBlank() || perPeerLimit !in 1..16 || globalLimit !in 1..64) {
      complete(null, IllegalArgumentException("Invalid native outbox flush parameters"))
      return
    }
    // Discovery callbacks and a scheduled flush can race an identity switch.
    // Re-read the active owner before claiming any rows so an old provider
    // snapshot cannot send one identity's queued messages after switching.
    NativeChatSessionStore.execute {
      val activeOwner = runCatching { NativeAppRepository.activeIdentityId(context.applicationContext) }
      main.post {
        val owner = activeOwner.getOrElse { complete(null, it); return@post }
        if (owner != senderIdentityId) {
          complete(JSONObject().put("sentCount", 0).put("eligiblePeerIds", JSONArray()).toString(), null)
        } else {
          flushOwned(context, senderIdentityId, installationId, now, discoveryWindowMs, inboundWindowMs, perPeerLimit, globalLimit, complete)
        }
      }
    }
  }

  private fun flushOwned(
    context: Context,
    senderIdentityId: String,
    installationId: String,
    now: Long,
    discoveryWindowMs: Long,
    inboundWindowMs: Long,
    perPeerLimit: Int,
    globalLimit: Int,
    complete: (String?, Throwable?) -> Unit,
  ) {
    if (!LanWifiNetwork.isLanWifiAvailable(context)) {
      complete(JSONObject().put("sentCount", 0).put("eligiblePeerIds", JSONArray()).toString(), null)
      return
    }
    val peers = runCatching {
      JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, discoveryWindowMs, inboundWindowMs))
    }.getOrElse { complete(null, it); return }
    if (peers.length() == 0) {
      complete(JSONObject().put("sentCount", 0).put("eligiblePeerIds", JSONArray()).toString(), null)
      return
    }
    val eligible = JSONArray()
    val eligibleIds = JSONArray()
    val peerById = linkedMapOf<String, JSONObject>()
    for (index in 0 until peers.length()) {
      val peer = peers.optJSONObject(index) ?: continue
      val id = peer.optString("identityId").trim()
      val host = peer.optString("host").trim()
      val port = peer.optInt("port", 0)
      if (id.isBlank() || host.isBlank() || host == "0.0.0.0" || port !in 1..65535 || peerById.containsKey(id)) continue
      peerById[id] = peer
      eligible.put(id)
      eligibleIds.put(id)
    }
    if (eligible.length() == 0) {
      complete(JSONObject().put("sentCount", 0).put("eligiblePeerIds", eligibleIds).toString(), null)
      return
    }

    NativeChatMutations.demoteStuckSentDeliveriesForPeers(context, eligible.toString(), now, perPeerLimit) { _, demoteError ->
      if (demoteError != null) { complete(null, demoteError); return@demoteStuckSentDeliveriesForPeers }
      NativeChatMutations.reserveFileCompletionProbesForPeers(context, eligible.toString(), now, perPeerLimit, probes@{ probeRaw, probeError ->
        if (probeError != null) { complete(null, probeError); return@probes }
        val probeBatches = runCatching { JSONObject(probeRaw ?: "{}") }.getOrElse { complete(null, it); return@probes }
        val targets = mutableListOf<Triple<String, JSONObject, JSONArray>>()
        for (peerId in peerById.keys) {
          val rows = probeBatches.optJSONArray(peerId) ?: continue
          val ids = JSONArray()
          for (rowIndex in 0 until minOf(rows.length(), 4)) {
            val messageId = rows.optJSONObject(rowIndex)?.optString("message_id")?.trim().orEmpty()
            if (messageId.matches(Regex("[a-f0-9]{32}"))) ids.put(messageId)
          }
          if (ids.length() > 0) targets += Triple(peerId, peerById.getValue(peerId), ids)
        }
        sendProbeBatches(senderIdentityId, installationId, targets, 0) {
          NativeChatMutations.reserveDueDeliveryBatches(context, senderIdentityId, eligible.toString(), now, perPeerLimit, globalLimit) { retryRaw, retryError ->
            if (retryError != null) { complete(null, retryError); return@reserveDueDeliveryBatches }
            val batches = runCatching { JSONObject(retryRaw ?: "{}") }.getOrElse { complete(null, it); return@reserveDueDeliveryBatches }
            val candidates = JSONArray()
            for (peerId in peerById.keys) {
              val rows = batches.optJSONArray(peerId) ?: continue
              val peer = peerById.getValue(peerId)
              for (rowIndex in 0 until rows.length()) {
                val candidate = rows.optJSONObject(rowIndex) ?: continue
                val message = candidate.optJSONObject("message") ?: continue
                if (message.optString("group_id") != "null" && message.optString("group_id").isNotBlank() && message.optString("message_id").startsWith("pending-")) continue
                candidates.put(JSONObject(candidate.toString())
                  .put("host", peer.optString("host"))
                  .put("port", peer.optInt("port"))
                  .put("selfInstallationId", installationId)
                  .put("peerIdentityId", peerId))
              }
            }
            NativeChatMutations.sendReservedDeliveryBatch(context, candidates.toString()) { resultRaw, sendError ->
              if (sendError != null) { complete(null, sendError); return@sendReservedDeliveryBatch }
              val result = runCatching { JSONObject(resultRaw ?: "{}") }.getOrElse { complete(null, it); return@sendReservedDeliveryBatch }
              val sentCount = result.optJSONArray("sentMessageIds")?.length() ?: 0
              complete(JSONObject().put("sentCount", sentCount).put("eligiblePeerIds", eligibleIds).toString(), null)
            }
          }
        }
      })
    }
  }

  private fun sendProbeBatches(
    senderIdentityId: String,
    installationId: String,
    targets: List<Triple<String, JSONObject, JSONArray>>,
    index: Int,
    complete: () -> Unit,
  ) {
    if (index >= targets.size) { complete(); return }
    val (peerId, peer, ids) = targets[index]
    NativeChatMutations.sendAckRequestsNative(
      senderIdentityId,
      installationId,
      peerId,
      peer.optString("host"),
      peer.optInt("port"),
      ids.toString(),
    ) {
      // A failed probe remains due for the regular receiver retry. Continue
      // processing the other peer batches either way.
      sendProbeBatches(senderIdentityId, installationId, targets, index + 1, complete)
    }
  }
}
