package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import expo.modules.lantransport.NativeDiscoverySnapshot
import expo.modules.lantransport.NativeLanTransportDispatch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap

/** Foreground native retry/recovery coordinator; React only observes resulting SQLite changes. */
internal object NativeChatOutboxScheduler {
  private const val INTERVAL_MS = 10_000L
  private const val RETRY_COOLDOWN_MS = 15_000L
  private const val FRIEND_REQUEST_TTL_MS = 10 * 60_000L
  private const val GROUP_JOIN_TTL_MS = 5 * 60_000L
  private const val DISCOVERY_WINDOW_MS = 5_000L
  private const val INBOUND_WINDOW_MS = 8_000L
  private const val PER_PEER_LIMIT = 4
  private const val GLOBAL_LIMIT = 16

  private val main = Handler(Looper.getMainLooper())
  private val running = AtomicBoolean(false)
  @Volatile private var foreground = false
  @Volatile private var generation = 0L
  @Volatile private var context: Context? = null
  private var lastExpiryCheck = 0L
  private var lastDiagnostic = 0L
  private var recoveredOwner = ""
  private val recoveredPeers = mutableSetOf<String>()
  private val immediateCompletions = mutableListOf<(Int) -> Unit>()
  private val groupBootstrapAt = ConcurrentHashMap<String, Long>()

  private fun completeImmediate(count: Int) {
    val callbacks = immediateCompletions.toList()
    immediateCompletions.clear()
    callbacks.forEach { runCatching { it(count) } }
  }

  private val tick = object : Runnable {
    override fun run() {
      val runGeneration = generation
      if (!foreground) return
      context?.let { app ->
        val now = System.currentTimeMillis()
        if (lastExpiryCheck == 0L || now - lastExpiryCheck >= 60_000L) {
          lastExpiryCheck = now
          NativeChatMutations.expireStaleDeliveries(app, now - NativeDeliveryRetention.TEXT_TTL,
            now - NativeDeliveryRetention.FILE_TTL) { error ->
            if (error != null) android.util.Log.w("LLCHAT_OUTBOX", "Delivery expiry check failed", error)
          }
        }
      }
      if (!NativeDiscoverySnapshot.isRunning()) {
        completeImmediate(0)
        scheduleNext(runGeneration)
        return
      }
      if (!running.compareAndSet(false, true)) {
        scheduleNext(runGeneration)
        return
      }
      val app = context ?: run {
        finish(runGeneration, 0)
        return
      }
      NativeChatSessionStore.execute {
        val ownerAndInstallation = runCatching {
          val owner = NativeAppRepository.activeIdentityId(app)?.trim().orEmpty()
          val instance = NativeAppRepository.appInstance(app)?.let(::JSONObject)
          val installation = instance?.optString("installation_id")?.trim().orEmpty()
          require(owner.isNotBlank() && installation.isNotBlank()) { "Active LAN identity is unavailable" }
          owner to installation
        }
        ownerAndInstallation.onSuccess { (owner, installation) ->
          // The native queue validates owner scope, descriptors and current DB
          // state before it starts any durable incoming file pulls.
          runCatching { NativeChatSessionStore.recoverPendingChatFilePullJobs(app, owner) }
          main.post {
            if (!isCurrent(runGeneration) || !NativeDiscoverySnapshot.isRunning()) {
              finish(runGeneration, 0)
              return@post
            }
            val now = System.currentTimeMillis()
            if (lastDiagnostic == 0L || now - lastDiagnostic >= 60_000L) {
              lastDiagnostic = now
              val peerCount = runCatching { JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(now, DISCOVERY_WINDOW_MS, INBOUND_WINDOW_MS)).length() }.getOrDefault(-1)
              NativeChatMutations.deliveryQueueSummary(app, owner) { summary, error ->
                if (error != null) Log.w("LLCHAT_OUTBOX", "Queue summary failed", error)
                else Log.i("LLCHAT_OUTBOX", "livePeers=$peerCount queue=$summary")
              }
            }
            NativeChatMutations.reconcileOutgoingChannelStates(app, owner) { stateError ->
              if (stateError != null) Log.w("LLCHAT_OUTBOX", "Channel state reconciliation failed", stateError)
            }
            recoverQueue(app, owner, runGeneration) recovered@{ recoveryError ->
              if (!isCurrent(runGeneration)) { finish(runGeneration, 0); return@recovered }
              if (recoveryError != null) Log.w("LLCHAT_OUTBOX", "Queue recovery failed", recoveryError)
              NativePendingLanActionDispatcher.flush(
              app, owner, now, RETRY_COOLDOWN_MS, FRIEND_REQUEST_TTL_MS,
              GROUP_JOIN_TTL_MS, DISCOVERY_WINDOW_MS, INBOUND_WINDOW_MS,
            ) { actionCount, _ ->
              if (!isCurrent(runGeneration) || !NativeDiscoverySnapshot.isRunning()) {
                finish(runGeneration, actionCount)
                return@flush
              }
              NativeChatOutboxRuntime.flush(
                app, owner, installation, System.currentTimeMillis(), DISCOVERY_WINDOW_MS,
                INBOUND_WINDOW_MS, PER_PEER_LIMIT, GLOBAL_LIMIT,
              ) { raw, error ->
                if (error != null) Log.w("LLCHAT_OUTBOX", "Delivery pass failed", error)
                val messageCount = runCatching { JSONObject(raw ?: "{}").optInt("sentCount") }.getOrDefault(0)
                if (messageCount > 0) Log.i("LLCHAT_OUTBOX", "Retry sent $messageCount messages")
                finish(runGeneration, actionCount + messageCount, drainMore = messageCount >= PER_PEER_LIMIT)
              }
            }
            }
          }
        }.onFailure {
          main.post { finish(runGeneration, 0) }
        }
      }
    }
  }

  @Synchronized fun setForeground(context: Context, active: Boolean) {
    this.context = context.applicationContext
    generation += 1
    foreground = active
    lastDiagnostic = 0L
    Log.i("LLCHAT_OUTBOX", "foreground=$active")
    recoveredOwner = ""
    recoveredPeers.clear()
    // An in-flight pass from the previous generation cannot finish this one.
    // Release its latch on every lifecycle change so the next pass can run.
    running.set(false)
    main.removeCallbacks(tick)
    if (active) main.post(tick)
    else {
      running.set(false)
      completeImmediate(0)
    }
  }

  /** Reconcile peers that were already live before this foreground session subscribed. */
  private fun recoverQueue(app: Context, owner: String, generation: Long, complete: (Throwable?) -> Unit) {
    val peers = runCatching {
      val rows = JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(System.currentTimeMillis(), DISCOVERY_WINDOW_MS, INBOUND_WINDOW_MS))
      (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.optString("identityId")?.takeIf(String::isNotBlank) }.toSet()
    }.getOrElse { complete(it); return }
    if (recoveredOwner != owner) { recoveredOwner = ""; recoveredPeers.clear() }
    recoveredPeers.retainAll(peers)
    val newPeers = (peers - recoveredPeers).toList()
    fun recoverPeer(index: Int) {
      if (!isCurrent(generation)) { complete(null); return }
      if (index >= newPeers.size) { complete(null); return }
      val peer = newPeers[index]
      NativeChatMutations.forceDueDeliveriesForPeer(app, peer) { count, error ->
        if (!isCurrent(generation)) { complete(null); return@forceDueDeliveriesForPeer }
        if (error != null) { complete(error); return@forceDueDeliveriesForPeer }
        recoveredPeers.add(peer)
        if (count > 0) Log.i("LLCHAT_OUTBOX", "Restored $count queued deliveries for live peer")
        recoverPeer(index + 1)
      }
    }
    if (recoveredOwner == owner) { recoverPeer(0); return }
    fun migrate() {
      NativeChatMutations.enqueueLegacyP2pDeliveries(app, owner, 200) { count, error ->
        if (!isCurrent(generation)) { complete(null); return@enqueueLegacyP2pDeliveries }
        if (error != null) { complete(error); return@enqueueLegacyP2pDeliveries }
        if (count == 200) { migrate(); return@enqueueLegacyP2pDeliveries }
        recoveredOwner = owner
        recoverPeer(0)
      }
    }
    migrate()
  }

  /** Let native packet/discovery events pull the next retry pass forward. */
  fun requestImmediateFlush(context: Context, complete: (Int) -> Unit) {
    main.post {
      this.context = context.applicationContext
      if (!foreground || !NativeDiscoverySnapshot.isRunning()) {
        complete(0)
        return@post
      }
      immediateCompletions.add(complete)
      main.removeCallbacks(tick)
      main.post(tick)
    }
  }

  /** A newly discovered or stale-again peer makes its queued deliveries due immediately. */
  fun onPeerDiscovered(context: Context, peerIdentityId: String) {
    val app = context.applicationContext
    val peer = peerIdentityId.trim()
    if (peer.isBlank()) return
    main.post {
      if (!foreground || !NativeDiscoverySnapshot.isRunning()) return@post
      bootstrapPeerGroups(app, peer)
      NativeChatMutations.forceDueDeliveriesForPeer(app, peer) { _, error ->
        if (error == null) requestImmediateFlush(app) { }
      }
    }
  }

  /** Persist discovery metadata and roster repair without routing the write through AppProvider. */
  fun syncDiscoveredPeerMetadata(context: Context, peerJson: String, complete: (String, String) -> Unit) {
    val app = context.applicationContext
    val peer = runCatching { JSONObject(peerJson) }.getOrNull() ?: return
    val peerId = peer.optString("identityId").trim()
    if (peerId.isBlank() || !foreground || !NativeDiscoverySnapshot.isRunning()) return
    NativeChatSessionStore.execute {
      val owner = runCatching { NativeAppRepository.activeIdentityId(app)?.trim().orEmpty() }.getOrNull().orEmpty()
      if (owner.isBlank() || owner == peerId || !NativeDiscoverySnapshot.isPeerRecentlyLive(
          peerId, System.currentTimeMillis(), DISCOVERY_WINDOW_MS, INBOUND_WINDOW_MS,
        )) return@execute
      val request = JSONObject(peer.toString())
        .put("now", System.currentTimeMillis())
        .toString()
      NativeChatMutations.syncDiscoveredPeerMetadata(app, request) { result, error ->
        if (error != null || result == null) return@syncDiscoveredPeerMetadata
        NativeChatSessionStore.execute {
          val stillOwner = runCatching { NativeAppRepository.activeIdentityId(app)?.trim() == owner }.getOrDefault(false)
          main.post {
            if (stillOwner && foreground && NativeDiscoverySnapshot.isRunning() &&
              NativeDiscoverySnapshot.isPeerRecentlyLive(peerId, System.currentTimeMillis(), DISCOVERY_WINDOW_MS, INBOUND_WINDOW_MS)
            ) complete(owner, result)
          }
        }
      }
    }
  }

  /** Keep Android's per-peer group announce/roster catch-up off AppProvider. */
  private fun bootstrapPeerGroups(context: Context, peer: String) {
    val now = System.currentTimeMillis()
    val previous = groupBootstrapAt[peer] ?: 0L
    val fullSyncDue = now - previous >= 20_000L
    if (fullSyncDue) groupBootstrapAt[peer] = now
    NativeChatSessionStore.execute {
      val snapshot = runCatching {
        val owner = NativeAppRepository.activeIdentityId(context)?.trim().orEmpty()
        require(owner.isNotBlank() && owner != peer)
        val groups = JSONArray(NativeAppRepository.groupsForIdentity(context, owner))
        val endpoint = NativeLanTransportDispatch.localEndpoint()
        Triple(owner, groups, endpoint)
      }.getOrNull() ?: return@execute
      main.post {
        if (!foreground || !NativeDiscoverySnapshot.isRunning() || !NativeDiscoverySnapshot.isPeerRecentlyLive(
            peer, System.currentTimeMillis(), DISCOVERY_WINDOW_MS, INBOUND_WINDOW_MS,
          )) return@post
        val (owner, groups, endpoint) = snapshot
        val host = endpoint?.get("host")?.toString().orEmpty().trim()
        val port = (endpoint?.get("port") as? Number)?.toInt() ?: 0
        for (index in 0 until groups.length()) {
          val group = groups.optJSONObject(index) ?: continue
          val groupId = group.optString("groupId").trim()
          if (groupId.isBlank()) continue
          if (host.isNotBlank() && port in 1..65535) {
            NativeLanTransportDispatch.sendSystemMessage(JSONObject()
              .put("selfIdentityId", owner).put("peerIdentityId", peer)
              .put("prefix", "qc:group_announce:")
              .put("body", JSONObject()
                .put("groupId", groupId).put("groupName", group.optString("groupName"))
                .put("groupType", group.optString("groupType")).put("groupEpoch", group.optInt("groupEpoch"))
                .put("host", host).put("port", port).put("hostIdentityId", owner))
              .toString()) { }
          }
          if (fullSyncDue) {
            NativeChatMutations.broadcastGroupSyncFromDatabase(context, owner, groupId, "bootstrap", null) { }
            NativeLanTransportDispatch.sendSystemMessage(JSONObject()
              .put("selfIdentityId", owner).put("peerIdentityId", peer)
              .put("prefix", "qc:group_sync_request:").put("body", JSONObject().put("groupId", groupId))
              .toString()) { }
          }
        }
      }
    }
  }

  /** Run the first durable delivery/action pass as soon as native discovery is ready. */
  fun onDiscoveryStarted(context: Context) {
    val app = context.applicationContext
    main.post {
      if (!foreground || !NativeDiscoverySnapshot.isRunning()) return@post
      requestImmediateFlush(app) { }
    }
  }

  /** A short Wi-Fi outage can leave peer liveness cached. Recheck deliveries
   * even when discovery does not emit a new peer event on reconnection. */
  fun onLanStateChanged(context: Context, available: Boolean) {
    val app = context.applicationContext
    main.post {
      recoveredPeers.clear()
      NativeChatSessionStore.execute {
        val owner = runCatching { NativeAppRepository.activeIdentityId(app) }.getOrNull().orEmpty()
        if (owner.isNotBlank()) NativeChatMutations.reconcileOutgoingChannelStates(app, owner) { error ->
          if (error != null) Log.w("LLCHAT_OUTBOX", "LAN state reconciliation failed", error)
        }
      }
      NativeChatChanges.signal()
      if (!foreground || !available || !NativeDiscoverySnapshot.isRunning()) return@post
      Log.i("LLCHAT_OUTBOX", "LAN restored; requesting delivery recovery")
      requestImmediateFlush(app) { }
    }
  }

  private fun isCurrent(value: Long) = foreground && generation == value

  private fun finish(value: Long, count: Int, drainMore: Boolean = false) {
    if (generation != value) return
    running.set(false)
    main.removeCallbacks(tick)
    completeImmediate(count)
    // Continue a productive full batch without making a recovered peer wait
    // another ten seconds. Keep the normal interval when no progress is made.
    if (drainMore && isCurrent(value)) main.postDelayed(tick, 150L)
    else scheduleNext(value)
  }

  private fun scheduleNext(value: Long) {
    if (isCurrent(value)) main.postDelayed(tick, INTERVAL_MS)
  }
}
