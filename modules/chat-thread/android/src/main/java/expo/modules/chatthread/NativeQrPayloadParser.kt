package expo.modules.chatthread

import org.json.JSONObject
import expo.modules.lantransport.LanSign
import expo.modules.lantransport.NativeScannedQrPayloads

/** Android implementation of the app's scan-screen QR envelope validation. */
internal object NativeQrPayloadParser {
  private val idPattern = Regex("^[a-f0-9]{32}$")
  private val sha256Pattern = Regex("^[a-f0-9]{64}$")

  data class Result(val payloadJson: String?, val errorCode: String?)

  /** Build the only scan projection allowed across the RN boundary. */
  fun sanitizeForBridge(raw: String, result: Result): String? {
    val validated = result.payloadJson ?: return null
    return runCatching {
      val full = JSONObject(validated)
      when (full.optString("kind")) {
        "room_passphrase" -> JSONObject(validated).also {
          it.remove("secret")
          it.put("scanToken", NativeScannedQrPayloads.holdRoomPayload(raw))
        }
        "file_ticket" -> JSONObject(validated).also {
          it.remove("contentKey")
          it.put("scanToken", NativeScannedQrPayloads.holdFileTicketPayload(raw))
        }
        "migration" -> JSONObject()
          .put("kind", "migration")
          .put("scanToken", NativeScannedQrPayloads.holdMigrationPayload(raw))
          .also { safe ->
            if (full.has("v")) safe.put("v", full.get("v"))
            if (full.has("sessionId")) safe.put("sessionId", full.get("sessionId"))
            if (full.has("senderIdentityId")) safe.put("senderIdentityId", full.get("senderIdentityId"))
          }
        "group_invite" -> JSONObject()
          .put("kind", "group_invite")
          .put("groupId", full.optString("groupId"))
          .put("groupName", full.optString("groupName"))
          .put("groupType", full.optString("groupType"))
          .put("inviterIdentityId", full.optString("inviterIdentityId"))
          .put("expiredAt", full.optLong("expiredAt"))
          .put("scanToken", NativeScannedQrPayloads.holdGroupJoinPayload(raw))
        "group_discover" -> JSONObject()
          .put("kind", "group_discover")
          .put("groupId", full.optString("groupId"))
          .put("groupName", full.optString("groupName"))
          .put("groupType", full.optString("groupType"))
          .put("hostIdentityId", full.optString("hostIdentityId"))
          .put("expiredAt", full.optLong("expiredAt"))
          .put("scanToken", NativeScannedQrPayloads.holdGroupJoinPayload(raw))
        else -> full
      }.toString()
    }.getOrNull()
  }

  fun parse(raw: String, selfIdentityId: String = ""): Result = runCatching {
    val data = JSONObject(raw)
    fun text(name: String): Boolean = (data.opt(name) as? String)?.trim()?.isNotEmpty() == true
    fun number(name: String): Boolean = data.opt(name) is Number
    fun versionOne(): Boolean = number("v") && data.optDouble("v", -1.0) == 1.0
    fun groupType(): Boolean = data.optString("groupType") in setOf("lan_bound", "lan_unbound")
    fun integer(name: String): Boolean = number(name) && data.optDouble(name, Double.NaN).let { it.isFinite() && it % 1.0 == 0.0 }
    fun validGroupDiscover(): Boolean {
      if ((data.opt("groupId") as? String)?.lowercase()?.let(idPattern::matches) != true ||
        (data.opt("groupName") as? String)?.let { it.trim().isNotEmpty() && it.length <= 80 } != true ||
        !groupType() || (data.opt("hostIdentityId") as? String)?.lowercase()?.let(idPattern::matches) != true ||
        (data.has("groupEpoch") && (!integer("groupEpoch") || data.optInt("groupEpoch", 0) <= 0)) ||
        !integer("expiredAt") || data.optDouble("expiredAt", 0.0) <= 0.0) return false
      if (data.has("host") && data.opt("host") != JSONObject.NULL &&
        (data.opt("host") as? String)?.let { it.isNotBlank() && it.length <= 253 && it != "0.0.0.0" } != true) return false
      if (data.has("port") && data.opt("port") != JSONObject.NULL &&
        (!integer("port") || data.optInt("port", 0) !in 1..65535)) return false
      if (data.has("boundLanHint") && data.opt("boundLanHint") != JSONObject.NULL &&
        (data.opt("boundLanHint") as? String)?.length?.let { it <= 512 } != true) return false
      return true
    }
    fun validGroupInvite(): Boolean {
      val groupId = (data.opt("groupId") as? String)?.lowercase()?.takeIf(idPattern::matches) ?: return false
      if ((data.opt("groupName") as? String)?.let { it.trim().isNotEmpty() && it.length <= 80 } != true ||
        !groupType() || (data.opt("groupRootPublicKey") as? String)?.lowercase()?.let(sha256Pattern::matches) != true ||
        (data.opt("joinToken") as? String)?.let { it.matches(Regex("^[a-fA-F0-9]{32}$")) } != true ||
        (data.has("groupEpoch") && (!integer("groupEpoch") || data.optInt("groupEpoch", 0) <= 0)) ||
        !integer("expiredAt") || data.optDouble("expiredAt", 0.0) <= 0.0 ||
        (data.opt("inviterIdentityId") as? String)?.lowercase()?.let(idPattern::matches) != true) return false
      val chain = data.optJSONArray("grantChain") ?: return false
      if (chain.length() !in 1..256) return false
      val sequences = mutableSetOf<Int>()
      for (index in 0 until chain.length()) {
        val link = chain.optJSONObject(index) ?: return false
        val linkGroup = link.optString("groupId").trim().lowercase()
        val sequence = link.opt("sequence")
        if (sequence !is Number || sequence.toDouble().let { !it.isFinite() || it % 1.0 != 0.0 || it < 0.0 || it >= chain.length().toDouble() }) return false
        val sequenceValue = sequence.toInt()
        if (!sequences.add(sequenceValue)) return false
        val grantor = link.optString("grantorPub").ifBlank { link.optString("grantorIdentityPub") }.trim().lowercase()
        val grantee = link.optString("granteePub").ifBlank { link.optString("granteeIdentityPub") }.trim().lowercase()
        val signature = link.optString("signature").trim().lowercase()
        if (linkGroup != groupId ||
          (sequenceValue == 0 && grantor.isNotEmpty()) || (sequenceValue > 0 && !sha256Pattern.matches(grantor)) ||
          !sha256Pattern.matches(grantee) || !Regex("^[a-f0-9]{128}$").matches(signature)) return false
      }
      if (sequences.size != chain.length() || !sequences.contains(0)) return false
      if (data.has("inviterPublicKey") && data.opt("inviterPublicKey") != JSONObject.NULL &&
        (data.opt("inviterPublicKey") as? String)?.lowercase()?.let(sha256Pattern::matches) != true) return false
      if (data.has("members") && data.opt("members") != JSONObject.NULL) {
        val members = data.optJSONArray("members") ?: return false
        if (members.length() > 256) return false
      }
      return true
    }
    fun fileTicket(): Boolean {
      val validCore =
        (data.opt("fileId") as? String)?.lowercase()?.let(idPattern::matches) == true &&
          (data.opt("fileTicket") as? String)?.lowercase()?.let(idPattern::matches) == true &&
          (data.opt("fileName") as? String)?.let { it.isNotBlank() && it.length <= 180 } == true &&
          integer("fileSize") && data.optDouble("fileSize", -1.0) >= 0.0 &&
          (data.opt("fileHash") as? String)?.lowercase()?.let(sha256Pattern::matches) == true &&
          integer("expiredAt") && data.optDouble("expiredAt", 0.0) > 0.0 &&
          (data.opt("senderIdentityId") as? String)?.lowercase()?.let(idPattern::matches) == true
      if (!validCore) return false
      if (data.has("contentKey") && data.opt("contentKey") != JSONObject.NULL &&
        (data.opt("contentKey") as? String)?.lowercase()?.let(sha256Pattern::matches) != true) return false
      if (data.has("host") && data.opt("host") != JSONObject.NULL &&
        (data.opt("host") as? String)?.let { it.isNotBlank() && it.length <= 253 } != true) return false
      for (portName in listOf("port", "quicPort")) {
        if (data.has(portName) && data.opt(portName) != JSONObject.NULL &&
          (!integer(portName) || data.optInt(portName, 0) !in 1..65535)) return false
      }
      if (data.has("quicCertFp") && data.opt("quicCertFp") != JSONObject.NULL &&
        (data.opt("quicCertFp") as? String)?.lowercase()?.let(sha256Pattern::matches) != true) return false
      return true
    }

    val valid = when (data.optString("kind")) {
      "plaza" -> versionOne() &&
        (data.opt("plazaId") as? String)?.let(idPattern::matches) == true &&
        (data.opt("name") as? String)?.let { it.trim().isNotEmpty() && it.length <= 80 } == true
      "identity" -> {
        val id = data.optString("identityId").trim().lowercase()
        val publicKey = data.optString("publicKey").trim().lowercase()
        val encKey = data.optString("encPublicKey").trim().lowercase()
        idPattern.matches(id) && Regex("^[a-f0-9]{64}$").matches(publicKey) &&
          LanSign.deriveIdentityId(publicKey) == id && text("nickname") && data.optString("nickname").length <= 40 &&
          (!data.has("encPublicKey") || data.opt("encPublicKey") == JSONObject.NULL || Regex("^[a-f0-9]{64}$").matches(encKey))
      }
      "group_discover" -> validGroupDiscover()
      "group_invite" -> validGroupInvite()
      "file_ticket" -> fileTicket()
      "migration" -> if (number("v") && data.optDouble("v", -1.0) == 2.0) {
        (data.opt("sessionId") as? String)?.let { it.matches(Regex("^[a-f0-9]{16}$")) } == true &&
          (data.opt("transPubKeyA") as? String)?.lowercase()?.let(sha256Pattern::matches) == true &&
          (data.opt("host") as? String)?.let { it.isNotBlank() && it.length <= 253 } == true &&
          integer("port") && data.optInt("port", 0) in 1..65535 &&
          integer("quicPort") && data.optInt("quicPort", 0) in 1..65535 &&
          (data.opt("quicCertFp") as? String)?.lowercase()?.let(sha256Pattern::matches) == true &&
          (data.opt("token") as? String)?.let { it.matches(Regex("^[a-f0-9]{32}$")) } == true &&
          integer("tokenExp") && data.optDouble("tokenExp", 0.0) > 0.0 &&
          (data.opt("senderIdentityId") as? String)?.lowercase()?.let(idPattern::matches) == true
      } else fileTicket() &&
        (data.opt("sessionId") as? String)?.let { it.matches(Regex("^[a-f0-9]{16}$")) } == true &&
        (data.opt("wrapKey") as? String)?.let(sha256Pattern::matches) == true
      "room_passphrase" -> versionOne() &&
        data.optString("mode") in setOf("pin6", "phrase") && text("secret") && number("expiresAt")
      else -> false
    }
    if (!valid) return@runCatching Result(null, "invalid")
    if (data.optString("kind") == "identity" && data.optString("identityId").equals(selfIdentityId, ignoreCase = true)) {
      return@runCatching Result(null, "self_identity")
    }
    val kind = data.optString("kind")
    val expiration = when {
      kind == "room_passphrase" -> data.optDouble("expiresAt", 0.0)
      kind == "migration" && data.optDouble("v", 0.0) == 2.0 -> data.optDouble("tokenExp", 0.0)
      kind in setOf("group_discover", "group_invite", "file_ticket", "migration") -> data.optDouble("expiredAt", 0.0)
      else -> 0.0
    }
    val hasExpiry = kind in setOf("room_passphrase", "group_discover", "group_invite", "file_ticket", "migration")
    val expired = if (kind == "migration") expiration > 0.0 && expiration <= System.currentTimeMillis()
      else hasExpiry && expiration <= System.currentTimeMillis()
    if (expired) {
      val error = when {
        kind == "room_passphrase" -> "expired_room"
        kind == "migration" -> "expired_migration"
        else -> "expired"
      }
      return@runCatching Result(null, error)
    }
    Result(data.toString(), null)
  }.getOrElse { Result(null, "invalid") }
}
