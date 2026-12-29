package expo.modules.lantransport

import android.content.Context
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class LanPeer(
  val identityId: String,
  val publicKey: String,
  val nickname: String,
  val installationId: String,
  val host: String,
  /** Legacy TCP / transitional connect port; Phase 3 = quicPort only. */
  val port: Int,
  val capabilities: List<String>,
  /** agent.27: MsQuic listen port from UDP probe (0 if peer not yet advertising). */
  val quicPort: Int = 0,
  /** agent.27: SHA-256 hex of peer ephemeral QUIC cert (empty if absent). */
  val quicCertFp: String = "",
)

/** BUG-32: verified UDP group advertise for Discover. */
data class LanDiscoveredGroup(
  val groupId: String,
  val groupName: String,
  val groupType: String,
  val groupEpoch: Long,
  val host: String,
  val port: Int,
  val hostIdentityId: String,
)

/** agent.14 §4.4 — signed group presence heartbeat, already verified on receive. */
data class LanGroupHeartbeat(
  val groupId: String,
  val mergleRoot: String,
  val viewCode: String,
  val committedGenerationId: String,
  val identityPub: String,
  /** Derived from identityPub (same as JS deriveIdentityId). */
  val identityId: String,
  val ts: Long,
  val fromHost: String,
)

/** agent.27 — pairwise group message hello (one independent root per groupId). */
data class LanGroupPeerHello(
  val groupId: String,
  val fromIdentityId: String,
  val toIdentityId: String,
  val identityPub: String,
  val ephemeralPub: String,
  val ts: Long,
  val fromHost: String,
)

class LanEngine(
  private val appContext: Context,
  private val fileStore: LanFileStore,
  private val onPeerDiscovered: (LanPeer) -> Unit,
  private val onPeerLost: (String) -> Unit,
  private val onEnvelope: (type: String, payload: org.json.JSONObject, remoteHost: String) -> Unit,
  private val onGroupHeartbeat: (LanGroupHeartbeat) -> Unit = {},
  private val onGroupPeerHello: (LanGroupPeerHello) -> Unit = {},
  private val onGroupDiscovered: (LanDiscoveredGroup) -> Unit = {},
  private val onLog: (String) -> Unit = {},
) {
  private val TAG = "LanEngine"
  private val running = AtomicBoolean(false)
  private val peers = ConcurrentHashMap<String, LanPeer>()
  private val lastSeenMs = ConcurrentHashMap<String, Long>()
  /** Last time we emitted onPeerDiscovered for an unchanged peer (liveness refresh). */
  private val lastEmittedMs = ConcurrentHashMap<String, Long>()
  /** agent.28 STEP1 — UDP endpoint table (QUIC dial only; never emitted to JS). */
  private val endpointsByFp = ConcurrentHashMap<String, EndpointProbe>()
  private val endpointLastSeenMs = ConcurrentHashMap<String, Long>()

  private data class EndpointProbe(
    val host: String,
    val quicPort: Int,
    val port: Int,
    val quicCertFp: String,
  )

  private var multicastLock: WifiManager.MulticastLock? = null
  private var wifiNetworkCallback: ConnectivityManager.NetworkCallback? = null
  private var quicEngine: LanQuicEngine? = null
  private var nsd: LanNsdController? = null
  private var beacon: LanUdpBeacon? = null
  private var expiryFuture: ScheduledFuture<*>? = null
  private val scheduler = Executors.newSingleThreadScheduledExecutor()
  private var quicCoordinator: LanQuicCoordinator? = null
  private var onQuicSessionReady: ((String, String, String) -> Unit)? = null
  private var localPort: Int = 0
  private var localQuicPort: Int = 0
  private var selfIdentityId: String? = null

  fun isRunning(): Boolean = running.get()

  fun schedulerExecute(delayMs: Long, block: () -> Unit) {
    scheduler.schedule(block, delayMs, TimeUnit.MILLISECONDS)
  }

  fun setOnQuicSessionReady(listener: ((String, String, String) -> Unit)?) {
    onQuicSessionReady = listener
  }

  fun getLocalPort(): Int = localPort

  fun getLocalQuicPort(): Int = localQuicPort

  fun getQuicCertFingerprint(): String? = quicEngine?.certFingerprint()

  fun isQuicReady(): Boolean = quicEngine?.isTransportReady() == true

  fun quicRegistry(): QuicPeerRegistry? = quicEngine?.registry

  fun getQuicEngine(): LanQuicEngine? = quicEngine

  /** Wi‑Fi IPv4 only — never tun/VPN addresses. */
  fun getLocalIpv4(): String? = LanWifiNetwork.wifiIpv4(appContext)

  /** Returns lowercase BSSID, or null if unavailable (needs location permission on modern Android). */
  @Suppress("DEPRECATION")
  fun getWifiBssid(): String? {
    return try {
      val wifi = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      val info = wifi.connectionInfo ?: return null
      val raw = info.bssid ?: return null
      val normalized = raw.trim().lowercase()
      if (normalized.isEmpty() || normalized == "02:00:00:00:00:00" || normalized == "00:00:00:00:00:00") {
        null
      } else {
        normalized
      }
    } catch (e: Exception) {
      Log.w(TAG, "getWifiBssid failed", e)
      null
    }
  }

  /** Wi‑Fi SSID for Discover UI (needs location on modern Android). */
  @Suppress("DEPRECATION")
  fun getWifiSsid(): String? {
    return try {
      val wifi = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      val info = wifi.connectionInfo ?: return null
      val raw = info.ssid?.trim()?.trim('"').orEmpty()
      if (raw.isEmpty() || raw.equals("<unknown ssid>", ignoreCase = true)) null else raw
    } catch (e: Exception) {
      Log.w(TAG, "getWifiSsid failed", e)
      null
    }
  }

  fun getPeer(identityId: String): LanPeer? = peers[identityId]

  fun listPeers(): List<LanPeer> = peers.values.toList()

  fun start(options: DiscoveryOptions) {
    LanShell.requireHermesAnchorReady()
    if (!running.compareAndSet(false, true)) {
      stop()
      running.set(true)
    }
    selfIdentityId = options.identityId
    acquireMulticastLock()
    wifiNetworkCallback = LanWifiNetwork.requestWifiKeepalive(appContext)
    // agent.27: QUIC listen is required — if it fails, discovery must fail
    // (UDP-only presence without a dialable QUIC endpoint is not a valid mode).
    lateinit var quic: LanQuicEngine
    quic =
      LanQuicEngine(
        appContext = appContext,
        fileStore = fileStore,
        expectedAttestationPackageName = appContext.packageName,
        onLog = onLog,
        onEnvelope = { type, payload, connId, remoteHost ->
          when (type) {
            LanProtocol.TYPE_ADMIT,
            LanProtocol.TYPE_ADMIT_OK,
            LanProtocol.TYPE_IDENTITY_HB,
            LanProtocol.TYPE_GROUP_HB,
            LanProtocol.TYPE_GROUP_ADV,
            LanProtocol.TYPE_GROUP_PEER_HELLO,
            -> {
              quicCoordinator?.handleEnvelope(type, payload, connId, remoteHost)
            }
            else -> {
              // STEP4 — business frames only on verified QUIC identity bind
              val boundSender = quic.registry.verifiedIdentityForConn(connId)
              val senderMatches = type != LanProtocol.TYPE_MESSAGE ||
                isBoundMessageSender(boundSender, payload)
              if (type == LanProtocol.TYPE_MESSAGE) {
                Log.i("LanMessageIngress", "frame conn=${connId.take(8)} verified=${quic.registry.isVerifiedConn(connId)} senderMatches=$senderMatches")
              }
              if (quic.registry.isVerifiedConn(connId) && senderMatches) {
                onEnvelope(type, payload, remoteHost)
              } else {
                onLog("drop unverified or sender-mismatched QUIC frame type=$type conn=${connId.take(8)}")
              }
            }
          }
        },
        onConnectionState = { connId, host, port, state, fp ->
          onLog("QUIC state=$state $host:$port conn=${connId.take(8)} fp=${fp?.take(12)}")
          if (state == "connected") {
            val peerFp =
              fp?.trim()?.lowercase().orEmpty().ifBlank {
                endpointsByFp.values.firstOrNull { it.host == host }?.quicCertFp.orEmpty()
              }
            if (peerFp.isNotBlank()) {
              quic.registry.setPeerCertFp(connId, peerFp)
            }
            quicCoordinator?.onTlsConnected(connId, host, peerFp.ifBlank { null })
          } else if (state == "disconnected") {
            quicCoordinator?.onTlsDisconnected(connId)
          }
        },
      )
    localQuicPort = quic.startListen()
    quicEngine = quic
    quicCoordinator =
      LanQuicCoordinator(
        engine = this,
        quic = quic,
        selfIdentityId = { selfIdentityId },
        onGroupHeartbeat = onGroupHeartbeat,
        onGroupPeerHello = onGroupPeerHello,
        onGroupDiscovered = onGroupDiscovered,
        onQuicSessionReady = { peerId, finger, connId ->
          onQuicSessionReady?.invoke(peerId, finger, connId)
        },
        onLog = onLog,
      )
    // Discovery `port` field now advertises QUIC (TCP retired).
    localPort = localQuicPort
    onLog("QUIC listening on $localQuicPort fp=${quic.certFingerprint().take(16)}… ready=${quic.isTransportReady()}")

    val localIp = getLocalIpv4()
    onLog("LAN wifi IPv4=$localIp")

    // agent.28 STEP1/2: UDP endpoint probe + QUIC dial are native-internal (transparent).
    // Discover UI is driven only by STEP3 QUIC identity/group heartbeats.
    val udp = LanUdpBeacon(
      appContext = appContext,
      onEndpointProbe = { host, quicPort, port, quicCertFp, admitToken ->
        noteEndpointProbe(host, quicPort, port, quicCertFp, admitToken)
      },
      onLog = onLog,
    )
    udp.start(
      LanUdpBeacon.Presence(
        identityId = options.identityId,
        publicKey = options.publicKey,
        nickname = options.nickname,
        installationId = options.installationId,
        tcpPort = localQuicPort,
        quicPort = localQuicPort,
        quicCertFp = quic.certFingerprint(),
        localIpv4 = localIp,
      ),
      intervalMs = LanUdpBeacon.INTERVAL_MS,
    )
    beacon = udp
    for (peer in peers.values) {
      udp.notePeerHost(peer.host)
    }

    val nsdController = LanNsdController(
      context = appContext,
      serviceType = options.serviceType,
      onPeerResolved = { peer ->
        // Unicast seed only — no identity on NSD plane.
        onLog("NSD hint ${peer.host}:${peer.port} (unicast, not discover)")
        beacon?.notePeerHost(peer.host)
      },
      onPeerLost = { _ ->
        // no-op — Discover liveness is QUIC idhb gated
      },
      onLog = onLog,
    )
    nsdController.registerAndDiscover(
      identityId = options.identityId,
      publicKey = options.publicKey,
      nickname = options.nickname,
      installationId = options.installationId,
      port = localPort,
      localIpv4 = localIp,
    )
    nsd = nsdController

    LanShell.setOnCohortChanged {
      schedulerExecute(0) { onCohortChanged() }
    }

    expiryFuture = scheduler.scheduleAtFixedRate({
      if (!running.get()) return@scheduleAtFixedRate
      expireStalePeers()
    }, LanUdpBeacon.TIMEOUT_MS, 1000L, TimeUnit.MILLISECONDS)
  }

  fun stop() {
    running.set(false)
    LanShell.setOnCohortChanged(null)
    expiryFuture?.cancel(false)
    expiryFuture = null
    beacon?.stop()
    beacon = null
    val known = peers.keys.toList()
    nsd?.stop()
    nsd = null
    quicEngine?.stop()
    quicEngine = null
    quicCoordinator = null
    peers.clear()
    lastSeenMs.clear()
    lastEmittedMs.clear()
    endpointsByFp.clear()
    endpointLastSeenMs.clear()
    QuicAdmitTokens.clearAll()
    fileStore.clear()
    releaseMulticastLock()
    LanWifiNetwork.releaseWifiKeepalive(appContext, wifiNetworkCallback)
    wifiNetworkCallback = null
    localPort = 0
    localQuicPort = 0
    for (identityId in known) {
      try {
        onPeerLost(identityId)
      } catch (_: Exception) {
      }
    }
  }

  fun touchPeerFromQuicHb(identityId: String, payload: org.json.JSONObject, remoteHost: String) {
    val pub = payload.optString("identityPub").trim()
    val nick = payload.optString("nickname").trim()
    val installationId = payload.optString("installationId").trim()
    val existing = peers[identityId]
    val ep =
      endpointsByFp.values.firstOrNull { it.host == remoteHost }
        ?: existing?.quicCertFp?.let { endpointsByFp[it.lowercase()] }
    val stubNick = identityId.take(8)
    val merged =
      LanPeer(
        identityId = identityId,
        publicKey = pub.ifBlank { existing?.publicKey.orEmpty() },
        nickname =
          when {
            nick.isNotBlank() -> nick
            existing != null &&
              existing.nickname.isNotBlank() &&
              existing.nickname != stubNick -> existing.nickname
            else -> stubNick
          },
        installationId = installationId.ifBlank { existing?.installationId.orEmpty() },
        host = remoteHost.ifBlank { existing?.host ?: ep?.host.orEmpty() },
        port = existing?.port?.takeIf { it > 0 } ?: ep?.port ?: 0,
        capabilities = existing?.capabilities ?: listOf("msg", "ack", "file", "quic"),
        quicPort = existing?.quicPort?.takeIf { it > 0 } ?: ep?.quicPort ?: 0,
        quicCertFp = existing?.quicCertFp?.ifBlank { ep?.quicCertFp.orEmpty() } ?: ep?.quicCertFp.orEmpty(),
      )
    upsertPeer(merged)
  }

  /** STEP1 — record UDP endpoint; trigger STEP2 dial. Not visible to JS/Discover. */
  private fun noteEndpointProbe(
    host: String,
    quicPort: Int,
    port: Int,
    quicCertFp: String,
    admitToken: String,
  ) {
    val fp = quicCertFp.lowercase()
    endpointsByFp[fp] = EndpointProbe(host = host, quicPort = quicPort, port = port, quicCertFp = fp)
    endpointLastSeenMs[fp] = System.currentTimeMillis()
    if (admitToken.isNotBlank()) {
      QuicAdmitTokens.notePeerToken(fp, host, admitToken)
      for (meta in quicEngine?.registry?.sessionsForHost(host).orEmpty()) {
        if (!meta.admitted) {
          quicCoordinator?.nudgeAdmit(meta.connectionId, host, meta.peerCertFp.ifBlank { fp })
        }
      }
    }
    quicEngine?.registry?.noteEndpoint(host, quicPort, fp)
    quicCoordinator?.maybeDialEndpoint(host, quicPort, fp)
  }

  private fun expireStaleEndpoints() {
    val now = System.currentTimeMillis()
    for ((fp, seen) in endpointLastSeenMs.entries.toList()) {
      if (now - seen > LanUdpBeacon.EP_MISS_CLOSE_MS) {
        val ep = endpointsByFp.remove(fp)
        endpointLastSeenMs.remove(fp)
        QuicAdmitTokens.clearPeer(fp, ep?.host)
        onLog("UDP ep miss → close QUIC fp=${fp.take(12)} host=${ep?.host}")
        quicEngine?.closeMatching(fp, ep?.host)
      }
    }
  }

  private fun onCohortChanged() {
    if (!running.get()) return
    onLog("cohort change → close all QUIC + clear admit tokens/ep table")
    QuicAdmitTokens.clearAll()
    endpointsByFp.clear()
    endpointLastSeenMs.clear()
    quicEngine?.closeAll("cohort")
  }

  fun listQuicLinkTargets(): List<QuicPeerRegistry.SessionMeta> =
    quicEngine?.listSessionMetas().orEmpty()

  /** Heartbeats are signed for one TLS stream and must use that same stream.
   * An identity may temporarily have multiple connections during reconnects. */
  fun sendQuicHeartbeatOnConnection(connectionId: String, type: String, payload: org.json.JSONObject) {
    require(type == LanProtocol.TYPE_IDENTITY_HB || type == LanProtocol.TYPE_GROUP_HB || type == LanProtocol.TYPE_GROUP_ADV)
    val quic = quicEngine ?: throw IllegalStateException("QUIC engine not started")
    require(quic.registry.isAdmitted(connectionId)) { "QUIC connection not admitted" }
    quic.sendJson(connectionId, LanProtocol.envelope(type, payload))
  }

  fun sendQuicIdentityHb(peerIdentityId: String, payload: org.json.JSONObject) {
    quicCoordinator?.sendIdentityHb(peerIdentityId, payload)
      ?: throw IllegalStateException("QUIC coordinator not ready")
  }

  fun sendQuicGroupHb(peerIdentityId: String, payload: org.json.JSONObject) {
    quicCoordinator?.sendGroupHb(peerIdentityId, payload)
      ?: throw IllegalStateException("QUIC coordinator not ready")
  }

  fun sendQuicGroupAdv(peerIdentityId: String, payload: org.json.JSONObject) {
    quicCoordinator?.sendGroupAdv(peerIdentityId, payload)
      ?: throw IllegalStateException("QUIC coordinator not ready")
  }

  fun sendQuicGroupPeerHello(peerIdentityId: String, payload: org.json.JSONObject) {
    quicCoordinator?.sendGroupPeerHello(peerIdentityId, payload)
      ?: throw IllegalStateException("QUIC coordinator not ready")
  }

  fun connectQuicPeer(identityId: String, host: String, port: Int, force: Boolean = false): String {
    noteRoutingHint(identityId, host, port)
    val peer = peers[identityId]
    val ep = peer?.quicCertFp?.let { endpointsByFp[it.lowercase()] }
      ?: endpointsByFp.values.firstOrNull { it.host == (peer?.host ?: host) }
    val qPort = peer?.quicPort?.takeIf { it > 0 } ?: ep?.quicPort ?: port
    val fp = peer?.quicCertFp?.ifBlank { ep?.quicCertFp.orEmpty() } ?: ep?.quicCertFp.orEmpty()
    val h = peer?.host?.takeIf { it.isNotBlank() } ?: ep?.host ?: host
    val eng = quicEngine ?: throw IllegalStateException("QUIC engine not started")
    eng.registry.connForIdentity(identityId)?.takeIf { it.verified }?.let { return it.connectionId }

    if (qPort <= 0 || fp.isBlank() || h.isBlank()) {
      throw IllegalStateException("Missing QUIC endpoint for ${identityId.take(12)}")
    }
    val selfFp = eng.certFingerprint()
    if (!force && !QuicDialPolicy.shouldDial(selfFp, fp)) {
      // Listen-only: inbound accept + STEP3 idhb will bind; do not force-dial.
      val inbound =
        eng.registry.listSessions().firstOrNull { s ->
          s.host == h || (peer?.host != null && s.host == peer.host)
        }
      return inbound?.connectionId.orEmpty()
    }
    // Dial without binding identity — admit + STEP3 idhb own verified.
    // onConnectionState(connected) starts admit; session-ready fires after admit_ok.
    return eng.dial(h, qPort, fp, null)
  }

  fun noteMigrationQuicPin(identityId: String, host: String, quicPort: Int, quicCertFp: String) {
    val fp = quicCertFp.trim().lowercase()
    if (identityId.isBlank() || host.isBlank() || quicPort <= 0 || fp.isBlank()) return
    noteEndpointProbe(host, quicPort, quicPort, fp, "")
    noteRoutingHint(identityId, host, quicPort)
    val previous = peers[identityId] ?: return
    peers[identityId] = previous.copy(quicPort = quicPort, quicCertFp = fp, host = host, port = quicPort)
  }

  /**
   * Routing hint for outbox/QR before STEP3 Discover. Does **not** emit onPeerDiscovered.
   */
  fun noteRoutingHint(identityId: String, host: String, port: Int) {
    if (identityId.isBlank() || host.isBlank()) return
    beacon?.notePeerHost(host)
    val previous = peers[identityId]
    if (previous != null) {
      peers[identityId] =
        previous.copy(
          host = host.ifBlank { previous.host },
          port = if (port > 0) port else previous.port,
          quicPort = if (previous.quicPort > 0) previous.quicPort else if (port > 0) port else 0,
        )
      return
    }
    peers[identityId] =
      LanPeer(
        identityId = identityId,
        publicKey = "",
        nickname = "",
        installationId = "",
        host = host,
        port = port,
        capabilities = listOf("msg", "ack", "file", "quic"),
        quicPort = port,
        quicCertFp = endpointsByFp.values.firstOrNull { it.host == host }?.quicCertFp.orEmpty(),
      )
    // Intentionally no onPeerDiscovered — Discover waits for STEP3 idhb.
  }

  /** @deprecated Business traffic must use [sendToPeer] (verified identity). */
  fun sendJson(host: String, port: Int, json: org.json.JSONObject) {
    val peer =
      peers.values.firstOrNull { it.host == host && (it.quicPort == port || it.port == port) }
        ?: throw IllegalStateException("No verified peer for $host:$port — wait for QUIC idhb")
    if (peer.identityId.isBlank()) {
      throw IllegalStateException("Peer identity missing for $host:$port")
    }
    sendToPeer(peer.identityId, json)
  }

  fun sendToPeer(identityId: String, json: org.json.JSONObject) {
    // A verified QUIC connection can outlive the Wi-Fi route briefly.
    // Never send business frames over a migrated cellular connection.
    check(LanWifiNetwork.isLanWifiAvailable(appContext)) { "LAN Wi-Fi unavailable" }
    val eng = quicEngine ?: throw IllegalStateException("QUIC engine not started")
    val typeHint = json.optString("type").ifBlank { json.optString("t") }
    // Prefer an already-verified identity binding. Routing stubs often lack
    // quicCertFp until UDP ep + idhb merge; ACK/outbox must still work on the
    // live conn (was: throw "missing QUIC endpoint/fp" before checking registry).
    val existing = eng.registry.connForIdentity(identityId)
    if (existing != null) {
      if (!existing.verified) {
        throw IllegalStateException("QUIC conn not verified for ${identityId.take(12)}")
      }
      backfillPeerQuicPin(identityId, existing)
      Log.i(
        TAG,
        "QUIC send → ${identityId.take(12)} conn=${existing.connectionId.take(8)} type=$typeHint",
      )
      try {
        eng.sendJson(existing.connectionId, json)
        Log.i(TAG, "QUIC send ok → ${identityId.take(12)}")
      } catch (e: Exception) {
        Log.w(TAG, "QUIC send fail → ${identityId.take(12)}: ${e.message}")
        throw e
      }
      return
    }

    val peer = peers[identityId]
      ?: throw IllegalStateException("Peer not discovered: $identityId")
    val ep =
      peer.quicCertFp.takeIf { it.isNotBlank() }?.let { endpointsByFp[it.lowercase()] }
        ?: endpointsByFp.values.firstOrNull { it.host == peer.host }
    val qPort = if (peer.quicPort > 0) peer.quicPort else ep?.quicPort ?: peer.port
    val fp = peer.quicCertFp.ifBlank { ep?.quicCertFp.orEmpty() }
    if (qPort <= 0 || fp.isBlank()) {
      throw IllegalStateException("Peer ${identityId.take(12)} missing QUIC endpoint/fp")
    }
    Log.i(TAG, "QUIC send → ${peer.identityId} ${peer.host}:$qPort type=$typeHint")
    try {
      val selfFp = eng.certFingerprint()
      if (!QuicDialPolicy.shouldDial(selfFp, fp)) {
        throw IllegalStateException("Wait for peer QUIC (dial policy) ${identityId.take(12)}")
      }
      connectQuicPeer(identityId, peer.host, qPort, force = false)
      val bound = eng.registry.connForIdentity(identityId)
        ?: throw IllegalStateException("QUIC conn not verified for ${identityId.take(12)}")
      if (!bound.verified) {
        throw IllegalStateException("QUIC conn not verified for ${identityId.take(12)}")
      }
      eng.sendJson(bound.connectionId, json)
      Log.i(TAG, "QUIC send ok → ${peer.identityId}")
    } catch (e: Exception) {
      Log.w(TAG, "QUIC send fail → ${peer.identityId}: ${e.message}")
      throw e
    }
  }

  /** Copy cert/port from a live QUIC binding onto the Discover peer row. */
  private fun backfillPeerQuicPin(identityId: String, binding: QuicPeerRegistry.ConnBinding) {
    val previous = peers[identityId] ?: return
    val fp = binding.certFingerprintSha256.trim().lowercase()
    if (fp.isBlank()) return
    if (previous.quicCertFp.equals(fp, ignoreCase = true) &&
      previous.quicPort == binding.quicPort &&
      (previous.host.isBlank() || previous.host == binding.host)
    ) {
      return
    }
    peers[identityId] =
      previous.copy(
        host = binding.host.ifBlank { previous.host },
        quicPort = if (binding.quicPort > 0) binding.quicPort else previous.quicPort,
        quicCertFp = fp,
        port = if (binding.quicPort > 0) binding.quicPort else previous.port,
      )
  }

  /** Returns how many peers successfully accepted the QUIC frame. */
  fun broadcast(json: org.json.JSONObject, excludeIdentityId: String? = null): Int {
    val snapshot = peers.values.toList()
    var sent = 0
    Log.i(TAG, "QUIC broadcast to ${snapshot.size} peer(s) exclude=$excludeIdentityId")
    for (peer in snapshot) {
      if (excludeIdentityId != null && peer.identityId == excludeIdentityId) continue
      if (peer.nickname.isBlank() && peer.publicKey.isBlank()) continue // routing stub only
      try {
        sendToPeer(peer.identityId, json)
        sent += 1
      } catch (e: Exception) {
        Log.w(TAG, "broadcast to ${peer.identityId} ${peer.host} failed: ${e.message}")
        onLog("broadcast to ${peer.identityId} failed: ${e.message}")
      }
    }
    return sent
  }

  /**
   * agent.28: fan-out only to verified groupOnline members — no all-peers fallback.
   */
  fun broadcastToGroup(
    groupId: String,
    json: org.json.JSONObject,
    excludeIdentityId: String? = null,
  ): Int {
    val targets = quicEngine?.registry?.fanoutTargets(groupId).orEmpty()
    if (targets.isEmpty()) {
      Log.i(TAG, "QUIC group fanout empty for ${groupId.take(8)} (no verified members)")
      return 0
    }
    var sent = 0
    Log.i(TAG, "QUIC group fanout ${targets.size} member(s) group=${groupId.take(8)}")
    for (binding in targets) {
      if (!binding.verified) continue
      val identityId = quicEngine?.registry?.identityForConn(binding.connectionId) ?: continue
      if (excludeIdentityId != null && identityId == excludeIdentityId) continue
      try {
        sendToPeer(identityId, json)
        sent += 1
      } catch (e: Exception) {
        Log.w(TAG, "group fanout to $identityId failed: ${e.message}")
        onLog("group fanout failed: ${e.message}")
      }
    }
    return sent
  }

  fun isVerifiedPeer(identityId: String): Boolean =
    quicEngine?.registry?.isVerifiedIdentity(identityId) == true

  fun requireVerifiedPeerForHost(host: String, port: Int): LanPeer {
    val peer =
      peers.values.firstOrNull { p ->
        p.host == host && (p.port == port || p.quicPort == port) && p.publicKey.isNotBlank()
      } ?: peers.values.firstOrNull { it.host == host && it.publicKey.isNotBlank() }
    if (peer == null) {
      throw IllegalStateException("No STEP3 peer for $host — wait for QUIC idhb")
    }
    if (!isVerifiedPeer(peer.identityId)) {
      throw IllegalStateException("QUIC not verified for ${peer.identityId.take(12)}")
    }
    return peer
  }

  /** Routing hint. Never publishes a new Discover row (heartbeat-only presence). */
  fun rememberPeer(peer: LanPeer) {
    rememberPeerEndpoint(peer.identityId, peer.host, peer.port)
  }

  /** Routing hint after a successful QUIC send. Does not discover a new peer. */
  fun rememberPeerEndpoint(identityId: String, host: String, port: Int) {
    beacon?.notePeerHost(host)
    val previous = peers[identityId] ?: return
    peers[identityId] = previous.copy(host = host, port = port)
  }

  /** Update advertised identity fields (e.g. nickname) without tearing down sockets. */
  fun updateAdvertisedIdentity(
    nickname: String? = null,
    publicKey: String? = null,
  ) {
    beacon?.refreshFields(nickname = nickname, publicKey = publicKey)
  }

  /** agent.28: UDP identity hb retired — no-op kept for JS call-site compat. */
  fun updateIdentityHeartbeatSignature(_ts: Long, _sig: String) {
    // endpoint-only STEP1; identity signatures live on QUIC STEP3.
  }

  /** agent.28: UDP group presence retired — group hb rides verified QUIC. */
  fun updateGroupPresences(@Suppress("UNUSED_PARAMETER") groups: List<*>) {
    // no-op
  }

  /** agent.28: BD retired — no-op. */
  fun sendBdPacket(@Suppress("UNUSED_PARAMETER") json: org.json.JSONObject) {
    // no-op
  }

  private fun upsertPeer(peer: LanPeer) {
    if (peer.identityId.isBlank()) return
    val previous = peers[peer.identityId]
    val stubNick = peer.identityId.take(8)
    val merged =
      if (previous == null) {
        peer
      } else {
        val nextNick =
          when {
            peer.nickname.isBlank() -> previous.nickname
            peer.nickname == stubNick &&
              previous.nickname.isNotBlank() &&
              previous.nickname != stubNick -> previous.nickname
            else -> peer.nickname
          }
        peer.copy(
          publicKey = peer.publicKey.ifBlank { previous.publicKey },
          nickname = nextNick,
          installationId = peer.installationId.ifBlank { previous.installationId },
          capabilities =
            if (peer.capabilities.isEmpty()) previous.capabilities else peer.capabilities,
          quicCertFp = peer.quicCertFp.ifBlank { previous.quicCertFp },
          quicPort = if (peer.quicPort > 0) peer.quicPort else previous.quicPort,
          host = peer.host.ifBlank { previous.host },
          port = if (peer.port > 0) peer.port else previous.port,
        )
      }
    peers[merged.identityId] = merged
    if (merged.host.isNotBlank()) {
      quicEngine?.registry?.associateInboundSessions(merged.host, merged.identityId)
    }
    val now = System.currentTimeMillis()
    lastSeenMs[merged.identityId] = now
    beacon?.notePeerHost(merged.host)
    val changed =
      previous == null ||
        previous.host != merged.host ||
        previous.port != merged.port ||
        previous.nickname != merged.nickname ||
        previous.publicKey != merged.publicKey
    val lastEmit = lastEmittedMs[merged.identityId] ?: 0L
    if (changed || now - lastEmit >= PEER_LIVENESS_EMIT_MS) {
      lastEmittedMs[merged.identityId] = now
      onPeerDiscovered(merged)
    }
  }

  private fun expireStalePeers() {
    val now = System.currentTimeMillis()
    expireStaleEndpoints()
    for ((identityId, seen) in lastSeenMs.entries.toList()) {
      // Peer liveness follows QUIC idhb (~1s foreground JS); UDP ep keeps the socket.
      if (now - seen > QUIC_PEER_TIMEOUT_MS) {
        peers.remove(identityId)
        lastSeenMs.remove(identityId)
        lastEmittedMs.remove(identityId)
        try {
          onPeerLost(identityId)
        } catch (_: Exception) {
        }
      }
    }
  }

  companion object {
    /** Throttle onPeerDiscovered refresh; keep ≤ JS hb interval. */
    const val PEER_LIVENESS_EMIT_MS = 1_000L
    /** Discover peer TTL after last STEP3 QUIC idhb (under JS PEER_DISCOVERY_ONLINE_MS 5s). */
    const val QUIC_PEER_TIMEOUT_MS = 3_000L
  }

  private fun acquireMulticastLock() {
    try {
      val wifi = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
      val lock = wifi.createMulticastLock("qutiscytale-lan")
      lock.setReferenceCounted(true)
      lock.acquire()
      multicastLock = lock
    } catch (e: Exception) {
      Log.w(TAG, "MulticastLock failed", e)
    }
  }

  private fun releaseMulticastLock() {
    try {
      multicastLock?.let {
        if (it.isHeld) it.release()
      }
    } catch (_: Exception) {
    }
    multicastLock = null
  }
}

data class DiscoveryOptions(
  val identityId: String,
  val publicKey: String,
  val nickname: String,
  val installationId: String,
  val serviceType: String,
  /** agent.14 §3.3: JS-signed identity heartbeat material, forwarded as-is. */
  val heartbeatTs: Long = 0L,
  val heartbeatSig: String = "",
)
