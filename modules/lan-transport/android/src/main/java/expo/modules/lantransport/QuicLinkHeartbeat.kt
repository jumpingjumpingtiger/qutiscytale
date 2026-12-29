package expo.modules.lantransport

import org.json.JSONObject
import java.nio.charset.StandardCharsets

/** agent.28 — verify QUIC link identity / group heartbeats (native mirror of JS). */
object QuicLinkHeartbeat {
  const val MAX_AGE_MS = 15L * 60L * 1000L

  fun identityCanonical(
    identityPub: String,
    nickname: String,
    installationId: String,
    quicFinger: String,
    ts: Long,
  ): String =
    listOf("qc-quic-idhb-v2", identityPub, nickname, installationId, quicFinger, ts.toString()).joinToString("|")

  fun groupCanonical(
    groupId: String,
    mergleRoot: String,
    viewCode: String,
    committedGenerationId: String,
    identityPub: String,
    quicFinger: String,
    ts: Long,
  ): String =
    listOf(
      "qc-quic-ghb-v1",
      groupId,
      mergleRoot,
      viewCode,
      committedGenerationId,
      identityPub,
      quicFinger,
      ts.toString(),
    ).joinToString("|")

  fun groupAdvertiseCanonical(
    groupId: String,
    groupName: String,
    groupType: String,
    groupEpoch: Long,
    identityId: String,
    quicFinger: String,
    ts: Long,
  ): String =
    listOf(
      "qc-quic-gadv-v1",
      groupId,
      groupName,
      groupType,
      groupEpoch.toString(),
      identityId,
      quicFinger,
      ts.toString(),
    ).joinToString("|")

  fun groupPeerHelloCanonical(
    groupId: String,
    fromIdentityId: String,
    toIdentityId: String,
    ephemeralPub: String,
    ts: Long,
  ): String =
    listOf(
      "qc-gpeer-hello-v1",
      groupId,
      fromIdentityId,
      toIdentityId,
      ephemeralPub,
      ts.toString(),
    ).joinToString("|")

  fun verifyIdentity(payload: JSONObject, expectedFinger: String, nowMs: Long = System.currentTimeMillis()): String? {
    val identityPub = payload.optString("identityPub").trim()
    val nickname = payload.optString("nickname").trim()
    val installationId = payload.optString("installationId").trim()
    val quicFinger = payload.optString("quicFinger").trim().lowercase()
    val ts = payload.optLong("ts", 0L)
    val sig = payload.optString("sig").trim()
    if (identityPub.isBlank() || nickname.isBlank() || quicFinger.isBlank() || sig.isBlank() || ts <= 0L) return null
    if (quicFinger != expectedFinger.lowercase()) return null
    if (kotlin.math.abs(nowMs - ts) > MAX_AGE_MS) return null
    val message = identityCanonical(identityPub, nickname, installationId, quicFinger, ts)
    if (!LanSign.verify(identityPub, message.toByteArray(StandardCharsets.UTF_8), sig)) return null
    return LanSign.deriveIdentityId(identityPub)
  }

  fun verifyGroup(payload: JSONObject, expectedFinger: String, nowMs: Long = System.currentTimeMillis()): LanGroupHeartbeat? {
    val groupId = payload.optString("groupId").trim()
    val mergleRoot = payload.optString("mergleRoot").trim()
    val viewCode = payload.optString("viewCode").trim()
    val committedGenerationId = payload.optString("committedGenerationId").trim()
    val identityPub = payload.optString("identityPub").trim()
    val quicFinger = payload.optString("quicFinger").trim().lowercase()
    val ts = payload.optLong("ts", 0L)
    val sig = payload.optString("sig").trim()
    if (groupId.isBlank() || identityPub.isBlank() || sig.isBlank() || ts <= 0L) return null
    if (quicFinger != expectedFinger.lowercase()) return null
    if (kotlin.math.abs(nowMs - ts) > MAX_AGE_MS) return null
    val message =
      groupCanonical(groupId, mergleRoot, viewCode, committedGenerationId, identityPub, quicFinger, ts)
    if (!LanSign.verify(identityPub, message.toByteArray(StandardCharsets.UTF_8), sig)) return null
    val identityId = LanSign.deriveIdentityId(identityPub)
    return LanGroupHeartbeat(
      groupId = groupId,
      mergleRoot = mergleRoot,
      viewCode = viewCode,
      committedGenerationId = committedGenerationId,
      identityPub = identityPub,
      identityId = identityId,
      ts = ts,
      fromHost = "",
    )
  }

  fun verifyGroupAdvertise(
    payload: JSONObject,
    expectedFinger: String,
    nowMs: Long = System.currentTimeMillis(),
  ): LanDiscoveredGroup? {
    val groupId = payload.optString("groupId").trim()
    val groupName = payload.optString("groupName").trim()
    val groupType = payload.optString("groupType").ifBlank { "lan_unbound" }
    val groupEpoch = payload.optLong("groupEpoch", 0L)
    val identityId = payload.optString("identityId").trim()
    val identityPub = payload.optString("identityPub").trim()
    val quicFinger = payload.optString("quicFinger").trim().lowercase()
    val ts = payload.optLong("ts", 0L)
    val sig = payload.optString("sig").trim()
    if (groupId.isBlank() || groupName.isBlank() || identityId.isBlank() || identityPub.isBlank()) return null
    if (sig.isBlank() || ts <= 0L) return null
    if (quicFinger != expectedFinger.lowercase()) return null
    if (kotlin.math.abs(nowMs - ts) > MAX_AGE_MS) return null
    val message = groupAdvertiseCanonical(groupId, groupName, groupType, groupEpoch, identityId, quicFinger, ts)
    if (!LanSign.verify(identityPub, message.toByteArray(StandardCharsets.UTF_8), sig)) return null
    return LanDiscoveredGroup(
      groupId = groupId,
      groupName = groupName,
      groupType = groupType,
      groupEpoch = groupEpoch,
      host = payload.optString("host"),
      port = payload.optInt("port"),
      hostIdentityId = identityId,
    )
  }

  fun verifyGroupPeerHello(
    payload: JSONObject,
    expectedToIdentityId: String,
    nowMs: Long = System.currentTimeMillis(),
  ): LanGroupPeerHello? {
    val groupId = payload.optString("groupId").trim()
    val toIdentityId = payload.optString("toIdentityId").trim()
    val identityPub = payload.optString("identityPub").trim()
    val ephemeralPub = payload.optString("ephemeralPub").trim()
    val ts = payload.optLong("ts", 0L)
    val sig = payload.optString("sig").trim()
    if (groupId.isBlank() || toIdentityId.isBlank() || identityPub.isBlank()) {
      android.util.Log.i("LLCHAT_DIAG", "[gpeer-hello] verify blank ids")
      return null
    }
    if (ephemeralPub.isBlank() || sig.isBlank() || ts <= 0L) {
      android.util.Log.i("LLCHAT_DIAG", "[gpeer-hello] verify blank eph/sig/ts")
      return null
    }
    if (toIdentityId != expectedToIdentityId.trim()) {
      android.util.Log.i(
        "LLCHAT_DIAG",
        "[gpeer-hello] verify to-mismatch got=${toIdentityId.take(8)} want=${expectedToIdentityId.take(8)}",
      )
      return null
    }
    if (kotlin.math.abs(nowMs - ts) > MAX_AGE_MS) {
      android.util.Log.i("LLCHAT_DIAG", "[gpeer-hello] verify stale ts skew=${nowMs - ts}")
      return null
    }
    val fromIdentityId = LanSign.deriveIdentityId(identityPub)
    if (fromIdentityId.isBlank() || fromIdentityId == toIdentityId) {
      android.util.Log.i("LLCHAT_DIAG", "[gpeer-hello] verify bad fromId")
      return null
    }
    val message =
      groupPeerHelloCanonical(groupId, fromIdentityId, toIdentityId, ephemeralPub, ts)
    if (!LanSign.verify(identityPub, message.toByteArray(StandardCharsets.UTF_8), sig)) {
      android.util.Log.i(
        "LLCHAT_DIAG",
        "[gpeer-hello] verify sig-fail from=${fromIdentityId.take(8)} group=${groupId.take(8)}",
      )
      return null
    }
    return LanGroupPeerHello(
      groupId = groupId,
      fromIdentityId = fromIdentityId,
      toIdentityId = toIdentityId,
      identityPub = identityPub,
      ephemeralPub = ephemeralPub,
      ts = ts,
      fromHost = "",
    )
  }
}
