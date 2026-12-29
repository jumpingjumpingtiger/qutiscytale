package expo.modules.lantransport

import android.util.Log
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom

/**
 * agent.28 — orchestrates QUIC sessions, dial policy, link hb verify, and gated sends.
 *
 * Admission (UDP ep token) sits after TLS and before STEP3 idhb → verified.
 */
class LanQuicCoordinator(
  private val engine: LanEngine,
  private val quic: LanQuicEngine,
  private val selfIdentityId: () -> String?,
  private val onGroupHeartbeat: (LanGroupHeartbeat) -> Unit,
  private val onGroupPeerHello: (LanGroupPeerHello) -> Unit,
  private val onGroupDiscovered: (LanDiscoveredGroup) -> Unit,
  private val onQuicSessionReady: (peerIdentityId: String, quicFinger: String, connectionId: String) -> Unit,
  private val onLog: (String) -> Unit,
) {
  private val dialInFlight = ConcurrentHashMap.newKeySet<String>()
  private val admitTimeoutScheduled = ConcurrentHashMap.newKeySet<String>()
  private val sessionReadyFired = ConcurrentHashMap.newKeySet<String>()
  /** One outbound `admit` per conn — stops admit/admit_ok ping-pong log spam. */
  private val admitOfferSent = ConcurrentHashMap.newKeySet<String>()

  fun maybeDialEndpoint(host: String, quicPort: Int, quicCertFp: String) {
    val selfFp = quic.certFingerprint().trim().lowercase()
    val peerFp = quicCertFp.trim().lowercase()
    if (peerFp.isBlank() || peerFp == selfFp || host.isBlank() || quicPort <= 0) {
      android.util.Log.i(
        "LLCHAT_DIAG",
        "[quic/dial] skip-bad self=${selfFp.take(12)} peer=${peerFp.take(12)} host=$host port=$quicPort",
      )
      return
    }
    if (!QuicDialPolicy.shouldDial(selfFp, peerFp)) {
      android.util.Log.i(
        "LLCHAT_DIAG",
        "[quic/dial] listen-only self=${selfFp.take(12)} peer=${peerFp.take(12)}",
      )
      return
    }
    val dialKey = peerFp
    // Any live session (verified or not) — do not re-dial / re-fire session-ready every UDP ep.
    val existing =
      quic.registry.listSessions().firstOrNull { s ->
        s.host == host && s.quicPort == quicPort
      }
    if (existing != null) {
      android.util.Log.i(
        "LLCHAT_DIAG",
        "[quic/dial] skip-existing conn=${existing.connectionId.take(8)} admitted=${existing.admitted}",
      )
      return
    }
    if (!dialInFlight.add(dialKey)) {
      android.util.Log.i("LLCHAT_DIAG", "[quic/dial] in-flight peer=${peerFp.take(12)}")
      return
    }
    val delayMs = ThreadLocalRandom.current().nextLong(0, 300)
    android.util.Log.i(
      "LLCHAT_DIAG",
      "[quic/dial] schedule peer=${peerFp.take(12)} host=$host:$quicPort delay=${delayMs}ms",
    )
    engine.schedulerExecute(delayMs) {
      try {
        if (!engine.isRunning()) return@schedulerExecute
        // Re-check after jitter — dial() may have completed meanwhile.
        val still =
          quic.registry.listSessions().firstOrNull { s ->
            s.host == host && s.quicPort == quicPort
          }
        if (still != null) return@schedulerExecute
        val connId = quic.dial(host, quicPort, peerFp, null)
        android.util.Log.i(
          "LLCHAT_DIAG",
          "[quic/dial] ok peer=${peerFp.take(12)} conn=${connId.take(8)}",
        )
      } catch (e: Exception) {
        android.util.Log.i("LLCHAT_DIAG", "[quic/dial] fail peer=${peerFp.take(12)}: ${e.message}")
        Log.w("LanQuicCoordinator", "dial ${peerFp.take(12)}: ${e.message}")
      } finally {
        dialInFlight.remove(dialKey)
      }
    }
  }

  /** TLS connected — start admit exchange; delay Discover idhb until admitted. */
  fun onTlsConnected(connectionId: String, host: String, peerCertFp: String?) {
    val fp = peerCertFp?.trim()?.lowercase().orEmpty()
    if (fp.isNotBlank()) {
      quic.registry.setPeerCertFp(connectionId, fp)
    }
    trySendAdmit(connectionId, host, fp)
    scheduleAdmitTimeout(connectionId)
  }

  /** Peer UDP token arrived after connect — retry present without resetting timeout. */
  fun nudgeAdmit(connectionId: String, host: String, peerCertFp: String?) {
    if (quic.registry.isAdmitted(connectionId)) return
    val fp = peerCertFp?.trim()?.lowercase().orEmpty()
    if (fp.isNotBlank()) {
      quic.registry.setPeerCertFp(connectionId, fp)
    }
    trySendAdmit(connectionId, host, fp)
  }

  fun onTlsDisconnected(connectionId: String) {
    admitTimeoutScheduled.remove(connectionId)
    sessionReadyFired.remove(connectionId)
    admitOfferSent.remove(connectionId)
  }

  fun handleEnvelope(type: String, payload: JSONObject, connectionId: String, remoteHost: String) {
    when (type) {
      LanProtocol.TYPE_ADMIT -> {
        handleAdmit(payload, connectionId, remoteHost)
        return
      }
      LanProtocol.TYPE_ADMIT_OK -> {
        handleAdmitOk(connectionId)
        return
      }
    }

    if (!quic.registry.isAdmitted(connectionId)) {
      onLog("drop pre-admit frame type=$type conn=${connectionId.take(8)}")
      return
    }

    val finger = quic.registry.quicFingerForConn(connectionId) ?: return
    when (type) {
      LanProtocol.TYPE_IDENTITY_HB -> {
        val identityId = QuicLinkHeartbeat.verifyIdentity(payload, finger) ?: return
        val self = selfIdentityId()
        if (identityId == self) return
        val firstBind = !quic.registry.isVerifiedIdentity(identityId)
        quic.registry.markVerified(connectionId, identityId)
        engine.touchPeerFromQuicHb(identityId, payload, remoteHost)
        onLog("QUIC idhb ok ${identityId.take(8)} conn=${connectionId.take(8)}")
        if (firstBind) {
          onQuicSessionReady(identityId, finger, connectionId)
        }
      }
      LanProtocol.TYPE_GROUP_HB -> {
        val hb = QuicLinkHeartbeat.verifyGroup(payload, finger) ?: return
        if (hb.identityId == selfIdentityId()) return
        // Membership only after STEP3 identity bind — do not bind from group hb alone.
        if (!quic.registry.isVerifiedIdentity(hb.identityId)) {
          onLog("ghb: drop — identity not verified ${hb.identityId.take(8)}")
          return
        }
        quic.registry.noteGroupMemberOnline(hb.groupId, hb.identityId)
        onGroupHeartbeat(hb.copy(fromHost = remoteHost))
      }
      LanProtocol.TYPE_GROUP_PEER_HELLO -> {
        val self = selfIdentityId() ?: return
        val hello =
          QuicLinkHeartbeat.verifyGroupPeerHello(payload, self)
            ?: run {
              android.util.Log.i(
                "LLCHAT_DIAG",
                "[gpeer-hello] verify-fail to=${self.take(8)} group=${payload.optString("groupId").take(8)}",
              )
              return
            }
        if (hello.fromIdentityId == self) return
        if (!quic.registry.isVerifiedIdentity(hello.fromIdentityId)) {
          android.util.Log.i(
            "LLCHAT_DIAG",
            "[gpeer-hello] drop unverified peer=${hello.fromIdentityId.take(8)} group=${hello.groupId.take(8)}",
          )
          onLog("gpeer-hello: drop — identity not verified ${hello.fromIdentityId.take(8)}")
          return
        }
        // Do not require prior ghb onlineMembership here: both peers may initiate hello
        // before either has seen the other's ghb (deadlock → forever "queued").
        // Verified identity + JS group_members check is enough; still note online for fanout.
        if (hello.fromIdentityId !in quic.registry.onlineMembers(hello.groupId)) {
          android.util.Log.i(
            "LLCHAT_DIAG",
            "[gpeer-hello] soft-online peer=${hello.fromIdentityId.take(8)} group=${hello.groupId.take(8)}",
          )
          quic.registry.noteGroupMemberOnline(hello.groupId, hello.fromIdentityId)
        }
        android.util.Log.i(
          "LLCHAT_DIAG",
          "[gpeer-hello] ok peer=${hello.fromIdentityId.take(8)} group=${hello.groupId.take(8)}",
        )
        onGroupPeerHello(hello.copy(fromHost = remoteHost))
      }
      LanProtocol.TYPE_GROUP_ADV -> {
        if (!quic.registry.isVerifiedConn(connectionId)) {
          onLog("gadv: drop — conn not verified")
          return
        }
        val g = QuicLinkHeartbeat.verifyGroupAdvertise(payload, finger) ?: run {
          android.util.Log.i(
            "LLCHAT_DIAG",
            "[gadv] drop verify conn=${connectionId.take(8)} group=${payload.optString("groupId").take(8)}",
          )
          return
        }
        android.util.Log.i(
          "LLCHAT_DIAG",
          "[gadv] verified conn=${connectionId.take(8)} group=${g.groupId.take(8)}",
        )
        if (g.hostIdentityId == selfIdentityId()) return
        onGroupDiscovered(g.copy(host = payload.optString("host", remoteHost), port = payload.optInt("port")))
      }
    }
  }

  private fun handleAdmit(payload: JSONObject, connectionId: String, remoteHost: String) {
    if (quic.registry.isAdmitted(connectionId)) return
    val token = payload.optString("token").trim()
    if (!QuicAdmitTokens.accepts(token)) {
      android.util.Log.i("LLCHAT_DIAG", "[admit] reject conn=${connectionId.take(8)}")
      onLog("admit reject conn=${connectionId.take(8)} — token mismatch")
      quic.close(connectionId)
      return
    }
    quic.registry.markAdmitted(connectionId)
    android.util.Log.i("LLCHAT_DIAG", "[admit] ok conn=${connectionId.take(8)}")
    onLog("admit ok conn=${connectionId.take(8)}")
    try {
      quic.sendJson(connectionId, LanProtocol.envelope(LanProtocol.TYPE_ADMIT_OK, JSONObject()))
    } catch (e: Exception) {
      onLog("admit_ok send failed: ${e.message}")
    }
    // Reciprocate once with peer's latest UDP token when known.
    val meta = quic.registry.sessionMeta(connectionId)
    val fp = meta?.peerCertFp.orEmpty()
    trySendAdmit(connectionId, remoteHost.ifBlank { meta?.host.orEmpty() }, fp)
    fireSessionReadyIfNeeded(connectionId)
  }

  private fun handleAdmitOk(connectionId: String) {
    if (quic.registry.isAdmitted(connectionId)) return
    quic.registry.markAdmitted(connectionId)
    onLog("admit_ok conn=${connectionId.take(8)}")
    fireSessionReadyIfNeeded(connectionId)
  }

  private fun trySendAdmit(connectionId: String, host: String, peerCertFp: String) {
    if (admitOfferSent.contains(connectionId)) return
    val token =
      QuicAdmitTokens.peerTokenForFp(peerCertFp)
        ?: QuicAdmitTokens.peerTokenForHost(host)
    if (token.isNullOrBlank()) {
      onLog("admit defer conn=${connectionId.take(8)} — no peer UDP token yet")
      return
    }
    try {
      quic.sendJson(
        connectionId,
        LanProtocol.envelope(LanProtocol.TYPE_ADMIT, JSONObject().put("token", token)),
      )
      admitOfferSent.add(connectionId)
    } catch (e: Exception) {
      onLog("admit send failed: ${e.message}")
    }
  }

  private fun scheduleAdmitTimeout(connectionId: String) {
    if (!admitTimeoutScheduled.add(connectionId)) return
    engine.schedulerExecute(ADMIT_TIMEOUT_MS) {
      admitTimeoutScheduled.remove(connectionId)
      if (!engine.isRunning()) return@schedulerExecute
      if (quic.registry.sessionMeta(connectionId) == null) return@schedulerExecute
      if (quic.registry.isAdmitted(connectionId)) return@schedulerExecute
      onLog("admit timeout — closing conn=${connectionId.take(8)}")
      quic.close(connectionId)
    }
  }

  private fun fireSessionReadyIfNeeded(connectionId: String) {
    if (!sessionReadyFired.add(connectionId)) return
    val finger = quic.registry.quicFingerForConn(connectionId) ?: return
    val identityId = quic.registry.identityForConn(connectionId).orEmpty()
    onQuicSessionReady(identityId, finger, connectionId)
  }

  fun sendIdentityHb(peerIdentityId: String, payload: JSONObject) {
    val binding = openBinding(peerIdentityId)
    if (!quic.registry.isAdmitted(binding.connectionId)) {
      throw IllegalStateException("QUIC conn not admitted for ${peerIdentityId.take(8)}")
    }
    quic.sendJson(binding.connectionId, LanProtocol.envelope(LanProtocol.TYPE_IDENTITY_HB, payload))
  }

  fun sendGroupHb(peerIdentityId: String, payload: JSONObject) {
    val binding = openBinding(peerIdentityId)
    if (!quic.registry.isAdmitted(binding.connectionId)) {
      throw IllegalStateException("QUIC conn not admitted for ${peerIdentityId.take(8)}")
    }
    quic.sendJson(binding.connectionId, LanProtocol.envelope(LanProtocol.TYPE_GROUP_HB, payload))
  }

  fun sendGroupAdv(peerIdentityId: String, payload: JSONObject) {
    val binding = openBinding(peerIdentityId)
    if (!quic.registry.isAdmitted(binding.connectionId)) {
      throw IllegalStateException("QUIC conn not admitted for ${peerIdentityId.take(8)}")
    }
    quic.sendJson(binding.connectionId, LanProtocol.envelope(LanProtocol.TYPE_GROUP_ADV, payload))
  }

  fun sendGroupPeerHello(peerIdentityId: String, payload: JSONObject) {
    val binding = requireVerifiedBinding(peerIdentityId)
    android.util.Log.i(
      "LLCHAT_DIAG",
      "[gpeer-hello] send peer=${peerIdentityId.take(8)} group=${payload.optString("groupId").take(8)} conn=${binding.connectionId.take(8)}",
    )
    quic.sendJson(
      binding.connectionId,
      LanProtocol.envelope(LanProtocol.TYPE_GROUP_PEER_HELLO, payload),
    )
  }

  /** STEP4 business send — verified identity binding required. */
  fun sendVerified(peerIdentityId: String, envelope: JSONObject) {
    val binding = requireVerifiedBinding(peerIdentityId)
    quic.sendJson(binding.connectionId, envelope)
  }

  private fun openBinding(peerIdentityId: String): QuicPeerRegistry.ConnBinding {
    quic.registry.connForIdentity(peerIdentityId)?.let { return it }
    quic.registry.sessionMeta(peerIdentityId)?.let { meta ->
      return QuicPeerRegistry.ConnBinding(
        connectionId = meta.connectionId,
        host = meta.host,
        quicPort = meta.quicPort,
        certFingerprintSha256 = meta.peerCertFp,
        quicFinger = meta.quicFinger,
        verified = meta.verified,
        boundAtMs = System.currentTimeMillis(),
      )
    }
    val meta =
      quic.registry.listSessions().firstOrNull { it.peerIdentityId == peerIdentityId }
        ?: throw IllegalStateException("No QUIC session for ${peerIdentityId.take(12)}")
    return QuicPeerRegistry.ConnBinding(
      connectionId = meta.connectionId,
      host = meta.host,
      quicPort = meta.quicPort,
      certFingerprintSha256 = meta.peerCertFp,
      quicFinger = meta.quicFinger,
      verified = meta.verified,
      boundAtMs = System.currentTimeMillis(),
    )
  }

  private fun requireVerifiedBinding(peerIdentityId: String): QuicPeerRegistry.ConnBinding {
    val binding = openBinding(peerIdentityId)
    if (!binding.verified) {
      throw IllegalStateException("QUIC conn not verified for ${peerIdentityId.take(8)}")
    }
    return binding
  }

  companion object {
    /** Must complete UDP-token admit before idhb / verified. */
    const val ADMIT_TIMEOUT_MS = 8_000L
  }
}
