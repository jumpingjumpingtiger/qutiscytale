/** Domain models aligned with agent.3.MD product / protocol design. */

import type { GrantChain } from '@/services/grant-chain';

export type IdentityStatus = 'active' | 'archived';

export type ContactStatus =
  | 'discovered'
  | 'requested'
  | 'incoming'
  | 'accepted'
  | 'rejected'
  | 'blocked';

export type GroupType = 'lan_bound' | 'lan_unbound';

export type MessageType = 'text' | 'file' | 'system';

export type DeliveryStatus =
  | 'pending'
  | 'sent'
  | 'delivering'
  | 'delivered'
  | 'rejected'
  | 'paused'
  | 'failed';

export type FileTaskStatus =
  | 'announced'
  | 'downloading'
  | 'completed'
  | 'expired'
  | 'failed';

export interface Identity {
  identityId: string;
  publicKey: string;
  /** X25519 public key for P2P AEAD (agent.14). */
  encPublicKey: string;
  nickname: string;
  /** Local avatar pack id 1..3 (default 1). */
  avatarId: number;
  createdAt: number;
  status: IdentityStatus;
}

export interface AppInstance {
  installationId: string;
  instanceName: string;
  currentLanSessionId: string | null;
  currentIp: string | null;
  appVersion: string;
}

export interface Contact {
  identityId: string;
  publicKey: string;
  /** X25519 public key for P2P AEAD when known. */
  encPublicKey: string;
  nickname: string;
  remark: string | null;
  status: ContactStatus;
  installationId: string | null;
  lastSeenAt: number | null;
  createdAt: number;
  updatedAt: number;
}

export interface Group {
  groupId: string;
  groupName: string;
  groupType: GroupType;
  groupEpoch: number;
  /** Ed25519 public key anchoring the group's grant chain (agent.14 §4.1–4.2). */
  groupRootPublicKey: string;
  boundLanHint: string | null;
  createdAt: number;
  joinedAt: number;
}

export interface GroupMember {
  groupId: string;
  identityId: string;
  /** Personal identity public key (routing / UI). */
  publicKey: string;
  /** Group grant public key — chain holder / leave Sign identity for this group. */
  grantPublicKey: string;
  /** X25519 enc pubkey for pairwise group message crypto (gpeer). */
  encPublicKey?: string;
  nickname: string;
  joinedAt: number;
}

export interface Conversation {
  conversationId: string;
  kind: 'p2p' | 'group';
  peerIdentityId: string | null;
  groupId: string | null;
  updatedAt: number;
  lastMessagePreview: string | null;
  unreadCount: number;
}

export interface Message {
  messageId: string;
  conversationId: string | null;
  groupId: string | null;
  groupEpoch: number | null;
  orderId: string;
  messageType: MessageType;
  messageFrom: string;
  messageTo: string | null;
  senderIdentityId: string;
  senderInstallationId: string;
  plaintext: string | null;
  ciphertext: string | null;
  createdAt: number;
  deliveryStatus: DeliveryStatus;
  isOutgoing: boolean;
  /** Cumulative group recipients whose ACK reached a received/delivered state. */
  receivedCount?: number;
  /** Stable LegendList row key across pending → persisted id swap (UI-only). */
  uiRowKey?: string;
  /**
   * Single JSON layout field (DB `layout_meta`): measured row height + image
   * intrinsic size. Size the list first; fill pixels later (Telegram-style).
   */
  layoutMeta?: import('@/utils/chat-layout-meta').ChatLayoutMeta | null;
}

export type FileTransferStatus =
  | 'descriptor_pending'
  | 'descriptor_sent'
  | 'transferring'
  | 'completed'
  | 'failed';

export type ChatReplyKind = 'text' | 'image' | 'video' | 'file';

/** Snapshot carried inside a reply so the peer can render a quote without a lookup. */
export interface ChatReplyRef {
  messageId: string;
  senderIdentityId: string;
  senderLabel: string;
  preview: string;
  kind: ChatReplyKind;
  /** Original message time. Optional for replies received from older clients. */
  createdAt?: number;
}

export interface ChatFileDescriptor {
  v: 1;
  fileId: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  /** Hash algorithm for new descriptors; absent on legacy descriptors. */
  hashAlg?: 'sha256';
  mime: string;
  /** Intrinsic pixel width (images/video) — set at send; peers size the frame before download. */
  w?: number;
  /** Intrinsic pixel height. */
  h?: number;
  /** Optional explicit multi-selection, carried inside the encrypted descriptor. */
  album?: { id: string; index: number; count: number };
  replyTo?: ChatReplyRef;
}

export interface FileTransfer {
  fileId: string;
  messageId: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  mime: string;
  localUri: string | null;
  bytesTransferred: number;
  status: FileTransferStatus;
  direction: 'outgoing' | 'incoming';
  peerIdentityId: string | null;
  groupId: string | null;
  createdAt: number;
  updatedAt: number;
}

export interface FileAnnouncement {
  fileId: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  expiredAt: number;
  senderIdentityId: string;
  fileTicket: string;
  localUri: string | null;
  conversationId: string | null;
  groupId: string | null;
  status: FileTaskStatus;
  createdAt: number;
  /** Persisted from QR scan for offline-free pull (UI-60). */
  pullHost?: string | null;
  pullPort?: number | null;
  pullQuicPort?: number | null;
  pullQuicCertFp?: string | null;
}

export interface DiscoveredPeer {
  identityId: string;
  publicKey: string;
  nickname: string;
  installationId: string;
  host: string;
  port: number;
  /** UDP endpoint probe's QUIC listener port (public endpoint metadata only). */
  quicPort?: number;
  capabilities: string[];
  discoveredAt: number;
}

export interface DiscoveredGroup {
  groupId: string;
  groupName: string;
  groupType: GroupType;
  groupEpoch: number;
  host: string;
  port: number;
  /** Latest announcer (display / fallback). Any member may receive join requests. */
  hostIdentityId?: string;
  /**
   * Members who announced this group on the LAN. Join picks one at random —
   * not limited to the group creator.
   */
  announcers?: Array<{ identityId: string; host: string; port: number }>;
  discoveredAt: number;
}

export interface IdentityQrPayload {
  kind: 'identity';
  identityId: string;
  publicKey: string;
  /** X25519 public key required to start a fresh encrypted P2P session. */
  encPublicKey?: string;
  nickname: string;
}

/**
 * QR / Share discovery card for a group (plan B).
 * Does **not** grant membership — scanner sends `group_join_request` and waits for Approve.
 */
export interface GroupDiscoverPayload {
  kind: 'group_discover';
  /** Android one-time handle; the raw QR remains in the native scanner store. */
  scanToken?: string;
  groupId: string;
  groupName: string;
  groupType: GroupType;
  groupEpoch: number;
  /** Member to ask (usually the QR issuer). */
  hostIdentityId: string;
  /** LAN listen endpoint for the join request (optional if Discover already sees them). */
  host?: string;
  port?: number;
  boundLanHint?: string | null;
  /** Soft expiry for the QR card (not a capability token). */
  expiredAt: number;
}

/**
 * Certified membership invite — sent only after Approve (or known inviteeGrantPub).
 * Not used for anonymous QR / soft Share anymore.
 */
export interface GroupInvitePayload {
  kind: 'group_invite';
  groupId: string;
  groupName: string;
  groupType: GroupType;
  groupEpoch: number;
  /** Anchors grantChain verification (agent.14 §4.1–4.2). */
  groupRootPublicKey: string;
  /**
   * Signed authorization chain from the group root to (ideally) the invitee.
   * When approving a join request, extended to the applicant's grant pub.
   */
  grantChain: GrantChain;
  joinToken: string;
  expiredAt: number;
  inviterIdentityId: string;
  inviterPublicKey?: string;
  inviterNickname?: string;
  /** Full roster snapshot so joiners seed every member (online + offline). */
  members?: Array<{
    identityId: string;
    publicKey: string;
    grantPublicKey?: string;
    encPublicKey?: string;
    nickname: string;
  }>;
  /** bssid:.. or subnet:.. — required check for lan_bound */
  boundLanHint?: string | null;
}

/** Android scanner projection; the full signed grant chain stays in the native one-time cache. */
export type ScannedGroupInvitePayload = Pick<GroupInvitePayload,
  'kind' | 'groupId' | 'groupName' | 'groupType' | 'expiredAt' | 'inviterIdentityId'
> & { scanToken: string };

export interface FileTicketPayload {
  kind: 'file_ticket';
  fileId: string;
  fileTicket: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  expiredAt: number;
  senderIdentityId: string;
  /** AES-256 content key (hex). Capability + confidentiality for LAN chunks. */
  contentKey?: string;
  /** QUIC dial pins — scanner can pull without Discover online match (UI-60). */
  host?: string;
  port?: number;
  quicPort?: number;
  quicCertFp?: string;
}

export type ScannedFileTicketPayload = Omit<FileTicketPayload, 'contentKey'> & { scanToken: string };

/** Legacy v1 ticket (wrapKey in QR). Prefer v2. */
export interface MigrationQrPayloadV1 {
  kind: 'migration';
  sessionId: string;
  fileId: string;
  fileTicket: string;
  fileName: string;
  fileSize: number;
  fileHash: string;
  expiredAt: number;
  senderIdentityId: string;
  wrapKey: string;
}

/** v2: QR has DH pub + LAN endpoint + QUIC pin + one-shot token — no wrap secret. */
export interface MigrationQrPayloadV2 {
  kind: 'migration';
  v: 2;
  sessionId: string;
  transPubKeyA: string;
  host: string;
  port: number;
  quicPort: number;
  quicCertFp: string;
  token: string;
  tokenExp: number;
  senderIdentityId: string;
}

export type ScannedMigrationQrPayload = {
  kind: 'migration';
  v?: number;
  sessionId?: string;
  senderIdentityId?: string;
  tokenExp?: number;
  scanToken: string;
};

export type MigrationQrPayload = MigrationQrPayloadV1 | MigrationQrPayloadV2;

export interface RoomPassphraseQrPayload {
  v: 1;
  kind: 'room_passphrase';
  mode: 'pin6' | 'phrase';
  secret: string;
  expiresAt: number;
}

export type QrPayload =
  | { kind: 'plaza'; v: 1; plazaId: string; name: string }
  | IdentityQrPayload
  | GroupDiscoverPayload
  | GroupInvitePayload
  | ScannedGroupInvitePayload
  | FileTicketPayload
  | ScannedFileTicketPayload
  | MigrationQrPayload
  | ScannedMigrationQrPayload
  | RoomPassphraseQrPayload
  | (Omit<RoomPassphraseQrPayload, 'secret'> & { scanToken: string });
