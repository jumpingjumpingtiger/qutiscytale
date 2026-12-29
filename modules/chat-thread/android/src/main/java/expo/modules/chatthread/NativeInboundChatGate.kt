package expo.modules.chatthread

import android.content.Context
import android.util.Log
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.lantransport.NativeLanTransportDispatch
import expo.modules.lantransport.NativeMessageCrypto
import expo.modules.lantransport.LanSign
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

private val recentNativeDecryptFailureAt = ConcurrentHashMap<String, Long>()

internal fun nativeBdCommitSigningPayload(
  groupId: String,
  rekeyAttemptId: String,
  generationId: String,
  senderIdentityId: String,
  timestamp: Long,
): String = listOf("qc-bdc-v1", groupId, rekeyAttemptId, generationId, senderIdentityId, timestamp.toString()).joinToString("|")

/**
 * Handles authenticated-message duplicate recovery before LanTransport emits
 * the payload to React Native. Ordinary chat content, ACK probes, friendship
 * controls, authenticated group-join controls/invites, group announcements,
 * nickname updates and group-sync requests are handled natively; controls
 * requiring a foreground permission prompt retain the compatibility inbox.
 */
internal fun ModuleDefinitionBuilder.registerNativeInboundChatGate(
  contextForCall: () -> Context,
  emit: (String, Map<String, Any?>) -> Unit,
) {
  val authWorker = Executors.newSingleThreadExecutor { Thread(it, "NativeInboundAuthGate") }
  ChatOnCreate {
    val context = contextForCall().applicationContext
    NativeLanTransportDispatch.attachInboundControlProjectionReceiver { rawMetadata ->
      val metadata = runCatching { JSONObject(rawMetadata) }.getOrNull()
        ?: return@attachInboundControlProjectionReceiver false
      val result = metadata.optJSONObject("nativeControlResult")
        ?: return@attachInboundControlProjectionReceiver false
      val kind = result.optString("kind").trim()
      if (kind == "ignored") return@attachInboundControlProjectionReceiver true
      if (kind !in setOf(
          "projection_changed", "group_join_pending", "group_joined", "group_roster_changed",
          "friend_rejected", "friend_accepted", "friend_incoming", "nickname_updated",
          "group_member_nickname_updated", "group_announce",
        )) return@attachInboundControlProjectionReceiver false
      // Mutations may complete on the main thread. Resolve projections on the
      // storage queue before publishing, and never fall back to inbox handling
      // for a control that has already been committed.
      NativeChatSessionStore.execute {
        val ownerIdentityId = metadata.optString("ownerIdentityId").trim()
          .ifBlank { runCatching { NativeAppRepository.activeIdentityId(context).orEmpty().trim() }.getOrDefault("") }
        if (ownerIdentityId.isBlank()) return@execute
        val payload = mutableMapOf<String, Any?>("ownerIdentityId" to ownerIdentityId, "kind" to kind)
        result.optString("groupId").takeIf { it.isNotBlank() && it != "null" }?.let { payload["groupId"] = it }
        result.optString("peerIdentityId").takeIf { it.isNotBlank() && it != "null" }?.let { payload["peerIdentityId"] = it }
        result.optString("nickname").takeIf { it.isNotBlank() && it != "null" }?.let { payload["nickname"] = it }
        if (kind in setOf("friend_rejected", "friend_accepted", "friend_incoming", "nickname_updated")) {
          val peerId = result.optString("peerIdentityId").trim()
          if (peerId.isNotBlank()) {
            runCatching { NativeAppRepository.contact(context, peerId) }
              .onSuccess { payload["contactSnapshotResolved"] = true; payload["contactSnapshot"] = it }
              .onFailure { Log.w("NativeInboundChat", "Contact projection unavailable", it) }
          }
        }
        if (kind in setOf(
            "projection_changed", "group_join_pending", "group_joined", "group_roster_changed",
            "friend_rejected", "friend_accepted", "friend_incoming", "group_member_nickname_updated",
        )) {
          runCatching { NativeActivityNoticeRepository.badgeSnapshot(context) }
            .getOrNull()?.let { payload["activitySnapshot"] = it }
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post { emit("onNativeInboundControlCommitted", payload) }
      }
      true
    }
    NativeLanTransportDispatch.attachInboundChatReceiver { raw, forward ->
      val envelope = runCatching { JSONObject(raw) }.getOrNull()
        ?: return@attachInboundChatReceiver false
      val type = envelope.optString("messageType")
      val messageId = envelope.optString("messageId").trim()
      val senderId = envelope.optString("senderIdentityId").trim()
      if (type == "system") Log.i("NativeInboundChat", "system envelope received")
      if (type !in setOf("text", "file", "system") || messageId.isBlank() || senderId.isBlank()) {
        return@attachInboundChatReceiver false
      }
      val owner = runCatching { NativeAppRepository.setting(context, "activeIdentityId") }
        .onFailure { Log.w("NativeInboundChat", "active identity lookup failed", it) }
        .getOrNull().orEmpty().trim()
      if (owner.isBlank()) {
        if (type == "system") Log.w("NativeInboundChat", "system envelope has no active owner")
        return@attachInboundChatReceiver false
      }
      // handleInboundMessage silently drops packets that resolve back to the
      // current identity; avoid sending those into the RN inbox at all.
      if (owner == senderId) return@attachInboundChatReceiver true
      NativeChatMutations.recoverDuplicateInboundMessage(context, owner, messageId, senderId, type) { status, error ->
        if (error != null) {
          Log.w("NativeInboundChat", "duplicate recovery failed; falling back to inbox", error)
          forward(null)
        } else if (status != "handled") {
          if (type == "system") {
            authWorker.execute {
              val metadata = { openedInner: JSONObject?, nativeControlResult: JSONObject? ->
                JSONObject().put("duplicateChecked", true)
                  .put("ownerIdentityId", owner)
                  .put("openedInner", openedInner ?: JSONObject.NULL)
                  .put("nativeControlResult", nativeControlResult ?: JSONObject.NULL).toString()
              }
              val ciphertext = envelope.optString("ciphertext")
              var openedInner: JSONObject? = null
              val systemText = try {
                val wire = runCatching { JSONObject(ciphertext) }.getOrNull()
                val header = wire?.optJSONObject("h")
                if (header?.optString("magic") == "qc1" && header.optInt("protocolVersion") == 2) {
                  openedInner = JSONObject(
                    NativeLanTransportDispatch.openP2pEnvelope(owner, senderId, ciphertext, senderId)
                      ?: error("Native P2P opener is unavailable"),
                  )
                  if (openedInner?.optString("innerType") == "system") openedInner?.optString("body") ?: "" else null
                } else ciphertext
              } catch (openError: Throwable) {
                Log.w("NativeInboundChat", "system open failed; retaining inbox fallback", openError)
                forward(metadata(null, null))
                return@execute
              }
              if (systemText != null && NativeMigrationImportSession.receive(context, systemText, owner, senderId, emit)) {
                // Importer migration signals are session/peer-bound and handled
                // natively. RN receives only the validated UI projection event.
                forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:ack_request:")) {
                val targetMessageId = runCatching {
                  JSONObject(systemText.removePrefix("qc:ack_request:")).optString("targetMessageId").trim()
                }.getOrNull().orEmpty()
                if (targetMessageId.isNotBlank()) {
                  NativeChatMutations.respondToInboundAckProbe(context, owner, targetMessageId, senderId) { _, ackError ->
                    if (ackError != null) {
                      Log.w("NativeInboundChat", "native ACK probe response failed; consuming control message", ackError)
                    }
                  }
                }
                // ACK probe handling and receipt dispatch are native-owned on
                // Android. Invalid probes must not re-enter RN's old handler.
                return@execute
              }
              if (systemText != null && (systemText.startsWith("qc:bd_round1:") || systemText.startsWith("qc:bd_round2:"))) {
                // Both BD rounds are retired and maybeAdvanceBd is a no-op.
                // Consume stale signed packets here so they never re-enter the
                // legacy RN controller or mutate its process-local attempt map.
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:bd_commit:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:bd_commit:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim().lowercase()
                val generationId = body?.optString("generationId").orEmpty().trim()
                val rekeyAttemptId = body?.optString("rekeyAttemptId").orEmpty().trim()
                val timestamp = body?.optLong("ts", 0L) ?: 0L
                val signature = body?.optString("sig").orEmpty().trim()
                val suppliedPublicKey = body?.optString("identityPub").orEmpty().trim().lowercase()
                val shapeValid = groupId.matches(Regex("[a-f0-9]{32}")) &&
                  generationId.isNotBlank() && rekeyAttemptId.isNotBlank()
                if (!shapeValid || !NativeAppRepository.hasGroupMember(context, groupId, owner) ||
                  !NativeAppRepository.hasGroupMember(context, groupId, senderId)) {
                  return@execute
                }
                val memberPublicKey = runCatching {
                  NativeChatSessionStore.readDatabase(context).rawQuery(
                    "SELECT public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1",
                    arrayOf(groupId, senderId),
                  ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0).orEmpty().trim().lowercase() else "" }
                }.getOrDefault("")
                val signerPublicKey = suppliedPublicKey.ifBlank { memberPublicKey }
                val signatureValid = signature.isBlank() || (timestamp > 0L &&
                  signerPublicKey.matches(Regex("[a-f0-9]{64}")) &&
                  LanSign.deriveIdentityId(signerPublicKey) == senderId &&
                  NativeMessageCrypto.verify(
                    nativeBdCommitSigningPayload(groupId, rekeyAttemptId, generationId, senderId, timestamp),
                    signature,
                    signerPublicKey,
                  ))
                if (!signatureValid || (suppliedPublicKey.isNotBlank() &&
                    (!suppliedPublicKey.matches(Regex("[a-f0-9]{64}")) || LanSign.deriveIdentityId(suppliedPublicKey) != senderId))) {
                  return@execute
                }
                val localGeneration = runCatching {
                  JSONObject(NativeAppRepository.groupCryptoMeta(context, groupId).orEmpty())
                    .optString("committed_generation_id").ifBlank { "0" }
                }.getOrDefault("0")
                if (localGeneration != generationId) {
                  val installationId = runCatching {
                    JSONObject(NativeAppRepository.appInstance(context).orEmpty()).optString("installation_id").trim()
                  }.getOrDefault("")
                  if (installationId.isNotBlank()) {
                    NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                      .put("selfIdentityId", owner).put("selfInstallationId", installationId)
                      .put("peerIdentityId", senderId).put("prefix", "qc:key_restore_request:")
                      .put("bodyJson", JSONObject().put("groupId", groupId).put("generationId", generationId).toString())
                      .toString()) { sendError ->
                      if (sendError != null) Log.w("NativeInboundChat", "legacy BD key-restore request failed", sendError)
                    }
                  }
                }
                // BD rekey itself is retired; only its legacy generation-mismatch
                // recovery request remains compatible, now entirely native.
                // Neither branch changes visible state, so no RN projection is sent.
                return@execute
              }
              val viewPrefixes = listOf("qc:view_sync_root:", "qc:view_sync_buckets:", "qc:view_sync_pull:", "qc:view_sync_push:")
              val viewPrefix = viewPrefixes.firstOrNull { systemText?.startsWith(it) == true }
              if (viewPrefix != null) {
                val body = runCatching { JSONObject(systemText!!.removePrefix(viewPrefix)) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim().lowercase()
                val groupEligible = groupId.matches(Regex("[a-f0-9]{32}")) && owner != senderId &&
                  NativeAppRepository.hasGroupMember(context, groupId, owner) &&
                  NativeAppRepository.hasGroupMember(context, groupId, senderId)
                if (!groupEligible || body == null) {
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  return@execute
                }
                val instance = runCatching { JSONObject(NativeAppRepository.appInstance(context).orEmpty()) }.getOrNull()
                val installationId = instance?.optString("installation_id").orEmpty().trim()
                fun sendView(prefix: String, payload: JSONObject) {
                  if (installationId.isBlank()) {
                    forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    return
                  }
                  NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                    .put("selfIdentityId", owner).put("selfInstallationId", installationId)
                    .put("peerIdentityId", senderId).put("prefix", prefix).put("bodyJson", payload.toString()).toString()) { sendError ->
                    if (sendError != null) Log.w("NativeInboundChat", "native group-view reply failed", sendError)
                  }
                }
                when (viewPrefix) {
                  "qc:view_sync_root:" -> {
                    val remoteRoot = body.optString("root").trim().lowercase()
                    if (!remoteRoot.matches(Regex("[a-f0-9]{64}"))) {
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else {
                      val localRoot = NativeAppRepository.groupViewRoot(context, groupId).lowercase()
                      if (localRoot == remoteRoot) {
                        NativeGroupHeartbeatDispatch.recordDiffOutcome(groupId, senderId, localRoot)
                      } else sendView("qc:view_sync_buckets:", JSONObject()
                        .put("groupId", groupId).put("buckets", JSONArray(NativeAppRepository.groupViewBucketRoots(context, groupId))))
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                  }
                  "qc:view_sync_buckets:" -> {
                    val remote = body.optJSONArray("buckets")
                    if (remote == null || remote.length() != 16) {
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else {
                      val local = JSONArray(NativeAppRepository.groupViewBucketRoots(context, groupId))
                      val unequal = JSONArray()
                      for (index in 0 until 16) if (remote.optString(index) != local.optString(index)) unequal.put(index)
                      if (unequal.length() > 0) sendView("qc:view_sync_pull:", JSONObject().put("groupId", groupId).put("buckets", unequal))
                      else NativeGroupHeartbeatDispatch.recordDiffOutcome(groupId, senderId, NativeAppRepository.groupViewRoot(context, groupId))
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                  }
                  "qc:view_sync_pull:" -> {
                    val requested = body.optJSONArray("buckets")
                    val bucketSet = (0 until (requested?.length() ?: 0)).mapNotNull { requested?.optInt(it, -1) }
                      .filter { it in 0..15 }.toSet()
                    if (requested == null || requested.length() > 16 || bucketSet.size != requested.length()) {
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else {
                      val rows = JSONArray(NativeAppRepository.groupViewRecords(context, groupId))
                      val result = JSONArray()
                      for (index in 0 until rows.length()) {
                        val row = rows.optJSONObject(index) ?: continue
                        val member = row.optString("member_id")
                        val bucket = runCatching { NativeMessageCrypto.sha256(member).take(4).toInt(16) % 16 }.getOrDefault(-1)
                        if (bucket in bucketSet) result.put(JSONObject()
                          .put("groupId", row.optString("group_id")).put("memberId", member).put("status", row.optString("status"))
                          .put("grantChainDigest", row.optString("grant_chain_digest")).put("grantChainJson", row.optString("grant_chain_json"))
                          .put("leaveTombstoneFp", if (row.isNull("leave_tombstone_fp")) JSONObject.NULL else row.optString("leave_tombstone_fp"))
                          .put("eventTime", row.optLong("event_time")).put("signature", row.optString("signature"))
                          .put("signerIdentity", row.optString("signer_identity")))
                      }
                      sendView("qc:view_sync_push:", JSONObject().put("groupId", groupId).put("records", result))
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                  }
                  else -> {
                    val incoming = body.optJSONArray("records")
                    if (incoming == null || incoming.length() > 512) {
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else NativeChatMutations.mergeRemoteGroupViewRecords(context, JSONObject()
                      .put("ownerIdentityId", owner).put("senderIdentityId", senderId)
                      .put("groupId", groupId).put("records", incoming).toString()) { changed, mergeError ->
                      if (mergeError != null) {
                        Log.w("NativeInboundChat", "native group-view merge rejected", mergeError)
                        forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                      } else if (changed) {
                        NativeChatSessionStore.execute {
                          runCatching { NativeAppRepository.groupViewRoot(context, groupId) }
                            .onSuccess { NativeGroupHeartbeatDispatch.recordDiffOutcome(groupId, senderId, it) }
                            .onFailure { Log.w("NativeInboundChat", "Group root projection failed", it) }
                        }
                        forward(metadata(openedInner, JSONObject().put("kind", "group_roster_changed").put("groupId", groupId)))
                      } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                  }
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_grant_request:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_grant_request:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim().lowercase()
                if (body != null && groupId.matches(Regex("[a-f0-9]{32}"))) {
                  NativeChatMutations.processInboundGroupGrantRequest(context, JSONObject()
                    .put("ownerIdentityId", owner).put("senderIdentityId", senderId)
                    .put("groupId", groupId).put("granteeIdentityId", body.optString("granteeIdentityId"))
                    .put("granteeGrantPub", body.optString("granteeGrantPub").ifBlank { body.optString("granteeIdentityPub") })
                    .toString()) { grantError ->
                    if (grantError != null) Log.w("NativeInboundChat", "native group-grant request rejected", grantError)
                  }
                }
                // Consume every request-shaped control. Native validation binds
                // the grantee to the authenticated sender before any key use.
                forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_grant_response:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_grant_response:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim().lowercase()
                val chain = body?.optJSONArray("grantChain")
                if (body != null && groupId.matches(Regex("[a-f0-9]{32}")) && chain != null) {
                  NativeChatMutations.processInboundGroupGrantResponse(context, JSONObject()
                    .put("ownerIdentityId", owner).put("senderIdentityId", senderId)
                    .put("groupId", groupId).put("grantChain", chain).toString()) { changed, grantError ->
                    if (grantError != null) {
                      Log.w("NativeInboundChat", "native group-grant response rejected", grantError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (changed) {
                      NativeChatSessionStore.execute {
                        runCatching { NativeAppRepository.groupViewRoot(context, groupId) }
                          .onSuccess { NativeGroupHeartbeatDispatch.recordDiffOutcome(groupId, senderId, it) }
                          .onFailure { Log.w("NativeInboundChat", "Group root projection failed", it) }
                      }
                      forward(metadata(openedInner, JSONObject().put("kind", "group_roster_changed").put("groupId", groupId)))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:reject:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:reject:")) }.getOrNull()
                if (body != null) {
                  NativeChatMutations.processInboundProtocolReject(context, JSONObject()
                    .put("ownerIdentityId", owner).put("senderIdentityId", senderId)
                    .put("targetMessageId", body.optString("targetMessageId"))
                    .put("reasonCode", body.optString("reasonCode")).toString()) { result, rejectError ->
                    if (rejectError != null) {
                      Log.w("NativeInboundChat", "native delivery rejection failed; consuming control message", rejectError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (result == "friend_rejected") {
                      forward(metadata(openedInner, JSONObject().put("kind", "friend_rejected").put("peerIdentityId", senderId)))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              val keyRestorePrefixes = listOf(
                "qc:key_restore_request:",
                "qc:hold_key_challenge:",
                "qc:hold_key_response:",
                "qc:key_restore_response:",
              )
              val keyRestorePrefix = keyRestorePrefixes.firstOrNull { systemText?.startsWith(it) == true }
              if (keyRestorePrefix != null) {
                val body = runCatching { JSONObject(systemText!!.removePrefix(keyRestorePrefix)) }.getOrNull()
                NativeChatMutations.processInboundGroupKeyControl(context, JSONObject()
                  .put("ownerIdentityId", owner).put("senderIdentityId", senderId)
                  .put("prefix", keyRestorePrefix).put("body", body ?: JSONObject.NULL).toString()) { keyError ->
                  if (keyError != null) Log.w("NativeInboundChat", "native group key recovery failed; consuming control message", keyError)
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_leave:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_leave:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim()
                val leaverId = body?.optString("leaveIdentityId").orEmpty().trim()
                val fingerprint = body?.optString("leaveTombstoneFp").orEmpty().trim()
                val signature = body?.optString("signature").orEmpty().trim()
                if (groupId.isNotBlank() && leaverId == senderId && fingerprint.isNotBlank() && signature.isNotBlank()) {
                  NativeChatMutations.applyVerifiedGroupMemberLeave(context, JSONObject()
                    .put("groupId", groupId).put("memberId", leaverId).put("leaveTombstoneFp", fingerprint)
                    .put("signerIdentity", leaverId).put("signature", signature)
                    .put("grantPublicKey", body?.optString("grantPublicKey").orEmpty())
                    .put("expectedSenderIdentityId", senderId).put("eventTime", System.currentTimeMillis()).toString()) { applied, leaveError ->
                    if (leaveError != null) {
                      Log.w("NativeInboundChat", "native group leave validation failed; consuming control message", leaveError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (applied) {
                      forward(metadata(openedInner, JSONObject().put("kind", "group_roster_changed").put("groupId", groupId)))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:friend_delete:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:friend_delete:")) }.getOrNull()
                val peerId = body?.optString("identityId").orEmpty().trim()
                val deletedAt = body?.optLong("deletedAt", 0L) ?: 0L
                val publicKey = body?.optString("publicKey").orEmpty().trim()
                val signature = body?.optString("signature").orEmpty().trim()
                if (peerId.isNotBlank() && peerId == senderId && deletedAt > 0L && signature.isNotBlank()) {
                  NativeChatMutations.processVerifiedFriendDelete(context, JSONObject()
                    .put("ownerIdentityId", owner).put("peerIdentityId", peerId)
                    .put("expectedSenderIdentityId", senderId).put("deletedAt", deletedAt)
                    .put("publicKey", publicKey).put("signature", signature)
                    .put("now", System.currentTimeMillis()).toString()) { result, deleteError ->
                    if (deleteError != null) {
                      Log.w("NativeInboundChat", "native friend deletion validation failed; consuming control message", deleteError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (result == "applied" || result == "applied_session_pending") {
                      forward(metadata(openedInner, JSONObject().put("kind", "friend_rejected").put("peerIdentityId", peerId)))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_join_resolved:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_join_resolved:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim()
                val requesterId = body?.optString("requesterIdentityId").orEmpty().trim()
                if (groupId.isNotBlank() && requesterId.isNotBlank()) {
                  NativeChatMutations.processInboundGroupJoinResolved(context, JSONObject()
                    .put("ownerIdentityId", owner).put("groupId", groupId).put("requesterIdentityId", requesterId)
                    .put("decision", body?.optString("decision", "approved") ?: "approved")
                    .put("now", System.currentTimeMillis()).toString()) { _, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native group-join resolution failed; consuming control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                    else forward(metadata(openedInner, JSONObject().put("kind", "projection_changed")))
                  }
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_sync_request:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_sync_request:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim()
                if (groupId.isNotBlank()) {
                  NativeChatMutations.processInboundGroupSyncRequest(context, JSONObject()
                    .put("ownerIdentityId", owner).put("groupId", groupId).put("senderIdentityId", senderId)
                    .put("now", System.currentTimeMillis()).toString()) { _, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native group-sync request failed; consuming control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                    else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_join_pending:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_join_pending:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim()
                val requesterId = body?.optString("requesterIdentityId").orEmpty().trim()
                if (groupId.isNotBlank() && requesterId.isNotBlank()) {
                  NativeChatMutations.processInboundGroupJoinPending(context, JSONObject()
                    .put("ownerIdentityId", owner).put("groupId", groupId).put("requesterIdentityId", requesterId)
                    .put("publicKey", body?.optString("publicKey").orEmpty().trim()).put("encPublicKey", body?.optString("encPublicKey"))
                    .put("grantPublicKey", body?.optString("grantPublicKey"))
                    .put("nickname", body?.optString("nickname").orEmpty().ifBlank { requesterId.take(8) })
                    .put("installationId", body?.optString("installationId").orEmpty().trim()).put("createdAt", System.currentTimeMillis())
                    .put("replyHost", body?.optString("replyHost")).put("replyPort", body?.optInt("replyPort", 0) ?: 0).toString()) { result, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native group-join request failed; consuming control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (runCatching { JSONObject(result.orEmpty()).optString("status") }.getOrNull() == "stored") {
                      forward(metadata(openedInner, JSONObject().put("kind", "group_join_pending").put("groupId", groupId)))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_join_request:")) {
                Log.i("NativeInboundChat", "received group join request")
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_join_request:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim().lowercase()
                val publicKey = body?.optString("publicKey").orEmpty().trim().lowercase()
                if (groupId.isNotBlank()) {
                  NativeChatMutations.processInboundGroupJoinRequest(context, JSONObject()
                    .put("ownerIdentityId", owner).put("senderIdentityId", senderId).put("groupId", groupId)
                    .put("publicKey", publicKey).put("encPublicKey", body?.optString("encPublicKey"))
                    .put("grantPublicKey", body?.optString("grantPublicKey"))
                    .put("nickname", body?.optString("nickname"))
                    .put("installationId", body?.optString("installationId"))
                    .put("replyHost", body?.optString("replyHost")).put("replyPort", body?.optInt("replyPort", 0) ?: 0)
                    .put("now", System.currentTimeMillis()).toString()) { result, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native group-join request failed; consuming control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else {
                      val response = runCatching { JSONObject(result.orEmpty()) }.getOrNull()
                      if (response?.optString("status") == "stored") {
                        forward(metadata(openedInner, JSONObject().put("kind", "group_join_pending").put("groupId", groupId)))
                      } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                  }
                } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:nickname_update:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:nickname_update:")) }.getOrNull()
                val peerId = body?.optString("identityId").orEmpty().trim()
                val nickname = body?.optString("nickname").orEmpty().trim().take(40)
                if (peerId.isNotBlank() && nickname.isNotBlank() && peerId == senderId) {
                  NativeChatMutations.processInboundNicknameUpdate(context, JSONObject()
                    .put("ownerIdentityId", owner).put("peerIdentityId", peerId).put("expectedSenderIdentityId", senderId)
                    .put("nickname", nickname).put("publicKey", body?.optString("publicKey"))
                    .put("now", System.currentTimeMillis()).toString()) { processed, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native nickname update failed; dropping control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (processed) {
                      forward(metadata(openedInner, JSONObject().put("kind", "nickname_updated").put("peerIdentityId", peerId).put("nickname", nickname)))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                }
                if (peerId.isBlank() || peerId != senderId || nickname.isBlank()) {
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:friend_reject:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:friend_reject:")) }.getOrNull()
                val peerId = body?.optString("identityId").orEmpty().trim()
                if (peerId.isNotBlank()) {
                  NativeChatMutations.processInboundFriendReject(context, JSONObject()
                    .put("ownerIdentityId", owner).put("peerIdentityId", peerId).put("expectedSenderIdentityId", senderId)
                    .put("now", System.currentTimeMillis()).toString()) { _, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native friend rejection failed; dropping control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else {
                      forward(metadata(openedInner, JSONObject().put("kind", "friend_rejected").put("peerIdentityId", peerId)))
                    }
                  }
                  return@execute
                }
              }
              if (systemText != null && systemText.startsWith("qc:friend_request_ack:")) {
                val peerId = runCatching {
                  JSONObject(systemText.removePrefix("qc:friend_request_ack:")).optString("identityId").trim()
                }.getOrNull().orEmpty()
                if (peerId.isNotBlank() && peerId == senderId) {
                  NativeChatMutations.ackPendingLanByKindPeer(
                    context, "friend_request", peerId, System.currentTimeMillis(),
                  ) { error ->
                    if (error != null) Log.w("NativeInboundChat", "Friend request receipt commit failed", error)
                  }
                }
                forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:friend_accept_ack:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:friend_accept_ack:")) }.getOrNull()
                val peerId = body?.optString("identityId").orEmpty().trim()
                // An ACK can only complete the action addressed to the
                // authenticated sender; never let a peer retire another
                // peer's pending acceptance.
                if (peerId.isNotBlank() && peerId == senderId) {
                  NativeChatMutations.ackPendingLanByKindPeer(
                    context, "friend_accept", peerId, System.currentTimeMillis(),
                  ) { ackError ->
                    if (ackError != null) {
                      // Do not pass a failed or malformed ACK to the legacy
                      // JS handler: that path historically acknowledged the
                      // payload identity without binding it to envelope sender.
                      Log.w("NativeInboundChat", "native friend-accept ACK commit failed; dropping control message", ackError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else {
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                  }
                }
                // Consume every ACK-shaped control payload, including invalid
                // JSON, blank identities, and sender mismatches, so none can
                // fall through to the compatibility inbox handler.
                if (peerId.isBlank() || peerId != senderId) {
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:friend_accept:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:friend_accept:")) }.getOrNull()
                val peerId = body?.optString("identityId").orEmpty().trim()
                val publicKey = body?.optString("publicKey").orEmpty().trim()
                val nickname = body?.optString("nickname").orEmpty().trim()
                val installationId = body?.optString("installationId").orEmpty().trim()
                if (peerId == senderId && publicKey.isNotBlank() && nickname.isNotBlank() && installationId.isNotBlank()) {
                  NativeChatMutations.processInboundFriendAccept(context, JSONObject()
                    .put("ownerIdentityId", owner).put("peerIdentityId", peerId).put("expectedSenderIdentityId", senderId)
                    .put("publicKey", publicKey).put("encPublicKey", body?.optString("encPublicKey"))
                    .put("nickname", nickname).put("installationId", installationId)
                    .put("now", System.currentTimeMillis()).toString()) { state, controlError ->
                    if (controlError != null || state !in setOf("accepted_changed", "accepted_existing")) {
                      if (controlError != null) Log.w("NativeInboundChat", "native friend acceptance failed; dropping control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else {
                      NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                        .put("peerIdentityId", peerId).put("prefix", "qc:friend_accept_ack:")
                        .put("body", JSONObject().put("identityId", owner)).toString()) { ackError ->
                        if (ackError != null) {
                          Log.w("NativeInboundChat", "native friend-accept ACK failed; retaining inbox fallback", ackError)
                          forward(metadata(openedInner, null))
                        } else {
                          forward(metadata(openedInner, JSONObject().put("kind", "friend_accepted").put("peerIdentityId", peerId)))
                        }
                      }
                    }
                  }
                }
                // Consume malformed or identity-mismatched accept controls;
                // the old JS compatibility handler can otherwise create a
                // contact after the native verifier rejects the payload.
                if (peerId != senderId || publicKey.isBlank() || nickname.isBlank() || installationId.isBlank()) {
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:friend_request:")) {
                Log.i("NativeInboundChat", "received friend request")
                val body = runCatching { JSONObject(systemText.removePrefix("qc:friend_request:")) }.getOrNull()
                val peerId = body?.optString("identityId").orEmpty().trim()
                val publicKey = body?.optString("publicKey").orEmpty().trim()
                val nickname = body?.optString("nickname").orEmpty().trim()
                if (peerId == senderId && publicKey.isNotBlank() && nickname.isNotBlank()) {
                  NativeChatMutations.processIncomingFriendRequest(context, JSONObject()
                    .put("ownerIdentityId", owner).put("peerIdentityId", peerId).put("expectedSenderIdentityId", senderId)
                    .put("publicKey", publicKey).put("encPublicKey", body?.optString("encPublicKey"))
                    .put("nickname", nickname).put("installationId", body?.optString("installationId"))
                    .put("now", System.currentTimeMillis()).toString()) { state, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native friend request failed; dropping control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else when (state) {
                      "incoming" -> {
                        // Receipt confirms durable delivery only. Acceptance remains
                        // a separate user action. Repeated requests also get a receipt.
                        NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                          .put("selfIdentityId", owner).put("peerIdentityId", peerId)
                          .put("prefix", "qc:friend_request_ack:")
                          .put("body", JSONObject().put("identityId", owner)).toString()) { error ->
                          if (error != null) Log.w("NativeInboundChat", "Friend request receipt send failed", error)
                        }
                        forward(metadata(openedInner, JSONObject().put("kind", "friend_incoming").put("peerIdentityId", peerId)))
                      }
                      "accepted", "expired" -> forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                      "blocked" -> {
                        // Keep the blocked-request path native end to end. The
                        // mutation already checked the owner-scoped block and
                        // deliberately made no contact change; match the legacy
                        // inbox behavior by best-effort sending a reject and
                        // consuming the request even if transport is unavailable.
                        NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                          .put("peerIdentityId", senderId).put("prefix", "qc:friend_reject:")
                          .put("body", JSONObject().put("identityId", owner)).toString()) { rejectError ->
                          if (rejectError != null) Log.w("NativeInboundChat", "native friend-request reject response failed", rejectError)
                        }
                        forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                      }
                      else -> forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    }
                  }
                }
                if (peerId != senderId || publicKey.isBlank() || nickname.isBlank()) {
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_member_nickname_update:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_member_nickname_update:")) }.getOrNull()
                val groupId = body?.optString("groupId").orEmpty().trim()
                val peerId = body?.optString("identityId").orEmpty().trim()
                val nickname = body?.optString("nickname").orEmpty().trim().take(40)
                if (groupId.isNotBlank() && peerId.isNotBlank() && nickname.isNotBlank() && peerId == senderId) {
                  NativeChatMutations.processInboundNicknameUpdate(context, JSONObject()
                    .put("ownerIdentityId", owner).put("peerIdentityId", peerId).put("expectedSenderIdentityId", senderId)
                    .put("nickname", nickname).put("groupId", groupId).put("now", System.currentTimeMillis()).toString()) { processed, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native group nickname update failed; dropping control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (processed) {
                      forward(metadata(openedInner, JSONObject().put("kind", "group_member_nickname_updated").put("groupId", groupId)))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                }
                if (groupId.isBlank() || peerId.isBlank() || peerId != senderId || nickname.isBlank()) {
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_invite:")) {
                // Legacy unsealed system packets still require the inbox's
                // sender-signature/contact checks. Only consume the invite
                // here when the qc1 envelope opener authenticated its sender.
                if (openedInner?.optString("innerType") != "system") {
                  forward(metadata(openedInner, null))
                  return@execute
                }
                val invite = runCatching { JSONObject(systemText.removePrefix("qc:group_invite:")) }.getOrNull()
                val groupType = invite?.optString("groupType").orEmpty().ifBlank { "lan_unbound" }
                if (invite == null || groupType !in setOf("lan_bound", "lan_unbound")) {
                  forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  return@execute
                }
                // LAN-bound invites need the foreground location/BSSID permission
                // flow. RN performs that system prompt, then commits natively.
                if (groupType == "lan_bound") {
                  forward(metadata(openedInner, null))
                  return@execute
                }
                NativeChatMutations.evaluateInboundGroupInvite(context, JSONObject()
                  .put("ownerIdentityId", owner).put("groupId", invite.optString("groupId"))
                  .put("senderIdentityId", senderId).put("inviterIdentityId", invite.optString("inviterIdentityId"))
                  .put("inviterPublicKey", invite.optString("inviterPublicKey"))
                  .put("expiredAt", invite.optLong("expiredAt", 0L)).put("grantChain", invite.optJSONArray("grantChain") ?: org.json.JSONArray())
                  .toString()) { decision, decisionError ->
                  if (decisionError != null) {
                    Log.w("NativeInboundChat", "native group invite admission failed", decisionError)
                    forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  } else if (decision == "already_member") {
                    NativeChatMutations.recordGroupJoinedActivityNotice(context, invite.optString("groupId"), System.currentTimeMillis()) { _, noticeError ->
                      if (noticeError != null) Log.w("NativeInboundChat", "group-joined notice save failed", noticeError)
                      forward(metadata(openedInner, JSONObject().put("kind", "group_joined").put("groupId", invite.optString("groupId"))))
                    }
                  } else if (decision == "accept") {
                    NativeChatMutations.joinGroupFromInvite(context, JSONObject()
                      .put("selfIdentityId", owner).put("authenticatedSenderIdentityId", senderId)
                      .put("invite", invite).put("now", System.currentTimeMillis()).toString()) { joinedGroup, joinError ->
                      if (joinError != null || joinedGroup.isNullOrBlank()) {
                        Log.w("NativeInboundChat", "native group invite join failed", joinError)
                        forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                      } else {
                        val groupId = runCatching { JSONObject(joinedGroup).optString("groupId") }.getOrDefault("")
                        forward(metadata(openedInner, JSONObject().put("kind", "group_joined").put("groupId", groupId)))
                      }
                    }
                  } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                }
                return@execute
              }
              if (systemText != null && systemText.startsWith("qc:group_announce:")) {
                val body = runCatching { JSONObject(systemText.removePrefix("qc:group_announce:")) }.getOrNull()
                if (body != null) {
                  NativeChatMutations.processInboundGroupAnnouncement(context, JSONObject()
                    .put("ownerIdentityId", owner).put("senderIdentityId", senderId)
                    .put("announcement", body).toString()) { accepted, controlError ->
                    if (controlError != null) {
                      Log.w("NativeInboundChat", "native group announcement failed; consuming control message", controlError)
                      forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                    } else if (accepted) {
                      forward(metadata(openedInner, JSONObject().put("kind", "group_announce")))
                    } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                  }
                } else forward(metadata(openedInner, JSONObject().put("kind", "ignored")))
                return@execute
              }
              forward(metadata(openedInner, null))
            }
          } else {
          authWorker.execute {
            // After owner-scoped authorization, Android opens accepted P2P and
            // group content, persists the message/conversation/unread state,
            // and emits only a compact UI refresh event. Rejected senders are
            // also answered here with a signed native control message. Keep
            // RN inbox forwarding only for cases that cannot be authoritatively
            // resolved here (for example, a native repository lookup failure)
            // or for protocol versions that still require compatibility logic.
            val currentOwner = runCatching {
              NativeAppRepository.setting(context, "activeIdentityId")
            }.getOrNull().orEmpty().trim()
            if (currentOwner.isBlank() || currentOwner != owner) {
              forward(null)
              return@execute
            }
            val senderContext = runCatching {
              JSONObject(NativeAppRepository.inboundSenderContext(
                context,
                owner,
                senderId,
                envelope.optString("groupId").takeIf { it.isNotBlank() && it != "null" },
                envelope.optString("messageDigest"),
                envelope.optString("sendSignature"),
              ))
            }.getOrElse {
              Log.w("NativeInboundChat", "sender authorization lookup failed; falling back to inbox", it)
              forward(null)
              return@execute
            }
            val blocked = senderContext.optBoolean("peerBlocked") || senderContext.optBoolean("groupBlocked")
            if (!blocked && !senderContext.optBoolean("signatureInvalid") && !senderContext.optBoolean("authorized")) {
              // Mirrors handleInboundMessage's ignored result for a P2P sender
              // who is not accepted or a group whose local row is absent.
              return@execute
            }
            val groupId = envelope.optString("groupId").takeIf { it.isNotBlank() && it != "null" }
            val metadata = { openedInner: JSONObject? ->
              JSONObject()
                .put("duplicateChecked", true)
                .put("senderContext", senderContext)
                .put("openedInner", openedInner ?: JSONObject.NULL)
                .toString()
            }
            fun sendReject(reasonCode: String, retryable: Boolean) {
              NativeLanTransportDispatch.sendSystemMessage(JSONObject()
                .put("peerIdentityId", senderId)
                .put("prefix", "qc:reject:")
                .put("body", JSONObject()
                  .put("targetMessageId", messageId)
                  .put("reasonCode", reasonCode)
                  .put("retryable", retryable))
                .toString()) { rejectError ->
                if (rejectError != null) Log.w("NativeInboundChat", "native inbound reject send failed", rejectError)
              }
            }
            if (blocked) {
              sendReject(if (senderContext.optBoolean("peerBlocked")) "blocked" else "left_group", false)
              return@execute
            }
            if (senderContext.optBoolean("signatureInvalid")) {
              // A relation tombstone proves an eligibility failure. Without
              // one, preserve the retryable auth_failed semantics and keep the
              // friendship/group membership intact.
              var reason = "auth_failed"
              var retryable = true
              runCatching {
                val salt = NativeAppRepository.setting(context, "relationStubSalt").orEmpty().trim()
                if (salt.isNotBlank()) {
                  val group = envelope.optString("groupId").orEmpty().trim().takeIf { it.matches(Regex("[a-fA-F0-9]{32}")) }
                  val groupStub = group?.let { NativeMessageCrypto.sha256("$owner|$it|$salt|group") }
                    ?.let { NativeAppRepository.hasRelationStub(context, it) } == true
                  val friendStub = NativeMessageCrypto.sha256("$owner|$senderId|$salt|friend")
                    .let { NativeAppRepository.hasRelationStub(context, it) }
                  if (groupStub) { reason = "left_group"; retryable = false }
                  else if (friendStub) { reason = "not_friend"; retryable = false }
                }
              }.onFailure { Log.w("NativeInboundChat", "relation tombstone lookup failed for invalid sender", it) }
              sendReject(reason, retryable)
              return@execute
            }

            val ciphertext = envelope.optString("ciphertext")
            var openedInner: JSONObject? = null
            val plaintext = try {
              val wire = runCatching { JSONObject(ciphertext) }.getOrNull()
              val header = wire?.optJSONObject("h")
              if (groupId != null && Regex("^[0-9a-f]{16}\\|\\d+\\|", RegexOption.IGNORE_CASE).containsMatchIn(ciphertext)) {
                NativeLanTransportDispatch.openGroupPeerBody(owner, senderId, groupId, messageId, ciphertext)
                  ?: error("Native group-peer opener is unavailable")
              } else if (header?.optString("magic") == "qc1" && header.optInt("protocolVersion") == 2) {
                val innerJson = NativeLanTransportDispatch.openP2pEnvelope(owner, senderId, ciphertext, senderId)
                  ?: error("Native P2P opener is unavailable")
                openedInner = JSONObject(innerJson)
                val innerType = openedInner?.optString("innerType")
                if (innerType == "group_content" && groupId != null) {
                  val inner = openedInner!!
                  val generationId = inner.optString("generationId")
                  val sequence = inner.optLong("groupSeq", -1L)
                  val groupWire = inner.optString("groupLayerCiphertext")
                  if (generationId.isBlank() || sequence < 0 || groupWire.isBlank()) error("Group content metadata is missing")
                  val result = NativeLanTransportDispatch.openGroupContent(
                    groupId, senderId, inner.optString("messageId").ifBlank { messageId }, generationId, sequence, groupWire,
                  )
                  if (result?.get("status") == "generation_mismatch") return@execute
                  if (result?.get("status") == "missing") error("group init key missing")
                  if (result?.get("status") != "opened") {
                    forward(metadata(openedInner))
                    return@execute
                  }
                  result["plaintext"] ?: error("Opened group plaintext is missing")
                } else if (innerType == "p2p_content" && groupId != null) {
                  openedInner?.optString("body") ?: error("P2P content body is missing")
                } else if (innerType != "p2p_content") {
                  forward(metadata(openedInner))
                  return@execute
                } else {
                  openedInner?.optString("body") ?: error("P2P content body is missing")
                }
              } else if (groupId != null && envelope.optInt("protocolVersion") >= 2) {
                val stored = wire ?: error("Stored group ciphertext is malformed")
                if (stored.optInt("v") == 2 && stored.optString("c").isNotBlank()) {
                  val generationId = stored.optString("generationId")
                  val sequence = stored.optLong("groupSeq", -1L)
                  if (generationId.isBlank() || sequence < 0) error("Stored group metadata is missing")
                  val result = NativeLanTransportDispatch.openGroupContent(
                    groupId, senderId, messageId, generationId, sequence, stored.getString("c"),
                  )
                  if (result?.get("status") == "generation_mismatch") return@execute
                  if (result?.get("status") == "missing") error("group init key missing")
                  if (result?.get("status") != "opened") {
                    forward(metadata(null))
                    return@execute
                  }
                  result["plaintext"] ?: error("Opened group plaintext is missing")
                } else ciphertext
              } else ciphertext
            } catch (error: Throwable) {
              val errorMessage = error.message.orEmpty()
              if (errorMessage.contains("generation mismatch", ignoreCase = true)) {
                // Retired generations are silently dropped by the compatibility
                // inbox as well; do not reset a valid peer session for them.
                return@execute
              }
              if (errorMessage.contains("Group peer hello not completed", ignoreCase = true) ||
                errorMessage.contains("group-peer hello timeout", ignoreCase = true)) {
                // The sender can retransmit after the signed hello completes.
                return@execute
              }
              val failureKey = "$owner|$messageId"
              val now = System.currentTimeMillis()
              val previous = recentNativeDecryptFailureAt.put(failureKey, now)
              if (previous != null && now - previous < 120_000L) return@execute
              if (recentNativeDecryptFailureAt.size > 512) {
                recentNativeDecryptFailureAt.entries
                  .sortedBy { it.value }
                  .take(recentNativeDecryptFailureAt.size - 512)
                  .forEach { recentNativeDecryptFailureAt.remove(it.key, it.value) }
              }
              Log.w("NativeInboundChat", "native message open failed id=${messageId.takeLast(8)} " +
                "scope=${if (groupId == null) "p2p" else "group"} cause=${error.javaClass.simpleName}", error)
              // Group peer keys and direct-message ratchets have independent
              // lifetimes. A failed group packet must never reset a live P2P
              // session with the same sender.
              if (groupId == null) {
                NativeLanTransportDispatch.clearP2pSession(owner, senderId)
              } else {
                NativeLanTransportDispatch.clearGroupPeerSession(owner, senderId, groupId)
                val ephemeral = NativeLanTransportDispatch.ensureGroupPeerEphemeral(owner, senderId, groupId)
                if (!ephemeral.isNullOrBlank()) NativeLanTransportDispatch.sendSignedGroupPeerHello(owner, senderId, groupId, ephemeral) { helloError ->
                  if (helloError != null) Log.w("NativeInboundChat", "group session recovery hello failed", helloError)
                }
              }
              var reason = "decode_failed"
              var retryable = true
              runCatching {
                val salt = NativeAppRepository.setting(context, "relationStubSalt").orEmpty().trim()
                if (salt.isNotBlank()) {
                  val group = groupId?.trim()?.takeIf { it.matches(Regex("[a-fA-F0-9]{32}")) }
                  val groupStub = group?.let { NativeMessageCrypto.sha256("$owner|$it|$salt|group") }
                    ?.let { NativeAppRepository.hasRelationStub(context, it) } == true
                  val friendStub = NativeMessageCrypto.sha256("$owner|$senderId|$salt|friend")
                    .let { NativeAppRepository.hasRelationStub(context, it) }
                  if (groupStub) { reason = "left_group"; retryable = false }
                  else if (friendStub) { reason = "not_friend"; retryable = false }
                }
              }.onFailure { Log.w("NativeInboundChat", "relation tombstone lookup failed for decrypt error", it) }
              sendReject(reason, retryable)
              return@execute
            }

            val messageIdValue = envelope.optString("messageId").trim()
            val messageType = envelope.optString("messageType")
            val conversationId = envelope.optString("conversationId").takeIf { it.isNotBlank() && it != "null" }
              ?: if (groupId != null) "group:$groupId" else "p2p:${listOf(owner, senderId).sorted().joinToString(":")}" 
            val preview = nativeInboundTextPreview(plaintext)
            val message = JSONObject()
              .put("messageId", messageIdValue)
              .put("conversationId", conversationId)
              .put("groupId", groupId ?: JSONObject.NULL)
              .put("groupEpoch", if (envelope.has("groupEpoch") && !envelope.isNull("groupEpoch")) envelope.opt("groupEpoch") else JSONObject.NULL)
              .put("orderId", envelope.optString("orderId"))
              .put("messageType", messageType)
              .put("messageFrom", envelope.optString("messageFrom"))
              .put("messageTo", envelope.optString("messageTo").takeIf { it.isNotBlank() } ?: JSONObject.NULL)
              .put("senderIdentityId", senderId)
              .put("senderInstallationId", envelope.optString("senderInstallationId"))
              .put("plaintext", plaintext)
              .put("ciphertext", ciphertext)
              .put("createdAt", envelope.optLong("createdAt", System.currentTimeMillis()))
              .put("deliveryStatus", "delivered")
            val conversation = JSONObject()
              .put("conversationId", conversationId)
              .put("kind", if (groupId != null) "group" else "p2p")
              .put("peerIdentityId", if (groupId == null) senderId else JSONObject.NULL)
              .put("groupId", groupId ?: JSONObject.NULL)
              .put("updatedAt", System.currentTimeMillis())
              .put("lastMessagePreview", preview)
              .put("incrementUnread", true)
            if (groupId != null) {
              val contact = senderContext.optJSONObject("contact")
              conversation.put("inboundGroupMember", JSONObject()
                .put("groupId", groupId)
                .put("identityId", senderId)
                .put("publicKey", senderContext.optString("senderPublicKey"))
                .put("nickname", contact?.optString("nickname")?.takeIf { !it.isNullOrBlank() } ?: senderId.take(8))
                .put("joinedAt", System.currentTimeMillis()))
            }
            NativeChatMutations.persistInboundChatMessage(
              context,
              JSONObject().put("ownerIdentityId", owner).put("message", message).put("conversation", conversation).toString(),
            ) { inserted, commitError ->
              if (commitError != null) {
                Log.w("NativeInboundChat", "native P2P commit failed; retaining inbox fallback", commitError)
                forward(metadata(openedInner))
              } else if (inserted) {
                val projection = mutableMapOf<String, Any?>(
                  "ownerIdentityId" to owner,
                  "conversationId" to conversationId,
                  "groupId" to groupId,
                )
                runCatching { NativeActivityNoticeRepository.badgeSnapshot(context) }
                  .getOrNull()?.let { projection["activitySnapshot"] = it }
                emit("onNativeInboundChatCommitted", projection)
              }
            }
          }
          }
        }
      }
      true
    }
  }
  ChatOnDestroy {
    NativeLanTransportDispatch.attachInboundChatReceiver(null)
    NativeLanTransportDispatch.attachInboundControlProjectionReceiver(null)
    authWorker.shutdown()
  }
}

private fun nativeInboundTextPreview(plaintext: String): String {
  val replyPrefix = "qc:chat_reply:"
  if (plaintext.startsWith(replyPrefix)) {
    val reply = runCatching { JSONObject(plaintext.removePrefix(replyPrefix)) }.getOrNull()
    if (reply?.optInt("v") == 1 && reply.has("text")) return reply.optString("text")
  }
  return when {
    plaintext.startsWith("qc:group_invite_link:") -> {
      val body = runCatching { JSONObject(plaintext.removePrefix("qc:group_invite_link:")) }.getOrNull()
      body?.optString("groupName")?.takeIf { it.isNotBlank() }?.let { "Group invite · $it" } ?: "Group invite"
    }
    plaintext.startsWith("qc:profile_share_link:") -> {
      val body = runCatching { JSONObject(plaintext.removePrefix("qc:profile_share_link:")) }.getOrNull()
      when (body?.optString("kind")) {
        "identity" -> "Contact · ${body.optString("nickname").ifBlank { "Shared profile" }}"
        "plaza" -> "Plaza · ${body.optString("name").ifBlank { "Shared plaza" }}"
        else -> plaintext
      }
    }
    else -> plaintext
  }
}
