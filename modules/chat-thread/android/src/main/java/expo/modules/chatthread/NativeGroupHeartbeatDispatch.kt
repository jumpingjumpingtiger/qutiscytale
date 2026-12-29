package expo.modules.chatthread

import android.content.Context
import android.util.Log
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Starts signed group-view anti-entropy from verified Android heartbeat ingress. */
internal fun ModuleDefinitionBuilder.registerNativeGroupHeartbeatDispatch(contextForCall: () -> Context) {
  ChatOnCreate { NativeGroupHeartbeatDispatch.attach(contextForCall().applicationContext) }
  ChatOnDestroy { NativeGroupHeartbeatDispatch.detach() }
  AsyncFunction("recordGroupDiffOutcome") { groupId: String, peerId: String, rootAfter: String, promise: Promise ->
    NativeGroupHeartbeatDispatch.recordDiffOutcome(groupId, peerId, rootAfter)
    promise.resolve(null)
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("clearGroupDiffProgress") { groupId: String, peerId: String, promise: Promise ->
    NativeGroupHeartbeatDispatch.clearDiffProgress(groupId, peerId)
    promise.resolve(null)
  }.runOnQueue(Queues.MAIN)
}

internal object NativeGroupHeartbeatDispatch {
  private val lastRemoteRoot = ConcurrentHashMap<String, String>()
  private val inFlightRoot = ConcurrentHashMap<String, String>()
  private data class DiffProgress(val lastRoot: String, val attempt: Int, val nextEligibleAt: Long)
  private val diffProgress = ConcurrentHashMap<String, DiffProgress>()
  private const val DIFF_BACKOFF_BASE_MS = 5_000L
  private const val DIFF_BACKOFF_CAP_MS = 10 * 60_000L
  @Volatile private var context: Context? = null

  fun attach(appContext: Context) {
    context = appContext.applicationContext
    NativeLanTransportDispatch.attachGroupHeartbeatReceiver { heartbeat -> receive(heartbeat) }
  }

  fun detach() {
    NativeLanTransportDispatch.attachGroupHeartbeatReceiver(null)
    context = null
    lastRemoteRoot.clear()
    inFlightRoot.clear()
    diffProgress.clear()
  }

  fun recordDiffOutcome(groupId: String, peerId: String, rootAfter: String) {
    if (!isValidId(groupId) || !isValidId(peerId) || !rootAfter.matches(Regex("[a-fA-F0-9]{64}"))) return
    synchronized(diffProgress) {
      val key = diffKey(groupId, peerId)
      val normalizedRoot = rootAfter.lowercase()
      val previous = diffProgress[key]
      val next = if (previous == null || previous.lastRoot != normalizedRoot) {
        DiffProgress(normalizedRoot, 0, 0L)
      } else {
        val attempt = (previous.attempt + 1).coerceAtMost(10)
        val delay = (DIFF_BACKOFF_BASE_MS * (1L shl attempt)).coerceAtMost(DIFF_BACKOFF_CAP_MS)
        DiffProgress(normalizedRoot, attempt, System.currentTimeMillis() + delay)
      }
      diffProgress[key] = next
      trim(diffProgress, key)
    }
  }

  fun clearDiffProgress(groupId: String, peerId: String) {
    if (isValidId(groupId) && isValidId(peerId)) synchronized(diffProgress) {
      diffProgress.remove(diffKey(groupId, peerId))
    }
  }

  private fun receive(heartbeat: Map<String, Any?>): Boolean {
    val app = context ?: return false
    val groupId = (heartbeat["groupId"] as? String)?.trim()?.lowercase().orEmpty()
    val peerId = (heartbeat["identityId"] as? String)?.trim()?.lowercase().orEmpty()
    val remoteRoot = (heartbeat["mergleRoot"] as? String)?.trim()?.lowercase().orEmpty()
    if (!isValidId(groupId) || !isValidId(peerId) ||
      !remoteRoot.matches(Regex("[a-f0-9]{64}"))) return false

    // The QUIC ingress has already verified the heartbeat signature. Queue the
    // local membership/root read and system send on the native storage lane.
    var pendingKey: String? = null
    NativeChatSessionStore.execute {
      runCatching {
        val owner = NativeAppRepository.setting(app, "activeIdentityId")?.trim()?.lowercase().orEmpty()
        if (!owner.matches(Regex("[a-f0-9]{32}")) || owner == peerId ||
          !NativeAppRepository.hasGroupMember(app, groupId, owner)) return@runCatching
        val key = "$owner|$groupId|$peerId"
        if (lastRemoteRoot[key] == remoteRoot) return@runCatching
        val progressKey = diffKey(groupId, peerId)
        val previousRemoteRoot = lastRemoteRoot[key]
        if (previousRemoteRoot != null && previousRemoteRoot != remoteRoot) diffProgress.remove(progressKey)
        if ((diffProgress[progressKey]?.nextEligibleAt ?: 0L) > System.currentTimeMillis()) return@runCatching

        val localRoot = NativeAppRepository.groupViewRoot(app, groupId).lowercase()
        if (localRoot == remoteRoot) {
          lastRemoteRoot[key] = remoteRoot
          return@runCatching
        }
        val instance = JSONObject(NativeAppRepository.appInstance(app) ?: return@runCatching)
        val installationId = instance.optString("installation_id").trim()
        if (installationId.isBlank() || inFlightRoot.putIfAbsent(key, remoteRoot) != null) return@runCatching
        pendingKey = key

        val raw = JSONObject()
          .put("selfIdentityId", owner)
          .put("selfInstallationId", installationId)
          .put("peerIdentityId", peerId)
          .put("prefix", "qc:view_sync_root:")
          .put("bodyJson", JSONObject().put("groupId", groupId).put("root", localRoot).toString())
          .toString()
        NativeLanTransportDispatch.sendSystemMessage(raw) { error ->
          if (error == null) {
            lastRemoteRoot[key] = remoteRoot
            if (lastRemoteRoot.size > 512) lastRemoteRoot.keys.firstOrNull { it != key }?.let(lastRemoteRoot::remove)
          } else Log.w("NativeGroupHeartbeat", "Could not start native group-view sync", error)
          inFlightRoot.remove(key, remoteRoot)
        }
      }.onFailure { error ->
        pendingKey?.let { inFlightRoot.remove(it, remoteRoot) }
        Log.w("NativeGroupHeartbeat", "Heartbeat reconciliation failed", error)
      }
    }
    return true
  }

  private fun diffKey(groupId: String, peerId: String) = "$groupId|$peerId"
  private fun isValidId(value: String) = value.matches(Regex("[a-f0-9]{32}"))
  private fun <T> trim(map: ConcurrentHashMap<String, T>, keep: String) {
    if (map.size > 512) map.keys.firstOrNull { it != keep }?.let(map::remove)
  }
}
