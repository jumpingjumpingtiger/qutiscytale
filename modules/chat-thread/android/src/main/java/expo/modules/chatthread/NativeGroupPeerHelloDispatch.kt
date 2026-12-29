package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import java.util.concurrent.ConcurrentHashMap

/** Keeps Android's verified QUIC group-peer hello exchange off the RN protocol path. */
internal fun ModuleDefinitionBuilder.registerNativeGroupPeerHelloDispatch(
  contextForCall: () -> Context,
) {
  AsyncFunction("requestGroupPeerHello") { ownerId: String, peerId: String, groupId: String ->
    NativeGroupPeerHelloDispatch.request(ownerId, peerId, groupId)
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("requestGroupPeerHellosForGroup") { ownerId: String, groupId: String ->
    NativeGroupPeerHelloDispatch.requestForGroup(ownerId, groupId)
  }.runOnQueue(Queues.MAIN)
  ChatOnCreate {
    val context = contextForCall().applicationContext
    NativeGroupPeerHelloDispatch.attach(context)
  }
  ChatOnDestroy { NativeGroupPeerHelloDispatch.detach() }
}

internal object NativeGroupPeerHelloDispatch {
  private const val REPLY_RETRY_MS = 4_000L
  private const val INITIATE_RETRY_MS = 8_000L
  private const val EXCHANGE_RETRY_DELAY_MS = 4_000L
  private const val EXCHANGE_TIMEOUT_MS = 90_000L
  private const val HELLO_MAX_AGE_MS = 15L * 60L * 1000L
  private const val MAX_STASHED = 512
  private data class Hello(val group: String, val from: String, val to: String, val identityPub: String, val ephemeralPub: String, val ts: Long)
  private data class Accepted(val ephemeralPub: String, val ts: Long)

  private val stashed = ConcurrentHashMap<String, Hello>()
  private val accepted = ConcurrentHashMap<String, Accepted>()
  private val lastReplyAt = ConcurrentHashMap<String, Long>()
  private val lastInitiatedAt = ConcurrentHashMap<String, Long>()
  private val exchangeStartedAt = ConcurrentHashMap<String, Long>()
  private val initiating = ConcurrentHashMap.newKeySet<String>()
  private val retryScheduled = ConcurrentHashMap.newKeySet<String>()
  private val mainHandler = Handler(Looper.getMainLooper())
  @Volatile private var context: Context? = null

  private fun key(owner: String, peer: String, group: String) = "$owner|$peer|$group"

  private fun clearOtherOwners(owner: String) {
    fun prune(keys: MutableSet<String>) { keys.removeIf { !it.startsWith("$owner|") } }
    prune(stashed.keys)
    prune(accepted.keys)
    prune(lastReplyAt.keys)
    prune(lastInitiatedAt.keys)
    prune(exchangeStartedAt.keys)
    prune(initiating)
    prune(retryScheduled)
  }

  fun attach(appContext: Context) {
    context = appContext.applicationContext
    NativeLanTransportDispatch.attachGroupPeerHelloReceiver { payload -> receive(payload) }
    NativeLanTransportDispatch.attachGroupPeerReadyReceiver { peer -> startForPeer(peer) }
  }

  fun detach() {
    NativeLanTransportDispatch.attachGroupPeerHelloReceiver(null)
    NativeLanTransportDispatch.attachGroupPeerReadyReceiver(null)
    context = null
    stashed.clear()
    accepted.clear()
    lastReplyAt.clear()
    lastInitiatedAt.clear()
    exchangeStartedAt.clear()
    initiating.clear()
    retryScheduled.clear()
  }

  fun request(ownerRaw: String, peerRaw: String, groupRaw: String): Boolean {
    val app = context ?: return false
    val owner = ownerRaw.trim().lowercase()
    val peer = peerRaw.trim().lowercase()
    val group = groupRaw.trim().lowercase()
    if (!owner.matches(Regex("[a-f0-9]{32}")) || !peer.matches(Regex("[a-f0-9]{32}")) || !group.matches(Regex("[a-f0-9]{32}")) || owner == peer) return true
    NativeChatSessionStore.execute {
      val activeOwner = runCatching { NativeAppRepository.setting(app, "activeIdentityId") }.getOrNull().orEmpty().trim().lowercase()
      if (activeOwner != owner || !NativeAppRepository.hasGroupMember(app, group, owner) || !NativeAppRepository.hasGroupMember(app, group, peer)) return@execute
      clearOtherOwners(owner)
      initiate(app, owner, peer, group)
    }
    return true
  }

  fun requestForGroup(ownerRaw: String, groupRaw: String): Boolean {
    val app = context ?: return false
    val owner = ownerRaw.trim().lowercase()
    val group = groupRaw.trim().lowercase()
    if (!owner.matches(Regex("[a-f0-9]{32}")) || !group.matches(Regex("[a-f0-9]{32}"))) return true
    NativeChatSessionStore.execute {
      val activeOwner = runCatching { NativeAppRepository.setting(app, "activeIdentityId") }.getOrNull().orEmpty().trim().lowercase()
      if (activeOwner != owner || !NativeAppRepository.hasGroupMember(app, group, owner)) return@execute
      clearOtherOwners(owner)
      val peers = runCatching { org.json.JSONArray(NativeAppRepository.groupPeerIdentityIds(app, group, owner)) }.getOrNull() ?: return@execute
      for (index in 0 until peers.length()) initiate(app, owner, peers.optString(index).trim().lowercase(), group)
    }
    return true
  }

  private fun startForPeer(peerRaw: String): Boolean {
    val app = context ?: return false
    val peer = peerRaw.trim().lowercase()
    if (!peer.matches(Regex("[a-f0-9]{32}"))) return true
    NativeChatSessionStore.execute {
      val owner = runCatching { NativeAppRepository.setting(app, "activeIdentityId") }.getOrNull().orEmpty().trim().lowercase()
      if (owner.isBlank() || owner == peer) return@execute
      clearOtherOwners(owner)
      val groups = runCatching { org.json.JSONArray(NativeAppRepository.sharedGroupIds(app, owner, peer)) }.getOrNull() ?: return@execute
      for (index in 0 until groups.length()) {
        val group = groups.optString(index).trim().lowercase()
        initiate(app, owner, peer, group)
      }
    }
    return true
  }

  private fun initiate(app: Context, owner: String, peer: String, group: String) {
    if (!group.matches(Regex("[a-f0-9]{32}"))) return
    val pairKey = key(owner, peer, group)
    if (NativeLanTransportDispatch.hasGroupPeerSession(owner, peer, group)) {
      clearExchange(pairKey)
      return
    }
    val now = System.currentTimeMillis()
    val startedAt = exchangeStartedAt.putIfAbsent(pairKey, now) ?: now
    if (now - startedAt >= EXCHANGE_TIMEOUT_MS) {
      clearExchange(pairKey)
      return
    }
    scheduleRetry(app, owner, peer, group, pairKey)
    if (now - (lastInitiatedAt[pairKey] ?: 0L) < INITIATE_RETRY_MS || !initiating.add(pairKey)) return
    try {
      val ephemeral = NativeLanTransportDispatch.ensureGroupPeerEphemeral(owner, peer, group)
        ?: throw IllegalStateException("Native group-peer handshake is unavailable")
      lastInitiatedAt[pairKey] = now
      val queued = NativeLanTransportDispatch.sendSignedGroupPeerHello(owner, peer, group, ephemeral) { error ->
        initiating.remove(pairKey)
        if (error != null) Log.w("NativeGroupPeerHello", "Signed group-peer hello failed", error)
      }
      if (!queued) {
        initiating.remove(pairKey)
        throw IllegalStateException("Native group-peer sender is unavailable")
      }
    } catch (error: Throwable) {
      initiating.remove(pairKey)
      Log.w("NativeGroupPeerHello", "Could not initiate group-peer exchange", error)
    }
  }

  private fun scheduleRetry(app: Context, owner: String, peer: String, group: String, pairKey: String) {
    if (!retryScheduled.add(pairKey)) return
    mainHandler.postDelayed({
      retryScheduled.remove(pairKey)
      if (context !== app) return@postDelayed
      NativeChatSessionStore.execute {
        if (NativeLanTransportDispatch.hasGroupPeerSession(owner, peer, group)) {
          clearExchange(pairKey)
        } else if (System.currentTimeMillis() - (exchangeStartedAt[pairKey] ?: 0L) >= EXCHANGE_TIMEOUT_MS) {
          clearExchange(pairKey)
        } else {
          initiate(app, owner, peer, group)
        }
      }
    }, EXCHANGE_RETRY_DELAY_MS)
  }

  private fun clearExchange(pairKey: String) {
    exchangeStartedAt.remove(pairKey)
    lastInitiatedAt.remove(pairKey)
    initiating.remove(pairKey)
    retryScheduled.remove(pairKey)
  }

  private fun receive(payload: Map<String, Any?>): Boolean {
    val app = context ?: return false
    val hello = runCatching {
      Hello(
        group = (payload["groupId"] as? String ?: "").lowercase(),
        from = (payload["fromIdentityId"] as? String ?: "").lowercase(),
        to = (payload["toIdentityId"] as? String ?: "").lowercase(),
        identityPub = (payload["identityPub"] as? String ?: "").lowercase(),
        ephemeralPub = (payload["ephemeralPub"] as? String ?: "").lowercase(),
        ts = (payload["ts"] as? Number)?.toLong() ?: 0L,
      ).also {
        require(it.group.matches(Regex("[a-fA-F0-9]{32}")) && it.from.matches(Regex("[a-fA-F0-9]{32}")))
        require(it.to.matches(Regex("[a-f0-9]{32}")) && it.from != it.to)
        require(it.identityPub.matches(Regex("[a-f0-9]{64}")) && it.ephemeralPub.matches(Regex("[a-f0-9]{64}")) && it.ts > 0L)
        require(kotlin.math.abs(System.currentTimeMillis() - it.ts) <= HELLO_MAX_AGE_MS)
      }
    }.getOrElse {
      Log.w("NativeGroupPeerHello", "Rejected malformed verified hello", it)
      return true
    }
    val cutoff = System.currentTimeMillis() - HELLO_MAX_AGE_MS
    stashed.entries.removeIf { it.value.ts < cutoff }
    // QUIC ingress only validates the already-authenticated shape and queues
    // the rest. Do not open SQLite or perform DH work on the transport thread.
    NativeChatSessionStore.execute {
      val owner = runCatching { NativeAppRepository.setting(app, "activeIdentityId") }.getOrNull().orEmpty().trim().lowercase()
      if (owner.isBlank() || !hello.to.equals(owner, true)) return@execute
      clearOtherOwners(owner)
      handle(app, owner, hello)
    }
    return true
  }

  private fun handle(app: Context, owner: String, hello: Hello) {
    try {
      val db = NativeChatSessionStore.readDatabase(app)
      val activeOwner = db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null).use {
        if (it.moveToFirst()) it.getString(0).trim() else ""
      }
      if (!activeOwner.equals(owner, true)) return
      if (!NativeAppRepository.hasGroupMember(app, hello.group, owner)) return
      if (!NativeAppRepository.hasGroupMember(app, hello.group, hello.from)) {
        val stashKey = key(owner, hello.from, hello.group)
        if (stashed.size < MAX_STASHED || stashed.containsKey(stashKey)) stashed[stashKey] = hello
        return
      }

      val sessionKey = key(owner, hello.from, hello.group)
      val previous = accepted[sessionKey]
      if (previous != null && hello.ephemeralPub != previous.ephemeralPub && hello.ts <= previous.ts) return
      val hadSession = NativeLanTransportDispatch.hasGroupPeerSession(owner, hello.from, hello.group)
      val ourEphemeral = NativeLanTransportDispatch.ensureGroupPeerEphemeral(owner, hello.from, hello.group)
        ?: throw IllegalStateException("Native group-peer handshake is unavailable")
      NativeLanTransportDispatch.acceptGroupPeerEphemeral(owner, hello.from, hello.group, hello.ephemeralPub)
        ?: throw IllegalStateException("Native group-peer root install failed")
      accepted[sessionKey] = Accepted(hello.ephemeralPub, maxOf(hello.ts, previous?.ts ?: 0L))
      if (!hadSession) NativeChatMutations.onGroupPeerSessionReady(app, owner, hello.from, hello.group)
      clearExchange(sessionKey)
      stashed.remove(sessionKey)
      val now = System.currentTimeMillis()
      val replyAt = lastReplyAt[sessionKey] ?: 0L
      if (previous?.ephemeralPub != hello.ephemeralPub || now - replyAt >= REPLY_RETRY_MS) {
        lastReplyAt[sessionKey] = now
        val acceptedForReply = NativeLanTransportDispatch.sendSignedGroupPeerHello(owner, hello.from, hello.group, ourEphemeral) { error ->
          if (error != null) Log.w("NativeGroupPeerHello", "Signed group-peer reply failed", error)
        }
        if (!acceptedForReply) Log.w("NativeGroupPeerHello", "Native group-peer sender is unavailable")
      }
    } catch (error: Throwable) {
      Log.w("NativeGroupPeerHello", "Inbound group-peer exchange failed", error)
    }
  }

  fun rosterChanged(groupId: String) {
    val app = context ?: return
    val group = groupId.trim()
    if (group.isBlank()) return
    NativeChatSessionStore.execute {
      val cutoff = System.currentTimeMillis() - HELLO_MAX_AGE_MS
      stashed.entries.removeIf { it.value.ts < cutoff }
      val pending = stashed.entries.filter { it.value.group.equals(group, true) }
      for ((pendingKey, hello) in pending) {
        val owner = runCatching { NativeAppRepository.setting(app, "activeIdentityId") }.getOrNull().orEmpty().trim()
        if (owner.isBlank() || !hello.to.equals(owner, true)) {
          stashed.remove(pendingKey)
          continue
        }
        if (NativeAppRepository.hasGroupMember(app, hello.group, hello.from)) {
          stashed.remove(pendingKey)
          handle(app, owner, hello)
        }
      }
      val owner = runCatching { NativeAppRepository.setting(app, "activeIdentityId") }.getOrNull().orEmpty().trim().lowercase()
      if (owner.isNotBlank() && NativeAppRepository.hasGroupMember(app, group, owner)) {
        clearOtherOwners(owner)
        val peers = runCatching { org.json.JSONArray(NativeAppRepository.groupPeerIdentityIds(app, group, owner)) }.getOrNull()
        if (peers != null) for (index in 0 until peers.length()) initiate(app, owner, peers.optString(index).trim().lowercase(), group)
      }
    }
  }
}
