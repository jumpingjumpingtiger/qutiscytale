package expo.modules.lantransport

import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/** Existing qc-dr-v1 protocol, with serialized native ownership and durable-before-publish changes. */
internal class NativeP2pSessions(
  private val read: (String) -> String?,
  private val write: (String, String) -> Unit,
  private val delete: (String) -> Unit,
  private val deleteLegacy: (String) -> Unit = {},
) {
  private data class Id(val self: String, val peer: String) {
    fun vaultKey() = "qc.p2p.sess.$self.$peer"
    fun resetKey() = "qc.p2p.reset.$self.$peer"
  }
  private data class State(
    var root: ByteArray, var send: ByteArray, var recv: ByteArray,
    var sendN: Long, var recvN: Long, var prevSendN: Long,
    var dhPrivate: String, var dhPublic: String, var theirDh: String?,
    val skipped: LinkedHashMap<String, ByteArray>,
  ) {
    fun fork() = copy(root = root.copyOf(), send = send.copyOf(), recv = recv.copyOf(), skipped = LinkedHashMap(skipped))
    fun json(): String = JSONObject().apply {
      put("v", 1); put("rootKey", NativeMessageCrypto.hex(root)); put("sendChain", NativeMessageCrypto.hex(send)); put("recvChain", NativeMessageCrypto.hex(recv))
      put("sendN", sendN); put("recvN", recvN); put("prevSendN", prevSendN)
      put("ourDhPriv", dhPrivate); put("ourDhPub", dhPublic); put("theirDhPub", theirDh ?: JSONObject.NULL)
      put("skipped", JSONArray().apply { skipped.forEach { (id, key) -> put(JSONArray().put(id).put(NativeMessageCrypto.hex(key))) } })
    }.toString()
  }
  private val sessions = mutableMapOf<Id, State>()
  private fun bytes(json: JSONObject, key: String) = NativeMessageCrypto.unhex(json.getString(key)).also { require(it.size == 32) { "Invalid stored session key" } }
  private fun counter(value: Long) = value.also { require(it in 0..9_007_199_254_740_991L) { "Invalid ratchet counter" } }
  private fun parse(raw: String): State {
    val j = JSONObject(raw)
    require(j.getInt("v") == 1)
    val dhPrivate = NativeMessageCrypto.hex(bytes(j, "ourDhPriv"))
    val dhPublic = NativeMessageCrypto.hex(bytes(j, "ourDhPub"))
    val their = if (j.isNull("theirDhPub")) null else NativeMessageCrypto.hex(bytes(j, "theirDhPub"))
    val skipped = linkedMapOf<String, ByteArray>()
    val entries = j.getJSONArray("skipped")
    require(entries.length() <= 64)
    for (i in 0 until entries.length()) {
      val entry = entries.getJSONArray(i)
      val key = NativeMessageCrypto.unhex(entry.getString(1)); require(key.size == 32)
      skipped[entry.getString(0)] = key
    }
    return State(bytes(j, "rootKey"), bytes(j, "sendChain"), bytes(j, "recvChain"), counter(j.getLong("sendN")), counter(j.getLong("recvN")), counter(j.getLong("prevSendN")), dhPrivate, dhPublic, their, skipped)
  }
  private fun dhPair(): Pair<String, String> {
    val key = X25519PrivateKeyParameters(SecureRandom())
    return NativeMessageCrypto.hex(key.encoded) to NativeMessageCrypto.hex(key.generatePublicKey().encoded)
  }
  private fun shared(privateKey: String, publicKey: String): ByteArray {
    val privateBytes = NativeMessageCrypto.unhex(privateKey); val publicBytes = NativeMessageCrypto.unhex(publicKey)
    require(privateBytes.size == 32 && publicBytes.size == 32)
    return ByteArray(32).also { X25519PrivateKeyParameters(privateBytes, 0).generateSecret(X25519PublicKeyParameters(publicBytes, 0), it, 0) }
  }
  private fun commit(id: Id, state: State) {
    write(id.vaultKey(), state.json())
    sessions[id] = state
  }
  private fun get(id: Id) = sessions[id] ?: read(id.vaultKey())?.let(::parse)?.also { sessions[id] = it } ?: error("Native P2P session not initialized")
  private fun metadata(state: State): Map<String, Any?> = mapOf("sendN" to state.sendN.toDouble(), "recvN" to state.recvN.toDouble(), "prevSendN" to state.prevSendN.toDouble(), "ourDhPub" to state.dhPublic, "theirDhPub" to state.theirDh, "fingerprint" to NativeMessageCrypto.hex(state.root).take(16))

  @Synchronized fun ensure(self: String, peer: String, privateKey: String, publicKey: String, legacy: String?): Map<String, Any?> {
    return ensureLocked(self, peer, privateKey, publicKey) { legacy }
  }

  /** Lazy source avoids reading legacy SecureStore when native state is already authoritative. */
  @Synchronized fun ensureFromLegacySource(
    self: String,
    peer: String,
    privateKey: String,
    publicKey: String,
    legacySource: () -> String?,
  ): Map<String, Any?> = ensureLocked(self, peer, privateKey, publicKey, legacySource)

  private fun ensureLocked(
    self: String,
    peer: String,
    privateKey: String,
    publicKey: String,
    legacySource: () -> String?,
  ): Map<String, Any?> {
    require(self.isNotBlank() && peer.isNotBlank())
    val id = Id(self, peer)
    sessions[id]?.let { return metadata(it) }
    // Existing native state is always authoritative; never re-import stale legacy counters.
    val stored = read(id.vaultKey())
    val resetPending = read(id.resetKey()) == "1"
    val legacy = if (stored == null && !resetPending) legacySource() else null
    val state = if (stored != null) parse(stored) else if (legacy != null) parse(legacy) else {
      val root = NativeMessageCrypto.hkdf(shared(privateKey, publicKey), "qc-dr-init-v1")
      val dh = dhPair()
      State(root, NativeMessageCrypto.hkdf(root, "qc-dr-dir-v1|$self|$peer"), NativeMessageCrypto.hkdf(root, "qc-dr-dir-v1|$peer|$self"), 0, 0, 0, dh.first, dh.second, null, linkedMapOf())
    }
    commit(id, state)
    if (resetPending) delete(id.resetKey())
    return metadata(state)
  }
  @Synchronized fun seal(self: String, peer: String, plain: String, aad: String): Map<String, Any?> {
    val id = Id(self, peer); val s = get(id).fork()
    val n = s.sendN; counter(n + 1)
    val key = NativeMessageCrypto.hkdf(s.send, "qc-dr-msg-v1")
    s.send = NativeMessageCrypto.hkdf(s.send, "qc-dr-chain-v1"); s.sendN++
    val sealed = NativeMessageCrypto.seal(key, plain, aad)
    commit(id, s)
    return metadata(s) + mapOf("sealed" to sealed, "dhPub" to s.dhPublic, "n" to n.toDouble(), "pn" to s.prevSendN.toDouble())
  }
  private fun skip(s: State, until: Long, dh: String) {
    require(until - s.recvN <= 64) { "Too many skipped P2P keys" }
    while (s.recvN < until) {
      s.skipped["$dh|${s.recvN}"] = NativeMessageCrypto.hkdf(s.recv, "qc-dr-msg-v1")
      if (s.skipped.size > 64) s.skipped.remove(s.skipped.keys.first())
      s.recv = NativeMessageCrypto.hkdf(s.recv, "qc-dr-chain-v1"); s.recvN++
    }
  }
  private fun rotate(s: State, dh: String) {
    val recvMixed = s.root + shared(s.dhPrivate, dh)
    s.root = NativeMessageCrypto.hkdf(recvMixed, "qc-dr-root-v1")
    s.recv = NativeMessageCrypto.hkdf(recvMixed, "qc-dr-chain-init-v1"); s.recvN = 0; s.theirDh = dh
    val pair = dhPair()
    val sendMixed = s.root + shared(pair.first, dh)
    s.root = NativeMessageCrypto.hkdf(sendMixed, "qc-dr-root-v1")
    s.send = NativeMessageCrypto.hkdf(sendMixed, "qc-dr-chain-init-v1")
    s.prevSendN = s.sendN; s.sendN = 0; s.dhPrivate = pair.first; s.dhPublic = pair.second
  }
  @Synchronized fun open(self: String, peer: String, sealed: String, theirDh: String?, n: Long, pn: Long?, aad: String): Map<String, Any?> {
    counter(n); pn?.let(::counter)
    val id = Id(self, peer); val s = get(id).fork()
    val dh = theirDh?.takeIf { it.isNotEmpty() } ?: s.theirDh.orEmpty()
    val skipped = s.skipped.remove("$dh|$n")
    val plain = if (skipped != null) NativeMessageCrypto.open(skipped, sealed, aad) else {
      if (dh.isNotEmpty() && s.theirDh != null && dh != s.theirDh) {
        if (pn != null && pn > s.recvN) skip(s, pn, s.theirDh!!)
        rotate(s, dh)
      } else if (dh.isNotEmpty() && s.theirDh == null) s.theirDh = dh
      if (n > s.recvN) skip(s, n, dh.ifEmpty { "legacy" })
      require(n == s.recvN) { "Replay or stale P2P ratchet" }
      val key = NativeMessageCrypto.hkdf(s.recv, "qc-dr-msg-v1")
      NativeMessageCrypto.open(key, sealed, aad).also {
        s.recv = NativeMessageCrypto.hkdf(s.recv, "qc-dr-chain-v1"); s.recvN = counter(n + 1)
      }
    }
    commit(id, s)
    return metadata(s) + mapOf("plaintext" to plain)
  }
  @Synchronized fun clear(self: String, peer: String) {
    val id = Id(self, peer)
    delete(id.vaultKey())
    write(id.resetKey(), "1")
    sessions.remove(id)
    runCatching { deleteLegacy("qc.p2p.sess.$self.$peer") }
  }
  @Synchronized fun clearMemory(peer: String?) { if (peer == null) sessions.clear() else sessions.keys.removeAll { it.peer == peer } }
}
