package expo.modules.lantransport

import java.util.concurrent.ConcurrentHashMap

/**
 * agent.27/28 — in-memory routing tables for QUIC (process lifetime).
 *
 * peerEndpoint: discovery fingerprint → last UDP endpoint
 * identityConn: identityId → connection id (after STEP3 QUIC hb verify)
 * groupOnline: groupId → members seen via verified group hb on conn
 */
class QuicPeerRegistry {
  data class Endpoint(
    val host: String,
    val quicPort: Int,
    val certFingerprintSha256: String,
    val lastSeenMs: Long,
  )

  data class ConnBinding(
    val connectionId: String,
    val host: String,
    val quicPort: Int,
    val certFingerprintSha256: String,
    val quicFinger: String,
    val verified: Boolean,
    val boundAtMs: Long,
  )

  data class SessionMeta(
    val connectionId: String,
    val host: String,
    val quicPort: Int,
    val quicFinger: String,
    val peerIdentityId: String?,
    val verified: Boolean,
    /** Peer leaf cert fp when known (dial path); may be empty on inbound accept. */
    val peerCertFp: String = "",
    /** UDP admit token accepted for this conn (pre-verified gate). */
    val admitted: Boolean = false,
  )

  private val endpointsByFp = ConcurrentHashMap<String, Endpoint>()
  private val connByIdentity = ConcurrentHashMap<String, ConnBinding>()
  private val identityByConn = ConcurrentHashMap<String, String>()
  private val groupOnline = ConcurrentHashMap<String, MutableSet<String>>()
  private val sessionMeta = ConcurrentHashMap<String, SessionMeta>()

  fun noteEndpoint(host: String, quicPort: Int, certFp: String, nowMs: Long = System.currentTimeMillis()) {
    if (certFp.isBlank() || quicPort <= 0 || host.isBlank()) return
    endpointsByFp[certFp.lowercase()] =
      Endpoint(host = host, quicPort = quicPort, certFingerprintSha256 = certFp.lowercase(), lastSeenMs = nowMs)
  }

  fun endpointForFingerprint(certFp: String): Endpoint? = endpointsByFp[certFp.lowercase()]

  fun noteSession(
    connectionId: String,
    host: String,
    quicPort: Int,
    quicFinger: String,
    peerIdentityId: String? = null,
    verified: Boolean = false,
    peerCertFp: String = "",
    admitted: Boolean = false,
  ) {
    val prev = sessionMeta[connectionId]
    sessionMeta[connectionId] =
      SessionMeta(
        connectionId = connectionId,
        host = host,
        quicPort = quicPort,
        quicFinger = quicFinger,
        peerIdentityId = peerIdentityId ?: prev?.peerIdentityId,
        verified = verified || prev?.verified == true,
        peerCertFp = peerCertFp.ifBlank { prev?.peerCertFp.orEmpty() }.lowercase(),
        admitted = admitted || prev?.admitted == true,
      )
  }

  fun setPeerCertFp(connectionId: String, peerCertFp: String) {
    val fp = peerCertFp.trim().lowercase()
    if (fp.isBlank()) return
    sessionMeta[connectionId]?.let { meta ->
      sessionMeta[connectionId] = meta.copy(peerCertFp = fp)
    }
  }

  fun markAdmitted(connectionId: String) {
    sessionMeta[connectionId]?.let { meta ->
      sessionMeta[connectionId] = meta.copy(admitted = true)
    }
  }

  fun isAdmitted(connectionId: String): Boolean = sessionMeta[connectionId]?.admitted == true

  fun sessionsForPeerCertFp(peerCertFp: String): List<SessionMeta> {
    val fp = peerCertFp.trim().lowercase()
    if (fp.isBlank()) return emptyList()
    return sessionMeta.values.filter { it.peerCertFp == fp }
  }

  fun sessionsForHost(host: String): List<SessionMeta> {
    val h = host.trim()
    if (h.isBlank()) return emptyList()
    return sessionMeta.values.filter { it.host == h }
  }

  fun sessionMeta(connectionId: String): SessionMeta? = sessionMeta[connectionId]

  fun listSessions(): List<SessionMeta> = sessionMeta.values.toList()

  fun quicFingerForConn(connectionId: String): String? = sessionMeta[connectionId]?.quicFinger

  fun isVerifiedConn(connectionId: String): Boolean = sessionMeta[connectionId]?.verified == true

  fun isVerifiedIdentity(identityId: String): Boolean = connByIdentity[identityId]?.verified == true

  @Synchronized fun bindIdentity(identityId: String, binding: ConnBinding) {
    if (identityId.isBlank()) return
    connByIdentity[identityId]?.let { old -> identityByConn.remove(old.connectionId) }
    connByIdentity[identityId] = binding
    identityByConn[binding.connectionId] = identityId
    sessionMeta[binding.connectionId]?.let { meta ->
      sessionMeta[binding.connectionId] =
        meta.copy(peerIdentityId = identityId, verified = binding.verified)
    }
  }

  @Synchronized fun markVerified(connectionId: String, identityId: String) {
    val meta = sessionMeta[connectionId] ?: return
    // The heartbeat authenticates this connection. Reusing a previous binding
    // would mark this session verified while leaving its reverse mapping on
    // the old connection, causing business messages to be dropped.
    val binding = ConnBinding(
          connectionId = connectionId,
          host = meta.host,
          quicPort = meta.quicPort,
          certFingerprintSha256 = meta.peerCertFp,
          quicFinger = meta.quicFinger,
          verified = true,
          boundAtMs = System.currentTimeMillis(),
        )
    bindIdentity(identityId, binding.copy(verified = true))
    sessionMeta[connectionId] = meta.copy(peerIdentityId = identityId, verified = true)
  }

  @Synchronized fun unbindIdentity(identityId: String) {
    val old = connByIdentity.remove(identityId) ?: return
    identityByConn.remove(old.connectionId)
    sessionMeta[old.connectionId]?.let { meta ->
      sessionMeta[old.connectionId] = meta.copy(peerIdentityId = null, verified = false)
    }
    for (entry in groupOnline) {
      entry.value.remove(identityId)
    }
  }

  fun associateInboundSessions(host: String, identityId: String) {
    if (host.isBlank() || identityId.isBlank()) return
    if (connByIdentity.containsKey(identityId)) return
    for ((connId, meta) in sessionMeta) {
      if (meta.peerIdentityId != null) continue
      if (meta.host != host) continue
      bindIdentity(
        identityId,
        ConnBinding(
          connectionId = connId,
          host = meta.host,
          quicPort = meta.quicPort,
          certFingerprintSha256 = "",
          quicFinger = meta.quicFinger,
          verified = false,
          boundAtMs = System.currentTimeMillis(),
        ),
      )
      return
    }
  }

  @Synchronized fun dropSession(connectionId: String) {
    sessionMeta.remove(connectionId)
    identityByConn.remove(connectionId)?.let { identity ->
      val binding = connByIdentity[identity]
      if (binding?.connectionId == connectionId) connByIdentity.remove(identity, binding)
    }
  }

  fun connForIdentity(identityId: String): ConnBinding? = connByIdentity[identityId]

  fun identityForConn(connectionId: String): String? = identityByConn[connectionId]

  /** A verified session retains its authenticated identity even when another
   * connection becomes the preferred outbound route for that identity. */
  fun verifiedIdentityForConn(connectionId: String): String? =
    sessionMeta[connectionId]?.takeIf { it.verified }?.peerIdentityId

  fun noteGroupMemberOnline(groupId: String, identityId: String) {
    if (groupId.isBlank() || identityId.isBlank()) return
    if (!isVerifiedIdentity(identityId)) return
    groupOnline.getOrPut(groupId) { ConcurrentHashMap.newKeySet() }.add(identityId)
  }

  fun noteGroupMemberOffline(groupId: String, identityId: String) {
    groupOnline[groupId]?.remove(identityId)
  }

  fun onlineMembers(groupId: String): Set<String> =
    groupOnline[groupId]?.toSet() ?: emptySet()

  fun fanoutTargets(groupId: String): List<ConnBinding> {
    val members = onlineMembers(groupId)
    return members.mapNotNull { connByIdentity[it]?.takeIf { b -> b.verified } }
  }

  fun allConnBindings(): List<ConnBinding> = connByIdentity.values.toList()

  fun clear() {
    endpointsByFp.clear()
    connByIdentity.clear()
    identityByConn.clear()
    groupOnline.clear()
    sessionMeta.clear()
  }
}
