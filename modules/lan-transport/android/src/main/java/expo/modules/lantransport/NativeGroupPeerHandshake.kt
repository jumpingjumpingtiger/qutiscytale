package expo.modules.lantransport

/** Ephemeral DH keys never leave native memory. Signed hello validation remains at transport ingress. */
internal class NativeGroupPeerHandshake(private val sessions: NativeGroupPeerSessions) {
  private data class Id(val self: String, val peer: String, val group: String)
  private val pending = mutableMapOf<Id, Pair<String, String>>()
  @Synchronized fun has(self: String, peer: String, group: String): Boolean = sessions.has(self, peer, group)
  @Synchronized fun ensure(self: String, peer: String, group: String): String =
    pending.getOrPut(Id(self, peer, group)) { NativeMessageCrypto.x25519Pair() }.second
  @Synchronized fun accept(self: String, peer: String, group: String, ephemeral: String): String {
    val id = Id(self, peer, group)
    val pair = pending.getOrPut(id) { NativeMessageCrypto.x25519Pair() }
    val sorted = listOf(self, peer).sorted()
    val root = NativeMessageCrypto.hkdf(NativeMessageCrypto.shared(pair.first, ephemeral), "qc-gpeer-root-v1|$group|${sorted[0]}|${sorted[1]}")
    return sessions.install(self, peer, group, NativeMessageCrypto.hex(root))
  }
  @Synchronized fun clear(group: String?) {
    if (group == null) pending.clear() else pending.keys.removeAll { it.group == group }
  }
  @Synchronized fun clearOtherOwners(owner: String) { pending.keys.removeAll { !it.self.equals(owner, ignoreCase = true) } }
  @Synchronized fun clearPair(self: String, peer: String, group: String) { pending.remove(Id(self, peer, group)) }
}
