import { NativeModule, requireNativeModule } from 'expo';

declare class ChatThreadModuleType extends NativeModule {
  /** Apply the Android-owned SQLite schema migrations to the shared app database. */
  ensureNativeDatabaseSchema?(): Promise<number>;
  /** True when Android discovery commits contact and roster metadata natively. */
  /** Android exports the active native Room QR without returning its payload to JS. */
  exportCurrentRoomQrImage(): Promise<string>;
  /** Android copies the active local Room secret from the vault to system clipboard. */
  copyRoomPassphrase(): Promise<void>;
  /** Consume an Android native scan token and persist the file ticket without exposing its content key to JS. */
  rememberScannedFileTicket(token: string): Promise<void>;
  /** Commit a scan-confirmed Android identity/group/file/Room action in its native data owner. */
  confirmScannedQrActionNative?(kind: string, token?: string | null, identityJson?: string | null): Promise<boolean>;
  /** Copy/hash a Me/Files document-picker selection, persist it and its key, and publish it on Android. */
  announcePickedFileNative?(requestJson: string): Promise<string>;
  /** Launch Android's system document picker and natively copy/hash/announce the selected file. */
  pickAndAnnounceMeFileNative?(ownerIdentityId: string): Promise<string>;
  /** Verify a local announced file, rotate its expired ticket when needed, and republish it natively. */
  refreshLocalFileTicketNative?(fileId: string): Promise<string>;
  /** Delete a local file record, owned app-private file, and its vault key in one Android operation. */
  deleteFileAnnouncementNative?(fileId: string): Promise<void>;
  /** Verify downloaded bytes and atomically commit the completed local file row on Android. */
  completeFileDownloadNative?(requestJson: string): Promise<string>;
  /** Atomically claim an exact remote-file ticket before native QUIC writes its bytes. */
  beginFileDownloadNative?(fileId: string, ticket: string, sender: string, expectedOwner: string, expectedSize: number, expectedHash: string): Promise<void>;
  /** Persist a failed state for the exact active-owner ticket currently downloading. */
  failFileDownloadNative?(fileId: string, ticket: string, sender: string, expectedOwner: string): Promise<void>;
  /** Mark an unchanged expired remote ticket atomically for the current owner. */
  expireFileTicketNative?(fileId: string, ticket: string, sender: string, expectedOwner: string, now: number): Promise<void>;
  discardScannedFileTicket(token: string): void;
  discardScannedGroupInvite(token: string): void;
  consumeScannedMigrationQr(token: string): Promise<string>;
  /** Read migration routing metadata while keeping the one-time QR secret native. */
  previewScannedMigrationQr?(token: string): Promise<string>;
  discardScannedMigrationQr(token: string): void;
  /** Bind importer-side Android migration signals to one authenticated peer. */
  /** Create/rotate an Android migration offer without exposing its token or QR payload to JS. */
  createMigrationOfferNative?(ownerIdentityId: string, metadataJson: string): Promise<string>;
  /** Create an Android migration offer from the active identity and local DB snapshot without sending DB state from JS. */
  createMigrationOfferFromLocalState?(): Promise<string>;
  /** Create and activate the temporary migration identity while atomically marking it for takeover cleanup. */
  createMigrationBootstrapIdentityNative?(nickname: string, avatarId: number, createdAt: number): Promise<string>;
  refreshMigrationOfferNative?(sessionId: string): Promise<string>;
  clearMigrationOfferSession?(sessionId?: string | null): void;
  setMigrationOfferExportedIdentityIds?(sessionId: string, idsJson: string): void;
  markMigrationOfferReady?(sessionId: string): void;
  /** Approve an authenticated importer request and send the snapshot natively. */
  approveMigrationOfferNative?(sessionId: string, peerIdentityId: string): Promise<void>;
  /** Deny only the authenticated importer request bound to this offer. */
  denyMigrationOfferNative?(sessionId: string, peerIdentityId: string): Promise<void>;
  registerMigrationImportSession?(sessionId: string, peerIdentityId: string): Promise<void>;
  /** Begin native X25519 migration key exchange and dispatch the importer hello atomically. */
  beginMigrationImportHandshake?(requestJson: string): Promise<void>;
  /** Consume a scanned migration QR and begin its handshake without exposing its token to JS. */
  beginMigrationImportHandshakeFromScan?(token: string): Promise<void>;
  /** Creates a regular Android group and all creator-side records natively. */
  createGroupNative?(groupName: string, groupType: 'lan_unbound' | 'lan_bound'): Promise<string>;
  /** Sends a fresh group announcement using the native active owner and peer liveness snapshot. */
  announceCreatedGroupNative?(groupId: string): Promise<number>;
  /** Seal and send the native import completion proof to the bound migration peer. */
  sendMigrationImportedProofNative?(): Promise<void>;
  /** Send the importer approval request through its bound native migration session. */
  sendMigrationConfirmRequestNative?(): Promise<void>;
  clearMigrationImportSession?(sessionId?: string | null): void;
  /** Archive the exported source identities and clear active identity atomically on Android. */
  retireMigratedSource?(identityIdsJson: string): Promise<void>;
  /** Validate, update and return an active profile in one native SQLite transaction. */
  updateIdentityProfile?(identityId: string, field: 'nickname' | 'avatar', value: string): Promise<string>;
  /** Atomically create and dispatch a friend request from a validated Android QR payload. */
  sendFriendRequestFromQrNative(requestJson: string): Promise<boolean>;
  /** Validate, expiry-check and persist an incoming request in one Android transaction. */
  processIncomingFriendRequestNative?(requestJson: string): Promise<'blocked' | 'accepted' | 'expired' | 'incoming'>;
  /** Create, queue and dispatch a group join request from a validated Android QR payload. */
  requestGroupJoinFromQrNative(requestJson: string): Promise<boolean>;
  /** Select a live announcer and create/dispatch an Android join request from the native discovery directory. */
  requestGroupJoinFromDiscoveryNative?(groupId: string): Promise<boolean>;
  /** Build a group discovery QR from the active native identity, native group row, and local LAN endpoint. */
  buildGroupDiscoverQrPayload?(groupId: string, ttlMs?: number): Promise<string>;
  /** Validate an incoming Android group discovery link and return native membership state. */
  previewGroupDiscoverInvite?(payloadJson: string): Promise<string>;
  /** Android ChatThread consumes authenticated group-peer hellos before RN. */
  /** Build a native group invite and send it through the native P2P/group outbox. */
  sendGroupDiscoverInvite?(expectedOwnerIdentityId: string, sourceGroupId: string, targetType: 'peer' | 'group', targetId: string): Promise<boolean>;
  /** Sign, send and commit an Android group-member approval or denial natively. */
  resolveGroupJoinRequestNative?(groupId: string, requesterIdentityId: string, decision: 'approved' | 'denied'): Promise<void>;
  /** Send a P2P text from native SQLite identity/session state without RN message orchestration. */
  sendP2pTextFromNativeSession?(conversationId: string, plaintext: string, replyToJson?: string | null): Promise<string>;
  /** Send a group text from native SQLite membership and outbox state without RN message orchestration. */
  sendGroupTextFromNativeSession?(conversationId: string, plaintext: string, replyToJson?: string | null): Promise<string>;
  initializeMobileAds(): Promise<boolean>;
  preloadRewardedAd(unitId: string): Promise<void>;
  showRewardedAd(unitId: string): Promise<boolean>;
  /** Show a rewarded ad and persist today's banner-hide deadline in one native operation. */
  showRewardedAdAndGrantBannerHide(unitId: string): Promise<number | null>;
  /** Native Android local end-of-day banner-hide state; optional during binary rollout. */
  getMeBannerHideUntilMs(): Promise<number | null>;
  grantMeBannerHideUntilEndOfLocalDay(): Promise<number>;
  flushPendingLanActionsNative(
    ownerIdentityId: string,
    now: number,
    cooldownMs: number,
    friendTtlMs: number,
    groupJoinTtlMs: number,
    discoveryWindowMs: number,
    inboundWindowMs: number,
  ): Promise<number>;
}

/**
 * Native module proxy — view lives under ChatThreadView.
 * Kept so autolinking / default export shape matches Expo local modules.
 */
export default requireNativeModule<ChatThreadModuleType>('ChatThread');
