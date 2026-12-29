package expo.modules.chatthread

import android.content.Context
import android.os.Handler
import android.os.Looper
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import expo.modules.lantransport.NativeMigrationCrypto
import org.json.JSONObject
import java.security.MessageDigest

/** Process-only importer/exporter session binding and authenticated migration coordination. */
internal object NativeMigrationImportSession {
  private val main = Handler(Looper.getMainLooper())
  private data class Session(
    val id: String,
    val peerIdentityId: String,
    val host: String? = null,
    val port: Int? = null,
    val quicPort: Int? = null,
    val quicCertFp: String? = null,
  )
  private data class Offer(
    val id: String,
    val ownerIdentityId: String,
    var token: String,
    var tokenExp: Long,
    val metadata: String,
    var exporterPublicKey: String = "",
    var qrHost: String = "",
    var qrPort: Int = 0,
    var qrQuicPort: Int = 0,
    var qrQuicCertFp: String = "",
    var keyEstablished: Boolean = false,
    var exportedIdentityIds: List<String> = emptyList(),
    var transferReady: Boolean = false,
    var importedProofConsumed: Boolean = false,
    var tokenConsumed: Boolean = false,
    var confirmRequested: Boolean = false,
    var approvalInFlight: Boolean = false,
    var peerIdentityId: String? = null,
    var replyHost: String? = null,
    var replyPort: Int? = null,
  )
  @Volatile private var active: Session? = null
  @Volatile private var offer: Offer? = null

  @Synchronized
  fun register(
    sessionId: String,
    peerIdentityId: String,
    host: String? = null,
    port: Int? = null,
    quicPort: Int? = null,
    quicCertFp: String? = null,
  ) {
    val id = sessionId.trim().lowercase()
    val peer = peerIdentityId.trim().lowercase()
    require(id.matches(Regex("^[a-f0-9]{16,64}$"))) { "Invalid migration session ID" }
    require(peer.matches(Regex("^[a-f0-9]{32}$"))) { "Invalid migration peer identity" }
    require(quicPort == null || quicPort in 1..65535) { "Invalid migration QUIC port" }
    require(quicCertFp == null || quicCertFp.matches(Regex("^[a-f0-9]{64}$"))) { "Invalid migration certificate pin" }
    active?.takeIf { it.id != id }?.let {
      NativeLanTransportDispatch.clearMigrationCrypto(it.id)
      NativeLanTransportDispatch.removeMigrationBundle(it.id)
    }
    active = Session(
      id, peer, host?.trim()?.takeIf { it.isNotBlank() }, port?.takeIf { it in 1..65535 },
      quicPort, quicCertFp?.trim()?.lowercase(),
    )
  }

  fun beginImporterHandshake(raw: String, complete: (Throwable?) -> Unit) {
    val request = runCatching { JSONObject(raw) }.getOrElse { complete(it); return }
    val id = request.optString("sessionId").trim().lowercase()
    val peer = request.optString("peerIdentityId").trim().lowercase()
    val token = request.optString("token").trim().lowercase()
    val tokenExp = request.optLong("tokenExp", 0L)
    val exporterPublicKey = request.optString("exporterPublicKey").trim().lowercase()
    val host = request.optString("host").trim()
    val port = request.optInt("port", 0)
    val quicPort = request.optInt("quicPort", 0)
    val quicCertFp = request.optString("quicCertFp").trim().lowercase()
    try {
      require(id.matches(Regex("^[a-f0-9]{16,64}$"))) { "Invalid migration session ID" }
      require(peer.matches(Regex("^[a-f0-9]{32}$"))) { "Invalid migration peer identity" }
      require(token.matches(Regex("^[a-f0-9]{32}$")) && tokenExp > System.currentTimeMillis()) { "Migration QR token expired or invalid" }
      require(exporterPublicKey.matches(Regex("^[a-f0-9]{64}$"))) { "Invalid migration public key" }
      require(host.isNotBlank() && host.length <= 255 && port in 1..65535) { "Invalid migration host endpoint" }
      require(quicPort in 1..65535 && quicCertFp.matches(Regex("^[a-f0-9]{64}$"))) { "Invalid migration QUIC pin" }
      fun waitForEndpoint(attempt: Int) {
        val endpoint = NativeLanTransportDispatch.localEndpoint()
        val replyHost = endpoint?.get("host")?.toString()?.trim().orEmpty()
        val replyPort = (endpoint?.get("port") as? Number)?.toInt() ?: 0
        if (replyHost.isBlank() || replyHost.length > 255 || replyPort !in 1..65535) {
          if (attempt >= 20) {
            complete(IllegalStateException("LAN endpoint not ready on this device"))
          } else {
            main.postDelayed({ waitForEndpoint(attempt + 1) }, 250L)
          }
          return
        }
        try {
          val publicKey = NativeMigrationCrypto.begin(id)
          NativeMigrationCrypto.derive(id, exporterPublicKey)
          register(id, peer, host, port, quicPort, quicCertFp)
          val body = JSONObject()
            .put("sessionId", id)
            .put("token", token)
            .put("transPubKeyB", publicKey)
            .put("replyHost", replyHost)
            .put("replyPort", replyPort)
          val packet = JSONObject()
            .put("peerIdentityId", peer)
            .put("host", host)
            .put("port", port)
            .put("prefix", "qc:mig_hello:")
            .put("body", body)
            .toString()
          NativeLanTransportDispatch.sendSystemMessage(packet) { error ->
            if (error != null) {
              clear(id)
              complete(error)
            } else {
              complete(null)
            }
          }
        } catch (error: Throwable) {
          NativeMigrationCrypto.clear(id)
          clear(id)
          complete(error)
        }
      }
      waitForEndpoint(0)
    } catch (error: Throwable) {
      NativeMigrationCrypto.clear(id)
      clear(id)
      complete(error)
    }
  }

  /** Consume a scanned offer inside native code so its one-time token never crosses the Expo bridge. */
  fun beginImporterHandshakeFromScannedQr(rawQr: String, complete: (Throwable?) -> Unit) {
    val request = runCatching {
      val qr = JSONObject(rawQr)
      require(qr.optString("kind") == "migration" && qr.optInt("v", 0) == 2) { "Invalid migration QR" }
      JSONObject()
        .put("sessionId", qr.getString("sessionId"))
        .put("peerIdentityId", qr.getString("senderIdentityId"))
        .put("token", qr.getString("token"))
        .put("tokenExp", qr.getLong("tokenExp"))
        .put("exporterPublicKey", qr.getString("transPubKeyA"))
        .put("host", qr.getString("host"))
        .put("port", qr.getInt("port"))
        .put("quicPort", qr.getInt("quicPort"))
        .put("quicCertFp", qr.getString("quicCertFp"))
        .toString()
    }.getOrElse { complete(it); return }
    beginImporterHandshake(request, complete)
  }

  fun sendImportedProof(complete: (Throwable?) -> Unit) {
    val current = active ?: run { complete(IllegalStateException("Migration import session is unavailable")); return }
    val host = current.host ?: run { complete(IllegalStateException("Migration peer endpoint is unavailable")); return }
    val port = current.port ?: run { complete(IllegalStateException("Migration peer endpoint is unavailable")); return }
    try {
      val proof = NativeLanTransportDispatch.sealMigrationCrypto(current.id, "mig-commit|${current.id}", "imported")
        ?: error("Migration completion proof is unavailable")
      val packet = JSONObject()
        .put("peerIdentityId", current.peerIdentityId)
        .put("host", host)
        .put("port", port)
        .put("prefix", "qc:mig_imported:")
        .put("body", JSONObject().put("sessionId", current.id).put("sealedProof", proof))
        .toString()
      NativeLanTransportDispatch.sendSystemMessage(packet, complete)
    } catch (error: Throwable) {
      complete(error)
    }
  }

  fun sendConfirmRequest(complete: (Throwable?) -> Unit) {
    val current = active ?: run { complete(IllegalStateException("Migration import session is unavailable")); return }
    val host = current.host ?: run { complete(IllegalStateException("Migration peer endpoint is unavailable")); return }
    val port = current.port ?: run { complete(IllegalStateException("Migration peer endpoint is unavailable")); return }
    val packet = JSONObject()
      .put("peerIdentityId", current.peerIdentityId)
      .put("host", host)
      .put("port", port)
      .put("prefix", "qc:mig_confirm_req:")
      .put("body", JSONObject().put("sessionId", current.id))
      .toString()
    NativeLanTransportDispatch.sendSystemMessage(packet, complete)
  }

  @Synchronized
  fun clear(sessionId: String?) {
    val current = active
    val requestedId = sessionId?.trim()?.lowercase().orEmpty()
    if (current != null) {
      if (requestedId.isNotBlank() && current.id != requestedId) return
      active = null
      NativeLanTransportDispatch.clearMigrationCrypto(current.id)
      NativeLanTransportDispatch.removeMigrationBundle(current.id)
    }
    NativeMigrationUiProgress.clear(requestedId.ifBlank { current?.id })
  }

  /** Erase process-only migration keys and QR token state when the Expo module is torn down. */
  @Synchronized
  fun clearAll() {
    val sessionIds = listOfNotNull(active?.id, offer?.id).distinct()
    active = null
    offer = null
    sessionIds.forEach(NativeLanTransportDispatch::clearMigrationCrypto)
    sessionIds.forEach(NativeLanTransportDispatch::removeMigrationBundle)
    NativeMigrationUiProgress.clear(null)
  }

  /** Create the Android exporter offer without returning its one-time token or QR body to RN. */
  @Synchronized
  fun createOfferNative(context: Context, ownerIdentityId: String, metadata: String): String {
    val owner = ownerIdentityId.trim().lowercase()
    require(owner.matches(Regex("^[a-f0-9]{32}$"))) { "Invalid migration identity" }
    require(NativeAppRepository.activeIdentityId(context.applicationContext)?.equals(owner, true) == true) {
      "Migration identity is not active"
    }
    val parsedMetadata = JSONObject(metadata)
    require(parsedMetadata.optInt("identityCount", -1) >= 0 && parsedMetadata.optInt("messageCount", -1) >= 0) {
      "Invalid migration summary"
    }
    val endpoint = NativeLanTransportDispatch.localEndpoint() ?: error("LAN endpoint not ready")
    val host = endpoint["host"]?.toString()?.trim().orEmpty()
    val port = (endpoint["port"] as? Number)?.toInt() ?: 0
    val quicPort = (endpoint["quicPort"] as? Number)?.toInt() ?: 0
    val certFp = endpoint["quicCertFp"]?.toString()?.trim()?.lowercase().orEmpty()
    require(host.isNotBlank() && host.length <= 255 && port in 1..65535 && quicPort in 1..65535 &&
      certFp.matches(Regex("^[a-f0-9]{64}$"))) { "QUIC endpoint not ready" }
    val id = ByteArray(8).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val token = ByteArray(16).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    val tokenExp = System.currentTimeMillis() + 120_000L
    val previous = offer
    if (previous != null) NativeLanTransportDispatch.clearMigrationCrypto(previous.id)
    val publicKey = NativeMigrationCrypto.begin(id)
    offer = Offer(id, owner, token, tokenExp, parsedMetadata.toString(), publicKey, host, port, quicPort, certFp)
    return JSONObject().put("sessionId", id).put("tokenExp", tokenExp).put("senderIdentityId", owner).toString()
  }

  /** Renew an expired native QR while retaining the current exporter session. */
  @Synchronized
  fun refreshOfferNative(sessionId: String): String {
    val current = offer ?: error("No active migration offer")
    require(current.id == sessionId.trim().lowercase()) { "Migration session changed" }
    if (current.tokenConsumed && current.keyEstablished) {
      return JSONObject().put("sessionId", current.id).put("tokenExp", current.tokenExp).put("senderIdentityId", current.ownerIdentityId).toString()
    }
    if (current.tokenConsumed) {
      current.exporterPublicKey = NativeMigrationCrypto.begin(current.id)
      current.peerIdentityId = null
      current.replyHost = null
      current.keyEstablished = false
    }
    val endpoint = NativeLanTransportDispatch.localEndpoint() ?: error("LAN endpoint not ready")
    val host = endpoint["host"]?.toString()?.trim().orEmpty()
    val port = (endpoint["port"] as? Number)?.toInt() ?: 0
    val quicPort = (endpoint["quicPort"] as? Number)?.toInt() ?: 0
    val certFp = endpoint["quicCertFp"]?.toString()?.trim()?.lowercase().orEmpty()
    require(host.isNotBlank() && host.length <= 255 && port in 1..65535 && quicPort in 1..65535 &&
      certFp.matches(Regex("^[a-f0-9]{64}$"))) { "QUIC endpoint not ready" }
    current.qrHost = host
    current.qrPort = port
    current.qrQuicPort = quicPort
    current.qrQuicCertFp = certFp
    current.tokenExp = System.currentTimeMillis() + 120_000L
    current.token = ByteArray(16).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    current.tokenConsumed = false
    return JSONObject().put("sessionId", current.id).put("tokenExp", current.tokenExp).put("senderIdentityId", current.ownerIdentityId).toString()
  }

  @Synchronized
  fun offerQrPayload(sessionId: String): String {
    val current = offer ?: error("No active migration offer")
    require(current.id == sessionId.trim().lowercase() && current.tokenExp > System.currentTimeMillis()) { "Migration QR expired" }
    require(current.exporterPublicKey.isNotBlank() && current.qrHost.isNotBlank() && current.qrPort in 1..65535 &&
      current.qrQuicPort in 1..65535 && current.qrQuicCertFp.matches(Regex("^[a-f0-9]{64}$"))) { "Migration QR is not ready" }
    return JSONObject().put("kind", "migration").put("v", 2).put("sessionId", current.id)
      .put("transPubKeyA", current.exporterPublicKey).put("host", current.qrHost).put("port", current.qrPort)
      .put("quicPort", current.qrQuicPort).put("quicCertFp", current.qrQuicCertFp)
      .put("token", current.token).put("tokenExp", current.tokenExp).put("senderIdentityId", current.ownerIdentityId).toString()
  }

  @Synchronized
  fun clearOffer(sessionId: String?) {
    val current = offer ?: return
    if (!sessionId.isNullOrBlank() && current.id != sessionId.trim().lowercase()) return
    offer = null
    NativeLanTransportDispatch.clearMigrationCrypto(current.id)
  }

  @Synchronized
  fun setExportedIdentityIds(sessionId: String, rawIds: String) {
    val current = offer ?: throw IllegalStateException("No active migration offer")
    require(current.id == sessionId.trim().lowercase()) { "Migration session changed" }
    val json = org.json.JSONArray(rawIds)
    val ids = (0 until json.length()).map { json.optString(it).trim().lowercase() }
    require(ids.isNotEmpty() && ids.size <= 512 && ids.distinct().size == ids.size &&
      ids.all { it.matches(Regex("^[a-f0-9]{32}$")) }) { "Invalid exported identity list" }
    current.exportedIdentityIds = ids
  }

  @Synchronized
  fun markTransferReady(sessionId: String) {
    val current = offer ?: return
    if (current.id == sessionId.trim().lowercase() && current.exportedIdentityIds.isNotEmpty()) {
      current.transferReady = true
    }
  }

  /** Send approval and the native prepared bundle for the authenticated importer request. */
  fun approveOffer(context: Context, sessionId: String, peerIdentityId: String, complete: (Throwable?) -> Unit) {
    val app = context.applicationContext
    val current = synchronized(this) {
      val value = offer ?: run { complete(IllegalStateException("No active migration offer")); return }
      require(value.id == sessionId.trim().lowercase()) { "Migration offer changed" }
      require(value.peerIdentityId == peerIdentityId.trim().lowercase() && value.confirmRequested && value.keyEstablished) {
        "Migration confirmation is not bound to this device"
      }
      require(!value.approvalInFlight && !value.transferReady) { "Migration export is already running" }
      value.approvalInFlight = true
      value
    }
    NativeChatSessionStore.execute {
      val installation = runCatching {
        require(NativeAppRepository.activeIdentityId(app)?.trim()?.equals(current.ownerIdentityId, true) == true) {
          "Migration identity is no longer active"
        }
        JSONObject(NativeAppRepository.appInstance(app) ?: error("App installation is unavailable"))
          .optString("installation_id").trim().also { require(it.isNotBlank()) { "App installation ID is unavailable" } }
      }
      installation.onFailure { error ->
        synchronized(this) { if (offer === current) current.approvalInFlight = false }
        main.post { complete(error) }
      }.onSuccess { installationId ->
        val confirmation = JSONObject()
          .put("selfIdentityId", current.ownerIdentityId)
          .put("selfInstallationId", installationId)
          .put("peerIdentityId", peerIdentityId.trim().lowercase())
          .put("host", current.replyHost ?: "")
          .put("port", current.replyPort ?: 0)
          .put("prefix", "qc:mig_confirm_ack:")
          .put("body", JSONObject().put("sessionId", current.id))
          .toString()
        NativeLanTransportDispatch.sendSystemMessage(confirmation) { confirmError ->
          if (confirmError != null) {
            synchronized(this) { if (offer === current) current.approvalInFlight = false }
            complete(confirmError)
            return@sendSystemMessage
          }
          NativeChatSessionStore.execute {
            val draft = runCatching { JSONObject(NativeMigrationBundleExport.create(app, installationId, current.id)) }
            draft.onFailure { error ->
              synchronized(this) { if (offer === current) current.approvalInFlight = false }
              main.post { complete(error) }
            }.onSuccess { value ->
              val token = value.optString("token").trim()
              if (token.isBlank()) {
                synchronized(this) { if (offer === current) current.approvalInFlight = false }
                main.post { complete(IllegalStateException("Migration export draft is unavailable")) }
              } else {
                NativeMigrationBundleExport.send(app, token, mapOf(
                  "sessionId" to current.id,
                  "selfIdentityId" to current.ownerIdentityId,
                  "peerIdentityId" to peerIdentityId.trim().lowercase(),
                  "host" to current.replyHost.orEmpty(),
                  "port" to (current.replyPort ?: 0),
                  "prefix" to "qc:mig_ready:",
                )) { sendError ->
                  synchronized(this) {
                    if (offer === current) {
                      current.approvalInFlight = false
                      if (sendError == null) current.transferReady = true
                    }
                  }
                  complete(sendError)
                }
              }
            }
          }
        }
      }
    }
  }

  /** Send a denial only for the importer whose authenticated request is pending. */
  fun denyOffer(sessionId: String, peerIdentityId: String, complete: (Throwable?) -> Unit) {
    val current = synchronized(this) {
      val value = offer ?: run { complete(IllegalStateException("No active migration offer")); return }
      require(value.id == sessionId.trim().lowercase()) { "Migration offer changed" }
      require(value.peerIdentityId == peerIdentityId.trim().lowercase() && value.confirmRequested && !value.approvalInFlight) {
        "Migration confirmation is not bound to this device"
      }
      value
    }
    NativeLanTransportDispatch.sendSystemMessage(JSONObject()
      .put("selfIdentityId", current.ownerIdentityId)
      .put("peerIdentityId", peerIdentityId.trim().lowercase())
      .put("host", current.replyHost ?: "")
      .put("port", current.replyPort ?: 0)
      .put("prefix", "qc:mig_abort:")
      .put("body", JSONObject().put("sessionId", current.id).put("reason", "denied"))
      .toString()) { error ->
      if (error == null) synchronized(this) {
        if (offer === current && current.peerIdentityId == peerIdentityId.trim().lowercase()) {
          current.confirmRequested = false
        }
      }
      complete(error)
    }
  }

  /** Returns true for all importer control prefixes, including stale/malformed packets. */
  fun receive(context: Context, text: String, localOwnerIdentityId: String, senderIdentityId: String, emit: (String, Map<String, Any?>) -> Unit): Boolean {
    val offerPrefix = listOf("qc:mig_hello:", "qc:mig_confirm_req:").firstOrNull(text::startsWith)
    if (offerPrefix != null) {
      val body = runCatching { JSONObject(text.removePrefix(offerPrefix)) }.getOrNull() ?: return true
      val current = offer ?: return false
      if (localOwnerIdentityId.trim().lowercase() != current.ownerIdentityId || senderIdentityId == current.ownerIdentityId) return true
      val requestSessionId = body.optString("sessionId").trim().lowercase()
      if (requestSessionId != current.id) return true
      if (offerPrefix == "qc:mig_confirm_req:") {
        if (current.peerIdentityId == senderIdentityId) {
          synchronized(this) { if (offer === current) current.confirmRequested = true }
          emit("onNativeMigrationSignal", mapOf("type" to "offer_confirm", "sessionId" to current.id, "peerIdentityId" to senderIdentityId))
        }
        return true
      }
      val token = body.optString("token").trim().lowercase()
      val peerPublicKey = body.optString("transPubKeyB").trim().lowercase()
      if (current.tokenConsumed || System.currentTimeMillis() > current.tokenExp ||
        !MessageDigest.isEqual(token.toByteArray(Charsets.US_ASCII), current.token.toByteArray(Charsets.US_ASCII)) ||
        !peerPublicKey.matches(Regex("^[a-f0-9]{64}$"))) return true
      synchronized(this) {
        if (offer !== current || current.tokenConsumed) return true
        current.tokenConsumed = true
        current.peerIdentityId = senderIdentityId
        val replyHost = body.optString("replyHost").trim()
        val replyPort = body.optInt("replyPort", 0)
        if (replyHost.isNotBlank() && replyHost.length <= 255 && replyPort in 1..65535) {
          current.replyHost = replyHost
          current.replyPort = replyPort
        }
      }
      try {
        NativeLanTransportDispatch.deriveMigrationCrypto(current.id, peerPublicKey)
          ?: error("Native migration key derivation is unavailable")
        synchronized(this) { if (offer === current) current.keyEstablished = true }
        val sealedMeta = NativeLanTransportDispatch.sealMigrationCrypto(current.id, "mig-meta|${current.id}", current.metadata)
          ?: error("Native migration summary sealing is unavailable")
        NativeLanTransportDispatch.sendSystemMessage(JSONObject()
          .put("peerIdentityId", senderIdentityId).put("prefix", "qc:mig_hello_ack:")
          .put("body", JSONObject().put("sessionId", current.id).put("sealedMeta", sealedMeta)).toString()) { sendError ->
          if (sendError != null) {
            emit("onNativeMigrationSignal", mapOf("type" to "offer_error", "sessionId" to current.id,
              "peerIdentityId" to senderIdentityId, "message" to "Could not send migration handshake response"))
          } else {
            emit("onNativeMigrationSignal", mapOf("type" to "offer_hello", "sessionId" to current.id,
              "peerIdentityId" to senderIdentityId, "metadata" to current.metadata,
              "replyHost" to current.replyHost, "replyPort" to current.replyPort))
          }
        }
      } catch (error: Throwable) {
        emit("onNativeMigrationSignal", mapOf("type" to "offer_error", "sessionId" to current.id,
          "peerIdentityId" to senderIdentityId, "message" to (error.message ?: "Migration handshake failed").take(160)))
      }
      return true
    }
    if (text.startsWith("qc:mig_imported:")) {
      val body = runCatching { JSONObject(text.removePrefix("qc:mig_imported:")) }.getOrNull() ?: return true
      val current = offer ?: return true
      val sessionId = body.optString("sessionId").trim().lowercase()
      val sealedProof = body.optString("sealedProof").trim()
      synchronized(this) {
        if (offer !== current || !current.transferReady || current.importedProofConsumed ||
          current.id != sessionId || current.ownerIdentityId != localOwnerIdentityId.trim().lowercase() ||
          current.peerIdentityId != senderIdentityId.trim().lowercase() ||
          current.exportedIdentityIds.isEmpty() || sealedProof.isEmpty() || sealedProof.length > 4096) return true
        val proof = runCatching {
          NativeLanTransportDispatch.openMigrationCrypto(current.id, "mig-commit|${current.id}", sealedProof)
        }.getOrNull()
        if (proof != "imported") return true
        current.importedProofConsumed = true
      }
      val retiredProof = runCatching {
        NativeLanTransportDispatch.sealMigrationCrypto(current.id, "mig-retired|${current.id}", "retired")
          ?: error("Migration completion proof is unavailable")
      }.getOrElse {
        synchronized(this) { if (offer === current) current.importedProofConsumed = false }
        emit("onNativeMigrationSignal", mapOf("type" to "offer_error", "sessionId" to current.id,
          "peerIdentityId" to senderIdentityId, "message" to "Could not create migration completion proof"))
        return true
      }
      NativeLanTransportDispatch.sendSystemMessage(JSONObject()
        .put("selfIdentityId", current.ownerIdentityId)
        .put("peerIdentityId", senderIdentityId)
        .put("host", current.replyHost ?: "")
        .put("port", current.replyPort ?: 0)
        .put("prefix", "qc:mig_retired:")
        .put("body", JSONObject().put("sessionId", current.id).put("sealedProof", retiredProof)).toString()) { sendError ->
        if (sendError != null) {
          synchronized(this) { if (offer === current) current.importedProofConsumed = false }
          emit("onNativeMigrationSignal", mapOf("type" to "offer_error", "sessionId" to current.id,
            "peerIdentityId" to senderIdentityId, "message" to "Could not send migration completion proof"))
        } else {
          NativeChatMutations.retireMigratedSource(context.applicationContext, org.json.JSONArray(current.exportedIdentityIds).toString()) { retireError ->
            if (retireError != null) {
              synchronized(this) { if (offer === current) current.importedProofConsumed = false }
              emit("onNativeMigrationSignal", mapOf("type" to "offer_error", "sessionId" to current.id,
                "peerIdentityId" to senderIdentityId, "message" to "Could not archive migrated source identities"))
            } else {
              synchronized(this) { if (offer === current) offer = null }
              NativeLanTransportDispatch.clearMigrationCrypto(current.id)
              NativeLanTransportDispatch.stopDiscovery()
              emit("onNativeMigrationSignal", mapOf("type" to "offer_retired", "sessionId" to current.id,
                "peerIdentityId" to senderIdentityId))
            }
          }
        }
      }
      return true
    }
    val prefix = listOf(
      "qc:mig_hello_ack:", "qc:mig_confirm_ack:", "qc:mig_ready:", "qc:mig_abort:", "qc:mig_retired:",
    ).firstOrNull(text::startsWith) ?: return false
    val body = runCatching { JSONObject(text.removePrefix(prefix)) }.getOrNull() ?: return true
    val session = active ?: return true
    if (senderIdentityId.trim().lowercase() != session.peerIdentityId) return true
    val sessionId = body.optString("sessionId").trim().lowercase()
    if (prefix != "qc:mig_abort:" && sessionId != session.id) return true
    if (prefix == "qc:mig_abort:" && sessionId.isNotEmpty() && sessionId != session.id) return true

    val event: Map<String, Any?> = when (prefix) {
      "qc:mig_hello_ack:" -> {
        val sealedMeta = body.optString("sealedMeta").trim()
        if (sealedMeta.isEmpty() || sealedMeta.length > 1_000_000) return true
        val metadata = NativeLanTransportDispatch.openMigrationCrypto(
          session.id, "mig-meta|${session.id}", sealedMeta,
        ) ?: run {
          emit("onNativeMigrationSignal", mapOf("type" to "abort", "sessionId" to session.id,
            "reason" to "Could not verify the migration summary"))
          return true
        }
        val safeMetadata = runCatching {
          val source = JSONObject(metadata)
          val names = source.optJSONArray("nicknameSample") ?: org.json.JSONArray()
          val safeNames = org.json.JSONArray()
          for (index in 0 until minOf(names.length(), 3)) {
            names.optString(index).trim().take(40).takeIf { it.isNotBlank() }?.let { safeNames.put(it) }
          }
          JSONObject()
            .put("identityCount", source.optLong("identityCount", 0L).coerceIn(0L, 1_000_000_000L))
            .put("contactCount", source.optLong("contactCount", 0L).coerceIn(0L, 1_000_000_000L))
            .put("groupCount", source.optLong("groupCount", 0L).coerceIn(0L, 1_000_000_000L))
            .put("messageCount", source.optLong("messageCount", 0L).coerceIn(0L, 1_000_000_000L))
            .put("attachmentCount", source.optLong("attachmentCount", 0L).coerceIn(0L, 1_000_000_000L))
            .put("unavailableAttachmentCount", source.optLong("unavailableAttachmentCount", 0L).coerceIn(0L, 1_000_000_000L))
            .put("nicknameSample", safeNames)
        }.getOrNull() ?: run {
          emit("onNativeMigrationSignal", mapOf("type" to "abort", "sessionId" to session.id,
            "reason" to "Migration summary is invalid"))
          return true
        }
        mapOf("type" to "hello_ack", "sessionId" to session.id, "metadataJson" to safeMetadata.toString())
      }
      "qc:mig_confirm_ack:" -> mapOf("type" to "confirm_ack", "sessionId" to session.id)
      "qc:mig_ready:" -> {
        val fileId = body.optString("fileId").trim().lowercase()
        val ticket = body.optString("fileTicket").trim().lowercase()
        val name = body.optString("fileName").trim().take(180)
        val size = body.optLong("fileSize", 0L)
        val hash = body.optString("fileHash").trim().lowercase()
        if (!fileId.matches(Regex("^[a-f0-9]{32}$")) || !ticket.matches(Regex("^[a-f0-9]{32}$")) ||
          name.isBlank() || size <= 0L || !hash.matches(Regex("^[a-f0-9]{64}$"))) return true
        val quicPort = session.quicPort ?: return true
        val certFp = session.quicCertFp ?: return true
        val host = session.host ?: return true
        val port = session.port ?: return true
        val request = mapOf<String, Any?>(
          "sessionId" to session.id,
          "fileId" to fileId,
          "fileTicket" to ticket,
          "fileName" to name,
          "fileSize" to size,
          "fileHash" to hash,
          "host" to host,
          "port" to port,
          "quicPort" to quicPort,
          "peerIdentityId" to session.peerIdentityId,
          "quicCertFp" to certFp,
        )
        NativeMigrationUiProgress.update(session.id, "Downloading encrypted snapshot…", 0L, size, 0f, .72f, bytes = true)
        emit("onNativeMigrationSignal", mapOf("type" to "pull_started", "sessionId" to session.id))
        val started = NativeLanTransportDispatch.pullMigrationBundle(request, { transferred, total ->
          if (active?.id == session.id) {
            NativeMigrationUiProgress.update(session.id, "Downloading…", transferred, total, 0f, .72f, bytes = true)
            emit("onNativeMigrationSignal", mapOf(
              "type" to "pull_progress", "sessionId" to session.id,
              "bytesTransferred" to transferred, "totalBytes" to total,
            ))
          }
        }) { pulled, pullError ->
          if (active?.id != session.id) {
            // A user can cancel or replace the session while QUIC is writing.
            // The initial clear may have run before the file was created, so
            // remove it again when this stale completion arrives.
            NativeLanTransportDispatch.removeMigrationBundle(session.id)
            NativeLanTransportDispatch.clearMigrationCrypto(session.id)
          } else if (pullError != null || pulled == null) {
            emit("onNativeMigrationSignal", mapOf("type" to "abort", "sessionId" to session.id,
              "reason" to (pullError?.message ?: "Migration bundle download failed").take(120)))
          } else {
            NativeMigrationUiProgress.update(session.id, "Preparing import…", 1L, 1L, .72f, .72f)
            emit("onNativeMigrationSignal", mapOf(
              "type" to "ready", "sessionId" to session.id, "fileId" to fileId,
              "fileName" to (pulled["fileName"] as? String ?: name),
              "fileSize" to (pulled["fileSize"] as? Number ?: size),
              "fileHash" to (pulled["fileHash"] as? String ?: hash),
              "localUri" to pulled["localUri"],
            ))
          }
        }
        if (!started) {
          emit("onNativeMigrationSignal", mapOf("type" to "abort", "sessionId" to session.id,
            "reason" to "Native migration file puller is unavailable"))
        }
        return true
      }
      "qc:mig_abort:" -> mapOf("type" to "abort", "sessionId" to session.id,
        "reason" to body.optString("reason").take(120).ifBlank { "aborted" })
      else -> {
        val sealedProof = body.optString("sealedProof").trim()
        val proof = if (sealedProof.isNotEmpty() && sealedProof.length <= 4096) {
          runCatching { NativeLanTransportDispatch.openMigrationCrypto(session.id, "mig-retired|${session.id}", sealedProof) }.getOrNull()
        } else null
        if (proof != "retired") return true
        clear(session.id)
        mapOf("type" to "retired", "sessionId" to session.id)
      }
    }
    emit("onNativeMigrationSignal", event)
    return true
  }
}

internal fun ModuleDefinitionBuilder.registerNativeMigrationImportSessionFunctions(contextForCall: () -> Context) {
  ChatOnDestroy { NativeMigrationImportSession.clearAll() }
  AsyncFunction("createMigrationOfferFromLocalState") { promise: expo.modules.kotlin.Promise ->
    val context = contextForCall().applicationContext
    NativeChatSessionStore.execute {
      runCatching {
        val owner = NativeAppRepository.activeIdentityId(context)?.trim().orEmpty()
        require(owner.isNotBlank()) { "No active identity is available for migration" }
        val metadata = NativeAppRepository.migrationMetaSummary(context)
        val offer = JSONObject(NativeMigrationImportSession.createOfferNative(context, owner, metadata))
        offer.put("metadata", JSONObject(metadata)).toString()
      }.onSuccess(promise::resolve).onFailure { promise.reject("E_MIGRATION_OFFER_CREATE", it.message, it) }
    }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  AsyncFunction("createMigrationOfferNative") { ownerIdentityId: String, metadataJson: String, promise: expo.modules.kotlin.Promise ->
    runCatching { NativeMigrationImportSession.createOfferNative(contextForCall(), ownerIdentityId, metadataJson) }
      .onSuccess(promise::resolve)
      .onFailure { promise.reject("E_MIGRATION_OFFER_CREATE", it.message, it) }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  AsyncFunction("refreshMigrationOfferNative") { sessionId: String, promise: expo.modules.kotlin.Promise ->
    runCatching { NativeMigrationImportSession.refreshOfferNative(sessionId) }
      .onSuccess(promise::resolve)
      .onFailure { promise.reject("E_MIGRATION_OFFER_REFRESH", it.message, it) }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  Function("clearMigrationOfferSession") { sessionId: String? -> NativeMigrationImportSession.clearOffer(sessionId) }
  Function("setMigrationOfferExportedIdentityIds") { sessionId: String, idsJson: String -> NativeMigrationImportSession.setExportedIdentityIds(sessionId, idsJson) }
  Function("markMigrationOfferReady") { sessionId: String -> NativeMigrationImportSession.markTransferReady(sessionId) }
  AsyncFunction("approveMigrationOfferNative") { sessionId: String, peerIdentityId: String, promise: expo.modules.kotlin.Promise ->
    NativeMigrationImportSession.approveOffer(contextForCall(), sessionId, peerIdentityId) { error ->
      if (error != null) promise.reject("E_MIGRATION_APPROVE", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  AsyncFunction("denyMigrationOfferNative") { sessionId: String, peerIdentityId: String, promise: expo.modules.kotlin.Promise ->
    runCatching { NativeMigrationImportSession.denyOffer(sessionId, peerIdentityId) { error ->
      if (error != null) promise.reject("E_MIGRATION_DENY", error.message, error) else promise.resolve(null)
    } }.onFailure { promise.reject("E_MIGRATION_DENY", it.message, it) }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  AsyncFunction("registerMigrationImportSession") { sessionId: String, peerIdentityId: String ->
    NativeMigrationImportSession.register(sessionId, peerIdentityId)
  }
  AsyncFunction("beginMigrationImportHandshake") { raw: String, promise: expo.modules.kotlin.Promise ->
    NativeMigrationImportSession.beginImporterHandshake(raw) { error ->
      if (error != null) promise.reject("E_MIGRATION_HANDSHAKE", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  AsyncFunction("sendMigrationImportedProofNative") { promise: expo.modules.kotlin.Promise ->
    NativeMigrationImportSession.sendImportedProof { error ->
      if (error != null) promise.reject("E_MIGRATION_PROOF_SEND", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  AsyncFunction("sendMigrationConfirmRequestNative") { promise: expo.modules.kotlin.Promise ->
    NativeMigrationImportSession.sendConfirmRequest { error ->
      if (error != null) promise.reject("E_MIGRATION_CONFIRM_SEND", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(expo.modules.kotlin.functions.Queues.MAIN)
  Function("clearMigrationImportSession") { sessionId: String? -> NativeMigrationImportSession.clear(sessionId) }
}
