package expo.modules.lantransport

/** Owns ephemeral peer × group chains. Roots follow the existing authenticated hello lifetime. */
internal class NativeGroupPeerSessions {
  private data class Key(val self: String, val peer: String, val group: String)
  private data class Direction(var chain: ByteArray, var n: Long = 0, val skipped: LinkedHashMap<Long, ByteArray> = linkedMapOf()) {
    fun copyState() = Direction(chain.copyOf(), n, LinkedHashMap(skipped))
    fun take(seq: Long): ByteArray {
      require(seq >= 0 && seq <= 9_007_199_254_740_991L && seq - n <= 32) { "Invalid group receive sequence" }
      while (n < seq) {
        skipped[n] = NativeMessageCrypto.hkdf(chain, "qc-gpeer-mk-v1|$n")
        chain = NativeMessageCrypto.hkdf(chain, "qc-gpeer-chain-v1")
        n++
        if (skipped.size > 32) skipped.remove(skipped.keys.first())
      }
      skipped.remove(seq)?.let { return it }
      require(n == seq) { "Group message replay or missing key" }
      val messageKey = NativeMessageCrypto.hkdf(chain, "qc-gpeer-mk-v1|$seq")
      chain = NativeMessageCrypto.hkdf(chain, "qc-gpeer-chain-v1")
      n++
      return messageKey
    }
  }
  private data class Session(val keyId: String, var send: Direction, var recv: Direction)
  private val sessions = mutableMapOf<Key, Session>()

  @Synchronized fun has(self: String, peer: String, group: String): Boolean = sessions.containsKey(Key(self, peer, group))

  @Synchronized fun install(self: String, peer: String, group: String, rootHex: String): String {
    val root = NativeMessageCrypto.unhex(rootHex)
    require(root.size == 32 && self.isNotBlank() && peer.isNotBlank() && group.isNotBlank())
    val sorted = listOf(self, peer).sorted()
    val id = NativeMessageCrypto.sha256("${NativeMessageCrypto.hex(root)}|$group|${sorted[0]}|${sorted[1]}|qc-gpeer-keyid-v1").take(16)
    val key = Key(self, peer, group)
    if (sessions[key]?.keyId == id) return id
    sessions[key] = Session(id, Direction(NativeMessageCrypto.hkdf(root, "qc-gpeer-dir-v1|$self|$peer")), Direction(NativeMessageCrypto.hkdf(root, "qc-gpeer-dir-v1|$peer|$self")))
    return id
  }

  @Synchronized fun seal(self: String, peer: String, group: String, message: String, plaintext: String): Map<String, Any> {
    val s = sessions[Key(self, peer, group)] ?: error("Group peer hello not completed")
    val next = s.send.copyState()
    val seq = next.n
    val key = next.take(seq)
    val sealed = NativeMessageCrypto.seal(key, plaintext, "$group|$message|$seq")
    s.send = next // A failed encryption must not consume the chain.
    return mapOf("wire" to "${s.keyId}|$seq|$sealed", "keyIdHex" to s.keyId, "seq" to seq.toDouble())
  }

  @Synchronized fun open(self: String, peer: String, group: String, message: String, wire: String): String {
    val parts = wire.split('|', limit = 3)
    require(parts.size == 3) { "Invalid group wire" }
    val s = sessions[Key(self, peer, group)] ?: error("Group peer hello not completed")
    require(s.keyId == parts[0]) { "Group peer keyId mismatch" }
    val seq = parts[1].toLongOrNull() ?: error("Invalid group sequence")
    val next = s.recv.copyState()
    val plain = NativeMessageCrypto.open(next.take(seq), parts[2], "$group|$message|$seq")
    s.recv = next // Commit only after authentication, including skipped-key consumption.
    return plain
  }

  @Synchronized fun clear(group: String?) {
    if (group == null) sessions.clear() else sessions.keys.removeAll { it.group == group }
  }
  @Synchronized fun clearOtherOwners(owner: String) { sessions.keys.removeAll { !it.self.equals(owner, ignoreCase = true) } }
  @Synchronized fun clearPair(self: String, peer: String, group: String) { sessions.remove(Key(self, peer, group)) }
}
