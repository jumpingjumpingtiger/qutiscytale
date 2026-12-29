package expo.modules.chatthread

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.content.Context
import android.util.Log
import expo.modules.kotlin.modules.ModuleDefinitionBuilder
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import expo.modules.lantransport.NativeRoomPresentation
import expo.modules.lantransport.NativeScannedQrPayloads
import expo.modules.lantransport.NativeLanTransportDispatch
import expo.modules.kotlin.Promise
import expo.modules.kotlin.functions.Queues
import expo.modules.kotlin.records.Field
import expo.modules.kotlin.records.Record
import expo.modules.kotlin.types.OptimizedRecord
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.util.UUID
import org.json.JSONObject

private fun ModuleDefinitionBuilder.registerNativeGroupCreationFunctions(contextForCall: () -> Context) {
  AsyncFunction("createGroupNative") { groupName: String, groupType: String, promise: Promise ->
    NativeChatMutations.createGroupNative(contextForCall(), groupName, groupType) { result, error ->
      if (error != null) promise.reject("E_GROUP_CREATE", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("announceCreatedGroupNative") { groupId: String, promise: Promise ->
    NativeChatMutations.announceCreatedGroupNative(contextForCall(), groupId) { sent, error ->
      if (error != null) promise.reject("E_GROUP_ANNOUNCE", error.message, error)
      else promise.resolve(sent)
    }
  }.runOnQueue(Queues.MAIN)
}

private fun ModuleDefinitionBuilder.registerNativeDeliveryFunctions(contextForCall: () -> Context) {
  AsyncFunction("enqueueLegacyP2pDeliveries") { senderIdentityId: String, limit: Int, promise: Promise ->
    NativeChatMutations.enqueueLegacyP2pDeliveries(contextForCall(), senderIdentityId, limit) { count, error ->
      if (error != null) promise.reject("E_CHAT_DELIVERY_LEGACY", error.message, error)
      else promise.resolve(count)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("backfillOwnGroupMessagesToMember") { groupId: String, memberId: String, limit: Int, promise: Promise ->
    NativeChatMutations.backfillOwnGroupMessagesToMember(contextForCall(), groupId, memberId, limit) { count, error ->
      if (error != null) promise.reject("E_CHAT_GROUP_BACKFILL", error.message, error)
      else promise.resolve(count)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("persistOutgoingP2pFile") { raw: String, promise: Promise ->
    NativeChatMutations.persistOutgoingP2pFile(contextForCall(), raw) { error ->
      if (error == null) promise.resolve(null)
      else promise.reject("E_CHAT_FILE_OUTBOX_COMMIT", error.message, error)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("persistOutgoingGroupFile") { raw: String, promise: Promise ->
    NativeChatMutations.persistOutgoingGroupFile(contextForCall(), raw) { error ->
      if (error == null) promise.resolve(null)
      else promise.reject("E_CHAT_GROUP_FILE_COMMIT", error.message, error)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("failDeliveryPermanently") { messageId: String, recipient: String, clearReason: Boolean, promise: Promise ->
    NativeChatMutations.failDeliveryPermanently(contextForCall(), messageId, recipient, clearReason) { error ->
      if (error != null) promise.reject("E_CHAT_DELIVERY_GIVE_UP", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("reserveDeliveryAttempt") { messageId: String, recipient: String, expectedAttempt: Int, now: Double, promise: Promise ->
    NativeChatMutations.reserveDeliveryAttempt(contextForCall(), messageId, recipient, expectedAttempt, now.toLong()) { result, error ->
      if (error != null) promise.reject("E_CHAT_DELIVERY_RESERVE", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("reserveDueDeliveryBatch") { senderIdentityId: String, recipient: String, now: Double, limit: Int, promise: Promise ->
    NativeChatMutations.reserveDueDeliveryBatch(contextForCall(), senderIdentityId, recipient, now.toLong(), limit) { result, error ->
      if (error != null) promise.reject("E_CHAT_DELIVERY_BATCH", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("reserveDueDeliveryBatches") { senderIdentityId: String, recipientsJson: String, now: Double, perPeerLimit: Int, globalLimit: Int, promise: Promise ->
    NativeChatMutations.reserveDueDeliveryBatches(contextForCall(), senderIdentityId, recipientsJson, now.toLong(), perPeerLimit, globalLimit) { result, error ->
      if (error != null) promise.reject("E_CHAT_DELIVERY_BATCHES", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sendPlazaPacketAndCommit") { ownerId: String, messageId: String, packetJson: String, localUri: String?, promise: Promise ->
    NativeChatMutations.sendPlazaPacketAndCommit(contextForCall(), ownerId, messageId, packetJson, localUri) { result, error ->
      if (error != null) promise.reject("E_CHAT_PLAZA_SEND", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sendPlazaLikeAndCommit") { ownerId: String, packetJson: String, promise: Promise ->
    NativeChatMutations.sendPlazaLikeAndCommit(contextForCall(), ownerId, packetJson) { inserted, error ->
      if (error != null) promise.reject("E_CHAT_PLAZA_LIKE_SEND", error.message, error)
      else promise.resolve(inserted)
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("sendPlazaLikeFromLocalState") { ownerId: String, plazaId: String, targetMessageId: String, promise: Promise ->
    NativeChatMutations.sendPlazaLikeFromLocalState(contextForCall(), ownerId, plazaId, targetMessageId) { inserted, error ->
      if (error != null) promise.reject("E_CHAT_PLAZA_LIKE_SEND", error.message, error)
      else promise.resolve(inserted)
    }
  }.runOnQueue(Queues.MAIN)
}

private fun ModuleDefinitionBuilder.registerNativeScannedFileTicketFunctions(contextForCall: () -> Context) {
  AsyncFunction("rememberScannedFileTicket") { token: String, promise: Promise ->
    rememberScannedFileTicketNative(contextForCall(), token) { error ->
      if (error != null) promise.reject("E_FILE_TICKET_IMPORT", error.message, error)
      else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
  Function("discardScannedFileTicket") { token: String -> NativeScannedQrPayloads.discardFileTicketPayload(token) }
}

private fun ModuleDefinitionBuilder.registerNativeScannedMigrationFunctions(contextForCall: () -> Context) {
  AsyncFunction("previewScannedMigrationQr") { token: String, promise: Promise ->
    runCatching {
      val raw = NativeScannedQrPayloads.peekMigrationPayload(token)
        ?: error("Scanned migration QR expired or was already used")
      val selfIdentityId = NativeAppRepository.activeIdentityId(contextForCall()).orEmpty()
      val parsed = NativeQrPayloadParser.parse(raw, selfIdentityId)
      require(parsed.errorCode == null && parsed.payloadJson != null) { "Migration QR is invalid or expired" }
      val qr = JSONObject(parsed.payloadJson)
      require(qr.optInt("v", 0) == 2) { "This migration QR is obsolete. Update the old device and scan a new QR." }
      JSONObject()
        .put("kind", "migration")
        .put("v", 2)
        .put("sessionId", qr.getString("sessionId"))
        .put("senderIdentityId", qr.getString("senderIdentityId"))
        .put("transPubKeyA", qr.getString("transPubKeyA"))
        .put("host", qr.getString("host"))
        .put("port", qr.getInt("port"))
        .put("quicPort", qr.getInt("quicPort"))
        .put("quicCertFp", qr.getString("quicCertFp"))
        .put("tokenExp", qr.getLong("tokenExp"))
        .toString()
    }.onSuccess(promise::resolve)
      .onFailure { promise.reject("E_MIGRATION_QR_PREVIEW", it.message, it) }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("beginMigrationImportHandshakeFromScan") { token: String, promise: Promise ->
    val context = contextForCall()
    val raw = NativeScannedQrPayloads.consumeMigrationPayload(token)
    if (raw == null) {
      promise.reject("E_MIGRATION_QR_TOKEN", "Scanned migration QR expired or was already used", null)
    } else {
      val selfIdentityId = NativeAppRepository.activeIdentityId(context).orEmpty()
      val parsed = NativeQrPayloadParser.parse(raw, selfIdentityId)
      if (parsed.errorCode != null || parsed.payloadJson == null) {
        promise.reject("E_MIGRATION_QR_INVALID", "Migration QR is invalid or expired", null)
      } else {
        NativeMigrationImportSession.beginImporterHandshakeFromScannedQr(parsed.payloadJson) { error ->
          if (error != null) promise.reject("E_MIGRATION_HANDSHAKE", error.message, error)
          else promise.resolve(null)
        }
      }
    }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("consumeScannedMigrationQr") { token: String, promise: Promise ->
    val raw = NativeScannedQrPayloads.consumeMigrationPayload(token)
    if (raw == null) promise.reject("E_MIGRATION_QR_TOKEN", "Scanned migration QR expired or was already used", null)
    else promise.resolve(raw)
  }.runOnQueue(Queues.MAIN)
  Function("discardScannedMigrationQr") { token: String -> NativeScannedQrPayloads.discardMigrationPayload(token) }
}

private fun ModuleDefinitionBuilder.registerNativeSponsoredBannerView() {
  View(NativeSponsoredBannerView::class) {
    Name("NativeSponsoredBannerView")
    Events("onAction")
    Prop("model") { view: NativeSponsoredBannerView, value: String? -> view.setModel(value) }
  }
}

private fun ModuleDefinitionBuilder.registerNativeGroupMembersView() {
  View(NativeGroupMembersView::class) {
    Name("NativeGroupMembersView")
    Events("onAction")
    Prop("model") { view: NativeGroupMembersView, value: String? -> view.setModel(value) }
    OnViewDestroys { view: NativeGroupMembersView -> view.disposeForDestroy() }
  }
}

private fun ModuleDefinitionBuilder.registerNativeProfileRouteView() {
  View(NativeProfileRouteView::class) {
    Name("NativeProfileRouteView")
    Events("onAction", "onProfileAction")
    Prop("model") { view: NativeProfileRouteView, value: String? -> view.setModel(value) }
    OnViewDestroys { view: NativeProfileRouteView -> view.disposeForDestroy() }
  }
}

private fun ModuleDefinitionBuilder.registerNativeGroupMemberProfileView() {
  View(NativeGroupMemberProfileView::class) {
    Name("NativeGroupMemberProfileView")
    Events("onAction")
    Prop("model") { view: NativeGroupMemberProfileView, value: String? -> view.setModel(value) }
    OnViewDestroys { view: NativeGroupMemberProfileView -> view.disposeForDestroy() }
  }
}

private fun ModuleDefinitionBuilder.registerNativeDirectoryViews() {
    View(NativeDirectoryView::class) {
      Name("NativeDirectoryView")
      Events("onRowAction", "onControlAction")
      Prop("mode") { view: NativeDirectoryView, value: String? -> view.setMode(value) }
      Prop("sessionContext") { view: NativeDirectoryView, value: String? -> view.setContext(value) }
      Prop("palette") { view: NativeDirectoryView, value: String? -> view.setPalette(value) }
    }

    View(NativeConversationListView::class) {
      Name("NativeConversationListView")
      Events("onRowAction")
      Prop("sessionContext") { view: NativeConversationListView, value: String? -> view.setSessionContext(value) }
      Prop("palette") { view: NativeConversationListView, value: String? -> view.setPalette(value) }
    }

}

private fun ModuleDefinitionBuilder.registerNativeHostedPageView() {
  View(NativeHostedPageView::class) {
    Events("onPageEvent")
    Prop("kind") { view: NativeHostedPageView, value: String? -> view.setKind(value) }
    Prop("model") { view: NativeHostedPageView, value: String? -> view.setModel(value) }
    Prop("command") { view: NativeHostedPageView, value: String? -> view.setCommand(value) }
    Prop("active") { view: NativeHostedPageView, value: Boolean? -> view.setActive(value == true) }
  }
}

private fun ModuleDefinitionBuilder.registerNativeGroupCreateView() {
  View(NativeGroupCreateView::class) {
    Name("NativeGroupCreateView")
    Events("onAction")
    Prop("model") { view: NativeGroupCreateView, value: String? -> view.setModel(value) }
  }
}

private fun ModuleDefinitionBuilder.registerNativeChatMessageSearchView() {
  View(NativeChatMessageSearchView::class) {
    Name("NativeChatMessageSearchView")
    Events("onAction")
    Prop("model") { view: NativeChatMessageSearchView, value: String? -> view.setModel(value) }
  }
}

private fun ModuleDefinitionBuilder.registerNativeAdsFunctions(
  contextForCall: () -> Context,
  activityForCall: () -> android.app.Activity?,
) {
  AsyncFunction("initializeMobileAds") { promise: Promise ->
    NativeAdsController.initialize(contextForCall()) { promise.resolve(it) }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("preloadRewardedAd") { unitId: String, promise: Promise ->
    NativeAdsController.preload(contextForCall(), unitId) { promise.resolve(null) }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("showRewardedAd") { unitId: String, promise: Promise ->
    NativeAdsController.show(contextForCall(), activityForCall(), unitId) { promise.resolve(it) }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("showRewardedAdAndGrantBannerHide") { unitId: String, promise: Promise ->
    val context = contextForCall().applicationContext
    NativeAdsController.show(context, activityForCall(), unitId) { shown ->
      if (!shown) {
        promise.resolve(null)
      } else {
        val calendar = java.util.Calendar.getInstance().apply {
          timeInMillis = System.currentTimeMillis()
          set(java.util.Calendar.HOUR_OF_DAY, 23)
          set(java.util.Calendar.MINUTE, 59)
          set(java.util.Calendar.SECOND, 59)
          set(java.util.Calendar.MILLISECOND, 999)
        }
        val until = calendar.timeInMillis
        NativeChatMutations.writeSetting(context, "qc.meBannerHideUntil.v1", until.toString()) { error ->
          if (error != null) promise.reject("E_BANNER_HIDE_WRITE", error.message, error)
          else promise.resolve(until)
        }
      }
    }
  }.runOnQueue(Queues.MAIN)
  ChatOnActivityEntersForeground { NativeBannerLifecycle.setForeground(true); NativeAdsController.onForegroundChanged(contextForCall(), true) }
  ChatOnActivityEntersBackground { NativeBannerLifecycle.setForeground(false); NativeAdsController.onForegroundChanged(contextForCall(), false) }
}

private fun ModuleDefinitionBuilder.registerNativeDatabaseSchema(contextForCall: () -> Context) {
  AsyncFunction("ensureNativeDatabaseSchema") {
    NativeDatabaseSchema.migrate(contextForCall())
  }.runOnQueue(Queues.DEFAULT)
}

private fun ModuleDefinitionBuilder.registerNativePlazaProjectionInvalidation(contextForCall: () -> Context) {
  ChatOnCreate {
    NativeLanTransportDispatch.attachPlazaSessionProjectionListener { NativeChatChanges.signal() }
    NativeChatFileProgressDispatch.attach(contextForCall())
  }
  ChatOnDestroy { NativeChatFileProgressDispatch.detach() }
}

private fun ModuleDefinitionBuilder.registerNativeChatThreadCore(contextForCall: () -> Context) {
  registerNativePlazaProjectionInvalidation(contextForCall)
  registerNativeDatabaseSchema(contextForCall)
}

private fun ModuleDefinitionBuilder.registerNativePendingLanActionFlush(contextForCall: () -> Context) {
  AsyncFunction("flushPendingLanActionsNative") {
      ownerIdentityId: String,
      now: Double,
      cooldownMs: Double,
      friendTtlMs: Double,
      groupJoinTtlMs: Double,
      discoveryWindowMs: Double,
      inboundWindowMs: Double,
      promise: Promise,
    ->
    NativePendingLanActionDispatcher.flush(
      contextForCall(), ownerIdentityId, now.toLong(), cooldownMs.toLong(), friendTtlMs.toLong(),
      groupJoinTtlMs.toLong(), discoveryWindowMs.toLong(), inboundWindowMs.toLong(),
    ) { sent, error ->
      if (error != null) promise.reject("E_PENDING_LAN_FLUSH", error.message, error)
      else promise.resolve(sent)
    }
  }.runOnQueue(Queues.MAIN)
}

private fun ModuleDefinitionBuilder.registerNativePlazaIngressFunctions(contextForCall: () -> Context) {
  AsyncFunction("processIncomingPlazaPacket") { ownerId: String, packetJson: String, localUri: String?, promise: Promise ->
    NativeChatMutations.processIncomingPlazaPacket(contextForCall(), ownerId, packetJson, localUri) { result, error ->
      if (error != null) promise.reject("E_CHAT_PLAZA_INGRESS", error.message, error)
      else promise.resolve(result)
    }
  }.runOnQueue(Queues.MAIN)
}

private fun ModuleDefinitionBuilder.registerNativeQrScannerView() {
  View(NativeQrScannerView::class) {
    Name("NativeQrScannerView")
    Events("onQrScanned", "onStatus")
    Prop("active") { view: NativeQrScannerView, value: Boolean? -> view.setActive(value ?: true) }
    Prop("backgroundColor") { view: NativeQrScannerView, value: String? -> view.setPalette(value, null) }
    Prop("textColor") { view: NativeQrScannerView, value: String? -> view.setPalette(null, value) }
    AsyncFunction("resumeScanning") { view: NativeQrScannerView -> view.resumeScanning() }
    OnViewDestroys { view: NativeQrScannerView -> view.destroy() }
  }
}

private fun ModuleDefinitionBuilder.registerNativePlazaMigrationFunctions(contextForCall: () -> Context) {
  AsyncFunction("getMigrationPlazaSnapshot") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativePlazaRepository.migrationSnapshot(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMigrationPlazaSubscriptions") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativePlazaRepository.migrationSubscriptions(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMigrationPlazaMessages") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativePlazaRepository.migrationMessages(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMigrationPlazaLikes") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativePlazaRepository.migrationLikes(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("listMigrationPlazaMediaUris") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativePlazaRepository.migrationMediaUris(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("getMigrationPlazaSummary") { promise: Promise ->
    val context = contextForCall()
    NativeChatSessionStore.execute { runCatching { NativePlazaRepository.migrationSummary(context) }
      .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
  }.runOnQueue(Queues.MAIN)
  AsyncFunction("importPlazaMigration") { raw: String, promise: Promise ->
    NativeChatMutations.importPlazaMigration(contextForCall(), raw) { error ->
      if (error != null) promise.reject("E_CHAT_PLAZA_IMPORT", error.message, error) else promise.resolve(null)
    }
  }.runOnQueue(Queues.MAIN)
}

@OptimizedRecord
class ChatThreadMessage : Record {
  internal var mediaAlbum: ChatMediaAlbum? = null
  internal var albumMembers: List<ChatThreadMessage>? = null
  internal var verticalAlbum: VerticalAlbum? = null
  internal fun containsMessageId(target: String): Boolean =
    id == target || sourceMessageId == target || albumMembers?.any { it.containsMessageId(target) } == true
  /** Native-only grouping metadata; intentionally not exposed over the module boundary. */
  var createdAtMs: Long = 0L
  var senderHeaderVisible: Boolean = false
  var messageMetaVisible: Boolean = true
  var continuesPreviousSenderRun: Boolean = false
  var continuesNextSenderRun: Boolean = false

  @Field
  var id: String = ""

  @Field
  var sourceMessageId: String? = null

  @Field
  var text: String = ""

  @Field
  var mine: Boolean = false

  /** text | file | system | unread */
  @Field
  var kind: String = "text"

  @Field
  var sender: String? = null

  /** Stable identity id of the author — avatar tap opens their profile. */
  @Field
  var senderIdentityId: String? = null

  @Field
  var time: String? = null

  @Field
  var status: String? = null

  @Field
  var quoteSender: String? = null

  @Field
  var quotePreview: String? = null

  @Field
  var quoteTime: String? = null

  @Field
  var quoteMessageId: String? = null

  @Field
  var fileName: String? = null

  @Field
  var fileGlyph: String? = null

  /** Slide-in from L/R once (Telegram / production Chats enter). */
  @Field
  var animateEnter: Boolean = false

  /** Show peer/self avatar chrome (group parity with Chats). */
  @Field
  var showAvatar: Boolean = false

  /** Single letter / short label painted inside the avatar circle. */
  @Field
  var avatarLabel: String? = null

  /** Local avatar pack id (1..3) → R.drawable.avatar_{n}. */
  @Field
  var avatarId: Int = 1

  /** Local file:// uri of a ready image to render inline in the bubble. */
  @Field
  var imageUri: String? = null

  /** Stable local attachment id used to find its persisted first-paint thumbnail. */
  @Field
  var mediaFileId: String? = null

  @Field
  var mediaWidth: Int = 0

  @Field
  var mediaHeight: Int = 0

  /** Local file:// uri for non-image files (open / video frame). */
  @Field
  var fileUri: String? = null

  /** Optional subtitle under file name (size / type). */
  @Field
  var fileSubtitle: String? = null

  @Field
  var fileProgress: Double? = null

  /** File mime type (e.g. "image/png"). */
  @Field
  var fileMime: String? = null

  /** "image" | "video" | "audio" | "file". */
  @Field
  var mediaKind: String? = null

  /** Cached JPEG/PNG poster generated by expo-video-thumbnails. */
  @Field
  var videoPosterUri: String? = null
}

class ChatThreadModule : Module() {
  private var chatRuntime: NativeChatRuntime? = null
  private val friendRequestExpiry = NativeFriendRequestExpiry { count ->
    runCatching { sendEvent("onFriendRequestsExpired", mapOf("count" to count)) }
  }
  private fun nativeRuntime(): NativeChatRuntime = chatRuntime ?: NativeChatRuntime(
    appContext.reactContext?.applicationContext ?: error("Application context unavailable"),
    { appContext.currentActivity },
    { id, name, payload -> sendEvent("onNativeChatEvent", mapOf("sessionId" to id, "name" to name, "payload" to payload)) },
    { payload -> sendEvent("onChatFileCopyProgress", payload) },
  ).also { created ->
    appContext.permissions?.let { manager ->
      created.permissionRequester = { permissions, complete -> manager.askForPermissions({ complete() }, *permissions) }
    }
    chatRuntime = created
  }
  override fun definition() = ModuleDefinition {
    Name("ChatThread")
    OnActivityResult { activity, result ->
      NativePlayUpdates.onActivityResult(activity, result.requestCode, result.resultCode)
    }
    AsyncFunction("openPlayStore") { ->
      NativePlayUpdates.openStore(appContext.currentActivity)
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("checkPlayUpdate") { daily: Boolean, promise: Promise ->
      NativePlayUpdates.check(appContext.reactContext?.applicationContext ?: error("Application unavailable"), daily, promise)
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("startPlayUpdate") { promise: Promise ->
      NativePlayUpdates.start(appContext.currentActivity, promise)
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("completePlayUpdate") { promise: Promise ->
      NativePlayUpdates.complete(appContext.reactContext?.applicationContext ?: error("Application unavailable"), promise)
    }.runOnQueue(Queues.MAIN)
    registerNativeChatThreadCore { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeDeliveryFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeChatOutboxFunctions(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeScannedFileTicketFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeScannedQrActions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeFileAnnouncementFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeScannedMigrationFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeMigrationImportSessionFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeChatFileDraftFunctions(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeChatAttachmentPickerFunctions(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeChatSendFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativePlazaIngressFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativePlazaPacketDispatch(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeInboundAckDispatch(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeInboundChatGate(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeGroupSyncDispatch(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeGroupHeartbeatDispatch { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeGroupPeerHelloDispatch(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
    )
    registerNativePlazaReadFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativePlazaMigrationFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeAppContactFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeMigrationBundleImport(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { name, payload -> sendEvent(name, payload) },
    )
    registerNativeActivityNoticeReadFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeActivityNoticeWriteFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeIdentityFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeBannerHideFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeChatFilePullQueueFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeRoomFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeFriendRequestFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeInboxControlFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeGroupInviteFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeGroupCreationFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeGroupMemberNicknameFunctions { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativePendingLanActionFlush { appContext.reactContext?.applicationContext ?: error("Application unavailable") }
    registerNativeFriendRequestExpiryFunctions(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      friendRequestExpiry,
      {
        android.os.Handler(android.os.Looper.getMainLooper()).post { chatRuntime?.dispose(); chatRuntime = null }
      },
    )

    Function("registerChatMediaPreview") { fileId: String, uri: String ->
      NativeChatSessionStore.registerMediaPreview(fileId, uri)
    }
    // Expo replaces the event definition on each Events call. Keep module events together.
    Events(
      "onChatFileCopyProgress", "onNativeChatEvent", "onMigrationImportProgress",
      "onNativeMigrationSignal", "onNativePeerMetadataSynced", "onFriendRequestsExpired",
      "onNativeInboundChatCommitted", "onNativeInboundControlCommitted", "onNativeAckCommitted",
      "onNativeGroupSyncCommitted", "onNativeGroupSyncError",
      "onNativePlazaPacketCommitted", "onNativePlazaPacketError",
    )
    AsyncFunction("configureNativeChat") { raw: String -> nativeRuntime().configure(raw) }.runOnQueue(Queues.MAIN)
    AsyncFunction("presentNativeProfile") { raw: String -> nativeRuntime().presentProfile(raw) }.runOnQueue(Queues.MAIN)
    AsyncFunction("presentNativeChat") { raw: String ->
      try { nativeRuntime().present(raw) }
      catch (error: Exception) { Log.e("LLCHAT_NAV", "native runtime present failed", error); throw error }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("attachNativeChatBusiness") { id: Double -> nativeRuntime().attach(id) }.runOnQueue(Queues.MAIN)
    AsyncFunction("replyFromNativeChatMessage") { id: Double, messageId: String -> nativeRuntime().replyFromNativeMessage(id, messageId) }.runOnQueue(Queues.MAIN)
    AsyncFunction("clearNativeChatReply") { id: Double -> nativeRuntime().clearReply(id) }.runOnQueue(Queues.MAIN)
    AsyncFunction("updateNativeChat") { id: Double, raw: String, messages: List<ChatThreadMessage> ->
      nativeRuntime().update(id, raw, messages)
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("closeNativeConversation") { conversation: String -> chatRuntime?.closeConversation(conversation) }.runOnQueue(Queues.MAIN)
    AsyncFunction("detachNativeChatBusiness") { id: Double -> chatRuntime?.detachBusiness(id) }.runOnQueue(Queues.MAIN)
    AsyncFunction("closeNativeChat") { id: Double -> chatRuntime?.closeNow(id) }.runOnQueue(Queues.MAIN)
    AsyncFunction("prepareNativeChatMedia") { id: Double, promise: Promise ->
      nativeRuntime().prepareMedia(id) { promise.resolve(null) }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("clearNativeChatHistory") { id: Double, promise: Promise ->
      nativeRuntime().clearHistory(id) { error ->
        if (error == null) promise.resolve(null)
        else promise.reject("E_NATIVE_CHAT_CLEAR", error.message, error)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("persistOutgoingP2pText") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.persistOutgoingP2pText(context, raw) { error ->
        if (error == null) promise.resolve(null)
        else promise.reject("E_CHAT_OUTBOX_COMMIT", error.message, error)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("persistInboundChatMessage") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.persistInboundChatMessage(context, raw) { inserted, error ->
        if (error != null) promise.reject("E_CHAT_INBOUND_COMMIT", error.message, error)
        else promise.resolve(inserted)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("persistVerifiedInboundAck") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.persistVerifiedInboundAck(context, raw) { inserted, error ->
        if (error != null) promise.reject("E_CHAT_ACK_COMMIT", error.message, error)
        else promise.resolve(inserted)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("processInboundAck") { raw: String, selfIdentityId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.processInboundAck(context, raw, selfIdentityId) { _, error ->
        if (error == null) promise.resolve(null)
        else promise.reject("E_CHAT_ACK_PROCESS", error.message, error)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("markDeliveryStatus") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.markDeliveryStatus(context, raw) { error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_STATUS", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("upsertDelivery") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.upsertDelivery(context, raw) { error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_UPSERT", error.message, error) else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("setDeliverySealedCiphertext") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.setDeliverySealedCiphertext(context, raw) { error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_SEAL", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("persistSealedDelivery") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.persistSealedDelivery(context, raw) { error ->
        if (error != null) promise.reject("E_CHAT_SEALED_DELIVERY", error.message, error) else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("deferFileCompletionProbe") { messageId: String, recipient: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.deferFileCompletionProbe(context, messageId, recipient) { error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_PROBE", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("reserveFileCompletionProbes") { recipient: String, now: Double, limit: Int, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.reserveFileCompletionProbes(context, recipient, now.toLong(), limit) { result, error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_PROBE_RESERVE", error.message, error)
        else promise.resolve(result)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("reserveFileCompletionProbesForPeers") { recipientsJson: String, now: Double, limit: Int, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.reserveFileCompletionProbesForPeers(context, recipientsJson, now.toLong(), limit) { result, error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_PROBE_RESERVE_BATCH", error.message, error)
        else promise.resolve(result)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("expireStaleDeliveries") { textCutoff: Double, fileCutoff: Double, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.expireStaleDeliveries(context, textCutoff.toLong(), fileCutoff.toLong()) { error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_EXPIRY", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getDelivery") { messageId: String, recipient: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeDeliveryRepository.get(context, messageId, recipient) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_DELIVERY_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listOpenDeliveries") { messageId: String?, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeDeliveryRepository.open(context, messageId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_DELIVERY_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listDueDeliveriesForPeer") { recipient: String, now: Double, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeDeliveryRepository.due(context, recipient, now.toLong()) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_DELIVERY_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listSentAwaitingAckForPeer") { recipient: String, cutoff: Double, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeDeliveryRepository.sentAwaitingAck(context, recipient, cutoff.toLong()) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_DELIVERY_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listFileCompletionsAwaitingAckForPeer") { recipient: String, now: Double, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeDeliveryRepository.fileCompletions(context, recipient, now.toLong()) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_DELIVERY_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("forceDueDeliveriesForPeer") { recipient: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.forceDueDeliveriesForPeer(context, recipient) { changed, error ->
        if (error != null) promise.reject("E_DELIVERY_FORCE_DUE", error.message, error)
        else promise.resolve(changed)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("demoteStuckSentDeliveriesForPeer") { recipient: String, cutoff: Double, limit: Int, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.demoteStuckSentDeliveriesForPeer(context, recipient, cutoff.toLong(), limit) { changed, error ->
        if (error != null) promise.reject("E_DELIVERY_STALE_SENT", error.message, error) else promise.resolve(changed)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("demoteStuckSentDeliveriesForPeers") { recipientsJson: String, cutoff: Double, limit: Int, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.demoteStuckSentDeliveriesForPeers(context, recipientsJson, cutoff.toLong(), limit) { changed, error ->
        if (error != null) promise.reject("E_DELIVERY_STALE_SENT_BATCH", error.message, error) else promise.resolve(changed)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("updateMessageStatus") { messageId: String, status: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.updateMessageStatus(context, messageId, status) { error ->
        if (error != null) promise.reject("E_CHAT_MESSAGE_STATUS", error.message, error) else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("commitP2pSendSuccess") { messageId: String, recipient: String, attemptCount: Int, now: Double, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.commitP2pSendSuccess(context, messageId, recipient, attemptCount, now.toLong()) { status, error ->
        if (error != null) promise.reject("E_CHAT_P2P_SEND_COMMIT", error.message, error) else promise.resolve(status)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("sendP2pMessageAndCommit") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.sendP2pMessageAndCommit(context, raw) { status, error ->
        if (error != null) promise.reject("E_CHAT_P2P_SEND", error.message, error) else promise.resolve(status)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("sendReservedDeliveryBatch") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.sendReservedDeliveryBatch(context, raw) { result, error ->
        if (error != null) promise.reject("E_CHAT_DELIVERY_BATCH", error.message, error) else promise.resolve(result)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("deleteMessage") { messageId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.deleteMessage(context, messageId) { error ->
        if (error != null) promise.reject("E_CHAT_MESSAGE_DELETE", error.message, error) else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("persistOutgoingGroupText") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.persistOutgoingGroupText(context, raw) { error ->
        if (error == null) promise.resolve(null)
        else promise.reject("E_CHAT_GROUP_OUTBOX_COMMIT", error.message, error)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("persistPlazaMessage") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.persistPlazaMessage(context, raw) { inserted, error ->
        if (error != null) promise.reject("E_CHAT_PLAZA_PERSIST", error.message, error)
        else promise.resolve(inserted)
      }
    }.runOnQueue(Queues.MAIN)
  AsyncFunction("persistIncomingPlazaLike") { raw: String, promise: Promise ->
    val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
    NativeChatMutations.persistIncomingPlazaLike(context, raw) { inserted, error ->
      if (error != null) promise.reject("E_CHAT_PLAZA_LIKE_PERSIST", error.message, error)
      else promise.resolve(inserted)
    }
  }.runOnQueue(Queues.MAIN)
    AsyncFunction("mutatePlaza") { action: String, raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.mutatePlaza(context, action, raw) { changed, error ->
        if (error != null) promise.reject("E_CHAT_PLAZA_MUTATION", error.message, error)
        else promise.resolve(changed)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getPlazaSubscriptions") { ownerId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativePlazaRepository.subscriptions(context, ownerId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getPlazaMessages") { ownerId: String, plazaId: String, beforeTime: Double, beforeId: String, limit: Int, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativePlazaRepository.messages(context, ownerId, plazaId, beforeTime.toLong(), beforeId, limit) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getPlazaLikeStats") { ownerId: String, plazaId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativePlazaRepository.likeStats(context, ownerId, plazaId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getPlazaMessagesAround") { ownerId: String, plazaId: String, messageId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativePlazaRepository.around(context, ownerId, plazaId, messageId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("searchPlazaMessages") { ownerId: String, plazaId: String, query: String, beforeTime: Double, beforeId: String, limit: Int, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativePlazaRepository.search(context, ownerId, plazaId, query, beforeTime.toLong(), beforeId, limit) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getPlazaMessagesByIds") { ownerId: String, plazaId: String, rawIds: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativePlazaRepository.byIds(context, ownerId, plazaId, org.json.JSONArray(rawIds)) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getPlazaReplies") { ownerId: String, plazaId: String, parentId: String, limit: Int, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativePlazaRepository.replies(context, ownerId, plazaId, parentId, limit) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_PLAZA_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("clearPlazaMessages") { ownerId: String, plazaId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.clearPlaza(context, ownerId, plazaId) { uris, error ->
        if (error != null) promise.reject("E_CHAT_PLAZA_CLEAR", error.message, error)
        else promise.resolve(uris)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("clearPlazaMessagesAndRemoveFiles") { ownerId: String, plazaId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.clearPlaza(context, ownerId, plazaId) { rawUris, error ->
        if (error != null) {
          promise.reject("E_CHAT_PLAZA_CLEAR", error.message, error)
        } else {
          NativeChatSessionStore.execute {
            runCatching {
              val uris = org.json.JSONArray(rawUris ?: "[]")
              NativeLanTransportDispatch.removePlazaFiles((0 until uris.length()).mapNotNull { index ->
                uris.optString(index).takeIf(String::isNotBlank)
              })
            }.onFailure { android.util.Log.w("ChatThread", "Could not remove cleared Plaza media", it) }
            promise.resolve(null)
          }
        }
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("recoverPlazaInterrupted") { ownerId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.recoverPlazaInterrupted(context, ownerId) { error ->
        if (error != null) promise.reject("E_CHAT_PLAZA_RECOVER", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("isChatTargetBlocked") { ownerId: String, type: String, targetId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.isBlocked(context, ownerId, type, targetId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_CHAT_BLOCK_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("setChatTargetBlocked") { ownerId: String, type: String, targetId: String, blocked: Boolean, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.setBlocked(context, ownerId, type, targetId, blocked) { error ->
        if (error != null) promise.reject("E_CHAT_BLOCK_WRITE", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getFileTransfer") { fileId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.fileTransfer(context, "file_id", fileId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_TRANSFER_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("getFileTransferByMessage") { messageId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.fileTransfer(context, "message_id", messageId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_TRANSFER_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listFileTransfers") { promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.fileTransfers(context, "ORDER BY created_at ASC", emptyArray()) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_TRANSFER_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listPendingFileTransfers") { promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.fileTransfers(context, "WHERE status IN ('descriptor_sent','transferring','descriptor_pending','failed') AND direction = 'incoming' ORDER BY updated_at ASC", emptyArray()) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_TRANSFER_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("recoverPendingChatFilePullJobs") { ownerIdentityId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.recoverPendingChatFilePullJobs(context, ownerIdentityId) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_TRANSFER_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listOutgoingChatFilesToAnnounce") { promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.outgoingChatFilesToAnnounce(context) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_TRANSFER_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listFileTransfersByMessages") { rawIds: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching {
        val ids = org.json.JSONArray(rawIds)
        val unique = (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotBlank) }.distinct().take(900)
        if (unique.isEmpty()) "[]" else NativeChatSessionStore.fileTransfers(context, "WHERE message_id IN (${unique.joinToString(",") { "?" }})", unique.toTypedArray())
      }.onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_TRANSFER_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("upsertFileTransfer") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.upsertFileTransfer(context, raw) { error ->
        if (error != null) promise.reject("E_FILE_TRANSFER_WRITE", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("listFileAnnouncements") { promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatSessionStore.execute { runCatching { NativeChatSessionStore.fileAnnouncements(context) }
        .onSuccess(promise::resolve).onFailure { promise.reject("E_FILE_ANNOUNCEMENT_READ", it.message, it) } }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("upsertFileAnnouncement") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.upsertFileAnnouncement(context, raw) { error ->
        if (error != null) promise.reject("E_FILE_ANNOUNCEMENT_WRITE", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("rememberRemoteFileTicket") { raw: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.rememberRemoteFileTicket(context, raw) { error ->
        if (error != null) promise.reject("E_FILE_TICKET_IMPORT", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("deleteFileAnnouncement") { fileId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.deleteFileAnnouncement(context, fileId) { error ->
        if (error != null) promise.reject("E_FILE_ANNOUNCEMENT_DELETE", error.message, error)
        else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("upsertActivityNotice") { raw: String, resurrect: Boolean, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.upsertActivityNotice(context, raw, resurrect) { error ->
        if (error != null) promise.reject("E_ACTIVITY_NOTICE_WRITE", error.message, error) else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("dismissActivityNotice") { id: String, groupId: String?, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.dismissActivityNotice(context, id, groupId) { error ->
        if (error != null) promise.reject("E_ACTIVITY_NOTICE_WRITE", error.message, error) else promise.resolve(null)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("dismissActivityNoticeAndGetSnapshot") { id: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      NativeChatMutations.dismissActivityNoticeAndGetSnapshot(context, id, null) { raw, error ->
        if (error != null) promise.reject("E_ACTIVITY_NOTICE_WRITE", error.message, error) else promise.resolve(raw)
      }
    }.runOnQueue(Queues.MAIN)
    AsyncFunction("resolveNativeChatAvatar") { id: Double, message: String -> nativeRuntime().avatar(id, message) }.runOnQueue(Queues.MAIN)
    AsyncFunction("resolveProfileAction") { id: String, value: String?, error: String? ->
      NativeProfileRequests.resolve(id, value, error)
    }.runOnQueue(Queues.MAIN)

    AsyncFunction("exportQrImage") { payload: String ->
      val context = appContext.reactContext?.applicationContext ?: error("Application unavailable")
      val directory = File(context.cacheDir, "room-passphrase").apply { mkdirs() }
      val destination = File(directory, "room-qr-${UUID.randomUUID()}.png")
      val bitmap = NativeQrEncoder.bitmap(payload)
      try { destination.outputStream().use { output -> check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) } }
      finally { bitmap.recycle() }
      Uri.fromFile(destination).toString()
    }.runOnQueue(Queues.DEFAULT)

    AsyncFunction("prepareVideoPoster") { fileId: String, uri: String ->
      val context = appContext.reactContext?.applicationContext
      if (context == null) null else {
        MediaBitmapCache.preparePersistentVideoPreview(context, fileId, uri)?.let {
          MediaBitmapCache.persistentPreviewFile(context, fileId)
            ?.takeIf { file -> file.isFile }?.let { file -> Uri.fromFile(file).toString() }
        }
      }
    }

    // Chats prefetches a short local window before navigation. Decode its
    // visible photos into the same cache used by media cells so their pixels
    // are already present on the first frame of the push animation.
    AsyncFunction("preloadImages") { uris: List<String>, cacheIds: List<String> ->
      val context = appContext.reactContext?.applicationContext
      if (context == null) 0 else uris.zip(cacheIds).take(8).count { (uri, cacheId) ->
        if (cacheId.isNotBlank()) {
          MediaBitmapCache.preparePersistentPreview(context, cacheId, uri) != null &&
            MediaBitmapCache.load(context, uri) != null
        } else {
          MediaBitmapCache.load(context, uri) != null
        }
      }
    }

    // Resolve image bounds without decoding pixels; the descriptor receives
    // stable geometry while the native media cache loads the preview later.
    AsyncFunction("probeImageDimensions") { uriString: String ->
      val context = appContext.reactContext?.applicationContext
        ?: return@AsyncFunction null
      val uri = Uri.parse(uriString)
      val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      try {
        when (uri.scheme) {
          "content", "android.resource" -> context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
          }
          "file" -> BitmapFactory.decodeFile(uri.path, options)
          else -> context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
          }
        }
        if (options.outWidth > 0 && options.outHeight > 0) {
          mapOf("width" to options.outWidth, "height" to options.outHeight)
        } else null
      } catch (_: Throwable) {
        null
      }
    }

    // Resolve video geometry before the message's first rendered frame. This
    // keeps the bubble height stable while its poster pixels load later.
    AsyncFunction("probeVideoDimensions") { uriString: String ->
      val context = appContext.reactContext?.applicationContext
        ?: return@AsyncFunction null
      val uri = Uri.parse(uriString)
      val retriever = MediaMetadataRetriever()
      try {
        when (uri.scheme) {
          "content" -> retriever.setDataSource(context, uri)
          "file" -> retriever.setDataSource(uri.path ?: return@AsyncFunction null)
          else -> retriever.setDataSource(uriString)
        }
        val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
          ?.toIntOrNull() ?: return@AsyncFunction null
        val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
          ?.toIntOrNull() ?: return@AsyncFunction null
        val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
          ?.toIntOrNull() ?: 0
        if (width <= 0 || height <= 0) return@AsyncFunction null
        if (rotation == 90 || rotation == 270) {
          mapOf("width" to height, "height" to width)
        } else {
          mapOf("width" to width, "height" to height)
        }
      } catch (_: Throwable) {
        null
      } finally {
        try { retriever.release() } catch (_: Throwable) {}
      }
    }.runOnQueue(Queues.DEFAULT)

    // Render only page one for the profile file list. The thumbnail stays in
    // app cache and the original PDF is still used when the row is opened.
    AsyncFunction("renderPdfFirstPage") { uriString: String, cacheKey: String ->
      val context = appContext.reactContext?.applicationContext
        ?: throw IllegalStateException("Application context is unavailable")
      val inputUri = Uri.parse(uriString)
      val descriptor = when (inputUri.scheme) {
        "content" -> context.contentResolver.openFileDescriptor(inputUri, "r")
        "file" -> inputUri.path?.let { path ->
          ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY)
        }
        else -> null
      } ?: return@AsyncFunction null

      descriptor.use { fileDescriptor ->
        PdfRenderer(fileDescriptor).use { renderer ->
          if (renderer.pageCount < 1) {
            null
          } else {
            renderer.openPage(0).use { page ->
              val maxWidth = 360
              val scale = minOf(1.0, maxWidth.toDouble() / page.width.coerceAtLeast(1))
              val width = (page.width * scale).toInt().coerceAtLeast(1)
              val height = (page.height * scale).toInt().coerceAtLeast(1)
              val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
              try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val safeKey = cacheKey.replace(Regex("[^A-Za-z0-9_-]"), "").take(64).ifBlank { UUID.randomUUID().toString() }
                val directory = File(context.cacheDir, "pdf-thumbnails").apply { mkdirs() }
                val thumbnail = File(directory, "$safeKey.jpg")
                val saved = thumbnail.outputStream().use { output -> bitmap.compress(Bitmap.CompressFormat.JPEG, 78, output) }
                if (!saved) throw IllegalStateException("Could not save PDF preview")
                Uri.fromFile(thumbnail).toString()
              } finally {
                bitmap.recycle()
              }
            }
          }
        }
      }
    }

    // Copy/hash work owns a dedicated queue and never occupies Expo's shared worker.
    AsyncFunction("materializeAndHashChatFile") { uri: String, destination: String, fileId: String, promise: Promise ->
      val context = appContext.reactContext?.applicationContext
        ?: throw IllegalStateException("Application context is unavailable")
      NativeAttachmentTasks.enqueue(context, uri, destination, fileId,
        { payload ->
          val progressId = payload["fileId"] as? String
          val bytes = (payload["bytes"] as? Number)?.toLong() ?: 0L
          val total = (payload["total"] as? Number)?.toLong() ?: 0L
          if (!progressId.isNullOrBlank()) {
            NativeChatMutations.updateChatFileProgress(context, progressId, bytes, total) { error ->
              if (error != null) Log.w("ChatThread", "Could not persist chat-file copy progress", error)
            }
          }
          runCatching { sendEvent("onChatFileCopyProgress", payload) }
        },
        { result -> result.fold({ promise.resolve(it) }, { promise.reject("E_CHAT_FILE_COPY", it.message, it) }) })
    }

    View(NativeMigrationView::class) {
      Name("NativeMigrationView")
      Events("onAction")
      Prop("model") { view: NativeMigrationView, value: String? -> view.setModel(value) }
    }

    View(NativeGroupInviteView::class) {
      Name("NativeGroupInviteView")
      Events("onAction")
      Prop("model") { view: NativeGroupInviteView, value: String? -> view.setModel(value) }
    }

    View(NativeQrCodeView::class) {
      Name("NativeQrCodeView")
      Prop("value") { view: NativeQrCodeView, value: String? -> view.setValue(value) }
    }

    registerNativeQrScannerView()

    View(NativeFileListView::class) {
      Name("NativeFileListView")
      Events("onAction")
      Prop("model") { view: NativeFileListView, value: String? -> view.setModel(value) }
    }

    View(NativeAccountEditorView::class) {
      Name("NativeAccountEditorView")
      Events("onAction")
      Prop("model") { view: NativeAccountEditorView, value: String? -> view.setModel(value) }
    }

    View(NativeSettingsListView::class) {
      Name("NativeSettingsListView")
      Events("onAction")
      Prop("model") { view: NativeSettingsListView, value: String? -> view.setModel(value) }
    }

    registerNativeGroupCreateView()
    registerNativeChatMessageSearchView()
    registerNativeGroupMembersView()
    registerNativeProfileRouteView()
    registerNativeGroupMemberProfileView()

    View(NativeChoiceListView::class) {
      Name("NativeChoiceListView")
      Events("onSelect")
      Prop("model") { view: NativeChoiceListView, value: String? -> view.setModel(value) }
    }

    View(NativePlazaFeedView::class) {
      Name("NativePlazaFeedView")
      Events("onAction", "onScrollPosition", "onReady")
      Prop("model") { view: NativePlazaFeedView, value: String? -> view.setModel(value) }
      Prop("scrollCommand") { view: NativePlazaFeedView, value: String? -> view.setScrollCommand(value) }
    }
    View(NativePlazaComposerView::class) {
      Name("NativePlazaComposerView")
      Events("onAction", "onDraftChanged", "onContentSize")
      Prop("model") { view: NativePlazaComposerView, value: String? -> view.setModel(value) }
      Prop("draftCommand") { view: NativePlazaComposerView, value: String? -> view.setDraftCommand(value) }
    }
    registerNativeHostedPageView()
    View(NativePlazaPageView::class) {
      Name("NativePlazaPageView")
      Events("onAction", "onReady")
      Prop("model") { view: NativePlazaPageView, value: String? -> view.setModel(value) }
      Prop("scrollCommand") { view: NativePlazaPageView, value: String? -> view.setScrollCommand(value) }
    }
    View(NativePlazaSearchView::class) {
      Name("NativePlazaSearchView")
      Events("onOpen")
      Prop("model") { view: NativePlazaSearchView, value: String? -> view.setModel(value) }
    }
    View(NativeProfileSheetView::class) {
      Name("NativeProfileSheetView")
      Events("onAction")
      Prop("model") { view: NativeProfileSheetView, value: String? -> view.setModel(value) }
    }
    View(NativeProfileSearchView::class) {
      Name("NativeProfileSearchView")
      Events("onAction")
      Prop("model") { view: NativeProfileSearchView, value: String? -> view.setModel(value) }
    }
    View(NativeNoticeBannerView::class) {
      Name("NativeNoticeBannerView")
      Events("onAction", "onDismissed", "onContentSize")
      Prop("model") { view: NativeNoticeBannerView, value: String? -> view.setModel(value) }
    }

    View(NativeAttachmentsView::class) {
      Name("NativeAttachmentsView")
      Events("onAction")
      Prop("model") { view: NativeAttachmentsView, value: String? -> view.setModel(value) }
    }

    View(NativePlazaDetailsView::class) {
      Name("NativePlazaDetailsView")
      Events("onAction", "onState", "onContentSize")
      Prop("model") { view: NativePlazaDetailsView, value: String? -> view.setModel(value) }
    }

    View(NativeRoomSetupView::class) {
      Name("NativeRoomSetupView")
      Events("onAction")
      Prop("model") { view: NativeRoomSetupView, value: String? -> view.setModel(value) }
    }

    View(NativeRoomCardView::class) {
      Name("NativeRoomCardView")
      Events("onAction", "onContentSize")
      Prop("model") { view: NativeRoomCardView, value: String? -> view.setModel(value) }
    }

    View(NativeMeSummaryView::class) {
      Name("NativeMeSummaryView")
      Events("onAction", "onContentSize")
      Prop("model") { view: NativeMeSummaryView, value: String? -> view.setModel(value) }
    }

    View(NativeMeActionsView::class) {
      Name("NativeMeActionsView")
      Events("onAction")
      Prop("palette") { view: NativeMeActionsView, value: String? -> view.setPalette(value) }
    }

    registerNativeSponsoredBannerView()
    registerNativeAdsFunctions(
      { appContext.reactContext?.applicationContext ?: error("Application unavailable") },
      { appContext.currentActivity },
    )

    registerNativeDirectoryViews()
    installChatLifecycle()

    View(ChatThreadView::class) {
      Name("ChatThreadView")
      AsyncFunction("resolveAvatarSource") { view: ChatThreadView, messageId: String ->
        view.resolveAvatarSource(messageId)
      }.runOnQueue(Queues.MAIN)
      AsyncFunction("prepareMediaSend") { view: ChatThreadView, promise: Promise ->
        view.prepareMediaSend { promise.resolve(null) }
      }.runOnQueue(Queues.MAIN)

      Events(
        "onSend",
        "onNativeProfileAction",
        "onNativeShare",
        "onNativeOpenChat",
        "onHeaderBack",
        "onHeaderProfile",
        "onHeaderMenu",
        "onAttach",
        "onLongPress",
        "onImagePress",
        "onQuotePress",
        "onAvatarPress",
        "onClearReply",
        "onStartReached",
        "onInitialLayoutReady",
        "onUnreadJump",
        "onAtBottomChange",
        "onNativeSessionError",
        "onNativeSendCommitted",
        "onNativeSendError",
        "onNativeWindowOpened",
        "onNativeWindowClosed",
      )

      Prop("nativeWindow") { view: ChatThreadView, value: Boolean? ->
        view.setNativeWindow(value == true)
      }
      // Open-target + chrome flags BEFORE messages so first submit can consume them.
      Prop("nativeSessionConfig") { view: ChatThreadView, value: String? ->
        view.setNativeSessionConfig(value)
      }

      Prop("groupMode") { view: ChatThreadView, value: Boolean? ->
        if (value == true) view.setGroupMode(true)
        // null/false: ignore here — setMessages infers; setGroupMode(false) only for DMs.
      }

      Prop("transitionReady") { view: ChatThreadView, value: Boolean? ->
        view.setTransitionReady(value == true)
      }

      Prop("unreadCount") { view: ChatThreadView, value: Int? ->
        view.setUnreadCount((value ?: 0).coerceAtLeast(0))
      }

      Prop("scrollToMessageId") { view: ChatThreadView, value: String? ->
        view.setScrollToMessageId(value)
      }

      Prop("scrollAlign") { view: ChatThreadView, value: String? ->
        view.setScrollAlign(value)
      }

      Prop("alignTop") { view: ChatThreadView, value: Boolean? ->
        view.setAlignTop(value == true)
      }

      Prop("messages") { view: ChatThreadView, value: List<ChatThreadMessage>? ->
        Log.i("LLCHAT_THREAD", "messages-prop view=${System.identityHashCode(view)} rows=${value?.size ?: 0}")
        view.setMessages(value ?: emptyList())
      }

      Prop("placeholder") { view: ChatThreadView, value: String? ->
        view.setPlaceholder(value ?: "Message")
      }

      Prop("headerTitle") { view: ChatThreadView, value: String? ->
        view.setHeader(value, null, null, null)
      }

      Prop("headerSubtitle") { view: ChatThreadView, value: String? ->
        view.setHeader(null, value, null, null)
      }

      Prop("headerAvatarId") { view: ChatThreadView, value: Int? ->
        view.setHeader(null, null, value, null)
      }

      Prop("headerWarning") { view: ChatThreadView, value: Boolean? ->
        view.setHeader(null, null, null, value)
      }

      Prop("headerBackground") { view: ChatThreadView, value: String? ->
        view.setHeaderBackground(value)
      }

      Prop("statusText") { view: ChatThreadView, value: String? ->
        Log.i("LLCHAT_THREAD", "status-prop view=${System.identityHashCode(view)} present=${!value.isNullOrBlank()}")
        view.setStatusText(value)
      }

      Prop("sendLabel") { view: ChatThreadView, value: String? ->
        view.setSendLabel(value ?: "Send")
      }

      Prop("replyPreview") { view: ChatThreadView, value: String? ->
        view.setReplyPreview(value)
      }

      Prop("replyToJson") { view: ChatThreadView, value: String? ->
        view.setReplyToJson(value)
      }

      Prop("restoreDraftText") { view: ChatThreadView, value: String? ->
        view.setRestoreDraftText(value.orEmpty())
      }

      Prop("restoreDraftNonce") { view: ChatThreadView, value: Int? ->
        view.setRestoreDraftNonce(value ?: 0)
      }

      Prop("focusNonce") { view: ChatThreadView, value: Int? ->
        view.setFocusNonce(value ?: 0)
      }

      Prop("pinToEndMessageId") { view: ChatThreadView, value: String? ->
        view.setPinToEndMessageId(value)
      }

      Prop("pinToEndNonce") { view: ChatThreadView, value: Int? ->
        view.setPinToEndNonce(value ?: 0)
      }

      // KeyboardController height assist (MIUI animation frames). Pixel ignores
      // this while WindowInsetsAnimation owns the lift.
      Prop("keyboardHeight") { view: ChatThreadView, value: Double? ->
        view.setKeyboardHeightDp(value ?: 0.0)
      }

      Prop("backgroundColor") { view: ChatThreadView, value: String? ->
        view.setThreadBackground(value)
      }

      Prop("bubbleMine") { view: ChatThreadView, value: String? ->
        view.colors.bubbleMine = parseColor(value, view.colors.bubbleMine)
        view.refreshBubbleColors()
      }

      Prop("bubbleTheirs") { view: ChatThreadView, value: String? ->
        view.colors.bubbleTheirs = parseColor(value, view.colors.bubbleTheirs)
        view.refreshBubbleColors()
      }

      Prop("bubbleMineText") { view: ChatThreadView, value: String? ->
        view.colors.bubbleMineText = parseColor(value, view.colors.bubbleMineText)
        view.refreshBubbleColors()
      }

      Prop("bubbleTheirsText") { view: ChatThreadView, value: String? ->
        view.colors.bubbleTheirsText = parseColor(value, view.colors.bubbleTheirsText)
        view.refreshBubbleColors()
      }

      Prop("composerBackground") { view: ChatThreadView, value: String? ->
        view.colors.composerBackground = parseColor(value, view.colors.composerBackground)
        view.applyComposerColors()
      }

      Prop("composerField") { view: ChatThreadView, value: String? ->
        view.colors.composerField = parseColor(value, view.colors.composerField)
        view.applyComposerColors()
      }

      Prop("tint") { view: ChatThreadView, value: String? ->
        view.colors.tint = parseColor(value, view.colors.tint)
        view.applyComposerColors()
      }

      Prop("textOnAccent") { view: ChatThreadView, value: String? ->
        view.colors.textOnAccent = parseColor(value, view.colors.textOnAccent)
        view.applyComposerColors()
      }

      Prop("textColor") { view: ChatThreadView, value: String? ->
        view.colors.text = parseColor(value, view.colors.text)
        view.applyComposerColors()
      }

      Prop("textSecondary") { view: ChatThreadView, value: String? ->
        view.colors.textSecondary = parseColor(value, view.colors.textSecondary)
        view.applyHeaderColors()
        view.refreshBubbleColors()
        view.applyComposerColors()
      }

      Prop("senderColor") { view: ChatThreadView, value: String? ->
        view.colors.sender = parseColor(value, view.colors.sender)
        view.refreshBubbleColors()
      }

      Prop("borderColor") { view: ChatThreadView, value: String? ->
        view.colors.border = parseColor(value, view.colors.border)
        view.refreshBubbleColors()
      }

      Prop("disabled") { view: ChatThreadView, value: Boolean? ->
        view.setSendDisabled(value == true)
      }

      Prop("attachEnabled") { view: ChatThreadView, value: Boolean? ->
        view.setAttachEnabled(value != false)
      }
    }

    View(ChatTransitionHostView::class) {
      Name("ChatTransitionHostView")
      Events("onTransitionStart", "onTransitionEnd", "onCloseRequested")

      Prop("coordinateChats") { view: ChatTransitionHostView, value: Boolean? ->
        view.setCoordinateChats(value == true)
      }

      Prop("startOnListReady") { view: ChatTransitionHostView, value: Boolean? ->
        view.setStartOnListReady(value == true)
      }

      Prop("mode") { view: ChatTransitionHostView, value: String? ->
        view.setHostMode(value)
      }

      GroupView<ChatTransitionHostView> {
        AddChildView<android.view.View> { parent, child, index -> parent.addView(child, index) }
        GetChildCount { parent: ChatTransitionHostView -> parent.childCount }
        GetChildViewAt<android.view.View> { parent, index -> parent.getChildAt(index) }
        RemoveChildView<android.view.View> { parent, child -> parent.removeView(child) }
        RemoveChildViewAt { parent: ChatTransitionHostView, index -> parent.removeViewAt(index) }
      }
    }

    View(ChatTransitionParticipantView::class) {
      Name("ChatTransitionParticipantView")

      Prop("scope") { view: ChatTransitionParticipantView, value: String? ->
        view.setScope(value)
      }

      GroupView<ChatTransitionParticipantView> {
        AddChildView<android.view.View> { parent, child, index -> parent.addView(child, index) }
        GetChildCount { parent: ChatTransitionParticipantView -> parent.childCount }
        GetChildViewAt<android.view.View> { parent, index -> parent.getChildAt(index) }
        RemoveChildView<android.view.View> { parent, child -> parent.removeView(child) }
        RemoveChildViewAt { parent: ChatTransitionParticipantView, index -> parent.removeViewAt(index) }
      }
    }
  }
}

internal fun parseColor(hex: String?, fallback: Int): Int {
  if (hex.isNullOrBlank()) return fallback
  return try {
    android.graphics.Color.parseColor(hex)
  } catch (_: Exception) {
    fallback
  }
}
