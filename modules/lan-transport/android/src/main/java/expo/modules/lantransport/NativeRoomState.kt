package expo.modules.lantransport

import android.content.Context
import org.json.JSONObject
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.UUID

/** Bounded one-time native handoff; scanner events and router params can stay sanitized. */
object NativeScannedQrPayloads {
  private data class Entry(val raw: String, val expiresAt: Long)
  private val pendingPayloads = ConcurrentHashMap<String, Entry>()
  private const val TOKEN_TTL_MS = 5 * 60 * 1000L
  private const val MAX_PENDING = 8

  fun holdRoomPayload(raw: String): String = holdPayload(raw)

  private fun holdPayload(raw: String): String {
    val now = System.currentTimeMillis()
    pendingPayloads.entries.removeIf { it.value.expiresAt <= now }
    while (pendingPayloads.size >= MAX_PENDING) {
      val oldest = pendingPayloads.entries.minByOrNull { it.value.expiresAt } ?: break
      pendingPayloads.remove(oldest.key, oldest.value)
    }
    val token = UUID.randomUUID().toString()
    pendingPayloads[token] = Entry(raw, now + TOKEN_TTL_MS)
    return token
  }

  fun consumeRoomPayload(token: String): String? {
    val entry = pendingPayloads.remove(token) ?: return null
    return entry.raw.takeIf { entry.expiresAt > System.currentTimeMillis() }
  }

  fun discardRoomPayload(token: String) { pendingPayloads.remove(token) }

  fun holdFileTicketPayload(raw: String): String = holdPayload(raw)
  fun consumeFileTicketPayload(token: String): String? = consumePayload(token)
  fun discardFileTicketPayload(token: String) { discardPayload(token) }
  fun holdMigrationPayload(raw: String): String = holdPayload(raw)
  fun peekMigrationPayload(token: String): String? = peekPayload(token)
  fun consumeMigrationPayload(token: String): String? = consumePayload(token)
  fun discardMigrationPayload(token: String) { discardPayload(token) }

  fun holdGroupInvitePayload(raw: String): String = holdPayload(raw)
  fun consumeGroupInvitePayload(token: String): String? = consumePayload(token)
  fun holdGroupDiscoverPayload(raw: String): String = holdPayload(raw)
  fun consumeGroupDiscoverPayload(token: String): String? = consumePayload(token)
  fun holdGroupJoinPayload(raw: String): String = holdPayload(raw)
  fun consumeGroupJoinPayload(token: String): String? = consumePayload(token)
  fun discardGroupInvitePayload(token: String) { discardPayload(token) }

  private fun consumePayload(token: String): String? = consumeRoomPayload(token)
  private fun peekPayload(token: String): String? = pendingPayloads[token]?.takeIf { it.expiresAt > System.currentTimeMillis() }?.raw
  private fun discardPayload(token: String) = discardRoomPayload(token)
}

/** The single Android Room writer. Disabled state is persisted so legacy imports cannot resurrect it. */
internal class NativeRoomState(
  private val read: () -> String?, private val write: (String) -> Unit,
  private val applySecret: (String) -> Unit,
  private val stateChanged: () -> Unit = {},
  private val readLegacy: () -> String? = { null },
  private val deleteLegacy: () -> Boolean = { true },
) {
  companion object {
    fun create(context: Context, changed: () -> Unit, stateChanged: () -> Unit = {}): NativeRoomState {
      val vault = NativeSessionVault(context)
      return NativeRoomState({ vault.read("room-passphrase-state-v1") }, { vault.write("room-passphrase-state-v1", it) },
        { hex -> LanShell.setRoomSecret(hex); changed() }, stateChanged,
        { NativeLegacySecureStoreSecret.read(context, "qc.roomPassphrase.v1") },
        { NativeLegacySecureStoreSecret.delete(context, "qc.roomPassphrase.v1") })
    }
  }
  private val executor = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "NativeRoomState") }
  private var expiry: ScheduledFuture<*>? = null
  private var record: JSONObject? = null
  private var loaded = false
  private var applied: String? = null
  private var legacyCleanupPending = false

  private fun cleanupLegacyIfNeeded() {
    if (!legacyCleanupPending) return
    if (runCatching { deleteLegacy() }.getOrDefault(false)) legacyCleanupPending = false
  }

  /** Read and adopt legacy storage on the native worker before any UI or KDF read. */
  private fun ensureLoaded(legacyOverride: String? = null) {
    if (loaded) {
      // Retry deletion if an earlier best-effort removal failed after commit.
      cleanupLegacyIfNeeded()
      return
    }
    val saved = read()
    if (saved != null) {
      val wrapper = JSONObject(saved)
      require(wrapper.optInt("version") == 1) { "Unsupported Room state" }
      record = validate(wrapper.optJSONObject("record"))
      // A committed vault record is authoritative; any old duplicate can now be removed.
      legacyCleanupPending = true
      cleanupLegacyIfNeeded()
    } else {
      val legacy = legacyOverride ?: readLegacy()
      record = validate(legacy?.let(::JSONObject))
      persist(record)
      legacyCleanupPending = legacy != null
      cleanupLegacyIfNeeded()
    }
    loaded = true
  }

  fun load(legacy: String?, done: (Result<String?>) -> Unit) = submit(done) {
    ensureLoaded(legacy)
    applyAndSchedule()
    record?.toString()
  }
  fun presentation(done: (Result<String?>) -> Unit) = submit(done) {
    ensureLoaded()
    applyAndSchedule()
    record?.toString()
  }
  /** A UI-safe label for the Me shell; never returns the Room secret across the bridge. */
  fun prefix(done: (Result<String?>) -> Unit) = submit(done) {
    ensureLoaded()
    val active = record?.takeIf { it.optBoolean("enabled") && it.optLong("expiresAt") > System.currentTimeMillis() }
      ?: return@submit "—"
    val digest = java.security.MessageDigest.getInstance("MD5")
      .digest(active.optString("secret").toByteArray(Charsets.UTF_8))
    digest.take(4).joinToString("") { "%02x".format(it) } + "…"
  }
  fun summary(done: (Result<String?>) -> Unit) = submit(done) {
    ensureLoaded()
    applyAndSchedule()
    record?.let { JSONObject(it.toString()).also { safe -> safe.remove("secret") }.toString() }
  }
  fun save(raw: String?, done: (Result<String?>) -> Unit) = submit(done) {
    ensureLoaded()
    val next = validate(raw?.let(::JSONObject))
    persist(next)
    legacyCleanupPending = true
    cleanupLegacyIfNeeded()
    record = next; loaded = true
    applyAndSchedule()
    stateChanged()
    record?.toString()
  }
  fun saveDraft(mode: String, secret: String, expiresAt: Long, done: (Result<Boolean>) -> Unit) {
    try {
      executor.execute {
        val result = runCatching {
          ensureLoaded()
          val now = System.currentTimeMillis()
          require(expiresAt > now && expiresAt <= now + 168L * 60 * 60 * 1000) { "Expiry must be within the next 7 days." }
          val next = validate(JSONObject().put("enabled", true).put("mode", mode).put("secret", secret.trim())
            .put("expiresAt", expiresAt).put("createdAt", now).put("origin", "local"))
          persist(next); legacyCleanupPending = true; cleanupLegacyIfNeeded(); record = next; loaded = true; applyAndSchedule()
          stateChanged()
          true
        }
        done(result)
      }
    } catch (error: Exception) { done(Result.failure(error)) }
  }
  fun importQr(raw: String, done: (Result<String?>) -> Unit) = submit(done) {
    ensureLoaded()
    val payload = JSONObject(raw)
    val now = System.currentTimeMillis()
    require(payload.optInt("v") == 1 && payload.optString("kind") == "room_passphrase") { "Invalid Room QR payload" }
    val mode = payload.optString("mode")
    val secret = payload.optString("secret").trim()
    val expiresAt = payload.optLong("expiresAt")
    require(mode in setOf("pin6", "phrase") && secret.isNotEmpty() && secret.length <= 256 && expiresAt > now) { "Room passphrase QR is invalid or expired" }
    val next = validate(JSONObject().put("enabled", true).put("mode", mode).put("secret", secret)
      .put("expiresAt", expiresAt).put("createdAt", now).put("origin", "imported"))
    persist(next); record = next; loaded = true
    legacyCleanupPending = true
    cleanupLegacyIfNeeded()
    applyAndSchedule()
    stateChanged()
    record?.toString()
  }
  private fun submit(done: (Result<String?>) -> Unit, operation: () -> String?) {
    try { executor.execute { done(runCatching(operation)) } }
    catch (error: Exception) { done(Result.failure(error)) }
  }
  private fun persist(value: JSONObject?) {
    write(JSONObject().put("version", 1).put("record", value ?: JSONObject.NULL).toString())
  }
  private fun validate(value: JSONObject?): JSONObject? {
    if (value == null || !value.optBoolean("enabled")) return null
    val mode = value.optString("mode")
    require(mode in setOf("pin6", "phrase")) { "Invalid Room mode" }
    require(value.optString("origin") in setOf("local", "imported")) { "Invalid Room origin" }
    val secret = value.optString("secret").trim()
    require(secret.isNotEmpty() && value.optLong("expiresAt") > 0 && value.optLong("createdAt") > 0) { "Invalid Room record" }
    if (mode == "pin6") require(secret.length == 6 && secret.all { it in NativeRoomSecret.pinCharset() }) { "Room PIN must contain six supported characters" }
    else require(secret.length >= 4) { "Room phrase is too short" }
    return JSONObject(value.toString())
  }
  private fun applyAndSchedule() {
    expiry?.cancel(false); expiry = null
    val now = System.currentTimeMillis()
    val active = record?.takeIf { it.optLong("expiresAt") > now }
    val hex = NativeRoomSecret.derive(active?.optString("secret") ?: "000000")
    if (hex != applied) { applySecret(hex); applied = hex }
    if (active != null) {
      val expiresAt = active.optLong("expiresAt")
      val delay = (expiresAt - now).coerceIn(1, 30_000)
      expiry = executor.schedule({
        val deadlineReached = record?.let { it.optBoolean("enabled") && it.optLong("expiresAt") == expiresAt && System.currentTimeMillis() >= expiresAt } == true
        applyAndSchedule()
        if (deadlineReached) stateChanged()
      }, delay, TimeUnit.MILLISECONDS)
    }
  }
  fun close() { executor.shutdownNow() }
}

/** In-process Kotlin-only access for the native Room view; secrets never cross the RN bridge. */
object NativeRoomPresentation {
  @Volatile private var state: NativeRoomState? = null

  internal fun bind(state: NativeRoomState) {
    this.state = state
  }
  internal fun clear(state: NativeRoomState) { if (this.state === state) this.state = null }

  fun read(done: (String?) -> Unit) {
    val current = state
    if (current == null) { done(null); return }
    current.presentation { result -> done(result.getOrNull()) }
  }
  fun prefix(done: (String) -> Unit) {
    val current = state
    if (current == null) { done("—"); return }
    current.prefix { result -> done(result.getOrDefault("—") ?: "—") }
  }
  fun save(mode: String, secret: String, expiresAt: Long, done: (Boolean, String?) -> Unit) {
    val current = state
    if (current == null) { done(false, "Room storage is not ready."); return }
    current.saveDraft(mode, secret, expiresAt) { result ->
      done(result.getOrDefault(false), result.exceptionOrNull()?.message)
    }
  }

  /** Consume and apply a scanner-held Room QR without sending its secret over the Expo bridge. */
  fun importScannedQr(token: String, done: (Boolean, String?) -> Unit) {
    val raw = NativeScannedQrPayloads.consumeRoomPayload(token)
    if (raw == null) { done(false, "Scanned Room QR expired or was already used."); return }
    val current = state
    if (current == null) { done(false, "Room storage is not ready."); return }
    current.importQr(raw) { result -> done(result.isSuccess, result.exceptionOrNull()?.message) }
  }
}

internal object NativeRoomSecret {
  private const val PIN_CHARSET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
  private const val PHRASE_WORD_COUNT_MIN = 6
  private const val PHRASE_WORD_COUNT_MAX = 12
  private val phraseWords = listOf(
    "amber", "anchor", "atlas", "beacon", "bridge", "cedar", "cipher", "coral",
    "delta", "ember", "falcon", "forest", "garden", "harbor", "ivory", "jade",
    "kernel", "lantern", "meadow", "mirror", "nebula", "orbit", "pilot", "prism",
    "quartz", "river", "signal", "summit", "tunnel", "vertex", "willow", "zenith",
  )
  private val random = java.security.SecureRandom()

  fun pinCharset(): String = PIN_CHARSET

  @Synchronized fun generate(mode: String, requestedWordCount: Int? = null): String = when (mode) {
    "pin6" -> buildString(6) { repeat(6) { append(PIN_CHARSET[random.nextInt(PIN_CHARSET.length)]) } }
    "phrase" -> {
      val count = requestedWordCount ?: (PHRASE_WORD_COUNT_MIN + random.nextInt(PHRASE_WORD_COUNT_MAX - PHRASE_WORD_COUNT_MIN + 1))
      require(count in PHRASE_WORD_COUNT_MIN..PHRASE_WORD_COUNT_MAX) { "Phrase word count must be between 6 and 12." }
      List(count) { phraseWords[random.nextInt(phraseWords.size)] }.joinToString(" ")
    }
    else -> throw IllegalArgumentException("Invalid Room passphrase mode")
  }

  fun derive(source: String): String = ByteArray(32).also { bytes ->
    HKDFBytesGenerator(SHA256Digest()).apply {
      init(HKDFParameters(source.trim().toByteArray(Charsets.UTF_8), "lanlocalchat-room-v1".toByteArray(Charsets.UTF_8), "shell-user-cohort".toByteArray(Charsets.UTF_8)))
      generateBytes(bytes, 0, bytes.size)
    }
  }.let(NativeMessageCrypto::hex)
}
