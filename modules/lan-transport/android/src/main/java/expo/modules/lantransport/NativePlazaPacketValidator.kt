package expo.modules.lantransport

import org.json.JSONObject
import kotlin.math.abs

/** Android ingress validation matching plaza-protocol.ts before bytes reach RN. */
object NativePlazaPacketValidator {
  private val idPattern = Regex("^[a-f0-9]{32}$")
  private val hashPattern = Regex("^[a-f0-9]{64}$")
  private val baseKeys = setOf("v", "type", "plazaId", "name", "nickname", "timestamp")
  private const val MAX_FILE_BYTES = 16L * 1024L * 1024L
  private const val MAX_PACKET_CHARS = 32 * 1024
  private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

  fun isValid(raw: String, now: Long = System.currentTimeMillis()): Boolean = runCatching {
    if (raw.length > MAX_PACKET_CHARS) return false
    val packet = JSONObject(raw)
    val version = packet.opt("v") as? Number ?: return false
    if (version.toDouble() != 1.0) return false
    val type = string(packet, "type") ?: return false
    val plazaId = string(packet, "plazaId") ?: return false
    val name = string(packet, "name") ?: return false
    val nickname = string(packet, "nickname") ?: return false
    val timestamp = integer(packet, "timestamp") ?: return false
    if (!idPattern.matches(plazaId) || name.isBlank() || name.length > 80 ||
      nickname.isBlank() || nickname.length > 40 || timestamp <= 0 || abs(now - timestamp) > 180_000L) return false

    when (type) {
      "like" -> {
        if (!hasOnly(packet, baseKeys + setOf("likeId", "targetMessageId"))) return false
        idPattern.matches(string(packet, "likeId") ?: return false) && idPattern.matches(string(packet, "targetMessageId") ?: return false)
      }
      "advert", "message" -> {
        if (!hasOnly(packet, baseKeys + setOf("messageId", "text", "file", "quote"))) return false
        val messageId = string(packet, "messageId") ?: return false
        val text = string(packet, "text") ?: return false
        if (!idPattern.matches(messageId) || text.length > 8_000) return false
        val file = packet.optJSONObject("file")
        val quote = packet.optJSONObject("quote")
        if (packet.has("file") && (file == null || !isValidFile(file))) return false
        if (packet.has("quote") && (quote == null || !isValidQuote(quote))) return false
        if (type == "advert") !packet.has("file") && !packet.has("quote") && text.isEmpty()
        else (text.isNotBlank() || file != null)
      }
      else -> false
    }
  }.getOrDefault(false)

  private fun isValidFile(file: JSONObject): Boolean {
    if (!hasOnly(file, setOf("name", "mime", "size", "hash", "width", "height"))) return false
    val name = string(file, "name") ?: return false
    val mime = string(file, "mime") ?: return false
    val size = integer(file, "size") ?: return false
    if (name.isEmpty() || name.length > 180 || mime.length > 100 || size < 0 || size > MAX_FILE_BYTES || !hashPattern.matches(string(file, "hash") ?: return false)) return false
    for (key in listOf("width", "height")) {
      if (!file.has(key)) continue
      val n = file.opt(key) as? Number ?: return false
      val value = n.toDouble()
      if (!value.isFinite() || value <= 0.0 || value > 100_000.0) return false
    }
    return true
  }

  private fun isValidQuote(quote: JSONObject): Boolean {
    if (!hasOnly(quote, setOf("messageId", "nickname", "preview"))) return false
    return idPattern.matches(string(quote, "messageId") ?: return false) &&
      (string(quote, "nickname") ?: return false).length <= 40 &&
      (string(quote, "preview") ?: return false).length <= 240
  }

  private fun integer(json: JSONObject, key: String): Long? {
    val raw = json.opt(key) as? Number ?: return null
    val doubleValue = raw.toDouble()
    if (!doubleValue.isFinite() || doubleValue % 1.0 != 0.0 || doubleValue < -MAX_SAFE_INTEGER || doubleValue > MAX_SAFE_INTEGER) return null
    return doubleValue.toLong()
  }

  private fun string(json: JSONObject, key: String): String? = json.opt(key) as? String

  private fun hasOnly(json: JSONObject, allowed: Set<String>): Boolean {
    val keys = json.keys()
    while (keys.hasNext()) if (!allowed.contains(keys.next())) return false
    return true
  }
}
