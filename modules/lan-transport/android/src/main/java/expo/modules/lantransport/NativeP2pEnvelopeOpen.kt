package expo.modules.lantransport

import android.content.Context
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import org.json.JSONObject

/** Opens a complete encrypted P2P outer envelope without exposing key material to RN. */
internal fun ModuleDefinitionBuilder.registerNativeP2pEnvelopeOpen(
  contextForCall: () -> Context,
  ensureSession: (String, String) -> Any?,
  openSession: (String, String, String, String?, Long, Long?, String) -> String,
) {
  AsyncFunction("openP2pEnvelopeNative") { selfRaw: String, peerRaw: String, wireRaw: String, aadRaw: String? ->
    openNativeP2pEnvelope(
      contextForCall(), selfRaw, peerRaw, wireRaw, aadRaw, ensureSession, openSession,
    )
  }
}

/** Shared Android P2P opener so native inbox consumers do not bridge through JavaScript. */
internal fun openNativeP2pEnvelope(
  context: Context,
  selfRaw: String,
  peerRaw: String,
  wireRaw: String,
  aadRaw: String?,
  ensureSession: (String, String) -> Any?,
  openSession: (String, String, String, String?, Long, Long?, String) -> String,
): String {
  val self = selfRaw.trim()
  val peer = peerRaw.trim()
  require(self.isNotBlank() && peer.isNotBlank() && self != peer)
  val wire = JSONObject(wireRaw)
  val header = wire.optJSONObject("h") ?: error("P2P envelope header missing")
  require(header.optString("magic") == "qc1" && header.optInt("protocolVersion") == 2) {
    "Unsupported P2P envelope"
  }
  require(header.optString("fromIdentityId") == peer) { "P2P envelope sender mismatch" }
  val sealed = wire.optString("b")
  require(sealed.isNotBlank()) { "P2P envelope body missing" }
  val aad = aadRaw ?: peer
  return when (header.optString("outerType")) {
    "prekey_sealed" -> {
      val ephemeral = header.optString("ephPublicKey")
      require(ephemeral.isNotBlank()) { "P2P envelope ephemeral key missing" }
      val privateKey = NativeIdentityKeyVault(context.applicationContext).read("identity.enc.private.$self")
        ?: error("Identity encryption key unavailable")
      NativeMessageCrypto.openPrekey(privateKey, ephemeral, sealed, aad)
    }
    "session" -> {
      val nValue = header.opt("ratchetN") as? Number ?: error("P2P ratchet counter missing")
      val nDouble = nValue.toDouble()
      require(nDouble.isFinite() && nDouble >= 0.0 && nDouble % 1.0 == 0.0 && nDouble <= 9_007_199_254_740_991.0) {
        "Invalid P2P ratchet counter"
      }
      val pnValue = if (header.has("ratchetPn") && !header.isNull("ratchetPn")) {
        header.opt("ratchetPn") as? Number ?: error("Invalid P2P previous ratchet counter")
      } else null
      val pnDouble = pnValue?.toDouble()
      require(pnDouble == null || (pnDouble.isFinite() && pnDouble >= 0.0 && pnDouble % 1.0 == 0.0 && pnDouble <= 9_007_199_254_740_991.0)) {
        "Invalid P2P previous ratchet counter"
      }
      ensureSession(self, peer)
      openSession(self, peer, sealed, header.optString("ratchetDhPub").takeIf { it.isNotBlank() }, nDouble.toLong(), pnDouble?.toLong(), aad)
    }
    else -> error("Unsupported P2P envelope type")
  }
}
