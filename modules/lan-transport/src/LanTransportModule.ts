import { NativeModule, requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import type {
  AnnounceFileOptions,
  ConnectQuicPeerOptions,
  EnsureQuicPeerPinnedOptions,
  LanInboundMessage,
  LanAckPayload,
  LanBdBroadcastPayload,
  LanTransportEvents,
  PullChatFileOptions,
  PullFileOptions,
  QuicLocalInfo,
  SendGroupOptions,
  SendGroupSyncOptions,
  SendP2pOptions,
  StartDiscoveryOptions,
  UpdateGroupPresenceOptions,
} from './LanTransport.types';

declare class LanTransportModuleType extends NativeModule<LanTransportEvents> {
  /** Decrypt a committed group-message layer using the Android Keystore-backed init key. */
  openGroupContent(groupId: string, senderIdentityId: string, messageId: string, generationId: string, sequence: number, wire: string): Promise<{ status: 'opened' | 'missing' | 'generation_mismatch'; plaintext?: string }>;
  /** Returns false when Wi-Fi multicast is currently unavailable (e.g. cellular). */
  configurePlazas(ids: string[], ownerIdentityId?: string, sessionGeneration?: number): Promise<boolean>;
  syncPlazasFromLocalState(sessionGeneration?: number): Promise<{ ownerIdentityId: string | null; enabled: boolean; configured: boolean }>;
  getPlazaSessionState?(): Promise<{ ownerIdentityId: string | null; enabled: boolean; configured: boolean }>;
  nativePlazaSessionOwnsFileCleanup?(): boolean;
  setPlazaUdpEnabled(enabled: boolean, sessionGeneration?: number): Promise<{ ownerIdentityId: string | null; enabled: boolean; configured: boolean }>;
  stopPlazas(ownerIdentityId?: string, sessionGeneration?: number): Promise<void>;
  /** Replace anonymous public Plaza advertisement metadata owned by native UDP. */
  setPlazaAdverts?(raw: string): Promise<void>;
  /** Snapshot of native, expiring public plaza advertisements. */
  getPlazaDirectory(): Promise<string>;
  /** Pull, hash-check and stage all Android migration attachments from the native plaintext bundle. */
  pullMigrationMediaFromNativeFile?(fileUri: string, sessionId: string, host: string, quicPort: number, peerIdentityId: string, quicCertFp: string): Promise<string>;
  removePlazaFiles(uris: string[]): Promise<void>;
  prunePlazaFiles(uris: string[]): Promise<void>;
  /** Prune stale Android Plaza receive files using retained URIs read natively from SQLite. */
  prunePlazaFilesFromLocalState?(): Promise<void>;
  preparePlazaFile(uri: string): Promise<{ uri: string; size: number; hash: string; width: number; height: number }>;
  sendPlazaPacket(json: string, uri: string | null): Promise<void>;
  isAvailable(): boolean;
  /** Native source of truth for the active Android LAN discovery lifecycle. */
  isDiscoveryRunning?(): boolean;
  /** Evaluate Android group channel reachability from native LAN/discovery state. */
  isGroupChannelOnline?(groupType: string, boundLanHint: string | null): Promise<boolean>;
  /** Read the primary Wi-Fi BSSID/subnet binding in one native operation. */
  getLanBoundHint?(): Promise<string | null>;
  /** Compare a LAN-bound group hint natively without exposing the local Wi-Fi fingerprint to JS. */
  isLanBoundHintCompatible?(boundLanHint: string | null): Promise<boolean>;
  /** Current Android peer/group projection from the native discovery owner. */
  getDiscoverySnapshot?(ownerIdentityId: string): string;
  recordPeerTraffic?(identityId: string, timestamp: number): void;
  notePeerLive?(identityId: string, timestamp: number): void;
  markPeerDead?(identityId: string, until: number): void;
  clearPeerDead?(identityId: string): void;
  isPeerDead?(identityId: string, now: number): boolean;
  isPeerRecentlyLive?(identityId: string, now: number, discoveryWindowMs: number, inboundWindowMs: number): boolean;
  isPeerOrPublicKeyRecentlyLive?(identityId: string, publicKey: string, now: number, discoveryWindowMs: number, inboundWindowMs: number): boolean;
  /** Select routable, live outbox peers from the native discovery/liveness snapshot. */
  filterLiveOutboxPeers?(candidatesJson: string, now: number, discoveryWindowMs: number, inboundWindowMs: number): string;
  /** Enumerate routable, live Android outbox peers directly from the native snapshot. */
  getLiveOutboxPeers?(now: number, discoveryWindowMs: number, inboundWindowMs: number): string;
  recordGroupHeartbeatSeen?(groupId: string, identityId: string, timestamp: number): void;
  isGroupHeartbeatFresh?(groupId: string, identityId: string, now: number, windowMs: number): boolean;
  clearGroupHeartbeats?(groupId: string): void;
  /** Android Keystore encrypted secret migration/storage APIs. */
  storeIdentitySecret(name: string, value: string): Promise<void>;
  storeIdentitySecrets(entriesJson: string): Promise<void>;
  loadIdentitySecret(name: string): Promise<string | null>;
  /** Check vault presence without returning secret material across the bridge. */
  hasIdentitySecret(name: string): Promise<boolean>;
  loadIdentitySecrets(namesJson: string): Promise<string>;
  deleteIdentitySecret(name: string): Promise<void>;
  deleteIdentityKeyMaterial(identityId: string): Promise<void>;
  signStoredIdentityMessage(identityId: string, message: string): Promise<string>;
  createReceiptAck?(selfIdentityId: string, ciphertext: string, ackType: LanAckPayload['ackType']): Promise<LanAckPayload>;
  /** Build, sign, and send a v3 receipt in one native operation. */
  sendReceiptAck?(selfIdentityId: string, ciphertext: string, ackType: LanAckPayload['ackType'], peerIdentityId: string): Promise<void>;
  prepareP2pDeliveryEnvelope?(options: {
    selfIdentityId: string;
    peerIdentityId: string;
    conversationId: string;
    messageId: string;
    orderId: string;
    messageType: string;
    messageFrom: string;
    senderInstallationId: string;
    createdAt: number;
    ciphertext: string;
    protocolVersion: number;
  }): Promise<LanInboundMessage>;
  signStoredIdentitySecret(name: string, message: string): Promise<string>;
  openStoredIdentityPrekey(identityId: string, ephemeral: string, sealed: string, aad: string): Promise<string>;
  /** Open an authenticated P2P v2 outer envelope using the Android Keystore and native ratchet. */
  openP2pEnvelopeNative?(selfIdentityId: string, peerIdentityId: string, wire: string, aad?: string): Promise<string>;
  createIdentityKeyMaterial(): Promise<{ identityId: string; publicKey: string; encPublicKey: string }>;
  createIdentityEncKeyMaterial(identityId: string): Promise<{ publicKey: string }>;
  createGroupRootMaterial(payload: string): Promise<{ keyHandle: string; publicKey: string; signature: string }>;
  adoptGroupRootKey(keyHandle: string, groupId: string): Promise<void>;
  createGroupGrantKeyPair(groupId: string): Promise<{ publicKey: string }>;
  /** Diagnostic bridge → logcat tag LLCHAT_DIAG (JS console is stripped in release). */
  diagLog(scope: string, message: string): void;
  getLocalEndpoint(): Promise<{
    host: string;
    port: number;
    quicPort?: number;
    quicCertFp?: string;
    quicReady?: boolean;
  } | null>;
  getQuicLocalInfo(): Promise<QuicLocalInfo | null>;
  connectQuicPeer(options: ConnectQuicPeerOptions): Promise<{ connectionId: string }>;
  /** Android pins, dials, and awaits native QUIC identity verification without JS event orchestration. */
  ensureQuicPeerPinned?(options: EnsureQuicPeerPinnedOptions): Promise<void>;
  getWifiBssid(): Promise<string | null>;
  getWifiIpv4(): Promise<string | null>;
  getWifiSsid(): Promise<string | null>;
  startDiscovery(options: StartDiscoveryOptions): Promise<void>;
  /** Android reads the active identity/install tuple from native SQLite. */
  startActiveDiscovery(): Promise<string>;
  stopDiscovery(): Promise<void>;
  updateDiscoveryIdentity(options: {
    nickname?: string;
    publicKey?: string;
    heartbeatTs?: number;
    heartbeatSig?: string;
  }): Promise<void>;
  /** agent.14 §3.3: periodic re-sign only — identity fields unchanged. */
  updateIdentityHeartbeatSignature(options: { ts: number; sig: string }): Promise<void>;
  /** agent.14 §4.4: replace the signed group-hb batch the beacon cycles through. */
  updateGroupPresence(options: UpdateGroupPresenceOptions): Promise<void>;
  /** agent.28: QUIC link targets for heartbeat push. */
  getQuicLinkTargets(): Promise<
    {
      connectionId: string;
      peerIdentityId?: string;
      quicFinger: string;
      host: string;
      quicPort: number;
      verified: boolean;
    }[]
  >;
  /** agent.28: push signed identity/group heartbeats over QUIC. */
  pushQuicLinkHeartbeats(options: {
    peers: {
      peerIdentityId: string;
      identityHb?: Record<string, unknown>;
      groupHbs?: Record<string, unknown>[];
      groupAdv?: Record<string, unknown>;
    }[];
  }): Promise<void>;
  /** Android signs and dispatches heartbeat materials without per-peer JS coordination. */
  prepareAndPushQuicLinkHeartbeats?(raw: string): Promise<void>;
  refreshQuicLinkHeartbeats(): Promise<void>;
  /** agent.27: push signed group_peer_hello over verified QUIC. */
  sendGroupPeerHello(options: {
    peerIdentityId: string;
    payload: Record<string, unknown>;
  }): Promise<void>;
  /** Sign and send a group peer hello inside Android using the Keystore key. */
  sendSignedGroupPeerHello?(options: {
    selfIdentityId: string;
    peerIdentityId: string;
    groupId: string;
    ephemeralPub: string;
  }): Promise<void>;
  /** agent.28: BD retired — no-op kept for call-site compatibility. */
  sendBdBroadcast(options: LanBdBroadcastPayload): Promise<void>;
  /** agent.30: opportunistic Play Integrity config. */
  configurePlayIntegrity(options: {
    cloudProjectNumber?: number;
    decodeUrl?: string;
    rejectOnFail?: boolean;
    allowSoftwareQuicCert?: boolean;
  }): Promise<{ cloudProjectNumber: number; decodeConfigured: boolean }>;
  refreshPlayIntegrity(options?: { nonce?: string }): Promise<{
    state: string;
    reason: string;
    checkedAtMs: number;
    raiseBar: boolean;
    blockLan: boolean;
  }>;
  getPlayIntegrityStatus(): Promise<{
    state: string;
    reason: string;
    checkedAtMs: number;
    raiseBar: boolean;
    blockLan: boolean;
  }>;
  getQuicCertInfo(): Promise<{
    fingerprintSha256: string;
    attested: boolean;
    androidKeyStore: boolean;
    challengeTsMs: number;
    chainLength: number;
    allowSoftwareQuicCert: boolean;
  }>;
  connectPeer(identityId: string, host: string, port: number): Promise<void>;
  disconnectPeer(identityId: string): Promise<void>;
  sendP2pMessage(options: SendP2pOptions): Promise<void>;
  /** Build/sign/encrypt and send a system control envelope without JS crypto hops. */
  sendSystemMessageNative?(raw: string): Promise<void>;
  sendGroupMessage(options: SendGroupOptions): Promise<void>;
  /** Prepare a complete encrypted group-recipient envelope with native ratchet and identity keys. */
  prepareGroupDeliveryEnvelope?(options: {
    selfIdentityId: string;
    peerIdentityId: string;
    groupId: string;
    messageId: string;
    plaintext: string;
    sealedCiphertext?: string | null;
    conversationId?: string | null;
    groupEpoch: number;
    orderId: string;
    messageType: string;
    messageFrom: string;
    senderInstallationId: string;
    createdAt: number;
  }): Promise<{ wire: string; payload: LanInboundMessage }>;
  sendGroupSync(options: SendGroupSyncOptions): Promise<void>;
  sendAck(options: { peerIdentityId: string; payload: LanAckPayload }): Promise<void>;
  announceFile(options: AnnounceFileOptions): Promise<void>;
  removeAnnouncedFile(fileId: string): Promise<void>;
  pullFile(options: PullFileOptions): Promise<{
    localUri: string;
    fileName?: string;
    fileSize?: number;
    fileHash?: string;
  }>;
  pullChatFile(options: PullChatFileOptions): Promise<{
    localUri: string;
    fileName?: string;
    fileSize?: number;
    fileHash?: string;
  }>;
  shareFile(options: {
    uri: string;
    mimeType?: string;
    title?: string;
    fileName?: string;
  }): Promise<void>;
  /** Open an app-owned file with Android's native ACTION_VIEW chooser. */
  openFile(options: {
    uri: string;
    mimeType?: string;
    fileName?: string;
  }): Promise<void>;
  savePublicFile(options: {
    uri: string;
    mimeType?: string;
    fileName?: string;
  }): Promise<{ uri: string; fileName?: string }>;
  getForegroundCapable(): boolean;
  getShellPublicInfo(): Promise<{
    appVer: string;
    packageName?: string;
    versionCode?: number;
    firstInstallTime?: number;
    installerPackage?: string;
    deviceSdkInt?: number;
    targetSdkInt?: number;
    signingCertShort?: string;
    gateway?: string;
    ssid?: string;
    bssidPrefix?: string;
    magicShort: string;
    magicPrev?: string;
    magicNext?: string;
    pinStatus?: string;
    hermesReady?: boolean;
    slot?: number;
    findMoreWithBssid?: boolean;
  }>;
  setShellHermesAnchor(sha256Hex: string): Promise<void>;
  setShellRoomSecret(hex: string): Promise<void>;
  /** Adopt legacy Room state natively and apply its KDF input without returning secret data. */
  ensureRoomStateLoaded(): Promise<void>;
  loadRoomState(legacy: string | null): Promise<string | null>;
  /** UI-safe Room label; Android keeps the passphrase inside the native vault. */
  getRoomPassphrasePrefix(): Promise<string>;
  /** Room metadata without the secret, for Android's RN-owned setup and status UI. */
  getRoomPassphraseSummary(): Promise<string | null>;
  loadDiscoveryPreference(key: string, legacy: string | null): Promise<boolean>;
  discoveryLocationState(request: boolean): Promise<{ granted: boolean; canAskAgain: boolean; services: boolean }>;
  saveDiscoveryPreference(key: string, enabled: boolean): Promise<void>;
  saveRoomState(record: string | null): Promise<void>;
  importRoomPassphraseQr(raw: string): Promise<void>;
  importScannedRoomPassphraseQr(token: string): Promise<boolean>;
  discardScannedRoomPassphraseQr(token: string): void;
  /** Generate a Room secret with Android SecureRandom. */
  generateRoomPassphrase(mode: 'pin6' | 'phrase', wordCount?: number): Promise<string>;
  setFindMoreWithBssid(enabled: boolean): Promise<void>;
  getFindMoreWithBssid(): boolean;
  refreshShellNetworkMaterial(): Promise<void>;
  sealShell(payload: string): Promise<string>;
  openShell(wire: string): Promise<{
    ok: boolean;
    envelope?: string;
    code?: string;
  }>;
}

let nativeModule: LanTransportModuleType | null = null;

if (Platform.OS === 'android') {
  // Android owns LAN state natively; never let a missing module silently
  // switch preferences, discovery, or transport back to a JS implementation.
  nativeModule = requireNativeModule<LanTransportModuleType>('LanTransport');
} else {
  try {
    nativeModule = requireNativeModule<LanTransportModuleType>('LanTransport');
  } catch {
    nativeModule = null;
  }
}

export default nativeModule;
