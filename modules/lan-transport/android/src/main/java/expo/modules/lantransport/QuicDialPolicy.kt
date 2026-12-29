package expo.modules.lantransport

/** agent.28 — deterministic dialer election (smaller quicCertFp dials). */
object QuicDialPolicy {
  fun shouldDial(selfQuicCertFp: String, peerQuicCertFp: String): Boolean {
    val self = selfQuicCertFp.trim().lowercase()
    val peer = peerQuicCertFp.trim().lowercase()
    if (self.isBlank() || peer.isBlank()) return false
    if (self == peer) return false
    return self < peer
  }
}
