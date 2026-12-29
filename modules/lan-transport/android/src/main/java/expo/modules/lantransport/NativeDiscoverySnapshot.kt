package expo.modules.lantransport

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** Process-local verified discovery directory, scoped to the active discovery identity. */
object NativeDiscoverySnapshot {
  data class ReceiveResult(val acceleratePeerDelivery: Boolean, val publishPeerProjection: Boolean)
  private val listeners = CopyOnWriteArraySet<() -> Unit>()
  private var owner = ""
  private var running = false
  private val peers = linkedMapOf<String, String>()
  private val groups = linkedMapOf<String, LinkedHashMap<String, String>>()
  private val inboundAt = linkedMapOf<String, Long>()
  private val discoveredAt = linkedMapOf<String, Long>()
  private val transportDeadUntil = linkedMapOf<String, Long>()
  private val groupHeartbeats = linkedMapOf<String, Long>()
  private val lastPeerProjectionAt = linkedMapOf<String, Long>()
  private val lastPeerProjectionSignature = linkedMapOf<String, String>()
  private val PEER_PROJECTION_MIN_INTERVAL_MS = 2_000L
  fun subscribe(listener: () -> Unit) { listeners.add(listener) }
  fun unsubscribe(listener: () -> Unit) { listeners.remove(listener) }
  fun begin(identity: String) { synchronized(this) { owner = identity.lowercase(); running = true; peers.clear(); groups.clear(); inboundAt.clear(); discoveredAt.clear(); transportDeadUntil.clear(); groupHeartbeats.clear(); lastPeerProjectionAt.clear(); lastPeerProjectionSignature.clear() }; signal() }
  fun stop(): String? {
    val stoppedOwner = synchronized(this) {
      running = false
      peers.clear(); groups.clear(); inboundAt.clear(); discoveredAt.clear(); transportDeadUntil.clear(); groupHeartbeats.clear(); lastPeerProjectionAt.clear(); lastPeerProjectionSignature.clear()
      owner.takeIf(String::isNotBlank)
    }
    signal()
    return stoppedOwner
  }
  @Synchronized fun isRunning(): Boolean = running
  @Synchronized fun peerJson(identity: String): String? =
    peers[identity.trim().lowercase()]

  @Synchronized fun groupJson(groupId: String): String? {
    val announcements = groups[groupId.trim().lowercase()] ?: return null
    return announcements.entries.lastOrNull { peers.containsKey(it.key) }?.value
  }
  /** Merge an authenticated direct group announcement only while its sender is discoverable. */
  fun recordAuthenticatedGroupAnnouncement(senderIdentityId: String, raw: String): Boolean {
    val sender = senderIdentityId.trim().lowercase()
    val body = runCatching { JSONObject(raw) }.getOrNull() ?: return false
    val groupId = body.optString("groupId").trim().lowercase()
    val name = body.optString("groupName").trim()
    val type = body.optString("groupType").trim()
    val epoch = body.optInt("groupEpoch", 0)
    if (!sender.matches(Regex("[a-f0-9]{32}")) || !groupId.matches(Regex("[a-f0-9]{32}")) ||
      name.isBlank() || name.length > 80 || type !in setOf("lan_bound", "lan_unbound") || epoch < 1
    ) return false
    val changed = synchronized(this) {
      if (!running || sender == owner || !peers.containsKey(sender)) return@synchronized false
      val peer = runCatching { JSONObject(peers[sender] ?: "{}") }.getOrNull() ?: return@synchronized false
      val hostIdentity = body.optString("hostIdentityId").trim().lowercase()
      if (hostIdentity.isNotBlank() && hostIdentity != sender) return@synchronized false
      val host = body.optString("host").trim().ifBlank { peer.optString("host").trim() }
      val port = body.optInt("port", peer.optInt("port", 0))
      if (host.isBlank() || host == "0.0.0.0" || port !in 1..65535) return@synchronized false
      val announcement = JSONObject()
        .put("groupId", groupId).put("groupName", name).put("groupType", type).put("groupEpoch", epoch)
        .put("host", host).put("port", port).put("hostIdentityId", sender)
        .put("discoveredAt", System.currentTimeMillis())
      groups.getOrPut(groupId) { linkedMapOf() }[sender] = announcement.toString()
      true
    }
    if (changed) signal()
    return changed
  }
  @Synchronized fun recordPeerTraffic(identity: String, timestamp: Long) {
    val id = identity.trim().lowercase(); if (id.isBlank()) return
    inboundAt[id] = maxOf(inboundAt[id] ?: 0L, timestamp)
    transportDeadUntil.remove(id)
  }
  @Synchronized fun notePeerLive(identity: String, timestamp: Long) {
    val id = identity.trim().lowercase(); if (id.isBlank()) return
    discoveredAt[id] = maxOf(discoveredAt[id] ?: 0L, timestamp)
  }
  @Synchronized fun markPeerDead(identity: String, until: Long) {
    val id = identity.trim().lowercase(); if (id.isBlank()) return
    transportDeadUntil[id] = maxOf(transportDeadUntil[id] ?: 0L, until)
  }
  @Synchronized fun clearPeerDead(identity: String) { transportDeadUntil.remove(identity.trim().lowercase()) }
  @Synchronized fun isPeerDead(identity: String, now: Long): Boolean {
    val id = identity.trim().lowercase(); val until = transportDeadUntil[id] ?: return false
    if (now >= until) { transportDeadUntil.remove(id); return false }
    return true
  }
  @Synchronized fun isPeerRecentlyLive(identity: String, now: Long, discoveryWindowMs: Long, inboundWindowMs: Long): Boolean {
    val id = identity.trim().lowercase()
    val inbound = inboundAt[id] ?: 0L
    val discovery = discoveredAt[id] ?: 0L
    return !isPeerDead(id, now) && ((inbound > 0L && now - inbound <= inboundWindowMs) || (discovery > 0L && now - discovery <= discoveryWindowMs))
  }
  @Synchronized fun isPublicKeyRecentlyLive(publicKey: String, now: Long, discoveryWindowMs: Long, inboundWindowMs: Long): Boolean {
    val key = publicKey.trim().lowercase()
    if (key.isBlank()) return false
    val identities = peers.entries.filter { (_, raw) -> JSONObject(raw).optString("publicKey").trim().lowercase() == key }.map { it.key }
    return identities.any { isPeerRecentlyLive(it, now, discoveryWindowMs, inboundWindowMs) }
  }
  @Synchronized fun isPeerOrPublicKeyRecentlyLive(identity: String, publicKey: String, now: Long, discoveryWindowMs: Long, inboundWindowMs: Long): Boolean {
    val id = identity.trim().lowercase()
    if (id.isNotBlank() && isPeerRecentlyLive(id, now, discoveryWindowMs, inboundWindowMs)) return true
    val key = publicKey.trim().lowercase()
    if (key.isBlank()) return false
    return peers.entries.any { (peerId, raw) ->
      JSONObject(raw).optString("publicKey").trim().lowercase() == key &&
        isPeerRecentlyLive(peerId, now, discoveryWindowMs, inboundWindowMs)
    }
  }
  @Synchronized fun recordGroupHeartbeatSeen(groupId: String, identity: String, timestamp: Long) {
    val group = groupId.trim().lowercase(); val id = identity.trim().lowercase()
    if (group.isBlank() || id.isBlank() || timestamp <= 0L) return
    val key = "$group::$id"
    groupHeartbeats[key] = maxOf(groupHeartbeats[key] ?: 0L, timestamp)
  }
  @Synchronized fun isGroupHeartbeatFresh(groupId: String, identity: String, now: Long, windowMs: Long): Boolean {
    val key = "${groupId.trim().lowercase()}::${identity.trim().lowercase()}"
    val seen = groupHeartbeats[key] ?: return false
    if (now - seen > windowMs) { groupHeartbeats.remove(key); return false }
    return true
  }
  @Synchronized fun clearGroupHeartbeats(groupId: String) {
    val prefix = "${groupId.trim().lowercase()}::"
    groupHeartbeats.keys.removeAll { it.startsWith(prefix) }
  }
  fun receive(event: String, body: Map<String, Any?>, now: Long = System.currentTimeMillis()): ReceiveResult {
    if (event == "onGroupHeartbeat") {
      val group = body["groupId"] as? String ?: return ReceiveResult(false, false)
      val id = body["identityId"] as? String ?: return ReceiveResult(false, false)
      val timestamp = (body["ts"] as? Number)?.toLong() ?: return ReceiveResult(false, false)
      val wasRoutable = JSONArray(liveOutboxPeers(now, 5_000L, 8_000L)).let { routes ->
        (0 until routes.length()).any { routes.optJSONObject(it)?.optString("identityId") == id }
      }
      recordGroupHeartbeatSeen(group, id, timestamp)
      notePeerLive(id, timestamp)
      val host = (body["host"] as? String).orEmpty().trim()
      if (host.isNotBlank() && host != "0.0.0.0") {
        synchronized(this) {
          val known = peers[id]?.let { runCatching { JSONObject(it) }.getOrNull() }
          val route = known ?: JSONObject()
            .put("identityId", id)
            .put("publicKey", (body["identityPub"] as? String).orEmpty())
            .put("nickname", id.take(8))
            .put("installationId", "")
            .put("capabilities", JSONArray())
            .put("quicPort", 0)
            .put("quicCertFp", "")
          val port = route.optInt("port", 0).takeIf { it in 1..65535 }
            ?: route.optInt("quicPort", 0).takeIf { it in 1..65535 }
            // This heartbeat is carried by a verified QUIC channel. The
            // sender reuses that channel and does not dial this placeholder.
            ?: 1
          route.put("host", host).put("port", port).put("discoveredAt", timestamp)
          peers[id] = route.toString()
          discoveredAt[id] = timestamp
        }
      }
      val routableNow = JSONArray(liveOutboxPeers(now, 5_000L, 8_000L)).let { routes ->
        (0 until routes.length()).any { routes.optJSONObject(it)?.optString("identityId") == id }
      }
      return ReceiveResult(!wasRoutable && routableNow, false)
    }
    var acceleratePeerDelivery = false
    var publishPeerProjection = false
    val changed = synchronized(this) {
      if (!running) return@synchronized false
      when (event) {
        "onPeerDiscovered" -> {
          val id = (body["identityId"] as? String ?: return@synchronized false).lowercase()
          if (id == owner) return@synchronized false
          val old = peers[id]?.let(::JSONObject)
          val host = body["host"] as? String ?: ""
          val port = (body["port"] as? Number)?.toInt() ?: 0
          val lastSeen = discoveredAt[id] ?: 0L
          acceleratePeerDelivery = old == null || old.optString("host") != host || old.optInt("port") != port || now - lastSeen > 5_000L
          peers[id] = JSONObject(body).toString()
          discoveredAt[id] = now
          transportDeadUntil.remove(id)
          publishPeerProjection = shouldPublishPeerProjectionLocked(id, body, now)
          true
        }
        "onPeerLost" -> { val id = (body["identityId"] as? String ?: return@synchronized false).lowercase(); peers.remove(id); discoveredAt.remove(id); lastPeerProjectionAt.remove(id); lastPeerProjectionSignature.remove(id); groups.values.forEach { it.remove(id) }; groups.entries.removeAll { it.value.isEmpty() }; true }
        "onGroupDiscovered" -> {
          val id = body["groupId"] as? String ?: return@synchronized false
          val host = body["hostIdentityId"] as? String ?: return@synchronized false
          if (host.lowercase() == owner) return@synchronized false
          groups.getOrPut(id) { linkedMapOf() }[host] = JSONObject(body).toString(); true
        }
        "onGroupLost" -> { groups.remove(body["groupId"] as? String); true }
        else -> false
      }
    }
    if (event == "onPeerDiscovered") {
      if (publishPeerProjection) signal()
    } else if (changed) signal()
    return ReceiveResult(acceleratePeerDelivery, publishPeerProjection)
  }
  /**
   * Native liveness is refreshed on every discovery heartbeat, but RN only
   * needs a bounded UI projection refresh. Publish first sighting and material
   * endpoint/identity changes immediately, then cap unchanged refreshes at
   * 2s (below the JS 5s fallback-online window).
   */
  private fun shouldPublishPeerProjectionLocked(id: String, body: Map<String, Any?>, now: Long): Boolean {
    val signature = listOf(
      body["host"], body["port"], body["publicKey"], body["nickname"],
      body["installationId"], body["capabilities"], body["quicPort"], body["quicCertFp"],
    ).joinToString("|") { it?.toString().orEmpty() }
    val changed = lastPeerProjectionSignature[id] != signature
    val lastAt = lastPeerProjectionAt[id] ?: 0L
    if (!changed && now - lastAt < PEER_PROJECTION_MIN_INTERVAL_MS) return false
    lastPeerProjectionAt[id] = now
    lastPeerProjectionSignature[id] = signature
    return true
  }
  @Synchronized fun snapshot(identity: String): String {
    if (!running || identity != owner) return JSONObject().put("running", false).put("peers", JSONArray()).put("groups", JSONArray()).toString()
    val now = System.currentTimeMillis()
    val livePeers = JSONArray()
    peers.forEach { (peerId, raw) ->
      val peer = JSONObject(raw)
      peer.put("identityId", peerId)
      peer.put("discoveredAt", discoveredAt[peerId] ?: now)
      livePeers.put(peer)
    }
    val liveGroups = JSONArray()
    groups.values.forEach { announcements ->
      val live = announcements.filterKeys { peers.containsKey(it) }.values.map(::JSONObject)
      if (live.isNotEmpty()) {
        val row = JSONObject(live.last().toString())
        row.put("discoveredAt", now)
        row.put("announcers", JSONArray(live.map { JSONObject().put("identityId", it.optString("hostIdentityId")).put("host", it.optString("host")).put("port", it.optInt("port")) }))
        liveGroups.put(row)
      }
    }
    return JSONObject().put("running", true).put("peers", livePeers).put("groups", liveGroups).toString()
  }
  @Synchronized fun liveOutboxPeers(now: Long, discoveryWindowMs: Long, inboundWindowMs: Long): String {
    if (!running) return "[]"
    val eligible = JSONArray()
    for ((identity, raw) in peers) {
      if (eligible.length() >= 256) break
      if (!isPeerRecentlyLive(identity, now, discoveryWindowMs, inboundWindowMs)) continue
      val peer = JSONObject(raw)
      val host = peer.optString("host").trim()
      val port = peer.optInt("port", 0)
      if (host.isBlank() || host == "0.0.0.0" || port !in 1..65535) continue
      peer.put("identityId", identity)
      eligible.put(peer)
    }
    return eligible.toString()
  }
  private fun signal() { listeners.forEach { runCatching(it) } }
}
