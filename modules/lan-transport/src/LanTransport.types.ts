export type LanTransportEvents = {
  /** Android native network change; consumers use it only to refresh projections. */
  onNetworkChanged: (event: { connected: boolean }) => void;
  /** Secret-free Room state changed or its native expiry deadline was reached. */
  onRoomStateChanged: (event: Record<string, never>) => void;
  onPlazaPacket: (event: { json: string; uri: string | null }) => void;
  onPlazaReceiveFailed: (event: { plazaId: string }) => void;
  onPlazaDirectoryChanged: (event: { snapshot: string }) => void;
  /** Native Android Plaza transport state for UI projection only. */
  onPlazaSessionStateChanged: (event: { ownerIdentityId: string | null; enabled: boolean; configured: boolean }) => void;
  onPeerDiscovered: (peer: LanPeerPayload) => void;
  onPeerLost: (payload: { identityId: string }) => void;
  onGroupDiscovered: (group: LanGroupPayload) => void;
  onGroupLost: (payload: { groupId: string }) => void;
  onMessageReceived: (payload: LanInboundMessage) => void;
  onAckReceived: (payload: LanAckPayload) => void;
  onGroupSync: (payload: LanGroupSyncPayload) => void;
  onGroupHeartbeat: (payload: LanGroupHeartbeatPayload) => void;
  /** agent.27 — verified pairwise group message hello (native sig-checked). */
  onGroupPeerHello: (payload: LanGroupPeerHelloPayload) => void;
  onQuicSessionReady: (payload: {
    peerIdentityId: string;
    quicFinger: string;
    connectionId: string;
  }) => void;
  onConnectionStateChanged: (payload: {
    peerIdentityId: string;
    state: 'connecting' | 'connected' | 'disconnected' | 'failed';
  }) => void;
  onFileProgress: (payload: {
    fileId: string;
    bytesTransferred: number;
    totalBytes: number;
  }) => void;
  onMigrationMediaProgress: (payload: { sessionId: string; done: number; total: number }) => void;
  onForegroundStateChanged: (payload: { isForegroundCapable: boolean }) => void;
  /** Native discovery lifecycle is the source of truth; consumers keep only a UI mirror. */
  onDiscoveryStateChanged: (payload: { running: boolean; identityId?: string }) => void;
};

export type LanPeerPayload = {
  identityId: string;
  publicKey: string;
  nickname: string;
  installationId: string;
  host: string;
  port: number;
  capabilities: string[];
  /** agent.27: MsQuic listen port from UDP probe. */
  quicPort?: number;
  /** agent.27: SHA-256 hex of peer ephemeral QUIC cert. */
  quicCertFp?: string;
};

export type LanGroupPayload = {
  groupId: string;
  groupName: string;
  groupType: 'lan_bound' | 'lan_unbound';
  groupEpoch: number;
  host: string;
  port: number;
  /** Announcer identity (UDP gadv / TCP announce). */
  hostIdentityId?: string;
};

export type LanInboundMessage = {
  protocolVersion: number;
  messageId: string;
  conversationId?: string;
  groupId?: string;
  groupEpoch?: number;
  orderId: string;
  messageType: 'text' | 'file' | 'system';
  messageFrom: string;
  messageTo?: string;
  senderIdentityId: string;
  senderInstallationId: string;
  createdAt: number;
  nonce: string;
  ciphertext: string;
  messageDigest: string;
  sendSignature: string;
  /** Native-only ingress result added by the Android transport event emitter. */
  __nativeInbox?: {
    duplicateChecked?: boolean;
    /** Native system-control operation already committed; JS only refreshes projections. */
    nativeControlResult?:
      | { kind: 'ignored' }
      | { kind: 'projection_changed' }
      | { kind: 'group_join_pending'; groupId: string }
      | { kind: 'group_joined'; groupId: string }
      | { kind: 'group_roster_changed'; groupId: string }
      | { kind: 'friend_rejected'; peerIdentityId: string }
      | { kind: 'friend_accepted'; peerIdentityId: string }
      | { kind: 'friend_incoming'; peerIdentityId: string }
      | { kind: 'nickname_updated'; peerIdentityId: string; nickname: string }
      | { kind: 'group_member_nickname_updated'; groupId: string }
      | null;
    senderContext?: {
      authorized: boolean;
      contact: Record<string, unknown> | null;
      senderPublicKey: string;
      signatureInvalid: boolean;
      peerBlocked: boolean;
      groupBlocked: boolean;
    };
    openedInner?: {
      innerType: string;
      body: string;
      messageId: string;
      conversationId?: string;
      groupId?: string;
      groupEpoch?: number;
      generationId?: string;
      groupSeq?: number;
      groupLayerCiphertext?: string;
    };
  };
};

export type LanAckType = 'descriptor_received' | 'delivered' | 'received';

export type LanAckPayload = {
  /** v2 binds every routing/status field into the Ed25519 signature. */
  ackVersion?: 2 | 3;
  ackId?: string;
  targetMessageId?: string;
  /** File metadata receipt is internal; final P2P/group receipts drive UI truth. */
  ackType: LanAckType;
  ackFrom?: string;
  ackTo?: string;
  createdAt?: number;
  /** v3 opaque lookup key; no message or identity metadata is sent. */
  receiptToken?: string;
  ackSignature: string;
};

export type LanGroupSyncMember = {
  identityId: string;
  publicKey: string;
  /** Member's group grant public key when known (agent.13). */
  grantPublicKey?: string;
  /** X25519 enc pubkey for gpeer group message crypto. */
  encPublicKey?: string;
  nickname: string;
};

export type LanGroupSyncPayload = {
  groupId: string;
  groupName: string;
  groupType: 'lan_bound' | 'lan_unbound';
  groupEpoch: number;
  /** Anchors grant-chain verification (agent.14 §4.1–4.2). */
  groupRootPublicKey?: string;
  members: LanGroupSyncMember[];
  reason: 'join' | 'leave' | 'rotate' | 'bootstrap';
  initiatedBy: string;
  leaveIdentityId?: string;
  createdAt: number;
  /** Optional LAN fingerprint for lan_bound groups */
  boundLanHint?: string | null;
};

export type StartDiscoveryOptions = {
  identityId: string;
  publicKey: string;
  nickname: string;
  installationId: string;
  serviceType?: string;
  /**
   * agent.14 §3.3: identity heartbeat pre-signed in JS (identity private key)
   * before discovery even starts native UDP send. See `src/services/lan-heartbeat.ts`.
   */
  heartbeatTs?: number;
  heartbeatSig?: string;
};

/**
 * agent.14 §4.4 — one group's signed presence, cycled through by the native
 * UDP beacon. `identityPub` doubles as the Ed25519 verification key.
 */
export type LanGroupHeartbeatPayload = {
  groupId: string;
  mergleRoot: string;
  viewCode: string;
  committedGenerationId: string;
  identityPub: string;
  ts: number;
  sig: string;
  /** BUG-32: Discover advertise (signed separately as gadv). */
  identityId?: string;
  /** Android ChatThread completed heartbeat-triggered group-view reconciliation natively. */
  nativeReconciled?: boolean;
  groupName?: string;
  groupType?: 'lan_bound' | 'lan_unbound' | string;
  groupEpoch?: number;
  advSig?: string;
};

/** QUIC group_peer_hello — one ephemeral per (from, to, groupId). */
export type LanGroupPeerHelloPayload = {
  groupId: string;
  fromIdentityId: string;
  toIdentityId: string;
  identityPub: string;
  ephemeralPub: string;
  ts: number;
};

export type UpdateGroupPresenceOptions = {
  groups: LanGroupHeartbeatPayload[];
};

/**
 * agent.14 §7.3/§7.6 — one-shot signed BD control broadcast (round1/round2/
 * commit). Native only relays + re-verifies the signature; JS
 * (`src/services/group-crypto.ts` / `protocol-control.ts`) is the source of
 * truth for the exact field set per `kind`, so this stays a loose bag of
 * JSON-serializable fields rather than a rigid per-kind union.
 */
export type LanBdBroadcastPayload = {
  t: 'bd1' | 'bd2' | 'bdc';
  groupId: string;
  rekeyAttemptId: string;
  senderIdentityId: string;
  identityPub: string;
  ts: number;
  sig: string;
  [key: string]: unknown;
};

/** Raw JSON forwarded from the native BD receive path — JS parses `json` and re-verifies. */
export type LanBdPacketPayload = {
  kind: 'bd1' | 'bd2' | 'bdc';
  json: string;
};

export type SendP2pOptions = {
  peerIdentityId: string;
  /** Optional: refresh native peer endpoint before send (survives map misses). */
  host?: string;
  port?: number;
  payload: LanInboundMessage;
};

export type SendGroupOptions = {
  groupId: string;
  payload: LanInboundMessage;
};

export type SendGroupSyncOptions = {
  payload: LanGroupSyncPayload;
};

export type PullChatFileOptions = {
  fileId: string;
  messageId: string;
  peerIdentityId: string;
  destinationUri: string;
  offset?: number;
};

export type AnnounceFileOptions = {
  fileId: string;
  fileTicket: string;
  localUri: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  expiredAt: number;
  /** Hex AES-256 content key; omit for cleartext (migration). */
  contentKey?: string;
};

export type PullFileOptions = {
  fileTicket: string;
  host: string;
  port: number;
  /** Optional on Android: native transport chooses an app-private destination. */
  destinationUri?: string;
  /** Used with fileId when Android allocates the destination natively. */
  suggestedFileName?: string;
  fileId?: string;
  /** Prefer: pull only after STEP3 verified bind for this identity. */
  peerIdentityId?: string;
  /** Pin when peer map is cold (migration QR). */
  quicCertFp?: string;
  /** Required when server meta has contentEnc. */
  contentKey?: string;
};

/** agent.27 — local MsQuic discovery material. */
export type QuicLocalInfo = {
  host: string;
  quicPort: number;
  quicCertFp: string;
  quicReady: boolean;
};

export type ConnectQuicPeerOptions = {
  host: string;
  quicPort: number;
  quicCertFp: string;
  /** When set, bind identityId → connection after dial. */
  identityId?: string;
  force?: boolean;
};

export type EnsureQuicPeerPinnedOptions = {
  identityId: string;
  host: string;
  quicPort: number;
  quicCertFp: string;
  timeoutMs?: number;
};
