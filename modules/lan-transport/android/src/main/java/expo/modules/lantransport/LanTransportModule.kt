package expo.modules.lantransport

import android.content.ClipData
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors

/**
 * Android LAN transport (agent.28):
 * STEP1 UDP endpoint probe → STEP2 QUIC (TLS pin) → STEP3 signed idhb/ghb →
 * STEP4 verified-QUIC business frames. NSD is unicast host:port hint only.
 */
class LanTransportModule : Module() {
  private val TAG = "LanTransport"
  private val mainHandler = Handler(Looper.getMainLooper())
  private val io = Executors.newCachedThreadPool()
  private val fileStore = LanFileStore()
  private val groupPeerSessions = NativeGroupPeerSessions()
  private val groupHandshake = NativeGroupPeerHandshake(groupPeerSessions)
  private var nativeP2p: NativeP2pSessions? = null
  private var identityKeys: NativeIdentityKeyVault? = null
  @Synchronized private fun identityKeyVault() = identityKeys ?: NativeIdentityKeyVault(requireContext()).also { identityKeys = it }
  @Synchronized private fun p2pSessions(): NativeP2pSessions = nativeP2p ?: NativeSessionVault(requireContext()).let { vault ->
    NativeP2pSessions(vault::read, vault::write, vault::delete) { key ->
      NativeLegacySecureStoreRatchet.delete(requireContext().applicationContext, key)
    }.also { nativeP2p = it }
  }
  private var engine: LanEngine? = null
  @Volatile private var networkStateMonitor: NativeNetworkStateMonitor? = null
  private val pendingVerifiedQuic = java.util.concurrent.ConcurrentHashMap<String, CompletableFuture<Unit>>()
  private var foregroundCapable = true
  private var selfIdentityId: String? = null
  private var discoverySessionKey: String? = null
  @Volatile private var quicHeartbeatScheduled = false
  private val quicHeartbeatInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
  @Volatile private var lastQuicHeartbeatFailureAt = 0L
  private val quicHeartbeatTick = object : Runnable {
    override fun run() {
      if (!quicHeartbeatScheduled || !foregroundCapable) return
      val active = engine
      val owner = selfIdentityId
      val context = appContext.reactContext?.applicationContext
      if (active != null && !owner.isNullOrBlank() && context != null && quicHeartbeatInFlight.compareAndSet(false, true)) {
        io.execute {
          try {
            NativeQuicHeartbeatScheduler.push(context, active, owner, identityKeyVault())
          } catch (error: Exception) {
            val now = System.currentTimeMillis()
            if (now - lastQuicHeartbeatFailureAt >= 30_000L) {
              lastQuicHeartbeatFailureAt = now
              Log.w(TAG, "native QUIC heartbeat refresh failed", error)
            }
          } finally { quicHeartbeatInFlight.set(false) }
        }
      }
      if (quicHeartbeatScheduled && foregroundCapable) mainHandler.postDelayed(this, 1_000L)
    }
  }
  private fun startQuicHeartbeatSchedule() {
    quicHeartbeatScheduled = true
    mainHandler.removeCallbacks(quicHeartbeatTick)
    if (foregroundCapable) mainHandler.post(quicHeartbeatTick)
  }
  private fun stopQuicHeartbeatSchedule() {
    quicHeartbeatScheduled = false
    mainHandler.removeCallbacks(quicHeartbeatTick)
  }
  private fun cancelPendingQuicVerifications(reason: String) {
    val error = IllegalStateException(reason)
    pendingVerifiedQuic.entries.toList().forEach { (identityId, waiter) ->
      if (pendingVerifiedQuic.remove(identityId, waiter)) waiter.completeExceptionally(error)
    }
  }
  private fun stopDiscoveryNow() {
    engine?.stop()
    cancelPendingQuicVerifications("Discovery stopped before QUIC verification completed")
    stopQuicHeartbeatSchedule()
    val stoppedIdentityId = NativeDiscoverySnapshot.stop()
    discoverySessionKey = null
    selfIdentityId = null
    emit("onDiscoveryStateChanged", mapOf("running" to false, "identityId" to (stoppedIdentityId ?: "")))
  }
  private var plaza: LanPlazaTransport? = null
  @Volatile private var plazaOwnerIdentity: String? = null
  @Volatile private var plazaSessionGeneration = 0L
  @Volatile private var plazaDirectoryMonitoring = false
  private val plazaRetry = Runnable {
    if (foregroundCapable && !plazaDirectoryMonitoring) reconcilePlazaSession("multicast-retry")
  }
  private val plazaFilesPruneRequested = java.util.concurrent.atomic.AtomicBoolean(false)
  private val plazaDirectoryRefresh = object : Runnable {
    override fun run() {
      if (!plazaDirectoryMonitoring || !foregroundCapable) return
      emit("onPlazaDirectoryChanged", mapOf("snapshot" to NativePlazaDirectory.snapshot()))
      if (plazaDirectoryMonitoring && foregroundCapable) mainHandler.postDelayed(this, 3_000L)
    }
  }
  private var nativeRoom: NativeRoomState? = null
  private var discoveryPreferences: NativeDiscoveryPreferences? = null
  private val discoveryPermissionPending = java.util.concurrent.atomic.AtomicBoolean(false)
  @Synchronized private fun discoveryPrefs() = discoveryPreferences ?: NativeDiscoveryPreferences.create(requireContext()).also { discoveryPreferences = it }
  private fun applyDiscoveryPreference(key: String, enabled: Boolean) {
    if (key == "bssid" && LanShell.isFindMoreWithBssid() != enabled) {
      LanShell.setFindMoreWithBssid(enabled)
      plaza?.resetCohort()
    }
  }
  /** Adopt legacy JS SecureStore state and apply native discovery inputs before opening sockets. */
  private fun prepareNativeDiscoveryState(context: android.content.Context) {
    val prefs = discoveryPrefs()
    synchronized(prefs) {
      val legacyKey = "qc.findMoreWithBssid.v1"
      val legacy = runCatching { NativeLegacySecureStoreSecret.read(context, legacyKey) }.getOrNull()
      val bssidEnabled = prefs.load("bssid", legacy)
      if (legacy != null) runCatching { NativeLegacySecureStoreSecret.delete(context, legacyKey) }
      applyDiscoveryPreference("bssid", bssidEnabled)
    }

    val roomLegacyKey = "qc.roomPassphrase.v1"
    val roomLegacy = runCatching { NativeLegacySecureStoreSecret.read(context, roomLegacyKey) }.getOrNull()
    val loaded = CompletableFuture<Result<String?>>()
    roomState().load(roomLegacy) { loaded.complete(it) }
    val result = loaded.get()
    result.getOrThrow()
    if (roomLegacy != null) runCatching { NativeLegacySecureStoreSecret.delete(context, roomLegacyKey) }
  }
  @Synchronized private fun roomState() = nativeRoom ?: NativeRoomState.create(
    requireContext(),
    changed = { plaza?.resetCohort() },
    stateChanged = { mainHandler.post { emit("onRoomStateChanged", emptyMap<String, Any>()) } },
  ).also {
    nativeRoom = it
    NativeRoomPresentation.bind(it)
  }

  private fun prepareAndPushQuicLinkHeartbeats(raw: String, promise: Promise) {
    io.execute {
      try {
        val eng = engine ?: throw IllegalStateException("Discovery not started")
        val self = selfIdentityId ?: throw IllegalStateException("Discovery identity unavailable")
        val context = appContext.reactContext?.applicationContext ?: throw IllegalStateException("Application unavailable")
        NativeQuicHeartbeatScheduler.push(context, eng, self, identityKeyVault())
        promise.resolve(null)
      } catch (error: Exception) {
        promise.reject("E_QUIC_HB_NATIVE", error.message, error)
      }
    }
  }

  private fun activeDiscoveryOptions(context: android.content.Context): Map<String, Any?> {
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database unavailable" }
    val db = SQLiteDatabase.openDatabase(file.canonicalPath, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    try {
      return db.rawQuery(
        "SELECT i.identity_id, i.public_key, i.nickname, a.installation_id FROM settings s " +
          "JOIN identities i ON i.identity_id = s.value AND i.status = 'active' " +
          "CROSS JOIN app_instance a WHERE s.key = 'activeIdentityId' LIMIT 1",
        null,
      ).use { cursor ->
        require(cursor.moveToFirst()) { "No active identity is available for LAN discovery" }
        val identityId = cursor.getString(0).trim()
        val publicKey = cursor.getString(1).orEmpty()
        val nickname = cursor.getString(2).orEmpty()
        val installationId = cursor.getString(3).trim()
        require(identityId.isNotBlank() && publicKey.isNotBlank() && nickname.isNotBlank() && installationId.isNotBlank()) {
          "Active identity or app installation metadata is incomplete"
        }
        mapOf(
          "identityId" to identityId,
          "publicKey" to publicKey,
          "nickname" to nickname,
          "installationId" to installationId,
          "serviceType" to "_qutiscytale._tcp.",
        )
      }
    } finally {
      db.close()
    }
  }

  /** Resolve the sender identity and installation natively for system control sends. */
  private fun activeSystemSender(context: android.content.Context): Pair<String, String> {
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database unavailable" }
    return SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery(
        "SELECT i.identity_id, a.installation_id FROM settings s " +
          "JOIN identities i ON i.identity_id = s.value AND i.status = 'active' " +
          "CROSS JOIN app_instance a WHERE s.key = 'activeIdentityId' LIMIT 1",
        null,
      ).use { cursor ->
        require(cursor.moveToFirst()) { "No active identity is available for system send" }
        val identityId = cursor.getString(0).trim()
        val installationId = cursor.getString(1).trim()
        require(identityId.isNotBlank() && installationId.isNotBlank()) { "Active sender metadata is incomplete" }
        identityId to installationId
      }
    }
  }

  /** Prune stale Plaza receive files against the retained URIs in local SQLite. */
  private fun prunePlazaFilesFromLocalState(context: android.content.Context) {
    val transport = plaza ?: return
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    if (!file.isFile) return
    val retained = mutableListOf<String>()
    SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery("SELECT local_uri FROM plaza_messages WHERE local_uri IS NOT NULL", null).use { cursor ->
        while (cursor.moveToNext()) cursor.getString(0)?.takeIf { it.isNotBlank() }?.let(retained::add)
      }
    }
    transport.pruneFiles(retained)
  }

  /** Restore locally owned attachment bytes after LanEngine.stop() clears its in-memory file store. */
  private fun restoreAnnouncedFiles(context: android.content.Context, ownerIdentityId: String) {
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    if (!file.isFile) return
    val owner = ownerIdentityId.trim()
    if (owner.isBlank()) return
    val now = System.currentTimeMillis()
    SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery(
        "SELECT file_id,file_ticket,local_uri,file_name,file_size,file_hash,expired_at " +
          "FROM file_announcements WHERE sender_identity_id=? AND local_uri IS NOT NULL AND expired_at>?",
        arrayOf(owner, now.toString()),
      ).use { cursor ->
        while (cursor.moveToNext()) {
          val id = cursor.getString(0)
          val localUri = cursor.getString(2)
          runCatching {
            val path = uriToPath(localUri)
            if (!File(path).isFile) return@runCatching
            fileStore.put(AnnouncedFile(
              fileId = id,
              fileTicket = cursor.getString(1),
              localPath = path,
              fileName = cursor.getString(3),
              fileSize = cursor.getLong(4),
              fileHash = cursor.getString(5),
              expiredAt = cursor.getLong(6),
              contentKeyHex = identityKeyVault().read("file.content.$id"),
            ))
          }.onFailure { Log.w(TAG, "Skipping unavailable announced file during discovery restore", it) }
        }
      }

      // Chat attachment finalization stores durable bytes in file_transfers;
      // its wire announcement is intentionally reconstructed with a fresh ticket TTL.
      db.rawQuery(
        "SELECT t.file_id,t.local_uri,t.file_name,t.file_size,t.file_hash FROM file_transfers t " +
          "JOIN messages m ON m.message_id=t.message_id " +
          "WHERE t.direction='outgoing' AND t.local_uri IS NOT NULL AND m.sender_identity_id=? AND (" +
          "EXISTS (SELECT 1 FROM message_deliveries d WHERE d.message_id=t.message_id AND d.status NOT IN ('delivered','received')) " +
          "OR t.file_id IN (SELECT recent.file_id FROM file_transfers recent " +
          "JOIN messages recent_message ON recent_message.message_id=recent.message_id " +
          "WHERE recent.direction='outgoing' AND recent.local_uri IS NOT NULL AND recent_message.sender_identity_id=? " +
          "ORDER BY recent.updated_at DESC LIMIT 40)) ORDER BY t.updated_at DESC",
        arrayOf(owner, owner),
      ).use { cursor ->
        while (cursor.moveToNext()) {
          val id = cursor.getString(0)
          val localUri = cursor.getString(1)
          runCatching {
            val path = uriToPath(localUri)
            if (!File(path).isFile) return@runCatching
            fileStore.put(AnnouncedFile(
              fileId = id,
              fileTicket = id,
              localPath = path,
              fileName = cursor.getString(2),
              fileSize = cursor.getLong(3),
              fileHash = cursor.getString(4),
              expiredAt = now + 24L * 60L * 60L * 1000L,
              contentKeyHex = identityKeyVault().read("file.content.$id"),
            ))
          }.onFailure { Log.w(TAG, "Skipping unavailable chat attachment during discovery restore", it) }
        }
      }
    }
  }

  /** Read the authoritative active owner, UDP preference and joined Plaza set from native SQLite. */
  private fun readPlazaSyncState(context: android.content.Context): PlazaSyncState {
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    if (!file.isFile) return PlazaSyncState(null, false, emptyList(), "[]")
    return SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      val owner = db.rawQuery(
        "SELECT i.identity_id FROM settings s JOIN identities i ON i.identity_id = s.value AND i.status = 'active' WHERE s.key = 'activeIdentityId' LIMIT 1",
        null,
      ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim().takeIf { it.isNotBlank() } else null }
      if (owner == null) return@use PlazaSyncState(null, false, emptyList(), "[]")
      val enabled = db.rawQuery("SELECT value FROM settings WHERE key = 'qc.plazaUdpEnabled.v1' LIMIT 1", null).use { cursor ->
        !cursor.moveToFirst() || cursor.getString(0) != "0"
      }
      val rows = mutableListOf<Triple<String, String, String>>()
      db.rawQuery(
        "SELECT plaza_id, name, nickname FROM plaza_subscriptions WHERE owner_id = ? AND joined = 1 ORDER BY plaza_id",
        arrayOf(owner),
      ).use { cursor ->
        while (cursor.moveToNext()) rows += Triple(cursor.getString(0), cursor.getString(1), cursor.getString(2))
      }
      val adverts = JSONArray().apply {
        rows.forEach { (id, name, nickname) ->
          put(JSONObject().put("plazaId", id).put("name", name).put("nickname", nickname))
        }
      }.toString()
      PlazaSyncState(owner, enabled, rows.map { it.first }, adverts)
    }
  }

  private fun writePlazaUdpEnabled(context: android.content.Context, enabled: Boolean): PlazaSyncState {
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database unavailable" }
    SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
      db.beginTransaction()
      try {
        db.execSQL(
          "INSERT OR REPLACE INTO settings(key, value) VALUES('qc.plazaUdpEnabled.v1', ?)",
          arrayOf(if (enabled) "1" else "0"),
        )
        db.setTransactionSuccessful()
      } finally {
        db.endTransaction()
      }
    }
    return readPlazaSyncState(context)
  }

  @Synchronized
  private fun configurePlazaSession(ids: List<String>, ownerIdentityId: String?, generation: Long?): Boolean {
    if (generation != null && generation < plazaSessionGeneration) return false
    if (generation != null) plazaSessionGeneration = generation
    val owner = ownerIdentityId?.trim()?.takeIf { it.isNotEmpty() }
    if (owner != null && plazaOwnerIdentity != null && plazaOwnerIdentity != owner) {
      stopPlazaSession(plazaOwnerIdentity, generation)
    }
    if (owner != null) plazaOwnerIdentity = owner
    val transport = plaza ?: LanPlazaTransport(
      requireContext(),
      onPacket = { json, uri ->
        NativePlazaDirectory.receive(json)
        if (!NativeLanTransportDispatch.receivePlazaPacket(json, uri)) {
          emit("onPlazaPacket", mapOf("json" to json, "uri" to uri))
        }
        if (runCatching { JSONObject(json).optString("type") == "advert" }.getOrDefault(false)) {
          emit("onPlazaDirectoryChanged", mapOf("snapshot" to NativePlazaDirectory.snapshot()))
        }
      },
      onFailure = { id -> emit("onPlazaReceiveFailed", mapOf("plazaId" to id)) },
    ).also { plaza = it }
    NativeLanTransportDispatch.attachPlaza { json, uri, complete ->
      io.execute {
        try { transport.send(json, uri); complete(null) }
        catch (e: Exception) { complete(e) }
      }
    }
    NativeLanTransportDispatch.attachPlazaFileRemover { uris -> transport.removeFiles(uris) }
    NativeLanTransportDispatch.attachPlazaFilePreparer { uri, complete ->
      io.execute {
        runCatching { transport.prepareFile(uri) }
          .onSuccess { complete(it, null) }
          .onFailure { complete(null, it) }
      }
    }
    val configured = transport.configure(ids)
    mainHandler.removeCallbacks(plazaRetry)
    if (!configured && foregroundCapable) mainHandler.postDelayed(plazaRetry, 15_000L)
    mainHandler.removeCallbacks(plazaDirectoryRefresh)
    plazaDirectoryMonitoring = configured
    if (configured) mainHandler.post(plazaDirectoryRefresh)
    else emit("onPlazaDirectoryChanged", mapOf("snapshot" to "[]"))
    return configured
  }

  @Synchronized
  private fun syncPlazaSession(requested: PlazaSyncState, generation: Long?): Boolean {
    // Serialize snapshot read + session replacement. A delayed JS bootstrap
    // call must never overwrite a newer native join/leave mutation.
    val state = readPlazaSyncState(requireContext().applicationContext)
    if (requested != state) Log.d(TAG, "Discarded stale Plaza session snapshot")
    if (!state.enabled || state.owner == null) {
      stopPlazaSession(state.owner, generation)
      NativeLanTransportDispatch.publishPlazaSessionProjection(state.owner, state.enabled, false)
      emit("onPlazaSessionStateChanged", mapOf("ownerIdentityId" to state.owner, "enabled" to state.enabled, "configured" to false))
      return false
    }
    val configured = configurePlazaSession(state.ids, state.owner, generation)
    if (configured) (plaza ?: error("Plaza transport is unavailable")).setAdvertMetadata(state.advertMetadata)
    NativeLanTransportDispatch.publishPlazaSessionProjection(state.owner, state.enabled, configured)
    emit("onPlazaSessionStateChanged", mapOf("ownerIdentityId" to state.owner, "enabled" to state.enabled, "configured" to configured))
    return configured
  }

  private fun reconcilePlazaSession(reason: String) {
    if (!foregroundCapable) return
    io.execute {
      runCatching {
        syncPlazaSession(readPlazaSyncState(requireContext().applicationContext), null)
      }.onFailure { error ->
        Log.w(TAG, "Plaza session reconciliation failed ($reason)", error)
      }
    }
  }

  private fun peerEncryptionPublicKey(context: android.content.Context, peerIdentityId: String): String {
    require(peerIdentityId.isNotBlank())
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database unavailable" }
    return SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery(
        "SELECT enc_public_key FROM contacts WHERE identity_id = ? AND enc_public_key IS NOT NULL AND TRIM(enc_public_key) != '' LIMIT 1",
        arrayOf(peerIdentityId.trim()),
      ).use { cursor ->
        require(cursor.moveToFirst()) { "Peer encryption key is unavailable" }
        cursor.getString(0).trim().also { require(it.isNotBlank()) { "Peer encryption key is unavailable" } }
      }
    }
  }

  private fun identityPublicKey(context: android.content.Context, identityId: String): String {
    require(identityId.isNotBlank())
    val file = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(file.isFile) { "Chat database unavailable" }
    return SQLiteDatabase.openDatabase(file.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery(
        "SELECT public_key FROM identities WHERE identity_id = ? LIMIT 1",
        arrayOf(identityId.trim()),
      ).use { cursor ->
        require(cursor.moveToFirst()) { "Identity public key is unavailable" }
        cursor.getString(0).trim().also {
          require(it.isNotBlank() && LanSign.deriveIdentityId(it) == identityId.trim()) { "Identity public key does not match identity" }
        }
      }
    }
  }

  /** Build the same signed P2P text envelope as the JS service, using native ratchet and vault keys. */
  private fun prepareP2pTextEnvelope(raw: String): String {
    val value = JSONObject(raw)
    val self = value.getString("selfIdentityId").trim()
    val peer = value.getString("peerIdentityId").trim()
    val conversation = value.getString("conversationId").trim()
    val message = value.getString("messageId").trim()
    val orderId = value.getString("orderId").trim()
    val installation = value.getString("senderInstallationId").trim()
    val plaintext = value.getString("plaintext")
    val createdAt = value.getLong("createdAt")
    val encPublic = value.optString("peerEncPublicKey").trim().lowercase()
    require(self.isNotBlank() && peer.isNotBlank() && peer != self && message.isNotBlank())
    require(conversation == "p2p:${listOf(self, peer).sorted().joinToString(":")}")
    require(orderId.isNotBlank() && installation.isNotBlank() && createdAt > 0L && plaintext.isNotEmpty())

    var protocolVersion = 1
    val ciphertext = if (encPublic.isBlank()) {
      plaintext
    } else {
      require(encPublic.matches(Regex("[0-9a-f]{64}"))) { "Peer encryption key is invalid" }
      val inner = JSONObject()
        .put("innerType", "p2p_content")
        .put("body", plaintext)
        .put("messageId", message)
        .put("conversationId", conversation)
        .toString()
      val privateEnc = identityKeyVault().read("identity.enc.private.$self")
      val wire = if (!privateEnc.isNullOrBlank()) {
        // JavaScript imports a legacy SecureStore ratchet before this operation.
        // ensure() then uses native durable state as the sole active counter owner.
        p2pSessions().ensure(self, peer, privateEnc, encPublic, null)
        val sealed = p2pSessions().seal(self, peer, inner, self)
        val header = JSONObject()
          .put("magic", "qc1")
          .put("protocolVersion", 2)
          .put("outerType", "session")
          .put("fromIdentityId", self)
          .put("ratchetDhPub", sealed["dhPub"] as String)
          .put("ratchetN", (sealed["n"] as Number).toLong())
          .put("ratchetPn", (sealed["pn"] as Number).toLong())
        JSONObject().put("h", header).put("b", sealed["sealed"] as String).toString()
      } else {
        val sealed = NativeMessageCrypto.sealPrekey(encPublic, inner, self)
        val header = JSONObject()
          .put("magic", "qc1")
          .put("protocolVersion", 2)
          .put("outerType", "prekey_sealed")
          .put("fromIdentityId", self)
          .put("ephPublicKey", sealed.getValue("ephPublicKey"))
        JSONObject().put("h", header).put("b", sealed.getValue("sealed")).toString()
      }
      protocolVersion = 2
      wire
    }

    val digest = "$message|$conversation|$ciphertext|$createdAt"
    val signingKey = identityKeyVault().read("identity.private.$self")
      ?: throw IllegalStateException("Identity signing key unavailable")
    val payload = JSONObject()
      .put("protocolVersion", protocolVersion)
      .put("messageId", message)
      .put("conversationId", conversation)
      .put("orderId", orderId)
      .put("messageType", "text")
      .put("messageFrom", self)
      .put("messageTo", peer)
      .put("senderIdentityId", self)
      .put("senderInstallationId", installation)
      .put("createdAt", createdAt)
      .put("nonce", message)
      .put("ciphertext", ciphertext)
      .put("messageDigest", digest)
      .put("sendSignature", NativeMessageCrypto.sign(digest, signingKey))
    return JSONObject().put("ciphertext", ciphertext).put("protocolVersion", protocolVersion).put("payload", payload).toString()
  }

  /** Adopt the legacy ratchet and initialize native session state before Android Chat opens. */
  private fun ensureP2pSessionForNativeChat(selfRaw: String, peerRaw: String): Map<String, Any?> {
    val self = selfRaw.trim()
    val peer = peerRaw.trim()
    require(self.isNotBlank() && peer.isNotBlank() && peer != self)
    val context = requireContext().applicationContext
    val dbFile = File(File(context.filesDir, "SQLite"), "qutiscytale.db")
    require(dbFile.isFile) { "Chat database unavailable" }
    val active = SQLiteDatabase.openDatabase(dbFile.canonicalPath, null,
      SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
      db.rawQuery("SELECT value FROM settings WHERE key = 'activeIdentityId' LIMIT 1", null)
        .use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).trim() else "" }
    }
    require(self == active) { "P2P session owner is not the active identity" }
    val publicKey = peerEncryptionPublicKey(context, peer)
    val privateKey = identityKeyVault().read("identity.enc.private.$self")
      ?: error("Encryption private key unavailable")
    val legacyKey = "qc.p2p.sess.$self.$peer"
    val metadata = p2pSessions().ensureFromLegacySource(self, peer, privateKey, publicKey) {
      NativeLegacySecureStoreRatchet.read(context, legacyKey)
    }
    check(NativeLegacySecureStoreRatchet.delete(context, legacyKey)) {
      "Could not remove the adopted legacy ratchet entry"
    }
    return metadata
  }

  /** Shared native QUIC file-pull worker for the JS adapter and ChatThread's native queue. */
  private fun pullChatFileNative(
    options: Map<String, Any?>,
    complete: (Map<String, Any?>?, Throwable?) -> Unit,
  ) {
    io.execute {
      try {
        if (!foregroundCapable) throw IllegalStateException("LAN pull blocked outside foreground-capable state")
        val fileId = options["fileId"] as? String ?: throw IllegalArgumentException("fileId required")
        val messageId = options["messageId"] as? String ?: throw IllegalArgumentException("messageId required")
        val peerIdentityId = (options["peerIdentityId"] as? String)?.trim().orEmpty()
        require(peerIdentityId.isNotBlank()) { "peerIdentityId required" }
        val destinationUri = options["destinationUri"] as? String ?: throw IllegalArgumentException("destinationUri required")
        val destPath = uriToPath(destinationUri)
        val offset = (options["offset"] as? Number)?.toLong() ?: 0L
        val eng = engine ?: throw IllegalStateException("Discovery not started")
        if (!eng.isVerifiedPeer(peerIdentityId)) {
          val endpoint = NativeDiscoverySnapshot.peerJson(peerIdentityId)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?: throw IllegalStateException("No native discovery endpoint for ${peerIdentityId.take(12)}")
          val host = endpoint.optString("host").trim()
          val port = endpoint.optInt("port", 0)
          require(host.isNotBlank() && port in 1..65535) { "Native discovery endpoint is incomplete" }
          emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "connecting"))
          try {
            eng.connectQuicPeer(peerIdentityId, host, port, force = false)
            if (!eng.isVerifiedPeer(peerIdentityId)) throw IllegalStateException("QUIC not verified for ${peerIdentityId.take(12)} — wait for idhb")
            emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "connected"))
          } catch (error: Throwable) {
            emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "failed"))
            throw error
          }
        }
        val quic = eng.getQuicEngine() ?: throw IllegalStateException("QUIC engine missing")
        val connId = quic.controlConnectionIdForPeer(peerIdentityId)
          ?: throw IllegalStateException("No QUIC session for ${peerIdentityId.take(12)}")
        val meta = quic.pullChatFile(connId, fileId, messageId, offset, destPath) { transferred, total ->
          if (!NativeLanTransportDispatch.receiveChatFileProgress(fileId, transferred, total)) {
            emit("onFileProgress", mapOf("fileId" to fileId, "bytesTransferred" to transferred, "totalBytes" to total))
          }
        }
        complete(mapOf(
          "localUri" to if (destPath.startsWith("/")) "file://$destPath" else destPath,
          "fileName" to meta.optString("fileName"),
          "fileSize" to meta.optLong("fileSize"),
          "fileHash" to meta.optString("fileHash"),
        ), null)
      } catch (error: Throwable) { complete(null, error) }
    }
  }

  private fun prepareGroupDeliveryEnvelope(raw: String): Map<String, Any?> {
    val value = JSONObject(raw)
    val self = value.getString("selfIdentityId").trim()
    val peer = value.getString("peerIdentityId").trim()
    val group = value.getString("groupId").trim()
    val message = value.getString("messageId").trim()
    val plaintext = value.getString("plaintext")
    val epoch = value.getInt("groupEpoch")
    val createdAt = value.getLong("createdAt")
    val orderId = value.getString("orderId").trim()
    val messageType = value.getString("messageType").trim()
    val messageFrom = value.getString("messageFrom").trim()
    val installation = value.getString("senderInstallationId").trim()
    require(self.isNotBlank() && peer.isNotBlank() && peer != self && group.isNotBlank() && message.isNotBlank())
    require(epoch > 0 && plaintext.isNotEmpty() && orderId.isNotBlank() && installation.isNotBlank())
    val suppliedWire = if (value.isNull("sealedCiphertext")) null else value.optString("sealedCiphertext").takeIf { it.isNotBlank() }
    val wire = suppliedWire ?: groupPeerSessions.seal(self, peer, group, message, plaintext)["wire"] as String
    val conversation = if (value.isNull("conversationId")) null else value.optString("conversationId").takeIf { it.isNotBlank() }
    require(messageFrom == self && messageType in setOf("text", "file", "system"))
    require(conversation == null || conversation == "group:$group")
    val digest = "$message|$group|$epoch|$wire|$createdAt"
    val signingKey = identityKeyVault().read("identity.private.$self") ?: error("Identity signing key unavailable")
    val payload = linkedMapOf<String, Any?>(
      "protocolVersion" to 2,
      "messageId" to message,
      "groupId" to group,
      "groupEpoch" to epoch,
      "orderId" to orderId,
      "messageType" to messageType,
      "messageFrom" to messageFrom,
      "messageTo" to peer,
      "senderIdentityId" to self,
      "senderInstallationId" to installation,
      "createdAt" to createdAt,
      "nonce" to message,
      "ciphertext" to wire,
      "messageDigest" to digest,
      "sendSignature" to NativeMessageCrypto.sign(digest, signingKey),
    )
    if (conversation != null) payload["conversationId"] = conversation
    return mapOf("wire" to wire, "payload" to payload)
  }

  private fun prepareP2pDeliveryEnvelope(raw: String): Map<String, Any?> {
    val value = JSONObject(raw)
    val self = value.getString("selfIdentityId").trim()
    val peer = value.getString("peerIdentityId").trim()
    val conversation = value.getString("conversationId").trim()
    val message = value.getString("messageId").trim()
    val orderId = value.getString("orderId").trim()
    val messageType = value.getString("messageType").trim()
    val messageFrom = value.getString("messageFrom").trim()
    val installation = value.getString("senderInstallationId").trim()
    val createdAt = value.getLong("createdAt")
    val ciphertext = value.getString("ciphertext")
    val protocolVersion = value.getInt("protocolVersion")
    require(self.isNotBlank() && peer.isNotBlank() && peer != self && conversation == "p2p:${listOf(self, peer).sorted().joinToString(":")}" && message.isNotBlank())
    require(orderId.isNotBlank() && messageType in setOf("text", "file", "system") && messageFrom == self)
    require(installation.isNotBlank() && createdAt > 0 && ciphertext.isNotBlank() && protocolVersion in 1..2)
    val digest = "$message|$conversation|$ciphertext|$createdAt"
    val privateKey = identityKeyVault().read("identity.private.$self") ?: error("Identity signing key unavailable")
    return linkedMapOf(
      "protocolVersion" to protocolVersion,
      "messageId" to message,
      "conversationId" to conversation,
      "orderId" to orderId,
      "messageType" to messageType,
      "messageFrom" to messageFrom,
      "messageTo" to peer,
      "senderIdentityId" to self,
      "senderInstallationId" to installation,
      "createdAt" to createdAt,
      "nonce" to message,
      "ciphertext" to ciphertext,
      "messageDigest" to digest,
      "sendSignature" to NativeMessageCrypto.sign(digest, privateKey),
    )
  }

  private fun startDiscoveryNow(options: Map<String, Any?>) {
    val context = requireContext()
    val eng = ensureEngine(context)
    val ver = try {
      context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
    } catch (_: Exception) {
      "1.0.0"
    }
    LanWireMagic.bind(context, ver)
    QuicAttestationVerifier.expectedSigningCertSha256Hex =
      LanShell.pinnedSigningCertSha256().ifBlank { LanShell.signingCertSha256(context) }
    val identityId = options["identityId"] as? String ?: throw IllegalArgumentException("identityId required")
    val installationId = options["installationId"] as? String ?: ""
    val serviceType = (options["serviceType"] as? String) ?: "_qutiscytale._tcp."
    val sessionKey = "${identityId.trim().lowercase()}|$installationId|$serviceType"
    if (NativeDiscoverySnapshot.isRunning() && discoverySessionKey == sessionKey) {
      val active = engine ?: throw IllegalStateException("Discovery state has no engine")
      active.updateAdvertisedIdentity(
        nickname = options["nickname"] as? String,
        publicKey = options["publicKey"] as? String,
      )
      emit("onDiscoveryStateChanged", mapOf("running" to true, "identityId" to identityId))
      NativeLanTransportDispatch.notifyDiscoveryStarted()
      return
    }
    // Keep group-peer sessions for the selected identity across a transport
    // restart, but wipe other owners' process-only ratchets and DH ephemerals.
    groupPeerSessions.clearOtherOwners(identityId)
    groupHandshake.clearOtherOwners(identityId)
    selfIdentityId = identityId
    NativeDiscoverySnapshot.begin(identityId)
    // Populate the serving registry before listeners are brought up so a peer
    // cannot race the first file request against the restoration query.
    restoreAnnouncedFiles(context, identityId)
    eng.start(
      DiscoveryOptions(
        identityId = identityId,
        publicKey = options["publicKey"] as? String ?: "",
        nickname = options["nickname"] as? String ?: "Peer",
        installationId = installationId,
        serviceType = serviceType,
        heartbeatTs = (options["heartbeatTs"] as? Number)?.toLong() ?: 0L,
        heartbeatSig = options["heartbeatSig"] as? String ?: "",
      )
    )
    eng.setOnQuicSessionReady { peerId, quicFinger, connectionId ->
      pendingVerifiedQuic.remove(peerId)?.complete(Unit)
      NativeLanTransportDispatch.notifyGroupPeerReady(peerId)
      emit("onQuicSessionReady", mapOf(
        "peerIdentityId" to peerId,
        "quicFinger" to quicFinger,
        "connectionId" to connectionId,
      ))
    }
    NativeLanTransportDispatch.notifyDiscoveryStarted()
    discoverySessionKey = sessionKey
    startQuicHeartbeatSchedule()
    emit("onDiscoveryStateChanged", mapOf("running" to true, "identityId" to identityId))
  }

  private fun startDiscoveryAsync(options: Map<String, Any?>, promise: Promise) {
    io.execute {
      try {
        startDiscoveryNow(options)
        promise.resolve(null)
      } catch (error: Throwable) {
        Log.e(TAG, "startDiscovery failed", error)
        val stoppedIdentityId = NativeDiscoverySnapshot.stop()
        stopQuicHeartbeatSchedule()
        discoverySessionKey = null
        selfIdentityId = null
        emit("onDiscoveryStateChanged", mapOf("running" to false, "identityId" to (stoppedIdentityId ?: "")))
        promise.reject("E_LAN_START", error.message, error)
      }
    }
  }

  private fun emit(event: String, body: Map<String, Any?>): NativeDiscoverySnapshot.ReceiveResult {
    val nativeEvent = NativeDiscoverySnapshot.receive(event, body)
    // Discovery/session freshness is committed natively above for every
    // heartbeat. Notify native views and Hermes only for bounded UI
    // projections instead of waking every subscriber once per heartbeat.
    if (event == "onPeerDiscovered" && !nativeEvent.publishPeerProjection) {
      return nativeEvent
    }
    mainHandler.post {
      try {
        sendEvent(event, body)
      } catch (e: Exception) {
        Log.w(TAG, "emit $event failed", e)
      }
    }
    return nativeEvent
  }

  private fun jsonToMap(json: JSONObject): Map<String, Any?> {
    val map = HashMap<String, Any?>()
    val keys = json.keys()
    while (keys.hasNext()) {
      val key = keys.next()
      val value = json.get(key)
      map[key] = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> jsonToMap(value)
        is JSONArray -> {
          val list = ArrayList<Any?>()
          for (i in 0 until value.length()) {
            val item = value.get(i)
            list.add(
              when (item) {
                is JSONObject -> jsonToMap(item)
                JSONObject.NULL -> null
                else -> item
              }
            )
          }
          list
        }
        else -> value
      }
    }
    return map
  }

  private fun ensureEngine(context: android.content.Context): LanEngine {
    val existing = engine
    if (existing != null) return existing
    val created = LanEngine(
      appContext = context,
      fileStore = fileStore,
      onPeerDiscovered = { peer ->
        val peerEvent = mapOf(
            "identityId" to peer.identityId,
            "publicKey" to peer.publicKey,
            "nickname" to peer.nickname,
            "installationId" to peer.installationId,
            "host" to peer.host,
            "port" to peer.port,
            "capabilities" to peer.capabilities,
            "quicPort" to peer.quicPort,
            "quicCertFp" to peer.quicCertFp,
          )
        val discoveryEvent = emit("onPeerDiscovered", peerEvent)
        if (discoveryEvent.publishPeerProjection) {
          NativeLanTransportDispatch.notifyPeerMetadata(JSONObject(peerEvent).toString())
        }
        // Discovery routing and the authoritative liveness snapshot are now
        // committed before ChatThread claims newly due deliveries. Unchanged
        // periodic liveness refreshes do not bypass retry backoff.
        if (discoveryEvent.acceleratePeerDelivery) NativeLanTransportDispatch.notifyPeerDiscovered(peer.identityId)
      },
      onPeerLost = { identityId ->
        emit("onPeerLost", mapOf("identityId" to identityId))
      },
      onGroupHeartbeat = { hb ->
        NativeLanTransportDispatch.notifyGroupPeerReady(hb.identityId)
        val heartbeat = mapOf(
            "groupId" to hb.groupId,
            "mergleRoot" to hb.mergleRoot,
            "viewCode" to hb.viewCode,
            "committedGenerationId" to hb.committedGenerationId,
            "identityPub" to hb.identityPub,
            "identityId" to hb.identityId,
            "ts" to hb.ts,
            // Group heartbeats arrive on an already verified QUIC connection.
            // Keep its remote host in the native discovery route even when
            // the peer's separate LAN beacon has gone quiet.
            "host" to hb.fromHost,
          )
        // Native group reconciliation can consume the heartbeat without
        // bridging an Expo event. Keep the transport snapshot in sync on both
        // paths so online group members remain routable for chat delivery.
        val heartbeatRoute = NativeDiscoverySnapshot.receive("onGroupHeartbeat", heartbeat)
        if (heartbeatRoute.acceleratePeerDelivery) {
          NativeLanTransportDispatch.notifyPeerDiscovered(hb.identityId)
        }
        val nativelyReconciled = NativeLanTransportDispatch.notifyGroupHeartbeat(heartbeat)
        // Only bridge the packet when native ChatThread could not own its
        // reconciliation. Successful native heartbeats need no RN callback.
        if (!nativelyReconciled) emit("onGroupHeartbeat", heartbeat + ("nativeReconciled" to false))
      },
      onGroupPeerHello = { hello ->
        val payload = mapOf(
            "groupId" to hello.groupId,
            "fromIdentityId" to hello.fromIdentityId,
            "toIdentityId" to hello.toIdentityId,
            "identityPub" to hello.identityPub,
            "ephemeralPub" to hello.ephemeralPub,
            "ts" to hello.ts,
          )
        if (!NativeLanTransportDispatch.receiveGroupPeerHello(payload)) emit("onGroupPeerHello", payload)
      },
      onGroupDiscovered = { g ->
        emit(
          "onGroupDiscovered",
          mapOf(
            "groupId" to g.groupId,
            "groupName" to g.groupName,
            "groupType" to g.groupType,
            "groupEpoch" to g.groupEpoch,
            "host" to g.host,
            "port" to g.port,
            "hostIdentityId" to g.hostIdentityId,
          )
        )
      },
      onEnvelope = { type, payload, _ ->
        when (type) {
          LanProtocol.TYPE_MESSAGE, LanProtocol.TYPE_GROUP -> {
            if (!NativeLanTransportDispatch.receiveInboundChatMessage(payload.toString())) {
              emit("onMessageReceived", jsonToMap(JSONObject(payload.toString()).put("__nativeInbox", JSONObject.NULL)))
            }
          }
          LanProtocol.TYPE_GROUP_SYNC -> {
            if (!NativeLanTransportDispatch.receiveGroupSync(payload.toString())) {
              emit("onGroupSync", jsonToMap(payload))
            }
          }
          LanProtocol.TYPE_ACK -> {
            if (!NativeLanTransportDispatch.receiveInboundAck(payload.toString())) {
              emit("onAckReceived", jsonToMap(payload))
            }
          }
        }
      },
      onLog = { msg -> Log.d(TAG, msg) },
    )
    engine = created
    NativeLanTransportDispatch.attachAdvertisedIdentityUpdater { owner, nickname, publicKey ->
      if (selfIdentityId != owner) return@attachAdvertisedIdentityUpdater false
      io.execute {
        if (selfIdentityId == owner) {
          runCatching { created.updateAdvertisedIdentity(nickname, publicKey) }
            .onFailure { Log.w(TAG, "Could not update advertised identity", it) }
        }
      }
      true
    }
    NativeLanTransportDispatch.attachLocalEndpointProvider {
      val current = engine ?: return@attachLocalEndpointProvider null
      val host = current.getLocalIpv4()
      val port = current.getLocalPort()
      if (host.isNullOrBlank() || port !in 1..65535) null
      else mapOf(
        "host" to host,
        "port" to port,
        "quicPort" to current.getLocalQuicPort(),
        "quicCertFp" to (current.getQuicCertFingerprint() ?: ""),
      )
    }
    NativeLanTransportDispatch.attach { peerIdentityId, host, port, payloadJson, complete ->
      io.execute {
        try {
          if (!foregroundCapable) throw IllegalStateException("LAN send blocked outside foreground-capable state")
          if (host.isNotBlank() && port > 0) {
            created.noteRoutingHint(peerIdentityId, host, port)
            emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "connecting"))
            try {
              created.connectQuicPeer(peerIdentityId, host, port, force = false)
            } catch (error: Throwable) {
              emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "failed"))
              throw error
            }
            emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to if (created.isVerifiedPeer(peerIdentityId)) "connected" else "connecting"))
          }
          created.sendToPeer(peerIdentityId, LanProtocol.envelope(LanProtocol.TYPE_MESSAGE, JSONObject(payloadJson)))
          if (host.isNotBlank() && port > 0) created.rememberPeerEndpoint(peerIdentityId, host, port)
          complete(null)
        } catch (error: Throwable) { complete(error) }
      }
    }
    NativeLanTransportDispatch.attachReceipt { selfIdentityId, ciphertext, ackType, peerIdentityId, complete ->
      io.execute {
        try {
          if (!foregroundCapable) throw IllegalStateException("LAN receipt blocked outside foreground-capable state")
          sendReceiptAckWithEngine(created, selfIdentityId, ciphertext, ackType, peerIdentityId)
          complete(null)
        } catch (error: Throwable) { complete(error) }
      }
    }
    NativeLanTransportDispatch.attachMessageReceipt { self, message, type, peer, complete ->
      io.execute {
        try {
          check(foregroundCapable) { "LAN receipt blocked outside foreground-capable state" }
          require(self.isNotBlank() && message.isNotBlank() && peer.isNotBlank() && type in setOf("received", "delivered", "descriptor_received"))
          val createdAt = System.currentTimeMillis()
          val ackId = NativeMessageCrypto.sha256("qc-ack-id-v2|$message|$self|$peer|$type")
          val digest = listOf("qc-ack-v2", ackId, message, type, self, peer, createdAt.toString()).joinToString("|")
          val privateKey = identityKeyVault().read("identity.private.$self") ?: error("Identity signing key unavailable")
          val payload = mapToJson(mapOf("ackVersion" to 2, "ackId" to ackId, "targetMessageId" to message,
            "ackType" to type, "ackFrom" to self, "ackTo" to peer, "createdAt" to createdAt,
            "ackSignature" to NativeMessageCrypto.sign(digest, privateKey)))
          created.sendToPeer(peer, LanProtocol.envelope(LanProtocol.TYPE_ACK, payload))
          complete(null)
        } catch (error: Throwable) { complete(error) }
      }
    }
    NativeLanTransportDispatch.attachChatFilePuller { options, complete ->
      pullChatFileNative(options, complete)
    }
    NativeLanTransportDispatch.attachGroupDeliveryPreparer { raw ->
      JSONObject().apply {
        val prepared = prepareGroupDeliveryEnvelope(raw)
        put("wire", prepared["wire"])
        put("payload", mapToJson(prepared["payload"] as Map<*, *>))
      }.toString()
    }
    NativeLanTransportDispatch.attachSystem { raw, complete ->
      sendSystemMessageNativeRaw(requireContext().applicationContext, raw, complete)
    }
    NativeLanTransportDispatch.attachDiscoveryStopper {
      io.execute {
        runCatching { stopDiscoveryNow() }
      }
    }
    NativeLanTransportDispatch.attachDiscoveryStopperWithCompletion { complete ->
      io.execute {
        runCatching { stopDiscoveryNow() }
          .onSuccess { complete(null) }
          .onFailure(complete)
      }
    }
    NativeLanTransportDispatch.attachActiveDiscoveryStarterWithCompletion { complete ->
      io.execute {
        runCatching {
          val context = requireContext().applicationContext
          prepareNativeDiscoveryState(context)
          startDiscoveryNow(activeDiscoveryOptions(context))
        }.onSuccess { complete(null) }.onFailure(complete)
      }
    }
    NativeLanTransportDispatch.attachDiscoveryStateReader { NativeDiscoverySnapshot.isRunning() }
    NativeLanTransportDispatch.attachDiscoveryStateSetter { running, complete ->
      io.execute {
        try {
          if (running) {
            val context = requireContext().applicationContext
            prepareNativeDiscoveryState(context)
            startDiscoveryNow(activeDiscoveryOptions(context))
          } else {
            stopDiscoveryNow()
          }
          complete(null)
        } catch (error: Throwable) {
          if (running) {
            val stoppedIdentityId = NativeDiscoverySnapshot.stop()
            stopQuicHeartbeatSchedule()
            discoverySessionKey = null
            selfIdentityId = null
            emit("onDiscoveryStateChanged", mapOf("running" to false, "identityId" to (stoppedIdentityId ?: "")))
          }
          complete(error)
        }
      }
    }
    NativeLanTransportDispatch.attachDiscoveryWifiDisplayReader {
      val context = requireContext().applicationContext
      val wifiReader = engine ?: LanEngine(
        appContext = context,
        fileStore = fileStore,
        onPeerDiscovered = {},
        onPeerLost = {},
        onEnvelope = { _, _, _ -> },
      )
      val prefix = wifiReader.getWifiBssid().orEmpty().split(':').filter(String::isNotBlank)
        .take(3).joinToString(":").let { if (it.isBlank()) "" else "$it…" }
      mapOf("wifiName" to wifiReader.getWifiSsid().orEmpty(), "bssidShort" to prefix)
    }
    NativeLanTransportDispatch.attachGroupSyncSender { payload, complete ->
      io.execute {
        val current = engine
        if (current == null) complete(IllegalStateException("Discovery not started"))
        else sendGroupSyncWithEngine(current, payload, complete)
      }
    }
    NativeLanTransportDispatch.attachGroupPeerHandshake(
      ensure = { self, peer, group -> groupHandshake.ensure(self, peer, group) },
      accept = { self, peer, group, ephemeral -> groupHandshake.accept(self, peer, group, ephemeral) },
      has = { self, peer, group -> groupHandshake.has(self, peer, group) },
      send = { self, peer, group, ephemeral, complete -> sendSignedGroupPeerHelloInternal(self, peer, group, ephemeral, complete) },
    )
    NativeLanTransportDispatch.attachGroupPeerSessionClearer { self, peer, group ->
      groupPeerSessions.clearPair(self, peer, group)
      groupHandshake.clearPair(self, peer, group)
    }
    return created
  }

  private fun sendSignedGroupPeerHelloInternal(
    selfRaw: String,
    peerRaw: String,
    groupRaw: String,
    ephemeralRaw: String,
    complete: (Throwable?) -> Unit,
  ) {
    io.execute {
      try {
        if (!foregroundCapable) throw IllegalStateException("LAN send blocked outside foreground-capable state")
        val self = selfRaw.trim()
        val peer = peerRaw.trim()
        val group = groupRaw.trim()
        val ephemeralPub = ephemeralRaw.trim()
        require(self.isNotBlank() && peer.isNotBlank() && peer != self && group.isNotBlank() && ephemeralPub.isNotBlank())
        require(selfIdentityId.equals(self, ignoreCase = true)) { "Group peer hello owner does not match the active identity" }
        val identityPub = identityPublicKey(requireContext().applicationContext, self)
        val timestamp = System.currentTimeMillis()
        val signed = QuicLinkHeartbeat.groupPeerHelloCanonical(group, self, peer, ephemeralPub, timestamp)
        val privateKey = identityKeyVault().read("identity.private.$self")
          ?: throw IllegalStateException("Identity signing key unavailable")
        val payload = JSONObject()
          .put("groupId", group)
          .put("toIdentityId", peer)
          .put("identityPub", identityPub)
          .put("ephemeralPub", ephemeralPub)
          .put("ts", timestamp)
          .put("sig", NativeMessageCrypto.sign(signed, privateKey))
        val eng = engine ?: throw IllegalStateException("Discovery not started")
        eng.sendQuicGroupPeerHello(peer, payload)
        mainHandler.post { complete(null) }
      } catch (error: Throwable) {
        mainHandler.post { complete(error) }
      }
    }
  }

  /** Native ChatThread group-sync path; payload comes from its authoritative SQLite state. */
  private fun sendGroupSyncWithEngine(eng: LanEngine, payloadRaw: String, complete: (Throwable?) -> Unit) {
    try {
      if (!foregroundCapable) throw IllegalStateException("LAN send blocked outside foreground-capable state")
      val payload = JSONObject(payloadRaw)
      val owner = selfIdentityId
      require(!owner.isNullOrBlank() && payload.optString("initiatedBy").equals(owner, ignoreCase = true)) {
        "Group sync owner does not match the active LAN identity"
      }
      if (!owner.isNullOrBlank()) {
        val livePeers = JSONArray(NativeDiscoverySnapshot.liveOutboxPeers(System.currentTimeMillis(), 5_000L, 8_000L))
        for (index in 0 until livePeers.length()) {
          val peer = livePeers.optJSONObject(index) ?: continue
          val peerId = peer.optString("identityId").trim()
          val host = peer.optString("host").trim()
          val port = peer.optInt("port", 0)
          if (peerId.isBlank() || peerId.equals(owner, ignoreCase = true) || host.isBlank() || port !in 1..65535) continue
          try {
            eng.noteRoutingHint(peerId, host, port)
            if (!eng.isVerifiedPeer(peerId)) eng.connectQuicPeer(peerId, host, port, force = false)
          } catch (error: Exception) {
            Log.d(TAG, "group sync peer connect skipped id=${peerId.take(8)}: ${error.message}")
          }
        }
      }
      eng.broadcast(LanProtocol.envelope(LanProtocol.TYPE_GROUP_SYNC, payload), excludeIdentityId = owner)
      complete(null)
    } catch (error: Throwable) { complete(error) }
  }

  /** Shared native system-message send path for JS and other native modules. */
  private fun sendSystemMessageNativeRaw(
    context: android.content.Context,
    raw: String,
    complete: (Throwable?) -> Unit,
  ) {
    io.execute {
      try {
        if (!foregroundCapable) throw IllegalStateException("LAN send blocked outside foreground-capable state")
        val value = JSONObject(raw)
        val requestedSelf = value.optString("selfIdentityId").trim()
        val (self, installation) = activeSystemSender(context)
        val peer = value.getString("peerIdentityId").trim()
        val prefix = value.getString("prefix")
        val bodyJson = SystemMessageBody.encode(value)
        val host = value.optString("host").trim()
        val port = value.optInt("port", 0)
        val suppliedEncPublicKey = value.optString("recipientEncPublicKey").trim()
        val recipientEncPublicKey = suppliedEncPublicKey.ifBlank {
          runCatching { peerEncryptionPublicKey(context, peer) }.getOrDefault("")
        }
        val requireEncrypted = value.optBoolean("requireEncrypted", false)
        require(requestedSelf.isBlank() || requestedSelf == self) { "System-send owner is not the active identity" }
        require(peer.isNotBlank() && prefix.isNotBlank())
        require(bodyJson.isNotBlank())
        val messageId = NativeMessageCrypto.hex(ByteArray(16).also(java.security.SecureRandom()::nextBytes))
        val createdAt = System.currentTimeMillis()
        val systemText = "$prefix$bodyJson"
        var protocolVersion = 1
        var ciphertext = systemText
        if (recipientEncPublicKey.isNotBlank()) {
          val sealed = runCatching {
            NativeMessageCrypto.sealPrekey(recipientEncPublicKey, SystemMessageBody.sealedInner(systemText, messageId), self)
          }.getOrNull()
          if (sealed != null) {
            val header = JSONObject()
              .put("magic", "qc1")
              .put("protocolVersion", 2)
              .put("outerType", "prekey_sealed")
              .put("fromIdentityId", self)
              .put("ephPublicKey", sealed.getValue("ephPublicKey"))
            ciphertext = JSONObject().put("h", header).put("b", sealed.getValue("sealed")).toString()
            protocolVersion = 2
          } else if (requireEncrypted) {
            throw IllegalStateException("Encrypted system channel unavailable")
          }
        } else if (requireEncrypted) {
          throw IllegalStateException("Encrypted system channel unavailable")
        }
        val digest = "$messageId|system|$createdAt"
        val privateKey = runCatching { identityKeyVault().read("identity.private.$self") }.getOrNull()
        val signature = if (privateKey.isNullOrBlank()) "" else runCatching { NativeMessageCrypto.sign(digest, privateKey) }.getOrDefault("")
        val packet = JSONObject()
          .put("protocolVersion", protocolVersion)
          .put("messageId", messageId)
          .put("orderId", createdAt.toString())
          .put("messageType", "system")
          .put("messageFrom", self)
          .put("messageTo", peer)
          .put("senderIdentityId", self)
          .put("senderInstallationId", installation)
          .put("createdAt", createdAt)
          .put("nonce", messageId)
          .put("ciphertext", ciphertext)
          .put("messageDigest", digest)
          .put("sendSignature", signature)
          .toString()
        NativeLanTransportDispatch.sendP2pMessage(peer, host, port, packet, complete)
      } catch (error: Throwable) {
        complete(error)
      }
    }
  }

  private fun requireContext(): android.content.Context {
    return appContext.reactContext?.applicationContext
      ?: throw IllegalStateException("React context unavailable")
  }

  private fun mapToJson(map: Map<*, *>): JSONObject {
    val json = JSONObject()
    for ((k, v) in map) {
      val key = k?.toString() ?: continue
      json.put(
        key,
        when (v) {
          null -> JSONObject.NULL
          is Map<*, *> -> mapToJson(v)
          is List<*> -> JSONArray(v)
          else -> v
        }
      )
    }
    return json
  }

  /** Validate local migration sources and keep transfer keys inside native code. */
  private fun prepareMigrationMediaEntries(entriesJson: String): String {
    val entries = JSONArray(entriesJson)
    require(entries.length() <= 20_000) { "Too many migration media entries" }
    val random = SecureRandom()
    val announcedIds = mutableListOf<String>()
    val tickets = JSONArray()
    fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    try {
      for (index in 0 until entries.length()) {
        val entry = entries.getJSONObject(index)
        val target = entry.getString("target")
        require(target in setOf("chat", "shared", "plaza")) { "Invalid migration media target" }
        val targetFileId = entry.getString("targetFileId").trim()
        require(targetFileId.isNotBlank() && targetFileId.length <= 160) { "Invalid migration media ID" }
        val path = uriToPath(entry.getString("localUri"))
        val file = File(path)
        require(file.isFile && file.canRead()) { "Migration media is unavailable: ${entry.optString("fileName")}" }
        val expectedSize = entry.getLong("fileSize")
        require(expectedSize >= 0L && file.length() == expectedSize) { "Migration media size changed: ${entry.optString("fileName")}" }
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
          }
        }
        val fileHash = hex(digest.digest())
        require(fileHash.equals(entry.getString("fileHash"), ignoreCase = true)) {
          "Migration media integrity check failed: ${entry.optString("fileName")}"
        }
        val fileId = java.util.UUID.randomUUID().toString().replace("-", "")
        val fileTicket = ByteArray(16).also(random::nextBytes).let(::hex)
        val contentKey = ByteArray(32).also(random::nextBytes).let(::hex)
        val expiresAt = System.currentTimeMillis() + 60L * 60L * 1000L
        fileStore.put(AnnouncedFile(
          fileId = fileId,
          fileTicket = fileTicket,
          localPath = path,
          fileName = entry.optString("fileName").ifBlank { file.name },
          fileSize = expectedSize,
          fileHash = fileHash,
          expiredAt = expiresAt,
          contentKeyHex = contentKey,
        ))
        announcedIds.add(fileId)
        tickets.put(JSONObject()
          .put("target", target)
          .put("targetFileId", targetFileId)
          .put("fileId", fileId)
          .put("fileTicket", fileTicket)
          .put("fileName", entry.optString("fileName").ifBlank { file.name })
          .put("fileSize", expectedSize)
          .put("fileHash", fileHash)
          .put("contentKey", contentKey)
          .put("expiredAt", expiresAt))
      }
      return tickets.toString()
    } catch (error: Exception) {
      announcedIds.forEach(fileStore::remove)
      throw error
    }
  }

  /** Seal and advertise the staged migration bundle, then send mig_ready natively. */
  private fun sendMigrationBundleNative(options: Map<String, Any?>, complete: (Throwable?) -> Unit) {
    io.execute {
      var fileId: String? = null
      var destination: File? = null
      val finished = java.util.concurrent.atomic.AtomicBoolean(false)
      fun finish(error: Throwable?) {
        if (!finished.compareAndSet(false, true)) return
        if (error != null) {
          fileId?.let(fileStore::remove)
          destination?.let { runCatching { it.delete() } }
        }
        complete(error)
      }
      try {
        if (!foregroundCapable) throw IllegalStateException("LAN migration send blocked outside foreground-capable state")
        val context = requireContext().applicationContext
        val inputUri = options["inputUri"] as? String ?: throw IllegalArgumentException("Migration bundle URI required")
        val sessionId = (options["sessionId"] as? String).orEmpty().trim()
        val selfId = (options["selfIdentityId"] as? String).orEmpty().trim().lowercase()
        val peerId = (options["peerIdentityId"] as? String).orEmpty().trim().lowercase()
        val host = (options["host"] as? String).orEmpty().trim()
        val port = (options["port"] as? Number)?.toInt() ?: 0
        val prefix = (options["prefix"] as? String).orEmpty().trim()
        require(sessionId.matches(Regex("[a-fA-F0-9]{16}"))) { "Invalid migration session ID" }
        require(selfId.matches(Regex("[a-f0-9]{32}")) && peerId.matches(Regex("[a-f0-9]{32}")) && selfId != peerId) {
          "Invalid migration identities"
        }
        require(prefix.isNotBlank()) { "Migration-ready prefix is required" }
        val inputPath = uriToPath(inputUri)
        require(File(inputPath).isFile) { "Migration export staging file is unavailable" }
        val outputDirectory = File(context.cacheDir, "migration-export").apply { mkdirs() }
        val fileName = "lanlocalchat-migration-$sessionId.bin"
        val output = File(outputDirectory, fileName).canonicalFile
        require(output.parentFile == outputDirectory.canonicalFile) { "Invalid migration export destination" }
        destination = output
        val sealed = NativeMigrationCrypto.sealFile(
          sessionId,
          "mig-blob|$sessionId",
          inputUri,
          Uri.fromFile(output).toString(),
          context.cacheDir,
        )
        val size = (sealed["fileSize"] as? Number)?.toLong() ?: output.length()
        val hash = (sealed["fileHash"] as? String)?.lowercase()
          ?: throw IllegalStateException("Migration file hash is unavailable")
        require(size == output.length() && size > 0L) { "Migration file output is incomplete" }
        val id = java.util.UUID.randomUUID().toString().replace("-", "")
        fileId = id
        val ticket = ByteArray(16).also(SecureRandom()::nextBytes)
          .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val expiresAt = System.currentTimeMillis() + 60L * 60L * 1000L
        fileStore.put(AnnouncedFile(
          fileId = id,
          fileTicket = ticket,
          localPath = output.path,
          fileName = fileName,
          fileSize = size,
          fileHash = hash,
          expiredAt = expiresAt,
          contentKeyHex = null,
        ))
        val systemMessage = JSONObject()
          .put("selfIdentityId", selfId)
          .put("peerIdentityId", peerId)
          .put("prefix", prefix)
          .put("host", host)
          .put("port", port)
          .put("body", JSONObject()
            .put("sessionId", sessionId)
            .put("fileId", id)
            .put("fileTicket", ticket)
            .put("fileName", fileName)
            .put("fileSize", size)
            .put("fileHash", hash))
          .toString()
        sendSystemMessageNativeRaw(context, systemMessage, ::finish)
      } catch (error: Throwable) {
        finish(error)
      }
    }
  }

  /** Pull the approved migration bundle while its one-time file ticket stays in native memory. */
  private fun pullMigrationBundleNative(
    options: Map<String, Any?>,
    progress: (Long, Long) -> Unit,
    complete: (Map<String, Any?>?, Throwable?) -> Unit,
  ) {
    io.execute {
      var destination: File? = null
      try {
        if (!foregroundCapable) throw IllegalStateException("LAN migration pull blocked outside foreground-capable state")
        val sessionId = (options["sessionId"] as? String).orEmpty().trim().lowercase()
        val fileId = (options["fileId"] as? String).orEmpty().trim().lowercase()
        val fileTicket = (options["fileTicket"] as? String).orEmpty().trim().lowercase()
        val fileName = (options["fileName"] as? String).orEmpty().trim().take(180)
        val expectedSize = (options["fileSize"] as? Number)?.toLong() ?: 0L
        val expectedHash = (options["fileHash"] as? String).orEmpty().trim().lowercase()
        val host = (options["host"] as? String).orEmpty().trim()
        val quicPort = (options["quicPort"] as? Number)?.toInt() ?: 0
        val peerId = (options["peerIdentityId"] as? String).orEmpty().trim().lowercase()
        val certFp = (options["quicCertFp"] as? String).orEmpty().trim().lowercase()
        require(sessionId.matches(Regex("^[a-f0-9]{16}$"))) { "Invalid migration session ID" }
        require(fileId.matches(Regex("^[a-f0-9]{32}$")) && fileTicket.matches(Regex("^[a-f0-9]{32}$"))) { "Invalid migration file ticket" }
        require(expectedSize > 0L && expectedHash.matches(Regex("^[a-f0-9]{64}$"))) { "Invalid migration file metadata" }
        require(host.isNotBlank() && host.length <= 255 && quicPort in 1..65535) { "Invalid migration endpoint" }
        require(peerId.matches(Regex("^[a-f0-9]{32}$")) && certFp.matches(Regex("^[a-f0-9]{64}$"))) { "Invalid migration peer pin" }
        val eng = engine ?: throw IllegalStateException("Discovery not started")
        if (!eng.isVerifiedPeer(peerId)) throw IllegalStateException("Migration peer is no longer QUIC-verified")
        val peer = eng.getPeer(peerId) ?: throw IllegalStateException("Migration peer is unavailable")
        require(peer.quicCertFp.equals(certFp, ignoreCase = true)) { "Migration peer certificate pin changed" }
        val quic = eng.getQuicEngine() ?: throw IllegalStateException("QUIC engine missing")
        val cache = File(requireContext().cacheDir, "migration-import").apply { mkdirs() }
        val outputFile = File(cache, "migration-$sessionId.bin").canonicalFile
        require(outputFile.parentFile == cache.canonicalFile) { "Invalid migration bundle destination" }
        if (outputFile.exists()) require(outputFile.delete()) { "Could not replace the previous migration bundle" }
        destination = outputFile
        val metadata = quic.pullFile(
          host = peer.host.ifBlank { host },
          quicPort = peer.quicPort.takeIf { it > 0 } ?: quicPort,
          expectedCertFp = certFp,
          fileTicket = fileTicket,
          destinationPath = outputFile.path,
          contentKeyHex = null,
          onProgress = { transferred, total ->
            progress(transferred, total)
          },
        )
        val actualSize = outputFile.length()
        require(outputFile.isFile && actualSize == expectedSize) { "Migration bundle size mismatch" }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        outputFile.inputStream().buffered().use { input ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
          }
        }
        val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
        require(actualHash == expectedHash) { "Migration bundle hash mismatch" }
        destination = null // Keep the verified bundle for the importer.
        complete(mapOf(
          "localUri" to Uri.fromFile(outputFile).toString(),
          "fileId" to fileId,
          "fileName" to fileName.ifBlank { metadata.optString("fileName").ifBlank { "Migration" } },
          "fileSize" to actualSize,
          "fileHash" to actualHash,
        ), null)
      } catch (error: Throwable) {
        destination?.let { partial -> if (partial.exists()) partial.delete() }
        complete(null, error)
      }
    }
  }

  private fun sendReceiptAckWithEngine(
    eng: LanEngine,
    selfIdentityId: String,
    ciphertext: String,
    ackType: String,
    peerIdentityId: String,
  ) {
    val self = selfIdentityId.trim()
    val peer = peerIdentityId.trim()
    require(self.isNotBlank() && peer.isNotBlank() && ciphertext.isNotBlank())
    require(ackType in setOf("descriptor_received", "delivered", "received"))
    val token = NativeMessageCrypto.sha256("qc-receipt-v3|$ciphertext")
    val digest = "qc-ack-v3|$token|$ackType"
    val privateKey = identityKeyVault().read("identity.private.$self") ?: error("Identity signing key unavailable")
    val payload = mapOf(
      "ackVersion" to 3,
      "ackType" to ackType,
      "receiptToken" to token,
      "ackSignature" to NativeMessageCrypto.sign(digest, privateKey),
    )
    eng.sendToPeer(peer, LanProtocol.envelope(LanProtocol.TYPE_ACK, mapToJson(payload)))
  }

  override fun definition() = ModuleDefinition {
    Name("LanTransport")
    OnCreate {
      NativeLanTransportDispatch.attachLocalServiceStateReader {
        when {
          !foregroundCapable -> "foreground"
          !LanWifiNetwork.isLanWifiAvailable(requireContext().applicationContext) -> "wifi"
          else -> {
            val current = engine
            if (current == null) "idle"
            else if (!current.getLocalIpv4().isNullOrBlank() && current.getLocalPort() in 1..65535) "ready" else "starting"
          }
        }
      }
      networkStateMonitor?.close()
      networkStateMonitor = NativeNetworkStateMonitor(
        requireContext().applicationContext,
        onChanged = { connected ->
          emit("onNetworkChanged", mapOf("connected" to connected))
          reconcilePlazaSession("network-change")
        },
        onLanChanged = NativeLanTransportDispatch::notifyLanState,
      )
      NativeLanTransportDispatch.attachBssidPreferenceAccess(
        reader = {
          val context = requireContext().applicationContext
          val legacyKey = "qc.findMoreWithBssid.v1"
          val legacy = runCatching { NativeLegacySecureStoreSecret.read(context, legacyKey) }.getOrNull()
          discoveryPrefs().load("bssid", legacy).also {
            if (legacy != null) runCatching { NativeLegacySecureStoreSecret.delete(context, legacyKey) }
            applyDiscoveryPreference("bssid", it)
          }
        },
        writer = { enabled ->
          val prefs = discoveryPrefs()
          synchronized(prefs) {
            prefs.save("bssid", enabled)
            applyDiscoveryPreference("bssid", enabled)
          }
        },
      )
      NativeLanTransportDispatch.attachAutoDiscoveryPreferenceAccess(
        reader = {
          val context = requireContext().applicationContext
          val legacyKey = "qc.autoDiscover.v1"
          val legacy = runCatching { NativeLegacySecureStoreSecret.read(context, legacyKey) }.getOrNull()
          discoveryPrefs().load("autoDiscovery", legacy).also {
            if (legacy != null) runCatching { NativeLegacySecureStoreSecret.delete(context, legacyKey) }
          }
        },
        writer = { enabled -> discoveryPrefs().save("autoDiscovery", enabled) },
      )
    }
    NativeLanTransportDispatch.attachInboundChatFallbackEmitter { raw, senderContext ->
      runCatching {
        val payload = JSONObject(raw).put("__nativeInbox", JSONObject.NULL)
        if (!senderContext.isNullOrBlank()) {
          payload.put("__nativeInbox", JSONObject(senderContext))
        }
        emit("onMessageReceived", jsonToMap(payload))
      }
    }
    // Membership changes are committed by ChatThread's native SQLite layer.
    // Re-read that committed state and update the UDP subscription directly,
    // without waiting for PlazaProvider to round-trip through JS.
    NativeLanTransportDispatch.attachPlazaSubscriptionSync {
      val context = requireContext().applicationContext
      syncPlazaSession(readPlazaSyncState(context), null)
    }
    NativeLanTransportDispatch.attachPlazaEnabledSetter { enabled, complete ->
      val context = requireContext().applicationContext
      io.execute {
        runCatching {
          val state = writePlazaUdpEnabled(context, enabled)
          syncPlazaSession(state, null)
          NativeLanTransportDispatch.getPlazaSessionProjection()
            ?: NativeLanTransportDispatch.PlazaSessionProjection(state.owner, state.enabled, false)
        }.onSuccess { complete(it, null) }.onFailure {
          Log.w(TAG, "Could not update Plaza preference", it)
          complete(null, it)
        }
      }
    }
    NativeLanTransportDispatch.attachGroupChannelOnlineEvaluator { groupType, boundLanHint ->
      evaluateGroupChannelOnline(requireContext().applicationContext, groupType, boundLanHint)
    }
    registerNativeP2pEnvelopeOpen(
      contextForCall = { requireContext() },
      ensureSession = { self, peer -> ensureP2pSessionForNativeChat(self, peer) },
      openSession = { self, peer, sealed, dh, n, pn, aad ->
        p2pSessions().open(self, peer, sealed, dh, n, pn, aad)["plaintext"] as? String
          ?: error("P2P session plaintext missing")
      },
    )
    NativeLanTransportDispatch.attachP2pEnvelopeOpener { self, peer, wire, aad ->
      openNativeP2pEnvelope(
        requireContext().applicationContext,
        self,
        peer,
        wire,
        aad,
        { from, to -> ensureP2pSessionForNativeChat(from, to) },
        { from, to, sealed, dh, n, pn, associated ->
          p2pSessions().open(from, to, sealed, dh, n, pn, associated)["plaintext"] as? String
            ?: error("P2P session plaintext missing")
        },
      )
    }
    NativeLanTransportDispatch.attachGroupPeerBodyOpener { self, peer, group, message, wire ->
      groupPeerSessions.open(self, peer, group, message, wire)
    }
    NativeLanTransportDispatch.attachGroupContentOpener { group, sender, message, generation, sequence, wire ->
      openNativeGroupContent(requireContext().applicationContext, group, sender, message, generation, sequence, wire)
    }
    registerNativeMigrationCrypto { requireContext().applicationContext }
    NativeLanTransportDispatch.attachP2pSessionEnsurer { self, peer -> ensureP2pSessionForNativeChat(self, peer) }
    NativeLanTransportDispatch.attachP2pSessionClearer { self, peer -> p2pSessions().clear(self, peer) }
    NativeLanTransportDispatch.attachP2pTextPreparer { raw -> prepareP2pTextEnvelope(raw) }
    NativeLanTransportDispatch.attachP2pDeliveryPreparer { raw -> mapToJson(prepareP2pDeliveryEnvelope(raw)).toString() }
    NativeLanTransportDispatch.attachChatFileAnnouncer { options ->
      val localUri = options["localUri"] as? String ?: throw IllegalArgumentException("localUri required")
      val fileTicket = options["fileTicket"] as? String ?: throw IllegalArgumentException("fileTicket required")
      val fileId = options["fileId"] as? String ?: fileTicket
      val path = uriToPath(localUri)
      val file = File(path)
      require(file.isFile) { "Announced chat file is unavailable" }
      fileStore.put(AnnouncedFile(
        fileId = fileId,
        fileTicket = fileTicket,
        localPath = path,
        fileName = options["fileName"] as? String ?: file.name,
        fileSize = (options["fileSize"] as? Number)?.toLong() ?: file.length(),
        fileHash = options["fileHash"] as? String ?: "",
        expiredAt = (options["expiredAt"] as? Number)?.toLong() ?: 0L,
        contentKeyHex = (options["contentKey"] as? String)?.takeIf { it.isNotBlank() }
          ?: identityKeyVault().read("file.content.$fileId")?.takeIf { it.isNotBlank() },
      ))
    }
    NativeLanTransportDispatch.attachChatFileRemover { fileId -> fileStore.remove(fileId) }
    NativeLanTransportDispatch.attachMigrationMediaPreparer(::prepareMigrationMediaEntries)
    NativeLanTransportDispatch.attachMigrationCrypto(NativeMigrationCrypto::derive, NativeMigrationCrypto::seal, NativeMigrationCrypto::open, NativeMigrationCrypto::clear)
    NativeLanTransportDispatch.attachMigrationMediaRemover { raw ->
      val values = JSONArray(raw)
      for (index in 0 until values.length()) {
        values.optJSONObject(index)?.optString("fileId")?.takeIf { it.isNotBlank() }?.let(fileStore::remove)
      }
    }
    NativeLanTransportDispatch.attachMigrationBundleSender(::sendMigrationBundleNative)
    NativeLanTransportDispatch.attachMigrationBundlePuller(::pullMigrationBundleNative)
    NativeLanTransportDispatch.attachMigrationBundleRemover { rawSessionId ->
      val sessionId = rawSessionId.trim().lowercase()
      if (sessionId.matches(Regex("^[a-f0-9]{16}$"))) {
        val cache = File(requireContext().cacheDir, "migration-import").canonicalFile
        val target = File(cache, "migration-$sessionId.bin").canonicalFile
        if (target.parentFile == cache && target.exists()) target.delete()
      }
    }
    NativeLanTransportDispatch.attachP2pRecoverySealer { raw ->
      val value = JSONObject(raw)
      val self = value.getString("selfIdentityId").trim()
      val peer = value.getString("peerIdentityId").trim()
      val encPublic = value.getString("peerEncPublicKey").trim().lowercase()
      require(self.isNotBlank() && peer.isNotBlank() && self != peer)
      require(encPublic.matches(Regex("[0-9a-f]{64}"))) { "Peer encryption key is invalid" }
      val inner = value.getString("inner")
      p2pSessions().clear(self, peer)
      val sealed = NativeMessageCrypto.sealPrekey(encPublic, inner, self)
      val header = JSONObject()
        .put("magic", "qc1")
        .put("protocolVersion", 2)
        .put("outerType", "prekey_sealed")
        .put("fromIdentityId", self)
        .put("ephPublicKey", sealed.getValue("ephPublicKey"))
      JSONObject().put("h", header).put("b", sealed.getValue("sealed")).toString()
    }

    Events(
      "onPeerDiscovered",
      "onPeerLost",
      "onGroupDiscovered",
      "onGroupLost",
      "onMessageReceived",
      "onAckReceived",
      "onGroupSync",
      "onGroupHeartbeat",
      "onGroupPeerHello",
      "onQuicSessionReady",
      "onConnectionStateChanged",
      "onFileProgress",
      "onMigrationMediaProgress",
      "onForegroundStateChanged",
      "onDiscoveryStateChanged",
      "onPlazaPacket",
      "onPlazaReceiveFailed",
      "onPlazaDirectoryChanged",
      "onPlazaSessionStateChanged",
      "onRoomStateChanged",
      "onNetworkChanged"
    )

    OnDestroy {
      NativeLanTransportDispatch.attachLocalServiceStateReader(null)
      networkStateMonitor?.close()
      networkStateMonitor = null
      plazaDirectoryMonitoring = false
      mainHandler.removeCallbacks(plazaDirectoryRefresh)
      cancelPendingQuicVerifications("LAN transport module was destroyed")
      appContext.reactContext?.applicationContext?.cacheDir?.let { cacheDir ->
        File(cacheDir, "migration-import").listFiles()?.forEach { file ->
          if (file.name.matches(Regex("^migration-[a-f0-9]{16}\\.bin$"))) file.delete()
        }
      }
      NativeLanTransportDispatch.attach(null)
      NativeLanTransportDispatch.attachInboundChatFallbackEmitter(null)
      NativeLanTransportDispatch.attachPlazaSubscriptionSync(null)
      NativeLanTransportDispatch.attachPlazaEnabledSetter(null)
      NativeLanTransportDispatch.attachGroupChannelOnlineEvaluator(null)
      NativeLanTransportDispatch.attachPlaza(null)
      NativeLanTransportDispatch.attachReceipt(null)
      NativeLanTransportDispatch.attachMessageReceipt(null)
      NativeLanTransportDispatch.attachSystem(null)
      NativeLanTransportDispatch.attachDiscoveryStopper(null)
      NativeLanTransportDispatch.attachDiscoveryStopperWithCompletion(null)
      NativeLanTransportDispatch.attachActiveDiscoveryStarterWithCompletion(null)
      NativeLanTransportDispatch.attachDiscoveryStateReader(null)
      NativeLanTransportDispatch.attachDiscoveryStateSetter(null)
      NativeLanTransportDispatch.attachDiscoveryWifiDisplayReader(null)
      NativeLanTransportDispatch.attachBssidPreferenceAccess(null, null)
      NativeLanTransportDispatch.attachAutoDiscoveryPreferenceAccess(null, null)
      NativeLanTransportDispatch.attachAdvertisedIdentityUpdater(null)
      NativeLanTransportDispatch.attachGroupSyncSender(null)
      NativeLanTransportDispatch.attachGroupPeerHandshake(null, null, null, null)
      NativeLanTransportDispatch.attachGroupPeerSessionClearer(null)
      NativeLanTransportDispatch.attachP2pTextPreparer(null)
      NativeLanTransportDispatch.attachP2pEnvelopeOpener(null)
      NativeLanTransportDispatch.attachGroupPeerBodyOpener(null)
      NativeLanTransportDispatch.attachGroupContentOpener(null)
      NativeLanTransportDispatch.attachP2pSessionEnsurer(null)
      NativeLanTransportDispatch.attachP2pSessionClearer(null)
      NativeLanTransportDispatch.attachP2pDeliveryPreparer(null)
      NativeLanTransportDispatch.attachChatFilePuller(null)
      NativeLanTransportDispatch.attachGroupDeliveryPreparer(null)
      NativeLanTransportDispatch.attachPlazaFileRemover(null)
      NativeLanTransportDispatch.attachChatFileAnnouncer(null)
      NativeLanTransportDispatch.attachChatFileRemover(null)
      NativeLanTransportDispatch.attachMigrationMediaPreparer(null)
      NativeLanTransportDispatch.attachMigrationCrypto(null, null, null, null)
      NativeLanTransportDispatch.attachMigrationMediaRemover(null)
      NativeLanTransportDispatch.attachMigrationBundleSender(null)
      NativeLanTransportDispatch.attachMigrationBundlePuller(null)
      NativeLanTransportDispatch.attachMigrationBundleRemover(null)
      NativeLanTransportDispatch.attachPlazaFilePreparer(null)
      NativeLanTransportDispatch.attachLocalEndpointProvider(null)
      NativeDiscoverySnapshot.stop()
      nativeRoom?.let { NativeRoomPresentation.clear(it); it.close() }; nativeRoom = null
      groupPeerSessions.clear(null)
      groupHandshake.clear(null)
      nativeP2p?.clearMemory(null)
      plaza?.stop()
      plaza = null
      plazaOwnerIdentity = null
      plazaSessionGeneration = 0L
      plazaFilesPruneRequested.set(false)
      engine?.stop()
      engine = null
      discoverySessionKey = null
      selfIdentityId = null
    }

    registerAvailabilityAndIdentityCryptoApi()
    registerSessionAndGroupCryptoApi()
    registerWifiAndDiscoveryApi()
    registerQuicAndIntegrityApi()
    registerMessagingAndDeliveryApi()
    registerFileTransferApi()
    registerRoomAndShellApi()
    registerShareAndSaveApi()
    OnActivityEntersForeground {
      foregroundCapable = true
      emit("onForegroundStateChanged", mapOf("isForegroundCapable" to true))
      reconcilePlazaSession("foreground")
      if (plazaDirectoryMonitoring) {
        mainHandler.removeCallbacks(plazaDirectoryRefresh)
        mainHandler.post(plazaDirectoryRefresh)
      }
      if (quicHeartbeatScheduled) { mainHandler.removeCallbacks(quicHeartbeatTick); mainHandler.post(quicHeartbeatTick) }
    }

    OnActivityEntersBackground {
      foregroundCapable = false
      mainHandler.removeCallbacks(plazaDirectoryRefresh)
      mainHandler.removeCallbacks(quicHeartbeatTick)
      emit("onForegroundStateChanged", mapOf("isForegroundCapable" to false))
    }
  }

  private fun ModuleDefinitionBuilder.registerAvailabilityAndIdentityCryptoApi() {
    Function("isAvailable") {
      true
    }
    Function("isDiscoveryRunning") { NativeDiscoverySnapshot.isRunning() }
    Function("getDiscoverySnapshot") { ownerIdentityId: String -> NativeDiscoverySnapshot.snapshot(ownerIdentityId) }
    Function("recordPeerTraffic") { identityId: String, timestamp: Double -> NativeDiscoverySnapshot.recordPeerTraffic(identityId, timestamp.toLong()) }
    Function("notePeerLive") { identityId: String, timestamp: Double -> NativeDiscoverySnapshot.notePeerLive(identityId, timestamp.toLong()) }
    Function("markPeerDead") { identityId: String, until: Double -> NativeDiscoverySnapshot.markPeerDead(identityId, until.toLong()) }
    Function("clearPeerDead") { identityId: String -> NativeDiscoverySnapshot.clearPeerDead(identityId) }
    Function("isPeerDead") { identityId: String, now: Double -> NativeDiscoverySnapshot.isPeerDead(identityId, now.toLong()) }
    Function("isPeerRecentlyLive") { identityId: String, now: Double, discoveryWindowMs: Double, inboundWindowMs: Double ->
      NativeDiscoverySnapshot.isPeerRecentlyLive(identityId, now.toLong(), discoveryWindowMs.toLong(), inboundWindowMs.toLong())
    }
    Function("isPeerOrPublicKeyRecentlyLive") { identityId: String, publicKey: String, now: Double, discoveryWindowMs: Double, inboundWindowMs: Double ->
      NativeDiscoverySnapshot.isPeerOrPublicKeyRecentlyLive(identityId, publicKey, now.toLong(), discoveryWindowMs.toLong(), inboundWindowMs.toLong())
    }
    Function("filterLiveOutboxPeers") { candidatesJson: String, now: Double, discoveryWindowMs: Double, inboundWindowMs: Double ->
      val candidates = JSONArray(candidatesJson)
      require(candidates.length() <= 256) { "Too many outbox peers" }
      val eligible = JSONArray()
      for (index in 0 until candidates.length()) {
        val candidate = candidates.optJSONObject(index) ?: continue
        val identityId = candidate.optString("identityId").trim()
        val host = candidate.optString("host").trim()
        val port = candidate.optInt("port", 0)
        if (identityId.isBlank() || host.isBlank() || host == "0.0.0.0" || port !in 1..65535) continue
        if (NativeDiscoverySnapshot.isPeerRecentlyLive(identityId, now.toLong(), discoveryWindowMs.toLong(), inboundWindowMs.toLong())) {
          eligible.put(candidate)
        }
      }
      eligible.toString()
    }
    Function("getLiveOutboxPeers") { now: Double, discoveryWindowMs: Double, inboundWindowMs: Double ->
      NativeDiscoverySnapshot.liveOutboxPeers(now.toLong(), discoveryWindowMs.toLong(), inboundWindowMs.toLong())
    }
    Function("recordGroupHeartbeatSeen") { groupId: String, identityId: String, timestamp: Double ->
      NativeDiscoverySnapshot.recordGroupHeartbeatSeen(groupId, identityId, timestamp.toLong())
    }
    Function("isGroupHeartbeatFresh") { groupId: String, identityId: String, now: Double, windowMs: Double ->
      NativeDiscoverySnapshot.isGroupHeartbeatFresh(groupId, identityId, now.toLong(), windowMs.toLong())
    }
    Function("clearGroupHeartbeats") { groupId: String -> NativeDiscoverySnapshot.clearGroupHeartbeats(groupId) }

    AsyncFunction("signMessage") { message: String, private: String -> NativeMessageCrypto.sign(message, private) }
    AsyncFunction("signStoredIdentityMessage") { identityId: String, message: String ->
      val privateKey = identityKeyVault().read("identity.private.$identityId") ?: error("Identity signing key unavailable")
      NativeMessageCrypto.sign(message, privateKey)
    }
    AsyncFunction("createReceiptAck") { selfIdentityId: String, ciphertext: String, ackType: String ->
      val self = selfIdentityId.trim()
      require(self.isNotBlank() && ciphertext.isNotBlank())
      require(ackType in setOf("descriptor_received", "delivered", "received"))
      val token = NativeMessageCrypto.sha256("qc-receipt-v3|$ciphertext")
      val digest = "qc-ack-v3|$token|$ackType"
      val privateKey = identityKeyVault().read("identity.private.$self") ?: error("Identity signing key unavailable")
      mapOf("ackVersion" to 3, "ackType" to ackType, "receiptToken" to token, "ackSignature" to NativeMessageCrypto.sign(digest, privateKey))
    }
    AsyncFunction("sendReceiptAck") { selfIdentityId: String, ciphertext: String, ackType: String, peerIdentityId: String, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          sendReceiptAckWithEngine(eng, selfIdentityId, ciphertext, ackType, peerIdentityId)
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_RECEIPT_ACK", e.message, e)
        }
      }
    }
    AsyncFunction("signStoredIdentitySecret") { name: String, message: String ->
      val privateKey = identityKeyVault().read(name) ?: error("Stored signing key unavailable")
      NativeMessageCrypto.sign(message, privateKey)
    }
    AsyncFunction("openStoredIdentityPrekey") { identityId: String, ephemeral: String, sealed: String, aad: String ->
      val privateKey = identityKeyVault().read("identity.enc.private.$identityId") ?: error("Identity encryption key unavailable")
      NativeMessageCrypto.openPrekey(privateKey, ephemeral, sealed, aad)
    }
    AsyncFunction("createIdentityKeyMaterial") {
      val (signPrivate, signPublic) = NativeMessageCrypto.ed25519Pair()
      val (encPrivate, encPublic) = NativeMessageCrypto.x25519Pair()
      val identityId = NativeMessageCrypto.sha256(signPublic).take(32)
      identityKeyVault().write("identity.private.$identityId", signPrivate)
      identityKeyVault().write("identity.enc.private.$identityId", encPrivate)
      mapOf("identityId" to identityId, "publicKey" to signPublic, "encPublicKey" to encPublic)
    }
    AsyncFunction("createIdentityEncKeyMaterial") { identityId: String ->
      require(identityId.isNotBlank())
      val (privateKey, publicKey) = NativeMessageCrypto.x25519Pair()
      identityKeyVault().write("identity.enc.private.$identityId", privateKey)
      mapOf("publicKey" to publicKey)
    }
    AsyncFunction("createGroupRootMaterial") { payload: String ->
      val (privateKey, publicKey) = NativeMessageCrypto.ed25519Pair()
      val handle = java.util.UUID.randomUUID().toString()
      identityKeyVault().write("pending.group.root.$handle", privateKey)
      mapOf("keyHandle" to handle, "publicKey" to publicKey, "signature" to NativeMessageCrypto.sign(payload, privateKey))
    }
    AsyncFunction("adoptGroupRootKey") { handle: String, groupId: String ->
      require(handle.isNotBlank() && groupId.isNotBlank())
      val pendingName = "pending.group.root.$handle"
      val privateKey = identityKeyVault().read(pendingName) ?: error("Pending group root key unavailable")
      identityKeyVault().write("group.root.private.$groupId", privateKey)
      identityKeyVault().delete(pendingName)
    }
    AsyncFunction("createGroupGrantKeyPair") { groupId: String ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      mapOf("publicKey" to NativeGroupGrantKeyStore.ensurePublicKey(context, groupId))
    }
    AsyncFunction("storeIdentitySecret") { name: String, value: String -> identityKeyVault().write(name, value) }
    AsyncFunction("storeIdentitySecrets") { raw: String ->
      val entries = JSONArray(raw)
      require(entries.length() <= 20_000) { "Too many vault entries" }
      val values = LinkedHashMap<String, String>()
      for (index in 0 until entries.length()) {
        val entry = entries.getJSONObject(index)
        val name = entry.getString("name").trim()
        val value = entry.getString("value")
        require(name.isNotBlank() && value.isNotEmpty())
        values[name] = value
      }
      identityKeyVault().writeMany(values)
    }
    AsyncFunction("loadIdentitySecret") { name: String -> identityKeyVault().read(name) }
    AsyncFunction("hasIdentitySecret") { name: String ->
      require(name.isNotBlank()) { "Vault key name is required" }
      identityKeyVault().contains(name)
    }
    AsyncFunction("loadIdentitySecrets") { raw: String ->
      val names = JSONArray(raw)
      require(names.length() <= 20_000) { "Too many vault keys" }
      val vault = identityKeyVault()
      val requested = (0 until names.length()).map { names.getString(it).trim() }
      require(requested.all { it.isNotBlank() }) { "Vault key name is required" }
      val values = JSONObject()
      vault.readMany(requested).forEach { (name, value) -> values.put(name, value) }
      values.toString()
    }
    AsyncFunction("deleteIdentitySecret") { name: String -> identityKeyVault().delete(name) }
    AsyncFunction("deleteIdentityKeyMaterial") { identityId: String ->
      require(identityId.isNotBlank())
      identityKeyVault().delete("identity.private.$identityId")
      identityKeyVault().delete("identity.enc.private.$identityId")
    }
    AsyncFunction("verifyMessage") { message: String, signature: String, public: String -> NativeMessageCrypto.verify(message, signature, public) }
    AsyncFunction("verifyGrantChain") { raw: String, groupRootPublicKey: String, groupId: String ->
      NativeMessageCrypto.verifyGrantChain(raw, groupRootPublicKey, groupId)
    }
    AsyncFunction("sealPrekey") { public: String, plain: String, aad: String -> NativeMessageCrypto.sealPrekey(public, plain, aad) }
    AsyncFunction("openPrekey") { private: String, ephemeral: String, sealed: String, aad: String -> NativeMessageCrypto.openPrekey(private, ephemeral, sealed, aad) }
    AsyncFunction("ensureP2pSession") { self: String, peer: String, publicKey: String, legacy: String? ->
      val privateKey = identityKeyVault().read("identity.enc.private.$self") ?: error("Encryption private key unavailable")
      p2pSessions().ensure(self, peer, privateKey, publicKey, legacy)
    }
    AsyncFunction("ensureP2pSessionFromDirectory") { self: String, peer: String, legacy: String? ->
      val context = requireContext().applicationContext
      val publicKey = peerEncryptionPublicKey(context, peer)
      val privateKey = identityKeyVault().read("identity.enc.private.$self") ?: error("Encryption private key unavailable")
      p2pSessions().ensure(self, peer, privateKey, publicKey, legacy)
    }
    AsyncFunction("ensureP2pSessionFromSecureStore") { selfRaw: String, peerRaw: String ->
      ensureP2pSessionForNativeChat(selfRaw, peerRaw)
    }
    AsyncFunction("sealP2pSession") { self: String, peer: String, plain: String, aad: String ->
      p2pSessions().seal(self, peer, plain, aad)
    }
  }

  private fun ModuleDefinitionBuilder.registerSessionAndGroupCryptoApi() {
    AsyncFunction("sealP2pContentWire") { selfId: String, peerId: String, messageId: String, conversationId: String, plaintext: String ->
      val self = selfId.trim()
      val peer = peerId.trim()
      val message = messageId.trim()
      val conversation = conversationId.trim()
      require(self.isNotBlank() && peer.isNotBlank() && self != peer && message.isNotBlank() && conversation.isNotBlank())
      val inner = JSONObject()
        .put("innerType", "p2p_content")
        .put("body", plaintext)
        .put("messageId", message)
        .put("conversationId", conversation)
        .toString()
      val result = p2pSessions().seal(self, peer, inner, self)
      val header = JSONObject()
        .put("magic", "qc1")
        .put("protocolVersion", 2)
        .put("outerType", "session")
        .put("fromIdentityId", self)
        .put("ratchetDhPub", result["dhPub"] as String)
        .put("ratchetN", (result["n"] as Number).toLong())
        .put("ratchetPn", (result["pn"] as Number).toLong())
      mapOf(
        "ciphertext" to JSONObject().put("h", header).put("b", result["sealed"] as String).toString(),
        "protocolVersion" to 2,
      ) + result
    }
    AsyncFunction("openP2pSession") { self: String, peer: String, sealed: String, dh: String?, n: Long, pn: Long?, aad: String ->
      p2pSessions().open(self, peer, sealed, dh, n, pn, aad)
    }
    AsyncFunction("clearP2pSession") { self: String, peer: String -> p2pSessions().clear(self, peer) }
    Function("clearP2pSessionMemory") { peer: String? -> nativeP2p?.clearMemory(peer) }

    Function("installGroupPeerRoot") { self: String, peer: String, group: String, root: String ->
      groupPeerSessions.install(self, peer, group, root)
    }
    Function("hasGroupPeerSession") { self: String, peer: String, group: String ->
      groupPeerSessions.has(self, peer, group)
    }
    AsyncFunction("ensureGroupPeerEphemeral") { self: String, peer: String, group: String -> groupHandshake.ensure(self, peer, group) }
    AsyncFunction("acceptGroupPeerEphemeral") { self: String, peer: String, group: String, ephemeral: String -> groupHandshake.accept(self, peer, group, ephemeral) }
    Function("clearGroupPeerSessions") { group: String? -> groupPeerSessions.clear(group); groupHandshake.clear(group) }
    Function("clearGroupPeerSession") { self: String, peer: String, group: String -> groupPeerSessions.clearPair(self, peer, group); groupHandshake.clearPair(self, peer, group) }
    AsyncFunction("sealGroupPeerBody") { self: String, peer: String, group: String, message: String, plain: String ->
      groupPeerSessions.seal(self, peer, group, message, plain)
    }
    AsyncFunction("openGroupPeerBody") { self: String, peer: String, group: String, message: String, wire: String ->
      groupPeerSessions.open(self, peer, group, message, wire)
    }
    AsyncFunction("openGroupContent") { groupId: String, senderIdentityId: String, messageId: String, generationId: String, sequence: Long, wire: String ->
      openNativeGroupContent(requireContext().applicationContext, groupId, senderIdentityId, messageId, generationId, sequence, wire)
    }
    AsyncFunction("prepareGroupDeliveryEnvelope") { raw: String -> prepareGroupDeliveryEnvelope(raw) }
    AsyncFunction("prepareP2pDeliveryEnvelope") { raw: String -> prepareP2pDeliveryEnvelope(raw) }

    registerNativePlazaSessionSync(
      contextForCall = { requireContext().applicationContext },
      readState = ::readPlazaSyncState,
      writeEnabled = ::writePlazaUdpEnabled,
      readProjection = { context ->
        val state = readPlazaSyncState(context)
        val configured = isPlazaSessionConfigured(state.owner, plazaOwnerIdentity, plazaDirectoryMonitoring)
        mapOf("ownerIdentityId" to state.owner, "enabled" to state.enabled, "configured" to configured)
      },
      sync = { state, generation ->
        val configured = syncPlazaSession(state, generation)
        if (configured && plazaFilesPruneRequested.compareAndSet(false, true)) {
          val context = requireContext().applicationContext
          io.execute {
            runCatching { prunePlazaFilesFromLocalState(context) }
              .onFailure {
                plazaFilesPruneRequested.set(false)
                Log.w(TAG, "Native Plaza receive-file cleanup failed", it)
              }
          }
        }
        configured
      },
    )
    Function("nativePlazaSessionOwnsFileCleanup") { true }
    AsyncFunction("configurePlazas") { ids: List<String>, ownerIdentityId: String?, generationValue: Double? ->
      configurePlazaSession(ids, ownerIdentityId, generationValue?.toLong())
    }
    AsyncFunction("stopPlazas") { ownerIdentityId: String?, generationValue: Double? ->
      stopPlazaSession(ownerIdentityId, generationValue?.toLong())
    }
    AsyncFunction("setPlazaAdverts") { raw: String -> (plaza ?: error("Plaza transport is offline")).setAdvertMetadata(raw) }
    AsyncFunction("getPlazaDirectory") { NativePlazaDirectory.snapshot() }
    AsyncFunction("preparePlazaFile") { uri: String ->
      (plaza ?: error("Plaza is offline")).prepareFile(uri)
    }
    AsyncFunction("removePlazaFiles") { uris: List<String> -> plaza?.removeFiles(uris) }
    AsyncFunction("prunePlazaFiles") { uris: List<String> -> plaza?.pruneFiles(uris) }
    AsyncFunction("prunePlazaFilesFromLocalState") { promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: requireContext().applicationContext
      io.execute {
        try {
          prunePlazaFilesFromLocalState(context)
          promise.resolve(null)
        } catch (error: Exception) {
          promise.reject("E_PLAZA_PRUNE", error.message, error)
        }
      }
    }
    AsyncFunction("sendPlazaPacket") { json: String, uri: String?, promise: Promise ->
      io.execute {
        try {
          (plaza ?: error("Plaza is offline")).send(json, uri)
          promise.resolve(null)
        } catch (e: Exception) { promise.reject("E_PLAZA_SEND", e.message, e) }
      }
    }

    // Diagnostic bridge: JS console is stripped in release/preview builds, so route
    // opt-in diag lines to logcat under a stable tag. Capture with:
    //   adb logcat -s LLCHAT_DIAG:I
    // Never pass plaintext message bodies or key material — ids/status/lengths only.
    Function("diagLog") { scope: String, message: String ->
      Log.i("LLCHAT_DIAG", "[$scope] $message")
    }

    Function("getForegroundCapable") {
      foregroundCapable
    }

    AsyncFunction("getLocalEndpoint") {
      val eng = engine
      val host = eng?.getLocalIpv4()
      val port = eng?.getLocalPort() ?: 0
      if (host == null || port <= 0) {
        null
      } else {
        mapOf(
          "host" to host,
          "port" to port,
          "quicPort" to (eng.getLocalQuicPort()),
          "quicCertFp" to (eng.getQuicCertFingerprint() ?: ""),
          "quicReady" to eng.isQuicReady(),
        )
      }
    }

    /** agent.27 Phase 1 — local QUIC discovery material (cert fp + listen port). */
    AsyncFunction("getQuicLocalInfo") {
      val eng = engine ?: return@AsyncFunction null
      val host = eng.getLocalIpv4() ?: return@AsyncFunction null
      val qPort = eng.getLocalQuicPort()
      val fp = eng.getQuicCertFingerprint() ?: return@AsyncFunction null
      if (qPort <= 0) return@AsyncFunction null
      mapOf(
        "host" to host,
        "quicPort" to qPort,
        "quicCertFp" to fp,
        "quicReady" to eng.isQuicReady(),
      )
    }

    /**
     * agent.27 — dial QUIC with fingerprint pin from UDP probe.
     */
    AsyncFunction("connectQuicPeer") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          val host = options["host"] as? String ?: throw IllegalArgumentException("host required")
          val quicPort = (options["quicPort"] as? Number)?.toInt() ?: 0
          val identityId = options["identityId"] as? String
            ?: throw IllegalArgumentException("identityId required")
          val force = options["force"] as? Boolean ?: false
          val quicCertFp = (options["quicCertFp"] as? String)?.trim()?.lowercase().orEmpty()
          if (quicPort <= 0) throw IllegalArgumentException("quicPort required")
          if (quicCertFp.isNotBlank()) {
            eng.noteMigrationQuicPin(identityId, host, quicPort, quicCertFp)
          }
          val connId = eng.connectQuicPeer(identityId, host, quicPort, force = force)
          promise.resolve(mapOf("connectionId" to connId, "quicReady" to eng.isQuicReady()))
        } catch (e: Exception) {
          Log.e(TAG, "connectQuicPeer failed", e)
          promise.reject("QUIC_DIAL", e.message, e)
        }
      }
    }

    /** Pin a QR endpoint, dial it, and keep the bridge call pending until native admit verifies the peer. */
    AsyncFunction("ensureQuicPeerPinned") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        val identityId = (options["identityId"] as? String)?.trim().orEmpty()
        val host = (options["host"] as? String)?.trim().orEmpty()
        val quicPort = (options["quicPort"] as? Number)?.toInt() ?: 0
        val certFp = (options["quicCertFp"] as? String)?.trim()?.lowercase().orEmpty()
        val timeoutMs = ((options["timeoutMs"] as? Number)?.toLong() ?: 30_000L).coerceIn(1_000L, 120_000L)
        var waiter: CompletableFuture<Unit>? = null
        try {
          require(identityId.isNotBlank()) { "identityId required" }
          require(host.isNotBlank()) { "host required" }
          require(quicPort > 0) { "quicPort required" }
          require(certFp.isNotBlank()) { "quicCertFp required" }
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          eng.noteMigrationQuicPin(identityId, host, quicPort, certFp)
          if (eng.isVerifiedPeer(identityId)) {
            promise.resolve(null)
            return@execute
          }
          val pending = CompletableFuture<Unit>()
          val existing = pendingVerifiedQuic.putIfAbsent(identityId, pending)
          waiter = existing ?: pending
          if (eng.isVerifiedPeer(identityId)) {
            waiter?.complete(Unit)
          } else if (existing == null) {
            eng.connectQuicPeer(identityId, host, quicPort, force = true)
          }
          waiter?.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
          if (!eng.isVerifiedPeer(identityId)) throw IllegalStateException("QUIC session ended before verification")
          promise.resolve(null)
        } catch (error: Throwable) {
          val reason = if (error is java.util.concurrent.TimeoutException) {
            "QUIC handshake timed out — keep both apps in foreground"
          } else error.message ?: "QUIC handshake failed"
          Log.w(TAG, "ensureQuicPeerPinned failed: $reason", error)
          promise.reject("QUIC_VERIFY", reason, error)
        } finally {
          waiter?.let { pendingVerifiedQuic.remove(identityId, it) }
        }
      }
    }

  }

  private fun ModuleDefinitionBuilder.registerWifiAndDiscoveryApi() {
    AsyncFunction("getWifiBssid") {
      try {
        val context = requireContext()
        val eng = engine
        if (eng != null) {
          eng.getWifiBssid()
        } else {
          // Allow BSSID read before discovery starts (create lan_bound group).
          LanEngine(
            appContext = context,
            fileStore = fileStore,
            onPeerDiscovered = {},
            onPeerLost = {},
            onEnvelope = { _, _, _ -> },
          ).getWifiBssid()
        }
      } catch (_: Exception) {
        null
      }
    }
    AsyncFunction("getWifiIpv4") {
      LanWifiNetwork.wifiIpv4(requireContext().applicationContext)
    }
    AsyncFunction("getLanBoundHint") {
      LanWifiNetwork.currentLanBoundHint(requireContext().applicationContext)
    }

    AsyncFunction("isLanBoundHintCompatible") { boundLanHint: String?, promise: Promise ->
      val context = requireContext().applicationContext
      io.execute {
        try {
          promise.resolve(LanWifiNetwork.lanBoundHintsCompatible(
            boundLanHint,
            LanWifiNetwork.currentLanBoundHint(context),
          ))
        } catch (error: Exception) {
          promise.reject("E_LAN_BOUND_HINT", error.message, error)
        }
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("isGroupChannelOnline") { groupType: String, boundLanHint: String?, promise: Promise ->
      val context = requireContext().applicationContext
      io.execute {
        try {
          promise.resolve(evaluateGroupChannelOnline(context, groupType, boundLanHint))
        } catch (error: Exception) {
          promise.reject("E_GROUP_CHANNEL_STATE", error.message, error)
        }
      }
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("getWifiSsid") {
      try {
        val context = requireContext()
        val eng = engine
        if (eng != null) {
          eng.getWifiSsid()
        } else {
          LanEngine(
            appContext = context,
            fileStore = fileStore,
            onPeerDiscovered = {},
            onPeerLost = {},
            onEnvelope = { _, _, _ -> },
          ).getWifiSsid()
        }
      } catch (_: Exception) {
        null
      }
    }

    AsyncFunction("startDiscovery") { options: Map<String, Any?>, promise: Promise ->
      startDiscoveryAsync(options, promise)
    }
    AsyncFunction("startActiveDiscovery") { promise: Promise ->
      io.execute {
        try {
          val context = requireContext().applicationContext
          prepareNativeDiscoveryState(context)
          val options = activeDiscoveryOptions(context)
          startDiscoveryNow(options)
          promise.resolve(options["identityId"] as? String)
        } catch (error: Throwable) {
          Log.e(TAG, "startActiveDiscovery failed", error)
          val stoppedIdentityId = NativeDiscoverySnapshot.stop()
          stopQuicHeartbeatSchedule()
          discoverySessionKey = null
          selfIdentityId = null
          emit("onDiscoveryStateChanged", mapOf("running" to false, "identityId" to (stoppedIdentityId ?: "")))
          promise.reject("E_LAN_START", error.message, error)
        }
      }
    }

    AsyncFunction("stopDiscovery") { promise: Promise ->
      io.execute {
        try {
          stopDiscoveryNow()
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_STOP", e.message, e)
        }
      }
    }

    AsyncFunction("updateDiscoveryIdentity") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          eng.updateAdvertisedIdentity(
            nickname = options["nickname"] as? String,
            publicKey = options["publicKey"] as? String,
          )
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_UPDATE_ID", e.message, e)
        }
      }
    }

    AsyncFunction("updateIdentityHeartbeatSignature") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          val ts = (options["ts"] as? Number)?.toLong()
            ?: throw IllegalArgumentException("ts required")
          val sig = options["sig"] as? String
            ?: throw IllegalArgumentException("sig required")
          eng.updateIdentityHeartbeatSignature(ts, sig)
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_HB_SIG", e.message, e)
        }
      }
    }

    AsyncFunction("updateGroupPresence") { _: Map<String, Any?>, promise: Promise ->
      // agent.28: UDP group presence retired — QUIC link heartbeats only.
      promise.resolve(null)
    }

    AsyncFunction("sendBdBroadcast") { _: Map<String, Any?>, promise: Promise ->
      // agent.28: BD retired
      promise.resolve(null)
    }

    /** agent.30 — configure opportunistic Play Integrity (0 project = disabled). */
    AsyncFunction("configurePlayIntegrity") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val project = (options["cloudProjectNumber"] as? Number)?.toLong() ?: 0L
          PlayIntegrityOpportunistic.cloudProjectNumber = project
          PlayIntegrityOpportunistic.decodeUrl =
            (options["decodeUrl"] as? String)?.trim().orEmpty()
          PlayIntegrityOpportunistic.rejectOnFail =
            options["rejectOnFail"] as? Boolean ?: false
          if (options.containsKey("allowSoftwareQuicCert")) {
            QuicAttestationVerifier.allowSoftwareQuicCert =
              options["allowSoftwareQuicCert"] as? Boolean ?: true
          }
          promise.resolve(
            mapOf(
              "cloudProjectNumber" to project,
              "decodeConfigured" to PlayIntegrityOpportunistic.decodeUrl.isNotEmpty(),
            ),
          )
        } catch (e: Exception) {
          promise.reject("E_INTEGRITY_CFG", e.message, e)
        }
      }
    }

    /** agent.30 — best-effort Integrity refresh. Never blocks LAN by itself unless rejectOnFail. */
    AsyncFunction("refreshPlayIntegrity") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val ctx = requireContext()
          val nonce =
            (options["nonce"] as? String)?.trim()?.takeIf { it.length >= 16 }
              ?: java.util.UUID.randomUUID().toString().replace("-", "")
          val snap = PlayIntegrityOpportunistic.refresh(ctx, nonce)
          promise.resolve(
            mapOf(
              "state" to snap.state.name.lowercase(),
              "reason" to snap.reason,
              "checkedAtMs" to snap.checkedAtMs,
              "raiseBar" to PlayIntegrityOpportunistic.shouldRaiseBar(),
              "blockLan" to PlayIntegrityOpportunistic.shouldBlockLan(),
            ),
          )
        } catch (e: Exception) {
          promise.reject("E_INTEGRITY", e.message, e)
        }
      }
    }

  }

  private fun evaluateGroupChannelOnline(context: android.content.Context, groupType: String, boundLanHint: String?): Boolean {
    return NativeChannelAvailability.groupOnline(context, groupType, boundLanHint)
  }

  private fun ModuleDefinitionBuilder.registerQuicAndIntegrityApi() {
    AsyncFunction("getPlayIntegrityStatus") {
      val snap = PlayIntegrityOpportunistic.snapshot()
      mapOf(
        "state" to snap.state.name.lowercase(),
        "reason" to snap.reason,
        "checkedAtMs" to snap.checkedAtMs,
        "raiseBar" to PlayIntegrityOpportunistic.shouldRaiseBar(),
        "blockLan" to PlayIntegrityOpportunistic.shouldBlockLan(),
      )
    }

    AsyncFunction("getQuicCertInfo") {
      val mat = QuicCertMaterial.current()
      mapOf(
        "fingerprintSha256" to mat.fingerprintSha256Hex,
        "attested" to mat.attested,
        "androidKeyStore" to mat.androidKeyStore,
        "challengeTsMs" to mat.challengeTsMs,
        "chainLength" to mat.certificateChain.size,
        "allowSoftwareQuicCert" to QuicAttestationVerifier.allowSoftwareQuicCert,
      )
    }

    AsyncFunction("getQuicLinkTargets") {
      val eng = engine ?: return@AsyncFunction emptyList<Map<String, Any?>>()
      eng.listQuicLinkTargets().map { meta ->
        mapOf(
          "connectionId" to meta.connectionId,
          "peerIdentityId" to meta.peerIdentityId,
          "quicFinger" to meta.quicFinger,
          "host" to meta.host,
          "quicPort" to meta.quicPort,
          "verified" to meta.verified,
        )
      }
    }

    AsyncFunction("pushQuicLinkHeartbeats") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          @Suppress("UNCHECKED_CAST")
          val peers = options["peers"] as? List<Map<String, Any?>>
            ?: throw IllegalArgumentException("peers required")
          for (entry in peers) {
            val peerId = entry["peerIdentityId"] as? String ?: continue
            val identity = entry["identityHb"] as? Map<String, Any?>
            if (identity != null) {
              eng.sendQuicIdentityHb(peerId, mapToJson(identity))
            }
            @Suppress("UNCHECKED_CAST")
            val groups = entry["groupHbs"] as? List<Map<String, Any?>> ?: emptyList()
            for (g in groups) {
              eng.sendQuicGroupHb(peerId, mapToJson(g))
            }
            val adv = entry["groupAdv"] as? Map<String, Any?>
            if (adv != null) {
              android.util.Log.i(
                "LLCHAT_DIAG",
                "[gadv] send peer=${peerId.take(8)} group=${(adv["groupId"] as? String).orEmpty().take(8)}",
              )
              eng.sendQuicGroupAdv(peerId, mapToJson(adv))
            }
          }
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_QUIC_HB", e.message, e)
        }
      }
    }

    AsyncFunction("prepareAndPushQuicLinkHeartbeats") { raw: String, promise: Promise ->
      prepareAndPushQuicLinkHeartbeats(raw, promise)
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("refreshQuicLinkHeartbeats") { promise: Promise ->
      prepareAndPushQuicLinkHeartbeats("", promise)
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("sendGroupPeerHello") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          val peerId = options["peerIdentityId"] as? String
            ?: throw IllegalArgumentException("peerIdentityId required")
          @Suppress("UNCHECKED_CAST")
          val payloadMap = options["payload"] as? Map<String, Any?>
            ?: throw IllegalArgumentException("payload required")
          eng.sendQuicGroupPeerHello(peerId, mapToJson(payloadMap))
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_GPEER_HELLO", e.message, e)
        }
      }
    }

    AsyncFunction("sendSignedGroupPeerHello") { options: Map<String, Any?>, promise: Promise ->
      val self = options["selfIdentityId"] as? String ?: ""
      val peer = options["peerIdentityId"] as? String ?: ""
      val group = options["groupId"] as? String ?: ""
      val ephemeral = options["ephemeralPub"] as? String ?: ""
      sendSignedGroupPeerHelloInternal(self, peer, group, ephemeral) { error ->
        if (error != null) promise.reject("E_GROUP_PEER_HELLO", error.message, error) else promise.resolve(null)
      }
    }

    AsyncFunction("connectPeer") { identityId: String, host: String, port: Int, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          emit(
            "onConnectionStateChanged",
            mapOf("peerIdentityId" to identityId, "state" to "connecting")
          )
          // Soft ensure: respect dial policy; never force. STEP4 send waits for verified.
          eng.connectQuicPeer(identityId, host, port, force = false)
          val state =
            if (eng.isVerifiedPeer(identityId)) "connected" else "connecting"
          emit(
            "onConnectionStateChanged",
            mapOf("peerIdentityId" to identityId, "state" to state)
          )
          promise.resolve(null)
        } catch (e: Exception) {
          emit(
            "onConnectionStateChanged",
            mapOf("peerIdentityId" to identityId, "state" to "failed")
          )
          promise.reject("E_LAN_CONNECT", e.message, e)
        }
      }
    }

    AsyncFunction("disconnectPeer") { identityId: String, promise: Promise ->
      emit(
        "onConnectionStateChanged",
        mapOf("peerIdentityId" to identityId, "state" to "disconnected")
      )
      promise.resolve(null)
    }

    AsyncFunction("sendSystemMessageNative") { raw: String, promise: Promise ->
      NativeLanTransportDispatch.sendSystemMessage(raw) { error ->
        mainHandler.post {
          if (error != null) promise.reject("E_SYSTEM_MESSAGE_SEND", error.message, error)
          else promise.resolve(null)
        }
      }
    }

    AsyncFunction("sendP2pMessage") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          if (!foregroundCapable) {
            throw IllegalStateException("LAN send blocked outside foreground-capable state")
          }
          val peerIdentityId = options["peerIdentityId"] as? String
            ?: throw IllegalArgumentException("peerIdentityId required")
          val host = (options["host"] as? String)?.trim().orEmpty()
          val port = (options["port"] as? Number)?.toInt() ?: 0
          @Suppress("UNCHECKED_CAST")
          val payloadMap = options["payload"] as? Map<String, Any?>
            ?: throw IllegalArgumentException("payload required")
          val envelope = LanProtocol.envelope(LanProtocol.TYPE_MESSAGE, mapToJson(payloadMap))
          // agent.28 STEP4: always verified identity path — host/port are routing hints only.
          if (host.isNotBlank() && port > 0) {
            eng.noteRoutingHint(peerIdentityId, host, port)
          }
          eng.sendToPeer(peerIdentityId, envelope)
          if (host.isNotBlank() && port > 0) {
            eng.rememberPeerEndpoint(peerIdentityId, host, port)
          }
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_SEND", e.message, e)
        }
      }
    }

  }

  private fun ModuleDefinitionBuilder.registerMessagingAndDeliveryApi() {
    AsyncFunction("sendGroupMessage") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          if (!foregroundCapable) {
            throw IllegalStateException("LAN send blocked outside foreground-capable state")
          }
          @Suppress("UNCHECKED_CAST")
          val payloadMap = options["payload"] as? Map<String, Any?>
            ?: throw IllegalArgumentException("payload required")
          val envelope = LanProtocol.envelope(LanProtocol.TYPE_GROUP, mapToJson(payloadMap))
          val groupId = (payloadMap["groupId"] as? String)?.trim().orEmpty()
          val sent =
            if (groupId.isNotBlank()) {
              eng.broadcastToGroup(groupId, envelope, excludeIdentityId = selfIdentityId)
            } else {
              eng.broadcast(envelope, excludeIdentityId = selfIdentityId)
            }
          Log.i(TAG, "sendGroupMessage delivered to $sent peer(s)")
          if (sent <= 0) {
            throw IllegalStateException("No LAN peers reachable for group broadcast")
          }
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_GROUP_SEND", e.message, e)
        }
      }
    }

    AsyncFunction("sendGroupSync") { options: Map<String, Any?>, promise: Promise ->
      @Suppress("UNCHECKED_CAST")
      val payloadMap = options["payload"] as? Map<String, Any?>
      if (payloadMap == null) { promise.reject("E_LAN_GROUP_SYNC", "payload required", null); return@AsyncFunction }
      io.execute {
        val eng = engine
        if (eng == null) { promise.reject("E_LAN_GROUP_SYNC", "Discovery not started", null); return@execute }
        sendGroupSyncWithEngine(eng, mapToJson(payloadMap).toString()) { error ->
          if (error != null) promise.reject("E_LAN_GROUP_SYNC", error.message, error) else promise.resolve(null)
        }
      }
    }

    AsyncFunction("sendAck") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          val peerIdentityId = options["peerIdentityId"] as? String
            ?: throw IllegalArgumentException("peerIdentityId required")
          @Suppress("UNCHECKED_CAST")
          val payloadMap = options["payload"] as? Map<String, Any?>
            ?: throw IllegalArgumentException("payload required")
          val envelope = LanProtocol.envelope(LanProtocol.TYPE_ACK, mapToJson(payloadMap))
          eng.sendToPeer(peerIdentityId, envelope)
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_ACK", e.message, e)
        }
      }
    }

    AsyncFunction("announceFile") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val localUri = options["localUri"] as? String
            ?: throw IllegalArgumentException("localUri required")
          val fileTicket = options["fileTicket"] as? String
            ?: throw IllegalArgumentException("fileTicket required")
          val fileId = options["fileId"] as? String ?: fileTicket
          val path = uriToPath(localUri)
          fileStore.put(
            AnnouncedFile(
              fileId = fileId,
              fileTicket = fileTicket,
              localPath = path,
              fileName = options["fileName"] as? String ?: File(path).name,
              fileSize = (options["fileSize"] as? Number)?.toLong() ?: File(path).length(),
              fileHash = options["fileHash"] as? String ?: "",
              expiredAt = (options["expiredAt"] as? Number)?.toLong() ?: 0L,
              contentKeyHex = (options["contentKey"] as? String)?.takeIf { it.isNotBlank() }
                ?: identityKeyVault().read("file.content.$fileId")?.takeIf { it.isNotBlank() },
            )
          )
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_ANNOUNCE", e.message, e)
        }
      }
    }

    AsyncFunction("removeAnnouncedFile") { fileId: String ->
      fileStore.remove(fileId)
    }

    AsyncFunction("pullChatFile") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          if (!foregroundCapable) {
            throw IllegalStateException("LAN pull blocked outside foreground-capable state")
          }
          val fileId = options["fileId"] as? String
            ?: throw IllegalArgumentException("fileId required")
          val messageId = options["messageId"] as? String
            ?: throw IllegalArgumentException("messageId required")
          val peerIdentityId = (options["peerIdentityId"] as? String)?.trim().orEmpty()
          if (peerIdentityId.isBlank()) {
            throw IllegalArgumentException("peerIdentityId required")
          }
          val destinationUri = options["destinationUri"] as? String
            ?: throw IllegalArgumentException("destinationUri required")
          val destPath = uriToPath(destinationUri)
          val offset = (options["offset"] as? Number)?.toLong() ?: 0L

          val eng = engine ?: throw IllegalStateException("Discovery not started")
          if (!eng.isVerifiedPeer(peerIdentityId)) {
            val endpoint = NativeDiscoverySnapshot.peerJson(peerIdentityId)
              ?.let { runCatching { JSONObject(it) }.getOrNull() }
              ?: throw IllegalStateException("No native discovery endpoint for ${peerIdentityId.take(12)}")
            val host = endpoint.optString("host").trim()
            val port = endpoint.optInt("port", 0)
            require(host.isNotBlank() && port in 1..65535) { "Native discovery endpoint is incomplete" }
            emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "connecting"))
            try {
              eng.connectQuicPeer(peerIdentityId, host, port, force = false)
              if (!eng.isVerifiedPeer(peerIdentityId)) {
                throw IllegalStateException("QUIC not verified for ${peerIdentityId.take(12)} — wait for idhb")
              }
              emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "connected"))
            } catch (error: Throwable) {
              emit("onConnectionStateChanged", mapOf("peerIdentityId" to peerIdentityId, "state" to "failed"))
              throw error
            }
          }
          val quic = eng.getQuicEngine() ?: throw IllegalStateException("QUIC engine missing")
          val connId =
            quic.controlConnectionIdForPeer(peerIdentityId)
              ?: throw IllegalStateException("No QUIC session for ${peerIdentityId.take(12)}")
          val meta =
            quic.pullChatFile(
              connectionId = connId,
              fileId = fileId,
              messageId = messageId,
              offset = offset,
              destinationPath = destPath,
              onProgress = { transferred, total ->
                if (!NativeLanTransportDispatch.receiveChatFileProgress(fileId, transferred, total)) {
                  emit("onFileProgress", mapOf("fileId" to fileId, "bytesTransferred" to transferred, "totalBytes" to total))
                }
              },
            )
          val localUri = if (destPath.startsWith("/")) "file://$destPath" else destPath
          promise.resolve(
            mapOf(
              "localUri" to localUri,
              "fileName" to meta.optString("fileName"),
              "fileSize" to meta.optLong("fileSize"),
              "fileHash" to meta.optString("fileHash"),
            ),
          )
        } catch (e: Exception) {
          promise.reject("E_LAN_CHAT_FILE", e.message, e)
        }
      }
    }

  }

  private fun ModuleDefinitionBuilder.registerFileTransferApi() {
    AsyncFunction("pullFile") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        var nativeDestination: File? = null
        try {
          if (!foregroundCapable) {
            throw IllegalStateException("LAN pull blocked outside foreground-capable state")
          }
          val fileTicket = options["fileTicket"] as? String
            ?: throw IllegalArgumentException("fileTicket required")
          val host = options["host"] as? String
            ?: throw IllegalArgumentException("host required")
          val port = (options["port"] as? Number)?.toInt()
            ?: throw IllegalArgumentException("port required")
          val progressFileId = options["fileId"] as? String ?: fileTicket
          val requestedDestination = options["destinationUri"] as? String
          val destPath = if (!requestedDestination.isNullOrBlank()) {
            uriToPath(requestedDestination)
          } else {
            NativeFilePullDestination.resolve(
              requireContext().filesDir,
              progressFileId,
              options["suggestedFileName"] as? String,
            ).also { nativeDestination = it }.absolutePath
          }

          val eng = engine ?: throw IllegalStateException("Discovery not started")
          val peerIdentityId = (options["peerIdentityId"] as? String)?.trim().orEmpty()
          val peer =
            if (peerIdentityId.isNotBlank()) {
              if (!eng.isVerifiedPeer(peerIdentityId)) {
                throw IllegalStateException("QUIC not verified for ${peerIdentityId.take(12)} — wait for idhb")
              }
              eng.getPeer(peerIdentityId)
                ?: throw IllegalStateException("Peer not in map: ${peerIdentityId.take(12)}")
            } else {
              eng.requireVerifiedPeerForHost(host, port)
            }
          val quic = eng.getQuicEngine() ?: throw IllegalStateException("QUIC engine missing")
          val fp =
            peer.quicCertFp.takeIf { it.isNotBlank() }
              ?: (options["quicCertFp"] as? String)?.trim()?.lowercase().orEmpty()
          if (fp.isBlank()) {
            throw IllegalStateException("Missing quicCertFp for file pull — wait for UDP probe + idhb")
          }
          val qPort = peer.quicPort.takeIf { it > 0 } ?: port
          val pullHost = peer.host.ifBlank { host }
          val meta = quic.pullFile(
            host = pullHost,
            quicPort = qPort,
            expectedCertFp = fp,
            fileTicket = fileTicket,
            destinationPath = destPath,
            contentKeyHex = (options["contentKey"] as? String)?.takeIf { it.isNotBlank() }
              ?: identityKeyVault().read("file.content.$progressFileId")?.takeIf { it.isNotBlank() },
            onProgress = { transferred, total ->
              if (!NativeLanTransportDispatch.receiveChatFileProgress(progressFileId, transferred, total)) {
                emit("onFileProgress", mapOf("fileId" to progressFileId, "bytesTransferred" to transferred, "totalBytes" to total))
              }
            }
          )

          val localUri = if (destPath.startsWith("/")) "file://$destPath" else destPath
          promise.resolve(
            mapOf(
              "localUri" to localUri,
              "fileName" to meta.optString("fileName"),
              "fileSize" to meta.optLong("fileSize"),
              "fileHash" to meta.optString("fileHash"),
            )
          )
        } catch (e: Exception) {
          nativeDestination?.takeIf { it.isFile }?.delete()
          promise.reject("E_LAN_FILE", e.message, e)
        }
      }
    }

    AsyncFunction("pullMigrationMediaFromNativeFile") { fileUri: String, sessionId: String, host: String, quicPort: Int, peerIdentityId: String, quicCertFp: String, promise: Promise ->
      io.execute {
        try {
          if (!foregroundCapable) throw IllegalStateException("LAN pull blocked outside foreground-capable state")
          require(sessionId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "Invalid migration session ID" }
          val plaintext = File(uriToPath(fileUri)).canonicalFile
          val cache = requireContext().cacheDir.canonicalFile
          require(plaintext.isFile && plaintext.path.startsWith(cache.path + File.separator)) {
            "Migration plaintext file is outside the app cache"
          }
          val root = JSONObject(plaintext.readText(Charsets.UTF_8))
          require(root.optInt("version") == 2) { "Unsupported migration bundle version" }
          val tickets = root.optJSONArray("mediaTickets") ?: throw IllegalArgumentException("Migration media tickets are missing")
          require(tickets.length() <= 200_000) { "Migration media ticket count is invalid" }
          val owner = peerIdentityId.trim()
          require(owner.isNotBlank() && host.isNotBlank() && quicPort in 1..65535) { "Migration peer endpoint is invalid" }
          val eng = engine ?: throw IllegalStateException("Discovery not started")
          if (!eng.isVerifiedPeer(owner)) throw IllegalStateException("QUIC not verified for ${owner.take(12)} — wait for idhb")
          val peer = eng.getPeer(owner) ?: throw IllegalStateException("Peer not in map: ${owner.take(12)}")
          val quic = eng.getQuicEngine() ?: throw IllegalStateException("QUIC engine missing")
          val fp = peer.quicCertFp.takeIf { it.isNotBlank() } ?: quicCertFp.trim().lowercase()
          require(fp.isNotBlank()) { "Missing QUIC certificate pin for migration media pull" }
          val pullHost = peer.host.ifBlank { host }
          val pullPort = peer.quicPort.takeIf { it > 0 } ?: quicPort
          val outputDir = File(requireContext().filesDir, "LanLocalChat/migrated").apply { mkdirs() }
          check(outputDir.isDirectory) { "Could not create migration media directory" }
          val results = JSONArray()
          for (index in 0 until tickets.length()) {
            val ticket = tickets.getJSONObject(index)
            val target = ticket.optString("target")
            val targetFileId = ticket.optString("targetFileId").trim()
            val fileId = ticket.optString("fileId").trim()
            val fileTicket = ticket.optString("fileTicket").trim()
            val fileName = ticket.optString("fileName").trim()
            val expectedSize = ticket.optLong("fileSize", -1L)
            val expectedHash = ticket.optString("fileHash").trim().lowercase()
            val contentKey = ticket.optString("contentKey").trim()
            val expiredAt = ticket.optLong("expiredAt", 0L)
            require(target in listOf("chat", "shared", "plaza") && targetFileId.isNotBlank() && fileId.isNotBlank() &&
              fileTicket.isNotBlank() && fileName.isNotBlank() && expectedSize >= 0L &&
              expectedHash.matches(Regex("[0-9a-f]{64}")) && contentKey.matches(Regex("(?i)[0-9a-f]{64}")) && expiredAt > 0L) {
              "Migration media ticket is invalid"
            }
            if (expiredAt < System.currentTimeMillis()) throw IllegalStateException("Migration media ticket expired")
            val safeName = fileName.replace(Regex("[^\\w.\\-]+"), "_").take(80).ifBlank { "file.bin" }
            val dest = File(outputDir, "$sessionId-$index-$safeName")
            var downloaded = false
            for (attempt in 1..3) {
              try {
                dest.delete()
                quic.pullFile(
                  host = pullHost,
                  quicPort = pullPort,
                  expectedCertFp = fp,
                  fileTicket = fileTicket,
                  destinationPath = dest.absolutePath,
                  contentKeyHex = contentKey,
                  onProgress = { transferred, total ->
                    if (!NativeLanTransportDispatch.receiveChatFileProgress(fileId, transferred, total)) {
                      emit("onFileProgress", mapOf("fileId" to fileId, "bytesTransferred" to transferred, "totalBytes" to total))
                    }
                  },
                )
                check(dest.isFile && dest.length() == expectedSize) { "Migration media size mismatch: $fileName" }
                val digest = MessageDigest.getInstance("SHA-256")
                FileInputStream(dest).buffered().use { input ->
                  val buffer = ByteArray(64 * 1024)
                  while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                  }
                }
                val actualHash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
                check(actualHash == expectedHash) { "Migration media hash mismatch: $fileName" }
                downloaded = true
                break
              } catch (error: Exception) {
                dest.delete()
                val transient = error.message.orEmpty().contains(Regex("connection closed|truncated file stream|timed out|timeout|reset|broken pipe", RegexOption.IGNORE_CASE))
                if (!transient || attempt == 3) throw error
                Thread.sleep(attempt * 400L)
              }
            }
            check(downloaded) { "Migration media download failed: $fileName" }
            results.put(JSONObject()
              .put("target", target)
              .put("targetFileId", targetFileId)
              .put("localUri", Uri.fromFile(dest).toString()))
            emit("onMigrationMediaProgress", mapOf("sessionId" to sessionId, "done" to index + 1, "total" to tickets.length()))
          }
          promise.resolve(results.toString())
        } catch (error: Exception) {
          promise.reject("E_MIGRATION_MEDIA_PULL", error.message, error)
        }
      }
    }

    AsyncFunction("setShellHermesAnchor") { hash: String, promise: Promise ->
      io.execute {
        try {
          LanShell.setHermesAnchor(hash)
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_SHELL_ANCHOR", e.message, e)
        }
      }
    }

    AsyncFunction("setShellRoomSecret") { hex: String, promise: Promise ->
      io.execute {
        try {
          LanShell.setRoomSecret(hex)
          plaza?.resetCohort()
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_SHELL_ROOM", e.message, e)
        }
      }
    }
    AsyncFunction("loadRoomState") { legacy: String?, promise: Promise ->
      roomState().load(legacy) { result -> result.fold({ promise.resolve(it) }, { promise.reject("E_ROOM_STATE", it.message, it) }) }
    }
    AsyncFunction("ensureRoomStateLoaded") { promise: Promise ->
      roomState().load(null) { result -> result.fold({ promise.resolve(null) }, { promise.reject("E_ROOM_STATE", it.message, it) }) }
    }
    AsyncFunction("getRoomPassphrasePrefix") { promise: Promise ->
      roomState().prefix { result -> result.fold({ promise.resolve(it) }, { promise.reject("E_ROOM_STATE", it.message, it) }) }
    }
    AsyncFunction("getRoomPassphraseSummary") { promise: Promise ->
      roomState().summary { result -> result.fold({ promise.resolve(it) }, { promise.reject("E_ROOM_STATE", it.message, it) }) }
    }
    AsyncFunction("loadDiscoveryPreference") { key: String, legacy: String? ->
      val prefs = discoveryPrefs()
      synchronized(prefs) { prefs.load(key, legacy).also { applyDiscoveryPreference(key, it) } }
    }
    AsyncFunction("discoveryLocationState") { request: Boolean, promise: Promise ->
      mainHandler.post {
        val manager = appContext.permissions
        if (manager == null) { promise.reject("E_DISCOVERY_PERMISSION", "Permissions manager unavailable", null); return@post }
        val fine = android.Manifest.permission.ACCESS_FINE_LOCATION
        fun finish(canAskAgain: Boolean) {
          try {
            val context = requireContext()
            val location = context.getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
            promise.resolve(mapOf("granted" to manager.hasGrantedPermissions(fine), "canAskAgain" to canAskAgain,
              "services" to androidx.core.location.LocationManagerCompat.isLocationEnabled(location)))
          } catch (error: Exception) { promise.reject("E_DISCOVERY_PERMISSION", error.message, error) }
        }
        if (!request || manager.hasGrantedPermissions(fine)) { finish(true); return@post }
        if (!discoveryPermissionPending.compareAndSet(false, true)) { promise.reject("E_DISCOVERY_PERMISSION_BUSY", "Location request already active", null); return@post }
        try {
          manager.askForPermissions({ response ->
            discoveryPermissionPending.set(false)
            finish(response[fine]?.canAskAgain ?: false)
          }, android.Manifest.permission.ACCESS_COARSE_LOCATION, fine)
        } catch (error: Exception) { discoveryPermissionPending.set(false); promise.reject("E_DISCOVERY_PERMISSION", error.message, error) }
      }
    }
    AsyncFunction("saveDiscoveryPreference") { key: String, enabled: Boolean ->
      val prefs = discoveryPrefs()
      synchronized(prefs) { prefs.save(key, enabled); applyDiscoveryPreference(key, enabled) }
    }
    AsyncFunction("generateRoomPassphrase") { mode: String, wordCount: Double? ->
      NativeRoomSecret.generate(mode, wordCount?.toInt())
    }
    AsyncFunction("saveRoomState") { raw: String?, promise: Promise ->
      roomState().save(raw) { result -> result.fold({ promise.resolve(null) }, { promise.reject("E_ROOM_STATE", it.message, it) }) }
    }
    AsyncFunction("importRoomPassphraseQr") { raw: String, promise: Promise ->
      roomState().importQr(raw) { result -> result.fold({ promise.resolve(null) }, { promise.reject("E_ROOM_QR_IMPORT", it.message, it) }) }
    }
    AsyncFunction("importScannedRoomPassphraseQr") { token: String, promise: Promise ->
      val raw = NativeScannedQrPayloads.consumeRoomPayload(token)
      if (raw == null) {
        promise.reject("E_ROOM_QR_TOKEN", "Scanned Room QR expired or was already used", null)
      } else {
        roomState().importQr(raw) { result ->
          result.fold({ promise.resolve(true) }, { promise.reject("E_ROOM_QR_IMPORT", it.message, it) })
        }
      }
    }
    Function("discardScannedRoomPassphraseQr") { token: String -> NativeScannedQrPayloads.discardRoomPayload(token) }

    AsyncFunction("setFindMoreWithBssid") { enabled: Boolean, promise: Promise ->
      io.execute {
        try {
          LanShell.setFindMoreWithBssid(enabled)
          plaza?.resetCohort()
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_FIND_MORE", e.message, e)
        }
      }
    }

    AsyncFunction("getFindMoreWithBssid") {
      LanShell.isFindMoreWithBssid()
    }

  }

  private fun ModuleDefinitionBuilder.registerRoomAndShellApi() {
    AsyncFunction("refreshShellNetworkMaterial") { promise: Promise ->
      io.execute {
        try {
          LanShell.refreshNetworkMaterial()
          promise.resolve(null)
        } catch (e: Exception) {
          promise.reject("E_LAN_NETWORK_REFRESH", e.message, e)
        }
      }
    }

    AsyncFunction("getShellPublicInfo") { promise: Promise ->
      io.execute {
        try {
          val ctx = appContext.reactContext ?: throw IllegalStateException("No context")
          val ver = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.0"
          } catch (_: Exception) {
            "1.0.0"
          }
          LanWireMagic.bind(ctx, ver)
          val info = LanShell.publicInfo(ctx, ver)
          promise.resolve(
            mapOf(
              "appVer" to info.appVer,
              "packageName" to info.packageName,
              "versionCode" to info.versionCode,
              "firstInstallTime" to info.firstInstallTime,
              "installerPackage" to info.installerPackage,
              "deviceSdkInt" to info.deviceSdkInt,
              "targetSdkInt" to info.targetSdkInt,
              "signingCertShort" to info.signingCertShort,
              "gateway" to info.gateway,
              "ssid" to info.ssid,
              "bssidPrefix" to info.bssidPrefix,
              "magicShort" to info.magicShort,
              "magicPrev" to info.magicPrev,
              "magicNext" to info.magicNext,
              "pinStatus" to info.pinStatus,
              "hermesReady" to info.hermesReady,
              "slot" to info.slot,
              "findMoreWithBssid" to info.findMoreWithBssid,
            )
          )
        } catch (e: Exception) {
          promise.reject("E_LAN_SHELL", e.message, e)
        }
      }
    }

    AsyncFunction("sealShell") { payload: String, promise: Promise ->
      io.execute {
        try {
          val ctx = appContext.reactContext ?: throw IllegalStateException("No context")
          val ver = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.0"
          } catch (_: Exception) {
            "1.0.0"
          }
          LanWireMagic.bind(ctx, ver)
          promise.resolve(LanShell.seal(ctx, ver, payload))
        } catch (e: Exception) {
          promise.reject("E_LAN_SHELL_SEAL", e.message, e)
        }
      }
    }

    AsyncFunction("openShell") { wire: String, promise: Promise ->
      io.execute {
        try {
          val ctx = appContext.reactContext ?: throw IllegalStateException("No context")
          val ver = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "1.0.0"
          } catch (_: Exception) {
            "1.0.0"
          }
          LanWireMagic.bind(ctx, ver)
          val result = LanShell.open(ctx, ver, wire)
          promise.resolve(result)
        } catch (e: Exception) {
          promise.reject("E_LAN_SHELL_OPEN", e.message, e)
        }
      }
    }

    /**
     * Share a local file via ACTION_SEND + FileProvider (app-private cache).
     * Public folders are only for the user-facing Save action, not Share.
     *
     * QQ/WeChat may hand the stream to a Service; Intent flags alone often
     * do not reach it. ClipData + explicit grantUriPermission (and <queries>)
     * are required so the target can read our private URI.
     */
  }

  private fun ModuleDefinitionBuilder.registerShareAndSaveApi() {
    AsyncFunction("openFile") { options: Map<String, Any?>, promise: Promise ->
      val ctx = appContext.reactContext ?: run {
        promise.reject("E_LAN_OPEN", "No context", null)
        return@AsyncFunction
      }
      val uri = options["uri"] as? String
      if (uri.isNullOrBlank()) {
        promise.reject("E_LAN_OPEN", "uri required", null)
        return@AsyncFunction
      }
      val mimeType = (options["mimeType"] as? String)?.trim()
      val fileName = (options["fileName"] as? String)?.trim().orEmpty().ifBlank { "file" }
      mainHandler.post {
        try {
          LanFileIntents.open(ctx, uri, mimeType, fileName)
          promise.resolve(null)
        } catch (error: Exception) {
          promise.reject("E_LAN_OPEN", error.message, error)
        }
      }
    }

    AsyncFunction("shareFile") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val ctx = appContext.reactContext ?: throw IllegalStateException("No context")
          val uriStr = options["uri"] as? String ?: throw IllegalArgumentException("uri required")
          val mimeType = (options["mimeType"] as? String)?.trim().orEmpty()
            .ifBlank { "application/octet-stream" }
          val title = (options["title"] as? String)?.trim().orEmpty()
            .ifBlank { "Share file" }
          val displayName = (options["fileName"] as? String)?.trim().orEmpty()
            .ifBlank { File(uriToPath(uriStr)).name }
          val path = uriToPath(uriStr)
          val source = File(path)
          if (!source.isFile || source.length() <= 0L) {
            throw IllegalArgumentException("Not a readable file: $path")
          }

          val shareDir = File(ctx.cacheDir, "share").apply { mkdirs() }
          val safeName = displayName.replace(Regex("[^\\w.\\- ()\\[\\]]+"), "_").take(120)
            .ifBlank { "shared-file" }
          val staged = File(shareDir, "s-${System.currentTimeMillis()}-$safeName")
          source.copyTo(staged, overwrite = true)
          if (!staged.isFile || staged.length() <= 0L) {
            throw IllegalStateException("Share staging copy failed")
          }

          val contentUri = fileProviderUri(ctx, staged)
          val grantFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
          val clip = ClipData.newUri(ctx.contentResolver, safeName, contentUri)

          mainHandler.post {
            try {
              val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_SUBJECT, safeName)
                putExtra(Intent.EXTRA_TITLE, safeName)
                addFlags(grantFlags)
                clipData = clip
              }
              val chooser = Intent.createChooser(sendIntent, title).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(grantFlags)
                clipData = clip
              }

              val knownPkgs = listOf(
                "com.tencent.mobileqq",
                "com.tencent.tim",
                "com.tencent.mm",
                "com.tencent.mobileqqi",
              )
              for (pkg in knownPkgs) {
                try {
                  ctx.grantUriPermission(pkg, contentUri, grantFlags)
                } catch (_: Exception) {
                }
              }
              val targets = ctx.packageManager.queryIntentActivities(
                sendIntent,
                PackageManager.MATCH_DEFAULT_ONLY
              )
              for (resolve in targets) {
                try {
                  ctx.grantUriPermission(
                    resolve.activityInfo.packageName,
                    contentUri,
                    grantFlags
                  )
                } catch (_: Exception) {
                }
              }

              Log.i(
                TAG,
                "shareFile uri=$contentUri mime=$mimeType size=${staged.length()} targets=${targets.size}"
              )
              ctx.startActivity(chooser)
              promise.resolve(null)
            } catch (e: Exception) {
              promise.reject("E_LAN_SHARE", e.message, e)
            }
          }
        } catch (e: Exception) {
          promise.reject("E_LAN_SHARE", e.message, e)
        }
      }
    }

    /**
     * Save a local file into public MediaStore (gallery / Downloads) — user-facing Save.
     * Share must NOT use this path; it stays app-private + FileProvider.
     */
    AsyncFunction("savePublicFile") { options: Map<String, Any?>, promise: Promise ->
      io.execute {
        try {
          val ctx = appContext.reactContext ?: throw IllegalStateException("No context")
          if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IllegalStateException("Public MediaStore save requires Android 10+")
          }
          val uriStr = options["uri"] as? String ?: throw IllegalArgumentException("uri required")
          val mimeType = (options["mimeType"] as? String)?.trim().orEmpty()
            .ifBlank { "application/octet-stream" }
          val displayName = (options["fileName"] as? String)?.trim().orEmpty()
            .ifBlank { File(uriToPath(uriStr)).name }
          val source = File(uriToPath(uriStr))
          if (!source.isFile || source.length() <= 0L) {
            throw IllegalArgumentException("Not a readable file: $uriStr")
          }
          val safeName = displayName.replace(Regex("[^\\w.\\- ()\\[\\]]+"), "_").take(120)
            .ifBlank { "saved-file" }
          val publicUri = mediaStoreInsert(ctx, source, safeName, mimeType)
            ?: throw IllegalStateException("MediaStore insert failed")
          promise.resolve(mapOf("uri" to publicUri.toString(), "fileName" to safeName))
        } catch (e: Exception) {
          promise.reject("E_LAN_SAVE", e.message, e)
        }
      }
    }

  }

  @Synchronized
  private fun stopPlazaSession(ownerIdentityId: String?, generation: Long? = null) {
    val requestedOwner = ownerIdentityId?.trim()?.takeIf { it.isNotEmpty() }
    val activeOwner = plazaOwnerIdentity
    // An old identity-scoped Provider may finish cleanup after the next
    // identity has already configured its UDP session. Never let stale cleanup
    // close a different owner's transport.
    if (requestedOwner != null && activeOwner != null && requestedOwner != activeOwner) return
    if (generation != null && generation < plazaSessionGeneration) return
    if (generation != null) plazaSessionGeneration = generation
    plazaOwnerIdentity = null
    plazaDirectoryMonitoring = false
    mainHandler.removeCallbacks(plazaRetry)
    mainHandler.removeCallbacks(plazaDirectoryRefresh)
    NativeLanTransportDispatch.attachPlaza(null)
    NativeLanTransportDispatch.attachPlazaFileRemover(null)
    NativeLanTransportDispatch.attachPlazaFilePreparer(null)
    plaza?.stop()
    NativePlazaDirectory.clear()
    NativeLanTransportDispatch.publishPlazaSessionProjection(requestedOwner ?: activeOwner, false, false)
    emit("onPlazaDirectoryChanged", mapOf("snapshot" to "[]"))
  }

  private fun uriToPath(uri: String): String {
    return when {
      uri.startsWith("file://") -> uri.removePrefix("file://")
      uri.startsWith("file:") -> uri.removePrefix("file:")
      else -> uri
    }
  }

  private fun fileProviderUri(context: android.content.Context, file: File): Uri {
    val pkg = context.packageName
    val authorities = listOf(
      "$pkg.lantransport.share",
      "$pkg.FileSystemFileProvider",
      "$pkg.fileprovider",
    )
    var last: Exception? = null
    for (authority in authorities) {
      try {
        return FileProvider.getUriForFile(context, authority, file)
      } catch (e: Exception) {
        last = e
      }
    }
    throw last ?: IllegalArgumentException("No FileProvider for ${file.absolutePath}")
  }

  private fun mediaStoreInsert(
    context: android.content.Context,
    file: File,
    displayName: String,
    mimeType: String,
  ): Uri? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    return try {
      val resolver = context.contentResolver
      val isImage = mimeType.startsWith("image/")
      val isVideo = mimeType.startsWith("video/")
      val isAudio = mimeType.startsWith("audio/")
      val collection = when {
        isImage -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        isVideo -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        isAudio -> MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
      }
      val values = ContentValues().apply {
        when {
          isImage -> {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.IS_PENDING, 1)
          }
          isVideo -> {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(MediaStore.Video.Media.IS_PENDING, 1)
          }
          isAudio -> {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
          }
          else -> {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.IS_PENDING, 1)
          }
        }
      }
      val item = resolver.insert(collection, values) ?: return null
      resolver.openOutputStream(item)?.use { out ->
        FileInputStream(file).use { input -> input.copyTo(out) }
      } ?: run {
        resolver.delete(item, null, null)
        return null
      }
      values.clear()
      when {
        isImage -> values.put(MediaStore.Images.Media.IS_PENDING, 0)
        isVideo -> values.put(MediaStore.Video.Media.IS_PENDING, 0)
        isAudio -> values.put(MediaStore.Audio.Media.IS_PENDING, 0)
        else -> values.put(MediaStore.Downloads.IS_PENDING, 0)
      }
      resolver.update(item, values, null, null)
      item
    } catch (e: Exception) {
      Log.w(TAG, "mediaStoreInsert failed: ${e.message}")
      null
    }
  }
}
