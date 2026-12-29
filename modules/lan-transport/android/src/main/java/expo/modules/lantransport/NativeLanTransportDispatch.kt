package expo.modules.lantransport

import org.json.JSONObject

/** Shared native dispatch seam used to keep P2P send completion off the JS bridge. */
object NativeLanTransportDispatch {
  @Volatile private var localServiceStateReader: (() -> String)? = null
  fun attachLocalServiceStateReader(reader: (() -> String)?) { localServiceStateReader = reader }
  fun localServiceState(): String = runCatching { localServiceStateReader?.invoke() }.getOrNull() ?: "starting"
  data class PlazaSessionProjection(val ownerIdentityId: String?, val enabled: Boolean, val configured: Boolean)
  @Volatile private var sender: ((String, String, Int, String, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var plazaSender: ((String, String?, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var receiptSender: ((String, String, String, String, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var messageReceiptSender: ((String, String, String, String, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var systemSender: ((String, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var discoveryStopper: (() -> Unit)? = null
  @Volatile private var discoveryStopperWithCompletion: (((Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var activeDiscoveryStarterWithCompletion: (((Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var discoveryStateReader: (() -> Boolean)? = null
  @Volatile private var discoveryStateSetter: ((Boolean, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var discoveryWifiDisplayReader: (() -> Map<String, String>)? = null
  @Volatile private var bssidPreferenceReader: (() -> Boolean)? = null
  @Volatile private var bssidPreferenceWriter: ((Boolean) -> Unit)? = null
  @Volatile private var autoDiscoveryPreferenceReader: (() -> Boolean)? = null
  @Volatile private var autoDiscoveryPreferenceWriter: ((Boolean) -> Unit)? = null
  @Volatile private var advertisedIdentityUpdater: ((String, String?, String?) -> Boolean)? = null
  @Volatile private var groupSyncSender: ((String, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var plazaPacketReceiver: ((String, String?) -> Unit)? = null
  @Volatile private var plazaSubscriptionSync: (() -> Unit)? = null
  @Volatile private var plazaEnabledSetter: ((Boolean, (PlazaSessionProjection?, Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var plazaSessionProjection: PlazaSessionProjection? = null
  @Volatile private var plazaSessionProjectionListener: ((PlazaSessionProjection) -> Unit)? = null
  @Volatile private var inboundAckReceiver: ((String) -> Boolean)? = null
  @Volatile private var inboundChatReceiver: ((String, (String?) -> Unit) -> Boolean)? = null
  @Volatile private var inboundChatFallbackEmitter: ((String, String?) -> Unit)? = null
  @Volatile private var inboundControlProjectionReceiver: ((String) -> Boolean)? = null
  @Volatile private var groupSyncReceiver: ((String) -> Boolean)? = null
  @Volatile private var groupPeerHelloReceiver: ((Map<String, Any?>) -> Boolean)? = null
  @Volatile private var groupPeerReadyReceiver: ((String) -> Boolean)? = null
  @Volatile private var peerDiscoveredReceiver: ((String) -> Unit)? = null
  @Volatile private var peerMetadataReceiver: ((String) -> Unit)? = null
  @Volatile private var discoveryStartedReceiver: (() -> Unit)? = null
  @Volatile private var lanStateReceiver: ((Boolean) -> Unit)? = null
  @Volatile private var groupHeartbeatReceiver: ((Map<String, Any?>) -> Boolean)? = null
  @Volatile private var groupPeerEphemeralEnsurer: ((String, String, String) -> String)? = null
  @Volatile private var groupChannelOnlineEvaluator: ((String, String?) -> Boolean)? = null
  @Volatile private var groupPeerEphemeralAccepter: ((String, String, String, String) -> String)? = null
  @Volatile private var groupPeerSessionChecker: ((String, String, String) -> Boolean)? = null
  @Volatile private var groupPeerSessionClearer: ((String, String, String) -> Unit)? = null
  @Volatile private var signedGroupPeerHelloSender: ((String, String, String, String, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var plazaFileRemover: ((List<String>) -> Unit)? = null
  @Volatile private var chatFileAnnouncer: ((Map<String, Any?>) -> Unit)? = null
  @Volatile private var chatFileRemover: ((String) -> Unit)? = null
  @Volatile private var plazaFilePreparer: ((String, (Map<String, Any>?, Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var localEndpointProvider: (() -> Map<String, Any?>?)? = null
  @Volatile private var p2pTextPreparer: ((String) -> String)? = null
  @Volatile private var p2pEnvelopeOpener: ((String, String, String, String?) -> String)? = null
  @Volatile private var groupPeerBodyOpener: ((String, String, String, String, String) -> String)? = null
  @Volatile private var groupContentOpener: ((String, String, String, String, Long, String) -> Map<String, String>)? = null
  @Volatile private var p2pDeliveryPreparer: ((String) -> String)? = null
  @Volatile private var p2pRecoverySealer: ((String) -> String)? = null
  @Volatile private var p2pSessionEnsurer: ((String, String) -> Unit)? = null
  @Volatile private var p2pSessionClearer: ((String, String) -> Unit)? = null
  @Volatile private var chatFilePuller: ((Map<String, Any?>, (Map<String, Any?>?, Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var chatFileProgressReceiver: ((String, Long, Long) -> Unit)? = null
  @Volatile private var groupDeliveryPreparer: ((String) -> String)? = null
  @Volatile private var migrationMediaPreparer: ((String) -> String)? = null
  @Volatile private var migrationMediaRemover: ((String) -> Unit)? = null
  @Volatile private var migrationBundleSender: ((Map<String, Any?>, (Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var migrationBundlePuller: ((Map<String, Any?>, (Long, Long) -> Unit, (Map<String, Any?>?, Throwable?) -> Unit) -> Unit)? = null
  @Volatile private var migrationBundleRemover: ((String) -> Unit)? = null
  @Volatile private var migrationCryptoOpener: ((String, String, String) -> String)? = null
  @Volatile private var migrationCryptoDeriver: ((String, String) -> Unit)? = null
  @Volatile private var migrationCryptoSealer: ((String, String, String) -> String)? = null
  @Volatile private var migrationCryptoClearer: ((String) -> Unit)? = null
  fun attach(next: ((String, String, Int, String, (Throwable?) -> Unit) -> Unit)?) { sender = next }
  fun attachPlaza(next: ((String, String?, (Throwable?) -> Unit) -> Unit)?) { plazaSender = next }
  fun attachReceipt(next: ((String, String, String, String, (Throwable?) -> Unit) -> Unit)?) { receiptSender = next }
  fun attachMessageReceipt(next: ((String, String, String, String, (Throwable?) -> Unit) -> Unit)?) { messageReceiptSender = next }
  fun sendMessageReceipt(self: String, message: String, type: String, peer: String, complete: (Throwable?) -> Unit) {
    val current = messageReceiptSender ?: run { complete(IllegalStateException("Receipt transport unavailable")); return }
    runCatching { current(self, message, type, peer, complete) }.onFailure(complete)
  }
  fun attachSystem(next: ((String, (Throwable?) -> Unit) -> Unit)?) { systemSender = next }
  fun attachDiscoveryStopper(next: (() -> Unit)?) { discoveryStopper = next }
  fun attachDiscoveryStopperWithCompletion(next: (((Throwable?) -> Unit) -> Unit)?) { discoveryStopperWithCompletion = next }
  fun attachActiveDiscoveryStarterWithCompletion(next: (((Throwable?) -> Unit) -> Unit)?) { activeDiscoveryStarterWithCompletion = next }
  fun attachDiscoveryStateReader(next: (() -> Boolean)?) { discoveryStateReader = next }
  fun isDiscoveryRunning(): Boolean = runCatching { discoveryStateReader?.invoke() == true }.getOrDefault(false)
  fun attachDiscoveryStateSetter(next: ((Boolean, (Throwable?) -> Unit) -> Unit)?) { discoveryStateSetter = next }
  fun setDiscoveryRunning(running: Boolean, complete: (Throwable?) -> Unit): Boolean {
    val setter = discoveryStateSetter ?: return false
    return try { setter(running, complete); true } catch (error: Throwable) { complete(error); true }
  }
  fun attachDiscoveryWifiDisplayReader(next: (() -> Map<String, String>)?) { discoveryWifiDisplayReader = next }
  fun discoveryWifiDisplay(): Map<String, String> =
    runCatching { discoveryWifiDisplayReader?.invoke() }.getOrNull() ?: emptyMap()
  fun attachBssidPreferenceAccess(reader: (() -> Boolean)?, writer: ((Boolean) -> Unit)?) {
    bssidPreferenceReader = reader
    bssidPreferenceWriter = writer
  }
  fun findMoreWithBssidEnabled(): Boolean = runCatching {
    bssidPreferenceReader?.invoke() ?: LanShell.isFindMoreWithBssid()
  }.getOrDefault(false)
  fun setFindMoreWithBssid(enabled: Boolean): Boolean {
    val writer = bssidPreferenceWriter ?: return false
    return runCatching { writer(enabled); true }.getOrDefault(false)
  }
  fun attachAutoDiscoveryPreferenceAccess(reader: (() -> Boolean)?, writer: ((Boolean) -> Unit)?) {
    autoDiscoveryPreferenceReader = reader
    autoDiscoveryPreferenceWriter = writer
  }
  fun autoDiscoveryEnabled(): Boolean = runCatching { autoDiscoveryPreferenceReader?.invoke() == true }.getOrDefault(false)
  fun setAutoDiscoveryEnabled(enabled: Boolean): Boolean {
    val writer = autoDiscoveryPreferenceWriter ?: return false
    return runCatching { writer(enabled); true }.getOrDefault(false)
  }
  fun stopDiscoveryAndWait(timeoutMs: Long = 10_000L): Throwable? = awaitLifecycle(discoveryStopperWithCompletion, timeoutMs)
  fun startActiveDiscoveryAndWait(timeoutMs: Long = 15_000L): Throwable? = awaitLifecycle(activeDiscoveryStarterWithCompletion, timeoutMs)
  private fun awaitLifecycle(operation: (((Throwable?) -> Unit) -> Unit)?, timeoutMs: Long): Throwable? {
    operation ?: return IllegalStateException("Native LAN lifecycle owner is unavailable")
    val latch = java.util.concurrent.CountDownLatch(1)
    val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
    return try {
      operation { error -> failure.set(error); latch.countDown() }
      if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
        IllegalStateException("Native LAN lifecycle operation timed out")
      } else failure.get()
    } catch (error: Throwable) { error }
  }
  fun attachAdvertisedIdentityUpdater(next: ((String, String?, String?) -> Boolean)?) { advertisedIdentityUpdater = next }
  fun updateAdvertisedIdentity(owner: String, nickname: String?, publicKey: String?): Boolean =
    runCatching { advertisedIdentityUpdater?.invoke(owner, nickname, publicKey) == true }.getOrDefault(false)
  fun stopDiscovery() { runCatching { discoveryStopper?.invoke() } }
  fun attachGroupSyncSender(next: ((String, (Throwable?) -> Unit) -> Unit)?) { groupSyncSender = next }
  fun attachGroupChannelOnlineEvaluator(next: ((String, String?) -> Boolean)?) { groupChannelOnlineEvaluator = next }
  fun isGroupChannelOnline(groupType: String, boundLanHint: String?): Boolean =
    runCatching { groupChannelOnlineEvaluator?.invoke(groupType, boundLanHint) == true }.getOrDefault(false)
  fun attachPlazaPacketReceiver(next: ((String, String?) -> Unit)?) { plazaPacketReceiver = next }
  fun attachPlazaSubscriptionSync(next: (() -> Unit)?) { plazaSubscriptionSync = next }
  fun syncPlazaSubscriptions(): Boolean {
    val current = plazaSubscriptionSync ?: return false
    return runCatching { current(); true }.getOrDefault(false)
  }
  fun attachPlazaEnabledSetter(next: ((Boolean, (PlazaSessionProjection?, Throwable?) -> Unit) -> Unit)?) { plazaEnabledSetter = next }
  fun setPlazaEnabled(enabled: Boolean, complete: (PlazaSessionProjection?, Throwable?) -> Unit): Boolean {
    val setter = plazaEnabledSetter ?: return false
    return try { setter(enabled, complete); true } catch (error: Throwable) { complete(null, error); true }
  }
  fun attachPlazaSessionProjectionListener(next: ((PlazaSessionProjection) -> Unit)?) { plazaSessionProjectionListener = next }
  fun publishPlazaSessionProjection(owner: String?, enabled: Boolean, configured: Boolean) {
    val next = PlazaSessionProjection(owner, enabled, configured)
    val previous = plazaSessionProjection
    plazaSessionProjection = next
    if (previous != next) runCatching { plazaSessionProjectionListener?.invoke(next) }
  }
  fun getPlazaSessionProjection(): PlazaSessionProjection? = plazaSessionProjection
  fun isPlazaOnline(ownerIdentityId: String): Boolean = plazaSessionProjection?.let {
    ownerIdentityId.isNotBlank() && it.ownerIdentityId == ownerIdentityId && it.enabled && it.configured
  } ?: false
  fun attachInboundAckReceiver(next: ((String) -> Boolean)?) { inboundAckReceiver = next }
  fun receiveInboundAck(raw: String): Boolean = runCatching { inboundAckReceiver?.invoke(raw) == true }.getOrDefault(false)
  fun attachInboundChatReceiver(next: ((String, (String?) -> Unit) -> Boolean)?) { inboundChatReceiver = next }
  fun attachInboundChatFallbackEmitter(next: ((String, String?) -> Unit)?) { inboundChatFallbackEmitter = next }
  fun attachInboundControlProjectionReceiver(next: ((String) -> Boolean)?) { inboundControlProjectionReceiver = next }
  fun receiveInboundChatMessage(raw: String): Boolean {
    val receiver = inboundChatReceiver ?: return false
    val forward: (String?) -> Unit = { senderContext ->
      val projectedNatively = senderContext?.let { metadata ->
        runCatching { inboundControlProjectionReceiver?.invoke(metadata) == true }.getOrDefault(false)
      } ?: false
      if (!projectedNatively) runCatching { inboundChatFallbackEmitter?.invoke(raw, senderContext) }
      Unit
    }
    return runCatching { receiver(raw, forward) }.getOrElse { forward(null); false }
  }
  fun attachGroupSyncReceiver(next: ((String) -> Boolean)?) { groupSyncReceiver = next }
  fun receiveGroupSync(raw: String): Boolean = runCatching { groupSyncReceiver?.invoke(raw) == true }.getOrDefault(false)
  fun attachGroupPeerHelloReceiver(next: ((Map<String, Any?>) -> Boolean)?) { groupPeerHelloReceiver = next }
  fun receiveGroupPeerHello(payload: Map<String, Any?>): Boolean = runCatching { groupPeerHelloReceiver?.invoke(payload) == true }.getOrDefault(false)
  fun attachGroupPeerReadyReceiver(next: ((String) -> Boolean)?) { groupPeerReadyReceiver = next }
  fun notifyGroupPeerReady(peer: String): Boolean = runCatching { groupPeerReadyReceiver?.invoke(peer) == true }.getOrDefault(false)
  fun attachPeerDiscoveredReceiver(next: ((String) -> Unit)?) { peerDiscoveredReceiver = next }
  fun notifyPeerDiscovered(peer: String) { runCatching { peerDiscoveredReceiver?.invoke(peer) } }
  fun attachPeerMetadataReceiver(next: ((String) -> Unit)?) { peerMetadataReceiver = next }
  fun notifyPeerMetadata(raw: String) { runCatching { peerMetadataReceiver?.invoke(raw) } }
  fun attachDiscoveryStartedReceiver(next: (() -> Unit)?) { discoveryStartedReceiver = next }
  fun notifyDiscoveryStarted() { runCatching { discoveryStartedReceiver?.invoke() } }
  fun attachLanStateReceiver(next: ((Boolean) -> Unit)?) { lanStateReceiver = next }
  fun notifyLanState(available: Boolean) { runCatching { lanStateReceiver?.invoke(available) } }
  fun attachGroupHeartbeatReceiver(next: ((Map<String, Any?>) -> Boolean)?) { groupHeartbeatReceiver = next }
  fun notifyGroupHeartbeat(payload: Map<String, Any?>): Boolean = runCatching { groupHeartbeatReceiver?.invoke(payload) == true }.getOrDefault(false)
  fun attachGroupPeerHandshake(
    ensure: ((String, String, String) -> String)?,
    accept: ((String, String, String, String) -> String)?,
    has: ((String, String, String) -> Boolean)?,
    send: ((String, String, String, String, (Throwable?) -> Unit) -> Unit)?,
  ) {
    groupPeerEphemeralEnsurer = ensure
    groupPeerEphemeralAccepter = accept
    groupPeerSessionChecker = has
    signedGroupPeerHelloSender = send
  }
  fun attachGroupPeerSessionClearer(next: ((String, String, String) -> Unit)?) { groupPeerSessionClearer = next }
  fun clearGroupPeerSession(self: String, peer: String, group: String): Boolean {
    val current = groupPeerSessionClearer ?: return false
    runCatching { current(self, peer, group) }.onFailure { return false }
    return true
  }
  fun ensureGroupPeerEphemeral(self: String, peer: String, group: String): String? = groupPeerEphemeralEnsurer?.invoke(self, peer, group)
  fun acceptGroupPeerEphemeral(self: String, peer: String, group: String, ephemeral: String): String? = groupPeerEphemeralAccepter?.invoke(self, peer, group, ephemeral)
  fun hasGroupPeerSession(self: String, peer: String, group: String): Boolean = groupPeerSessionChecker?.invoke(self, peer, group) == true
  fun sendSignedGroupPeerHello(self: String, peer: String, group: String, ephemeral: String, complete: (Throwable?) -> Unit): Boolean {
    val current = signedGroupPeerHelloSender ?: return false
    runCatching { current(self, peer, group, ephemeral, complete) }.onFailure(complete)
    return true
  }
  fun attachPlazaFileRemover(next: ((List<String>) -> Unit)?) { plazaFileRemover = next }
  fun attachChatFileAnnouncer(next: ((Map<String, Any?>) -> Unit)?) { chatFileAnnouncer = next }
  fun attachChatFileRemover(next: ((String) -> Unit)?) { chatFileRemover = next }
  fun removeChatFile(fileId: String) { runCatching { chatFileRemover?.invoke(fileId) } }
  fun announceChatFile(options: Map<String, Any?>): Boolean {
    val current = chatFileAnnouncer ?: return false
    return runCatching { current(options); true }.getOrDefault(false)
  }
  fun attachPlazaFilePreparer(next: ((String, (Map<String, Any>?, Throwable?) -> Unit) -> Unit)?) { plazaFilePreparer = next }
  fun attachLocalEndpointProvider(next: (() -> Map<String, Any?>?)?) { localEndpointProvider = next }
  fun localEndpoint(): Map<String, Any?>? = runCatching { localEndpointProvider?.invoke() }.getOrNull()
  fun preparePlazaFile(uri: String, complete: (Map<String, Any>?, Throwable?) -> Unit): Boolean {
    val current = plazaFilePreparer ?: return false
    runCatching { current(uri, complete) }.onFailure { complete(null, it) }
    return true
  }
  fun attachP2pTextPreparer(next: ((String) -> String)?) { p2pTextPreparer = next }
  fun attachP2pEnvelopeOpener(next: ((String, String, String, String?) -> String)?) { p2pEnvelopeOpener = next }
  fun openP2pEnvelope(self: String, peer: String, wire: String, aad: String? = null): String? =
    p2pEnvelopeOpener?.invoke(self, peer, wire, aad)
  fun attachGroupPeerBodyOpener(next: ((String, String, String, String, String) -> String)?) { groupPeerBodyOpener = next }
  fun openGroupPeerBody(self: String, peer: String, group: String, message: String, wire: String): String? =
    groupPeerBodyOpener?.invoke(self, peer, group, message, wire)
  fun attachGroupContentOpener(next: ((String, String, String, String, Long, String) -> Map<String, String>)?) { groupContentOpener = next }
  fun openGroupContent(group: String, sender: String, message: String, generation: String, sequence: Long, wire: String): Map<String, String>? =
    groupContentOpener?.invoke(group, sender, message, generation, sequence, wire)
  fun attachP2pDeliveryPreparer(next: ((String) -> String)?) { p2pDeliveryPreparer = next }
  fun attachP2pRecoverySealer(next: ((String) -> String)?) { p2pRecoverySealer = next }
  fun attachP2pSessionEnsurer(next: ((String, String) -> Unit)?) { p2pSessionEnsurer = next }
  fun attachP2pSessionClearer(next: ((String, String) -> Unit)?) { p2pSessionClearer = next }
  fun clearP2pSession(selfIdentityId: String, peerIdentityId: String): Boolean {
    val current = p2pSessionClearer ?: return false
    current(selfIdentityId, peerIdentityId)
    return true
  }
  fun ensureP2pSession(selfIdentityId: String, peerIdentityId: String): Boolean {
    val current = p2pSessionEnsurer ?: return false
    current(selfIdentityId, peerIdentityId)
    return true
  }
  fun attachChatFilePuller(next: ((Map<String, Any?>, (Map<String, Any?>?, Throwable?) -> Unit) -> Unit)?) { chatFilePuller = next }
  fun attachChatFileProgressReceiver(next: ((String, Long, Long) -> Unit)?) { chatFileProgressReceiver = next }
  fun receiveChatFileProgress(fileId: String, bytes: Long, total: Long): Boolean {
    val current = chatFileProgressReceiver ?: return false
    return runCatching { current(fileId, bytes, total); true }.getOrDefault(false)
  }
  fun attachGroupDeliveryPreparer(next: ((String) -> String)?) { groupDeliveryPreparer = next }
  fun attachMigrationMediaPreparer(next: ((String) -> String)?) { migrationMediaPreparer = next }
  fun attachMigrationMediaRemover(next: ((String) -> Unit)?) { migrationMediaRemover = next }
  fun prepareMigrationMedia(entriesJson: String): String? = migrationMediaPreparer?.invoke(entriesJson)
  fun removeMigrationMedia(ticketsJson: String) { migrationMediaRemover?.invoke(ticketsJson) }
  fun attachMigrationBundleSender(next: ((Map<String, Any?>, (Throwable?) -> Unit) -> Unit)?) { migrationBundleSender = next }
  fun attachMigrationBundlePuller(next: ((Map<String, Any?>, (Long, Long) -> Unit, (Map<String, Any?>?, Throwable?) -> Unit) -> Unit)?) { migrationBundlePuller = next }
  fun attachMigrationBundleRemover(next: ((String) -> Unit)?) { migrationBundleRemover = next }
  fun removeMigrationBundle(sessionId: String) { runCatching { migrationBundleRemover?.invoke(sessionId) } }
  fun pullMigrationBundle(
    options: Map<String, Any?>,
    onProgress: (Long, Long) -> Unit,
    complete: (Map<String, Any?>?, Throwable?) -> Unit,
  ): Boolean {
    val current = migrationBundlePuller ?: return false
    runCatching { current(options, onProgress, complete) }.onFailure { complete(null, it) }
    return true
  }
  fun attachMigrationCrypto(
    derive: ((String, String) -> Unit)?,
    seal: ((String, String, String) -> String)?,
    open: ((String, String, String) -> String)?,
    clear: ((String) -> Unit)?,
  ) {
    migrationCryptoDeriver = derive
    migrationCryptoSealer = seal
    migrationCryptoOpener = open
    migrationCryptoClearer = clear
  }
  fun deriveMigrationCrypto(sessionId: String, peerPublicKey: String) = migrationCryptoDeriver?.invoke(sessionId, peerPublicKey)
  fun sealMigrationCrypto(sessionId: String, aad: String, plaintext: String): String? = migrationCryptoSealer?.invoke(sessionId, aad, plaintext)
  fun openMigrationCrypto(sessionId: String, aad: String, ciphertext: String): String? =
    migrationCryptoOpener?.invoke(sessionId, aad, ciphertext)
  fun clearMigrationCrypto(sessionId: String) { runCatching { migrationCryptoClearer?.invoke(sessionId) } }
  fun sendMigrationBundle(options: Map<String, Any?>, complete: (Throwable?) -> Unit): Boolean {
    val current = migrationBundleSender ?: return false
    runCatching { current(options, complete) }.onFailure(complete)
    return true
  }
  fun prepareGroupDeliveryEnvelope(raw: String): String? = groupDeliveryPreparer?.invoke(raw)
  fun hasChatFilePuller(): Boolean = chatFilePuller != null
  fun pullChatFile(options: Map<String, Any?>, complete: (Map<String, Any?>?, Throwable?) -> Unit): Boolean {
    val current = chatFilePuller ?: return false
    runCatching { current(options, complete) }.onFailure { complete(null, it) }
    return true
  }
  fun prepareP2pText(raw: String): String? {
    val current = p2pTextPreparer ?: return null
    return current(raw)
  }
  fun prepareP2pDeliveryEnvelope(raw: String): String? = p2pDeliveryPreparer?.invoke(raw)
  fun resealP2pAfterDecryptFailure(raw: String): String? = p2pRecoverySealer?.invoke(raw)
  fun receivePlazaPacket(json: String, uri: String?): Boolean {
    val current = plazaPacketReceiver ?: return false
    return runCatching { current(json, uri); true }.getOrDefault(false)
  }
  fun removePlazaFiles(uris: List<String>) { runCatching { plazaFileRemover?.invoke(uris) } }
  fun sendP2pMessage(peer: String, host: String, port: Int, payload: String, complete: (Throwable?) -> Unit) {
    val current = sender ?: run { complete(IllegalStateException("Discovery transport is not running")); return }
    runCatching { JSONObject(payload) }.onSuccess { current(peer, host, port, payload, complete) }.onFailure(complete)
  }
  fun sendPlazaPacket(payload: String, uri: String?, complete: (Throwable?) -> Unit) {
    val current = plazaSender ?: run { complete(IllegalStateException("Plaza transport is not running")); return }
    runCatching { JSONObject(payload) }.onSuccess { current(payload, uri, complete) }.onFailure(complete)
  }
  fun sendReceiptAck(self: String, ciphertext: String, ackType: String, peer: String, complete: (Throwable?) -> Unit) {
    val current = receiptSender ?: run { complete(IllegalStateException("Discovery transport is not running")); return }
    if (self.isBlank() || peer.isBlank() || ciphertext.isBlank() || ackType !in setOf("descriptor_received", "delivered", "received")) {
      complete(IllegalArgumentException("Invalid receipt ACK parameters")); return
    }
    runCatching { current(self, ciphertext, ackType, peer, complete) }.onFailure(complete)
  }
  fun sendSystemMessage(raw: String, complete: (Throwable?) -> Unit) {
    val current = systemSender ?: run { complete(IllegalStateException("Discovery transport is not running")); return }
    runCatching { JSONObject(raw) }.onSuccess { current(raw, complete) }.onFailure(complete)
  }
  fun sendGroupSync(payload: String, complete: (Throwable?) -> Unit) {
    val current = groupSyncSender ?: run { complete(IllegalStateException("Discovery transport is not running")); return }
    runCatching { JSONObject(payload) }.onSuccess { current(payload, complete) }.onFailure(complete)
  }
}
