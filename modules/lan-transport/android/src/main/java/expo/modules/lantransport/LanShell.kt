package expo.modules.lantransport

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.floor
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.json.JSONObject

/**
 * agent.16 wire shell — binary camouflage for **UDP discovery** (`t=ep`):
 *
 *   wire = magic[5 raw bytes of K(slot)] || nonce[12] || ciphertext+tag
 *
 * QUIC app frames do **not** use LanShell (TLS only). Magic filter applies only
 * on the UDP seal/open path.
 *
 * Time: 10s slots with a 3-wide window {s-1,s,s+1} for clock skew.
 * Cohort (non-time): gateway|ssid|bssid|packageSeed|roomSecret — when this
 * changes, magic cache is rebuilt immediately (keyed by slot + cohortFp).
 */
object LanShell {
  private const val TAG = "LanShell"
  private const val APP_SALT = "lan-obfuscation-v1"
  /** HKDF-Expand `info` label (agent.14 §7.7 formula, agent.16 §3). */
  private const val HKDF_INFO = "lan-obfuscation-v1"
  private val SLOT_SECONDS = 10L
  /** Raw magic length on the wire (first bytes of slot key). */
  const val MAGIC_LEN = 5
  /** Me / logs: hex(magic) length = MAGIC_LEN * 2. */
  const val MAGIC_HEX_LEN = MAGIC_LEN * 2
  private const val NONCE_LEN = 12
  private const val GCM_TAG_LEN = 16
  /** Ignore brief gateway/BSSID read flicker before changing cohort (ms). */
  private const val COHORT_MATERIAL_STABLE_MS = 1500L

  data class PublicInfo(
    val appVer: String,
    val packageName: String,
    val versionCode: Long,
    val firstInstallTime: Long,
    val installerPackage: String,
    val deviceSdkInt: Int,
    val targetSdkInt: Int,
    val signingCertShort: String,
    val gateway: String,
    val ssid: String,
    /** BSSID is privacy-sensitive; only a stable prefix is ever returned. */
    val bssidPrefix: String,
    val magicShort: String,
    /** Previous / current / next slot magics (hex), for Me Dynamic Cohort UI. */
    val magicPrev: String,
    val magicNext: String,
    val pinStatus: String,
    val hermesReady: Boolean,
    val slot: Long,
    val findMoreWithBssid: Boolean,
  )

  data class MagicWindow(
    val slot: Long,
    /** SHA-256 hex of non-time cohort base (excludes slot). */
    val cohortFp: String,
    /** Ordered: slot-1, slot, slot+1 — each is hex(magicBytes). */
    val magics: List<String>,
  ) {
    fun contains(magicHex: String): Boolean = magics.contains(magicHex.lowercase())

    fun slotFor(magicHex: String): Long? {
      val idx = magics.indexOf(magicHex.lowercase())
      return if (idx < 0) null else slot - 1 + idx
    }
  }

  /**
   * Shell material fields (stable across OEMs on the same LAN):
   *  0 gateway — DHCP default gateway (always)
   *  1 ssid    — only when FindMoreWithBSSID + precise location
   *  2 bssid   — only when FindMoreWithBSSID + precise location
   *
   * Cohort split is intentional: empty ssid/bssid vs filled → different magic →
   * no mutual discovery between location-off and location-on peers.
   */
  data class NetworkMaterial(
    val gateway: String,
    val ssid: String,
    val bssid: String,
  ) {
    fun joined(): String = listOf(gateway, ssid, bssid).joinToString("|")

    fun asMap(): Map<String, String> =
      mapOf(
        "gateway" to gateway,
        "ssid" to ssid,
        "bssid" to bssid,
      )
  }

  private val magicCache = AtomicReference<MagicWindow?>(null)
  private val onCohortChanged = AtomicReference<(() -> Unit)?>(null)
  private val magicCacheLock = Any()
  /** Debounce transient Wi‑Fi read flicker (empty gateway / BSSID) before cohort tear-down. */
  private var stableMaterial: NetworkMaterial? = null
  private var pendingMaterial: NetworkMaterial? = null
  private var pendingMaterialSinceMs: Long = 0L
  /**
   * Discover → FindMoreWithBSSID. Off → force empty ssid/bssid (gateway-only cohort).
   * On → read Wi‑Fi name + BSSID when Android exposes them (needs precise location).
   */
  private val findMoreWithBssid = AtomicBoolean(false)

  /** Invoked when non-time cohort factors change (room / FindMore / network / hermes). */
  fun setOnCohortChanged(listener: (() -> Unit)?) {
    onCohortChanged.set(listener)
  }

  private fun notifyCohortChanged(reason: String) {
    Log.i(TAG, "cohort changed ($reason)")
    try {
      onCohortChanged.get()?.invoke()
    } catch (e: Exception) {
      Log.w(TAG, "onCohortChanged failed", e)
    }
  }

  fun setFindMoreWithBssid(enabled: Boolean) {
    val prev = findMoreWithBssid.getAndSet(enabled)
    if (prev != enabled) {
      synchronized(magicCacheLock) {
        magicCache.set(null)
        stableMaterial = null
        pendingMaterial = null
      }
      Log.i(TAG, "findMoreWithBssid=$enabled (magic cache cleared)")
      notifyCohortChanged("findMoreWithBssid")
    }
  }

  fun isFindMoreWithBssid(): Boolean = findMoreWithBssid.get()

  /** Re-read Android's current Wi-Fi identity after returning from Settings. */
  fun refreshNetworkMaterial() {
    synchronized(magicCacheLock) {
      magicCache.set(null)
      stableMaterial = null
      pendingMaterial = null
    }
  }

  fun currentSlot(): Long =
    floor(System.currentTimeMillis() / 1000.0 / SLOT_SECONDS).toLong()

  fun publicInfo(context: Context, appVer: String): PublicInfo {
    val seed = packageSeed(context)
    val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
    val cert = signingCertSha256(context)
    hermesAnchorState.requireReady()
    val slot = currentSlot()
    val window = refreshMagicCache(context, appVer)
    val network = stableNetworkMaterial(context)
    return PublicInfo(
      appVer = appVer,
      packageName = context.packageName,
      versionCode = if (Build.VERSION.SDK_INT >= 28) packageInfo.longVersionCode else packageInfo.versionCode.toLong(),
      firstInstallTime = packageInfo.firstInstallTime,
      installerPackage = installerPackageName(context),
      deviceSdkInt = Build.VERSION.SDK_INT,
      targetSdkInt = context.applicationInfo.targetSdkVersion,
      signingCertShort = cert.take(12),
      gateway = network.gateway,
      ssid = network.ssid,
      bssidPrefix = network.bssid
        .lowercase()
        .split(':')
        .filter { it.isNotBlank() }
        .take(3)
        .joinToString(":")
        .let { if (it.isBlank()) "" else "$it…" },
      magicShort = window.magics.getOrElse(1) { magicShort(context, appVer, slot) },
      magicPrev = window.magics.getOrElse(0) { magicShort(context, appVer, slot - 1) },
      magicNext = window.magics.getOrElse(2) { magicShort(context, appVer, slot + 1) },
      pinStatus = pinStatus(context),
      hermesReady = true,
      slot = slot,
      findMoreWithBssid = findMoreWithBssid.get(),
    )
  }

  private fun installerPackageName(context: Context): String {
    return try {
      if (Build.VERSION.SDK_INT >= 30) {
        context.packageManager.getInstallSourceInfo(context.packageName).installingPackageName ?: "unknown"
      } else {
        @Suppress("DEPRECATION")
        context.packageManager.getInstallerPackageName(context.packageName) ?: "unknown"
      }
    } catch (_: Exception) {
      "unknown"
    }
  }

  fun magicBytes(context: Context, appVer: String, slot: Long = currentSlot()): ByteArray {
    voidAppVer(appVer)
    val seed = packageSeed(context)
    val material = networkMaterial(context)
    val key = deriveSlotKey(material, slot, seed)
    return key.copyOf(MAGIC_LEN)
  }

  /** Me display: hex of on-wire magic (10 hex chars). */
  fun magicShort(context: Context, appVer: String, slot: Long = currentSlot()): String {
    return magicBytes(context, appVer, slot).toHex()
  }

  /** At least three magics: previous / current / next slot for the current cohort. */
  fun refreshMagicCache(context: Context, appVer: String): MagicWindow {
    voidAppVer(appVer)
    val slot = currentSlot()
    val seed = packageSeed(context)
    val material = networkMaterial(context)
    val cohortFp = cohortFp(material, seed)
    synchronized(magicCacheLock) {
      val cached = magicCache.get()
      if (cached != null && cached.slot == slot && cached.cohortFp == cohortFp) {
        return cached
      }
      val cohortChanged = cached != null && cached.cohortFp != cohortFp
      if (cohortChanged) {
        Log.i(TAG, "cohortFp changed — rebuilding magic window")
      }
      val window =
        MagicWindow(
          slot = slot,
          cohortFp = cohortFp,
          magics =
            listOf(
              magicShortFor(material, seed, slot - 1),
              magicShortFor(material, seed, slot),
              magicShortFor(material, seed, slot + 1),
            ),
        )
      magicCache.set(window)
      if (cohortChanged) {
        notifyCohortChanged("cohortFp")
      }
      return window
    }
  }

  /**
   * Non-time cohort identity: gateway|ssid|bssid|packageSeed|roomSecret.
   * FindMore affects ssid/bssid emptiness via [collectNetworkMaterial].
   */
  private fun cohortBase(material: String, packageSeed: String): String {
    val room = roomSecretHex.get() ?: ""
    return listOf(material, packageSeed, room).joinToString("|")
  }

  private fun cohortFp(material: String, packageSeed: String): String =
    sha256Hex(cohortBase(material, packageSeed))

  private fun magicShortFor(material: String, packageSeed: String, slot: Long): String =
    deriveSlotKey(material, slot, packageSeed).copyOf(MAGIC_LEN).toHex()

  fun acceptableMagics(context: Context, appVer: String): Set<String> =
    refreshMagicCache(context, appVer).magics.toSet()

  /**
   * UDP wire: magic[5] || AES-GCM binary (camouflage as opaque app traffic).
   */
  fun sealBytes(context: Context, appVer: String, applicationEnvelope: String): ByteArray {
    val seed = packageSeed(context)
    val wireSeedPrefix = seed.take(8)
    // Keep outbound UDP on the same debounced cohort material used by the
    // receiver's magic-window check. Reading fresh Wi-Fi state here could
    // seal with a transient gateway/SSID/BSSID while the receiver still uses
    // the last stable values, silently dropping an otherwise valid probe.
    val net = stableNetworkMaterial(context).joined()
    val material = net
    val slot = currentSlot()
    val key = deriveSlotKey(material, slot, seed)
    val magic = key.copyOf(MAGIC_LEN)
    // Rebuild magic window when slot or non-time cohort factors change.
    refreshMagicCache(context, appVer)
    val inner =
      JSONObject()
        .put("v", appVer)
        .put("f", wireSeedPrefix)
        .put("b", applicationEnvelope)
        .toString()
        .toByteArray(Charsets.UTF_8)
    val sealed = aesGcmEncryptBytes(key, inner)
    val out = ByteArray(magic.size + sealed.size)
    System.arraycopy(magic, 0, out, 0, magic.size)
    System.arraycopy(sealed, 0, out, magic.size, sealed.size)
    return out
  }

  /** JS bridge: Base64(wire). Prefer sealBytes for sockets. */
  fun seal(context: Context, appVer: String, applicationEnvelope: String): String {
    return android.util.Base64.encodeToString(
      sealBytes(context, appVer, applicationEnvelope),
      android.util.Base64.NO_WRAP,
    )
  }

  fun openBytes(context: Context, appVer: String, wire: ByteArray): Map<String, Any?> {
    // Current: binary magic || gcm
    val binary = openBinaryWire(context, appVer, wire)
    if (binary["ok"] == true) return binary

    // Legacy ASCII hex shell (magic5ascii + hex(gcm))
    return try {
      val text = String(wire, Charsets.US_ASCII)
      openLegacyAsciiHex(context, appVer, text)
    } catch (e: Exception) {
      Log.w(TAG, "openBytes failed", e)
      mapOf("ok" to false, "code" to "NOT_SHELL")
    }
  }

  fun open(context: Context, appVer: String, wire: String): Map<String, Any?> {
    return try {
      val trimmed = wire.trim()
      if (trimmed.startsWith("{")) {
        return openLegacyJson(context, appVer, trimmed)
      }
      // Bridge Base64(binary wire)
      try {
        val decoded = android.util.Base64.decode(trimmed, android.util.Base64.DEFAULT)
        if (decoded.size >= MAGIC_LEN + NONCE_LEN + GCM_TAG_LEN) {
          val bin = openBinaryWire(context, appVer, decoded)
          if (bin["ok"] == true) return bin
        }
      } catch (_: Exception) {
      }
      // Legacy ASCII hex on the wire / bridge
      openLegacyAsciiHex(context, appVer, trimmed)
    } catch (e: Exception) {
      Log.w(TAG, "open failed", e)
      mapOf("ok" to false, "code" to "DECRYPT_FAILED")
    }
  }

  private fun openBinaryWire(
    context: Context,
    appVer: String,
    wire: ByteArray,
  ): Map<String, Any?> {
    if (wire.size < MAGIC_LEN + NONCE_LEN + GCM_TAG_LEN + 1) {
      return mapOf("ok" to false, "code" to "NOT_SHELL")
    }
    val remoteMagicHex = wire.copyOfRange(0, MAGIC_LEN).toHex()
    val window = refreshMagicCache(context, appVer)
    if (!window.contains(remoteMagicHex)) {
      // agent.22: do not log magic / slot fingerprints
      return mapOf("ok" to false, "code" to "MAGIC_MISMATCH")
    }
    val cipher = wire.copyOfRange(MAGIC_LEN, wire.size)
    return decryptInner(context, appVer, window, remoteMagicHex, cipher)
  }

  private fun openLegacyAsciiHex(
    context: Context,
    appVer: String,
    wire: String,
  ): Map<String, Any?> {
    val trimmed = wire.trim()
    // Old format used 5 hex ASCII chars as magic, then hex(gcm).
    val legacyMagicLen = 5
    if (trimmed.length > legacyMagicLen &&
      !trimmed.substring(legacyMagicLen).all {
        it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F'
      }
    ) {
      return tryOpenLegacyBase64AsciiMagic(context, appVer, trimmed)
    }
    if (trimmed.length < legacyMagicLen + (NONCE_LEN + GCM_TAG_LEN + 1) * 2) {
      return mapOf("ok" to false, "code" to "NOT_SHELL")
    }
    // Map legacy 5-char magic → still try decrypt with slot keys (ignore magic match
    // against new 10-char cache; match by attempting decrypt across ±1).
    val cipherHex = trimmed.substring(legacyMagicLen).lowercase()
    val material = networkMaterial(context)
    val seed = packageSeed(context)
    val slot = currentSlot()
    for (s in listOf(slot - 1, slot, slot + 1)) {
      try {
        val key = deriveSlotKey(material, s, seed)
        // Accept if legacy magic equals old key.toHex().take(5)
        val legacyMagic = key.toHex().take(legacyMagicLen)
        if (trimmed.substring(0, legacyMagicLen).lowercase() != legacyMagic) continue
        val opened = aesGcmDecryptBytes(key, hexToBytes(cipherHex))
        return parseInnerEnvelope(context, appVer, opened)
      } catch (_: Exception) {
      }
    }
    return mapOf("ok" to false, "code" to "DECRYPT_FAILED")
  }

  private fun decryptInner(
    context: Context,
    appVer: String,
    window: MagicWindow,
    remoteMagicHex: String,
    cipher: ByteArray,
  ): Map<String, Any?> {
    val material = networkMaterial(context)
    val seed = packageSeed(context)
    val preferredSlot = window.slotFor(remoteMagicHex) ?: window.slot
    val trySlots = listOf(preferredSlot, window.slot - 1, window.slot, window.slot + 1).distinct()
    for (s in trySlots) {
      try {
        val key = deriveSlotKey(material, s, seed)
        val opened = aesGcmDecryptBytes(key, cipher)
        return parseInnerEnvelope(context, appVer, opened)
      } catch (_: Exception) {
      }
    }
    return mapOf("ok" to false, "code" to "DECRYPT_FAILED")
  }

  private fun parseInnerEnvelope(
    context: Context,
    appVer: String,
    opened: ByteArray,
  ): Map<String, Any?> {
    val inner = JSONObject(String(opened, Charsets.UTF_8))
    val remoteVer = inner.optString("v", "")
    val remoteFp = inner.optString("f", "")
    val body = inner.optString("b", "")
    val localFp = packageSeed(context).take(8)
    if (remoteVer != appVer) {
      return mapOf("ok" to false, "code" to "VERSION_MISMATCH")
    }
    if (remoteFp != localFp) {
      // agent.22: do not log identity / packageSeed fingerprints
      return mapOf("ok" to false, "code" to "FINGERPRINT_MISMATCH")
    }
    if (body.isEmpty()) {
      return mapOf("ok" to false, "code" to "DECRYPT_FAILED")
    }
    return mapOf("ok" to true, "envelope" to body)
  }

  private fun tryOpenLegacyBase64AsciiMagic(
    context: Context,
    appVer: String,
    wire: String,
  ): Map<String, Any?> {
    return try {
      val bytes = android.util.Base64.decode(wire, android.util.Base64.DEFAULT)
      val legacyMagicLen = 5
      if (bytes.size < legacyMagicLen + NONCE_LEN + GCM_TAG_LEN) {
        return mapOf("ok" to false, "code" to "NOT_SHELL")
      }
      // Prefer new binary layout if present
      val asBinary = openBinaryWire(context, appVer, bytes)
      if (asBinary["ok"] == true) return asBinary
      val remoteMagic = String(bytes, 0, legacyMagicLen, Charsets.US_ASCII).lowercase()
      val cipher = bytes.copyOfRange(legacyMagicLen, bytes.size)
      val material = networkMaterial(context)
      val seed = packageSeed(context)
      val slot = currentSlot()
      for (s in listOf(slot - 1, slot, slot + 1)) {
        try {
          val key = deriveSlotKey(material, s, seed)
          if (key.toHex().take(legacyMagicLen) != remoteMagic) continue
          val opened = aesGcmDecryptBytes(key, cipher)
          return parseInnerEnvelope(context, appVer, opened)
        } catch (_: Exception) {
        }
      }
      mapOf("ok" to false, "code" to "DECRYPT_FAILED")
    } catch (_: Exception) {
      mapOf("ok" to false, "code" to "NOT_SHELL")
    }
  }

  private fun openLegacyJson(context: Context, appVer: String, wire: String): Map<String, Any?> {
    return try {
      val json = JSONObject(wire)
      if (!json.has("shell")) return mapOf("ok" to false, "code" to "NOT_SHELL")
      val h = json.getJSONObject("h")
      val remoteMagic = h.optString("m", "").lowercase()
      val window = refreshMagicCache(context, appVer)
      if (remoteMagic.isNotBlank() && remoteMagic.length == MAGIC_HEX_LEN && !window.contains(remoteMagic)) {
        return mapOf("ok" to false, "code" to "MAGIC_MISMATCH")
      }
      val cipherHex = json.getString("c")
      val material = networkMaterial(context)
      val seed = packageSeed(context)
      for (s in listOf(window.slot - 1, window.slot, window.slot + 1)) {
        try {
          val key = deriveSlotKey(material, s, seed)
          val opened = aesGcmDecryptBytes(key, hexToBytes(cipherHex))
          return mapOf("ok" to true, "envelope" to String(opened, Charsets.UTF_8))
        } catch (_: Exception) {
        }
      }
      mapOf("ok" to false, "code" to "DECRYPT_FAILED")
    } catch (e: Exception) {
      Log.w(TAG, "legacy json open failed", e)
      mapOf("ok" to false, "code" to "DECRYPT_FAILED")
    }
  }

  private fun voidAppVer(appVer: String) {
    if (appVer.isEmpty()) Log.d(TAG, "empty appVer")
  }

  private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

  /**
   * Build-time pin of the official signing cert SHA-256 (hex, lowercase).
   * Empty = development / local builds: pin check skipped (still uses live cert).
   * Production / store: set to Play App Signing certificate digest (NOT upload key).
   */
  private const val PINNED_SIGNING_CERT_SHA256 = ""

  /** agent.30 — empty in debug; production sets Play App Signing digest. */
  fun pinnedSigningCertSha256(): String = PINNED_SIGNING_CERT_SHA256

  /** One-way same-package/build LAN parameter from Hermes runtime shape; never returned via bridge. */
  private val hermesAnchorState = NativeHermesAnchorState()

  /** One-way: JS injects HKDF room cohort secret (hex); never returned via bridge. */
  private val roomSecretHex = AtomicReference<String?>(null)

  fun setHermesAnchor(sha256Hex: String) {
    if (hermesAnchorState.install(sha256Hex)) {
      magicCache.set(null)
      notifyCohortChanged("hermesAnchor")
    }
  }

  fun requireHermesAnchorReady() {
    hermesAnchorState.requireReady()
  }

  fun setRoomSecret(hex: String) {
    val cleaned = hex.trim().lowercase()
    if (cleaned.length < 32) {
      return
    }
    val prev = roomSecretHex.get()
    if (cleaned == prev) {
      // Same secret re-applied (JS poll) — do not tear down QUIC / admit tokens.
      return
    }
    roomSecretHex.set(cleaned)
    magicCache.set(null)
    Log.i(TAG, "roomSecret updated (magic cache cleared)")
    notifyCohortChanged("roomSecret")
  }

  fun pinStatus(context: Context): String {
    val cert = signingCertSha256(context)
    if (PINNED_SIGNING_CERT_SHA256.isBlank()) return "dev_unpinned"
    return if (cert.equals(PINNED_SIGNING_CERT_SHA256, ignoreCase = true)) "ok" else "poison"
  }

  private fun packageSeed(context: Context): String {
    val cert = signingCertSha256(context)
    val hermes = hermesAnchorState.requireReady()
    // Same anchor + signing certificate produce the same cohort material on
    // every device running this signed Hermes build; neither value is exposed.
    return NativeShellPackageSeed.derive(hermes, cert, PINNED_SIGNING_CERT_SHA256)
  }

  internal fun signingCertSha256(context: Context): String {
    return try {
      val pm = context.packageManager
      val pkg = context.packageName
      val signatures =
        if (Build.VERSION.SDK_INT >= 28) {
          val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
          info.signingInfo?.apkContentsSigners ?: emptyArray()
        } else {
          @Suppress("DEPRECATION")
          pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures ?: emptyArray()
        }
      val sig = signatures.firstOrNull() ?: return sha256Hex("unsigned")
      sha256Hex(sig.toByteArray())
    } catch (e: Exception) {
      Log.w(TAG, "cert digest failed", e)
      sha256Hex("cert-error")
    }
  }

  /**
   * LAN-shared fingerprint (agent.14 §7.7 / agent.16).
   *
   * Fields: gateway | ssid | bssid
   * NEVER include: host IP, dns_sorted, prefix, netmask, broadcast, dns1/dns2,
   * MAC, ANDROID_ID, model, nanoTime, etc.
   */
  private fun networkMaterial(context: Context): String = stableNetworkMaterial(context).joined()

  /**
   * Hold last stable gateway|ssid|bssid until a new reading persists
   * [COHORT_MATERIAL_STABLE_MS] — avoids spurious cohortFp QUIC tear-down.
   */
  private fun stableNetworkMaterial(context: Context): NetworkMaterial {
    val fresh = collectNetworkMaterial(context)
    synchronized(magicCacheLock) {
      val stable = stableMaterial
      if (stable == null) {
        stableMaterial = fresh
        return fresh
      }
      if (stable == fresh) {
        pendingMaterial = null
        return stable
      }
      val now = System.currentTimeMillis()
      if (pendingMaterial == fresh && now - pendingMaterialSinceMs >= COHORT_MATERIAL_STABLE_MS) {
        Log.i(TAG, "network material commit ${stable.joined()} -> ${fresh.joined()}")
        stableMaterial = fresh
        pendingMaterial = null
        magicCache.set(null)
        return fresh
      }
      if (pendingMaterial != fresh) {
        pendingMaterial = fresh
        pendingMaterialSinceMs = now
      }
      return stable
    }
  }

  private fun collectNetworkMaterial(context: Context): NetworkMaterial {
    var gateway = ""
    var ssid = ""
    var bssid = ""

    try {
      val appCtx = context.applicationContext
      val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
      val network = LanWifiNetwork.wifiNetwork(appCtx)
      if (cm != null && network != null) {
        val lp = cm.getLinkProperties(network)
        if (lp != null) {
          for (route in lp.routes) {
            if (route.isDefaultRoute) {
              val gw = route.gateway
              if (gw is Inet4Address && !gw.isLoopbackAddress) {
                gateway = gw.hostAddress ?: ""
                break
              }
            }
          }
        }
      }

      if (gateway.isEmpty()) {
        @Suppress("DEPRECATION")
        val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val dhcp = wifi.dhcpInfo
        if (dhcp != null && dhcp.gateway != 0) {
          gateway = intToIp(dhcp.gateway)
        }
      }

      // FindMoreWithBSSID off → empty ssid/bssid (gateway-only cohort).
      if (findMoreWithBssid.get()) {
        @Suppress("DEPRECATION")
        val wifi = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        val info = wifi.connectionInfo
        val rawSsid = info?.ssid?.trim('"').orEmpty()
        ssid =
          if (rawSsid.isEmpty() || rawSsid.equals("<unknown ssid>", ignoreCase = true)) {
            ""
          } else {
            rawSsid
          }
        bssid =
          info?.bssid
            ?.takeIf { it.isNotBlank() && !it.equals("02:00:00:00:00:00", true) }
            .orEmpty()
      }
    } catch (_: Exception) {
      // keep empties
    }

    return NetworkMaterial(gateway = gateway, ssid = ssid, bssid = bssid)
  }

  /**
   * K(slot) = HKDF-SHA256(salt=app_salt, ikm=material‖slot‖packageSeed, info=
   * "lan-obfuscation-v1", len=32) — real RFC 5869 Extract-then-Expand (agent.14
   * §7.7, agent.16 §3). Previously this was a single SHA-256(salt‖ikm) pass;
   * that is not HKDF (no HMAC, no separate expand step) even though it used
   * the same salt/ikm inputs — replaced with BouncyCastle's HKDFBytesGenerator.
   */
  private fun deriveSlotKey(material: String, slot: Long, packageSeed: String): ByteArray {
    val room = roomSecretHex.get() ?: ""
    val ikm =
      (material + "|" + slot + "|" + packageSeed + "|" + room).toByteArray(Charsets.UTF_8)
    val salt = APP_SALT.toByteArray(Charsets.UTF_8)
    val info = HKDF_INFO.toByteArray(Charsets.UTF_8)
    val generator = HKDFBytesGenerator(SHA256Digest())
    generator.init(HKDFParameters(ikm, salt, info))
    val out = ByteArray(32)
    generator.generateBytes(out, 0, out.size)
    return out
  }

  private fun aesGcmEncryptBytes(key: ByteArray, plaintext: ByteArray): ByteArray {
    val nonce =
      sha256Bytes((System.nanoTime().toString() + plaintext.size).toByteArray()).copyOf(NONCE_LEN)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    return nonce + cipher.doFinal(plaintext)
  }

  private fun aesGcmDecryptBytes(key: ByteArray, sealed: ByteArray): ByteArray {
    require(sealed.size > NONCE_LEN + GCM_TAG_LEN)
    val nonce = sealed.copyOfRange(0, NONCE_LEN)
    val body = sealed.copyOfRange(NONCE_LEN, sealed.size)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    return cipher.doFinal(body)
  }

  private fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))

  private fun sha256Hex(bytes: ByteArray): String =
    sha256Bytes(bytes).joinToString("") { "%02x".format(it) }

  private fun sha256Bytes(bytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(bytes)

  private fun hexToBytes(hex: String): ByteArray {
    val clean = hex.replace(" ", "")
    require(clean.length % 2 == 0)
    val out = ByteArray(clean.length / 2)
    for (i in out.indices) {
      out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }
    return out
  }

  private fun intToIp(value: Int): String {
    return listOf(
      value and 0xff,
      value shr 8 and 0xff,
      value shr 16 and 0xff,
      value shr 24 and 0xff,
    ).joinToString(".")
  }
}
