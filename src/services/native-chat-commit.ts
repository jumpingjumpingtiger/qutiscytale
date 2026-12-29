import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';
import type { SQLiteDatabase } from 'expo-sqlite';
import type { ChatFileDescriptor, ChatReplyRef, Contact, FileTransfer, Message } from '@/types/models';

type ChatThreadNativeModule = {
  sendChatAttachmentFromNative: (raw: string) => Promise<string>;
  createOutgoingChatFileDraft: (raw: string) => Promise<string>;
  finalizeOutgoingChatFileDraft: (raw: string) => Promise<string>;
  buildOutgoingChatFileDescriptor: (raw: string) => Promise<string>;
  persistOutgoingChatFileDraft: (raw: string) => Promise<void>;
  recoverInterruptedOutgoingChatFileDrafts: () => Promise<void>;
  failOutgoingChatFileDraft: (messageId: string, fileId: string) => Promise<void>;
  updateChatFileProgress: (fileId: string, bytes: number, total: number) => Promise<void>;
  updateChatFileProgressBatch: (raw: string) => Promise<void>;
  completeOutgoingChatFileTransfer: (fileId: string, fileSize: number, updatedAt: number) => Promise<void>;
  persistOutgoingP2pText: (raw: string) => Promise<void>;
  persistOutgoingGroupText: (raw: string) => Promise<void>;
  persistOutgoingP2pFile: (raw: string) => Promise<void>;
  persistOutgoingGroupFile: (raw: string) => Promise<void>;
  reserveDeliveryAttempt: (messageId: string, recipient: string, expectedAttempt: number, now: number) => Promise<string | null>;
  reserveDueDeliveryBatch: (senderIdentityId: string, recipient: string, now: number, limit: number) => Promise<string | null>;
  reserveDueDeliveryBatches: (senderIdentityId: string, recipientsJson: string, now: number, perPeerLimit: number, globalLimit: number) => Promise<string | null>;
  enqueueLegacyP2pDeliveries: (senderIdentityId: string, limit: number) => Promise<number>;
  reserveFileCompletionProbes: (recipientIdentityId: string, now: number, limit: number) => Promise<string | null>;
  reserveFileCompletionProbesForPeers: (recipientsJson: string, now: number, limit: number) => Promise<string | null>;
  expireStaleDeliveries: (textCutoff: number, fileCutoff: number) => Promise<void>;
  demoteStuckSentDeliveriesForPeers: (recipientsJson: string, cutoff: number, limit: number) => Promise<number>;
  flushNativeOutbox: (selfIdentityId: string, installationId: string, now: number, discoveryWindowMs: number, inboundWindowMs: number, perPeerLimit: number, globalLimit: number) => Promise<string>;
  flushNativeChatOutboxNow: () => Promise<number>;
  sendP2pMessageAndCommit: (raw: string) => Promise<string | null>;
  sendAckRequestNative: (selfIdentityId: string, selfInstallationId: string, peerIdentityId: string, host: string, port: number, targetMessageId: string) => Promise<void>;
  sendAckRequestsNative: (selfIdentityId: string, selfInstallationId: string, peerIdentityId: string, host: string, port: number, targetMessageIdsJson: string) => Promise<void>;
  sendReservedDeliveryBatch: (raw: string) => Promise<string>;
  sendP2pTextFromNativeSession: (conversationId: string, plaintext: string, replyToJson: string | null) => Promise<string | null>;
  sealP2pFileDescriptorFromNativeSession: (conversationId: string, messageId: string, orderId: string, createdAt: number, plaintext: string) => Promise<string | null>;
  sendGroupTextFromNativeSession: (conversationId: string, plaintext: string, replyToJson: string | null) => Promise<string | null>;
  dispatchGroupFileFromNativeSession: (messageId: string) => Promise<boolean>;
  dispatchP2pFileFromNativeSession: (messageId: string) => Promise<boolean>;
  getP2pSendTarget: (ownerId: string, peerId: string) => Promise<string>;
  failDeliveryPermanently: (messageId: string, recipient: string, clearReason: boolean) => Promise<void>;
  verifyAndCommitIncomingChatFile: (raw: string) => Promise<string | null>;
  sendStoredMessageReceipt: (selfIdentityId: string, messageId: string, peerIdentityId: string, ackType: string) => Promise<void>;
};

/** Create an Android attachment draft from the native active identity and SQLite conversation state. */
export async function createOutgoingChatFileDraftNative(value: {
  conversationId: string;
  sourceUri: string;
  fileName: string;
  mime: string;
  fileSize: number;
  width?: number;
  height?: number;
  replyTo?: ChatReplyRef | null;
}): Promise<{ message: Message; transfer: FileTransfer; preview: string } | null> {
  if (Platform.OS !== 'android') return null;
  return JSON.parse(await nativeChat!.createOutgoingChatFileDraft(JSON.stringify(value))) as {
    message: Message; transfer: FileTransfer; preview: string;
  };
}

/** Finalize an Android attachment from the native copy/hash result in one SQLite transaction. */
export async function finalizeOutgoingChatFileDraftNative(value: {
  fileId: string;
  localUri: string;
  fileSize: number;
  fileHash: string;
  width?: number;
  height?: number;
}): Promise<{ message: Message; transfer: FileTransfer; preview: string; nativeAnnounced?: boolean } | null> {
  if (Platform.OS !== 'android') return null;
  return JSON.parse(await nativeChat!.finalizeOutgoingChatFileDraft(JSON.stringify(value))) as {
    message: Message; transfer: FileTransfer; preview: string; nativeAnnounced?: boolean;
  };
}

export async function persistOutgoingP2pFileNative(value: Record<string, unknown>): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.persistOutgoingP2pFile(JSON.stringify(value));
  return true;
}

/** Persist an Android outgoing file preview immediately without creating a sendable delivery yet. */
export async function persistOutgoingChatFileDraftNative(value: {
  message: Message;
  transfer: FileTransfer;
  preview: string;
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.persistOutgoingChatFileDraft(JSON.stringify(value));
  return true;
}

/** Mark unfinalized Android file drafts failed after process death before app UI opens. */
export async function recoverInterruptedOutgoingChatFileDraftsNative(): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.recoverInterruptedOutgoingChatFileDrafts();
  return true;
}

export async function failOutgoingChatFileDraftNative(messageId: string, fileId: string): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.failOutgoingChatFileDraft(messageId, fileId);
  return true;
}

/** Persist throttled Android transfer progress so the native Chat row can render it from SQLite. */
export async function updateChatFileProgressNative(fileId: string, bytes: number, total: number): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.updateChatFileProgress(fileId, bytes, total);
  return true;
}

/** Persist progress for all active Android pulls with one bridge call and SQLite transaction. */
export async function updateChatFileProgressBatchNative(updates: { fileId: string; bytes: number; total: number }[]): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.updateChatFileProgressBatch(JSON.stringify(updates));
  return true;
}

/** Complete an Android outgoing file transfer row without returning to Expo SQLite. */
export async function completeOutgoingChatFileTransferNative(value: {
  fileId: string;
  fileSize: number;
  updatedAt: number;
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.completeOutgoingChatFileTransfer(value.fileId, value.fileSize, value.updatedAt);
  return true;
}

/** Read the peer contact and owner-scoped block state in one Android SQLite call. */
export async function getP2pSendTargetNative(ownerId: string, peerId: string): Promise<{ contact: Contact | null; blocked: boolean } | null> {
  if (Platform.OS !== 'android') return null;
  return JSON.parse(await nativeChat!.getP2pSendTarget(ownerId, peerId)) as { contact: Contact | null; blocked: boolean };
}

export async function persistOutgoingGroupFileNative(value: Record<string, unknown>): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.persistOutgoingGroupFile(JSON.stringify(value));
  return true;
}

/** Stream-verify an Android chat file and commit its completed transfer row natively. */
export async function verifyAndCommitIncomingChatFileNative(value: {
  fileId: string;
  messageId: string;
  selfIdentityId: string;
  peerIdentityId: string;
  localUri: string;
  fileSize: number;
  fileHash?: string;
  updatedAt: number;
}): Promise<{ localUri: string; fileSize: number } | null> {
  if (Platform.OS !== 'android') return null;
  const raw = await nativeChat!.verifyAndCommitIncomingChatFile(JSON.stringify(value));
  return raw ? JSON.parse(raw) as { localUri: string; fileSize: number } : null;
}

/** Let Android read the stored inbound ciphertext and dispatch its receipt without crossing it through RN. */
export async function sendStoredMessageReceiptNative(value: {
  selfIdentityId: string;
  messageId: string;
  peerIdentityId: string;
  ackType: 'descriptor_received' | 'delivered' | 'received';
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.sendStoredMessageReceipt(value.selfIdentityId, value.messageId, value.peerIdentityId, value.ackType);
  return true;
}

export async function failDeliveryPermanentlyNative(messageId: string, recipientIdentityId: string, clearReason = false): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.failDeliveryPermanently(messageId, recipientIdentityId, clearReason);
  return true;
}

const nativeChat = Platform.OS === 'android'
  ? requireNativeModule<ChatThreadNativeModule>('ChatThread')
  : null;

/** Android owns attachment draft, file preparation, finalization and transport dispatch. */
export async function sendChatAttachmentFromNative(value: {
  conversationId: string;
  sourceUri: string;
  fileName: string;
  mime: string;
  fileSize: number;
  width?: number;
  height?: number;
  replyTo?: ChatReplyRef | null;
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.sendChatAttachmentFromNative(JSON.stringify(value));
  return true;
}

/** Build the canonical Android attachment descriptor off the RN business path. */
export async function buildOutgoingChatFileDescriptorNative(value: {
  fileId: string; fileName: string; fileSize: number; fileHash: string; mime: string;
  width?: number; height?: number; replyTo?: ChatReplyRef | null;
}): Promise<{ descriptor: ChatFileDescriptor; preview: string } | null> {
  if (Platform.OS !== 'android') return null;
  const result = JSON.parse(await nativeChat!.buildOutgoingChatFileDescriptor(JSON.stringify(value))) as {
    descriptor: string; preview: string;
  };
  return { descriptor: JSON.parse(result.descriptor) as ChatFileDescriptor, preview: result.preview };
}

export async function persistOutgoingP2pTextNative(value: {
  messageId: string;
  conversationId: string;
  selfIdentityId: string;
  peerIdentityId: string;
  selfInstallationId: string;
  orderId: string;
  plaintext: string;
  ciphertext: string;
  preview: string;
  receiptToken: string;
  createdAt: number;
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.persistOutgoingP2pText(JSON.stringify(value));
  return true;
}

export async function reserveDeliveryAttemptNative(value: {
  messageId: string;
  recipientIdentityId: string;
  expectedAttempt: number;
  now: number;
}): Promise<{ state: 'reserved'; attemptCount: number; lastAttemptAt: number; nextAttemptAt: number; requestAck: boolean } | { state: 'exhausted' | 'stale' } | null> {
  if (Platform.OS !== 'android') return null;
  const result = await nativeChat!.reserveDeliveryAttempt(value.messageId, value.recipientIdentityId, value.expectedAttempt, value.now);
  return result ? JSON.parse(result) as { state: 'reserved'; attemptCount: number; lastAttemptAt: number; nextAttemptAt: number; requestAck: boolean } | { state: 'exhausted' | 'stale' } : { state: 'stale' };
}

export async function reserveDueDeliveryBatchNative(value: {
  senderIdentityId: string;
  recipientIdentityId: string;
  now: number;
  limit: number;
}): Promise<{ message: Record<string, unknown>; delivery: Record<string, unknown>; requestAck: boolean }[] | null> {
  if (Platform.OS !== 'android') return null;
  const raw = await nativeChat!.reserveDueDeliveryBatch(value.senderIdentityId, value.recipientIdentityId, value.now, value.limit);
  return raw ? (JSON.parse(raw) as { message: Record<string, unknown>; delivery: Record<string, unknown>; requestAck: boolean }[]) : [];
}

export async function reserveDueDeliveryBatchesNative(value: {
  senderIdentityId: string;
  recipientIdentityIds: string[];
  now: number;
  perPeerLimit: number;
  globalLimit: number;
}): Promise<Record<string, { message: Record<string, unknown>; delivery: Record<string, unknown>; requestAck: boolean }[]> | null> {
  if (Platform.OS !== 'android') return null;
  const raw = await nativeChat!.reserveDueDeliveryBatches(value.senderIdentityId, JSON.stringify(value.recipientIdentityIds), value.now, value.perPeerLimit, value.globalLimit);
  return raw ? JSON.parse(raw) as Record<string, { message: Record<string, unknown>; delivery: Record<string, unknown>; requestAck: boolean }[]> : {};
}

/** Android atomically converts old pending P2P rows into the delivery queue. */
export async function enqueueLegacyP2pDeliveriesNative(senderIdentityId: string, limit = 200): Promise<number | null> {
  if (Platform.OS !== 'android') return null;
  return nativeChat!.enqueueLegacyP2pDeliveries(senderIdentityId, limit);
}

/** Android atomically claims and defers due file completion probes before network dispatch. */
export async function reserveFileCompletionProbesNative(value: {
  recipientIdentityId: string;
  now: number;
  limit: number;
}): Promise<Record<string, unknown>[] | null> {
  if (Platform.OS !== 'android') return null;
  const raw = await nativeChat!.reserveFileCompletionProbes(value.recipientIdentityId, value.now, value.limit);
  return raw ? JSON.parse(raw) as Record<string, unknown>[] : [];
}

/** Atomically claim Android completion probes for the live peer set in one call. */
export async function reserveFileCompletionProbesForPeersNative(value: {
  recipientIdentityIds: string[];
  now: number;
  limit: number;
}): Promise<Record<string, Record<string, unknown>[]> | null> {
  if (Platform.OS !== 'android') return null;
  const raw = await nativeChat!.reserveFileCompletionProbesForPeers(JSON.stringify(value.recipientIdentityIds), value.now, value.limit);
  return raw ? JSON.parse(raw) as Record<string, Record<string, unknown>[]> : {};
}

/** Expire Android delivery rows and update their message status in one native transaction. */
export async function expireStaleDeliveriesNative(value: { textCutoff: number; fileCutoff: number }): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.expireStaleDeliveries(value.textCutoff, value.fileCutoff);
  return true;
}

/** Android resolves, encrypts, signs, and dispatches an outbox ACK request in native code. */
export async function sendAckRequestNative(value: {
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  host: string;
  port: number;
  targetMessageId: string;
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.sendAckRequestNative(value.selfIdentityId, value.selfInstallationId, value.peerIdentityId, value.host, value.port, value.targetMessageId);
  return true;
}

/** Dispatch a bounded Android file-completion ACK probe batch in one bridge call. */
export async function sendAckRequestsNative(value: {
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  host: string;
  port: number;
  targetMessageIds: string[];
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.sendAckRequestsNative(value.selfIdentityId, value.selfInstallationId, value.peerIdentityId, value.host, value.port, JSON.stringify(value.targetMessageIds.slice(0, 4)));
  return true;
}

/** Demote stale Android deliveries for a live peer set in one native transaction. */
export async function demoteStuckSentDeliveriesForPeersNative(value: {
  recipientIdentityIds: string[];
  cutoff: number;
  limit: number;
}): Promise<number | null> {
  if (Platform.OS !== 'android') return null;
  return nativeChat!.demoteStuckSentDeliveriesForPeers(JSON.stringify(value.recipientIdentityIds), value.cutoff, value.limit);
}

/** Run Android live-peer selection, retry reservation, receipt probes and sends in native code. */
export async function flushNativeOutbox(value: {
  selfIdentityId: string;
  installationId: string;
  now: number;
  discoveryWindowMs: number;
  inboundWindowMs: number;
  perPeerLimit: number;
  globalLimit: number;
}): Promise<{ sentCount: number; eligiblePeerIds: string[] } | null> {
  if (Platform.OS !== 'android') return null;
  return JSON.parse(await nativeChat!.flushNativeOutbox(
    value.selfIdentityId,
    value.installationId,
    value.now,
    value.discoveryWindowMs,
    value.inboundWindowMs,
    value.perPeerLimit,
    value.globalLimit,
  )) as { sentCount: number; eligiblePeerIds: string[] };
}

/** Wake Android's native foreground outbox after discovery/message events. */
export async function flushNativeChatOutboxNow(): Promise<number | null> {
  if (Platform.OS !== 'android') return null;
  return nativeChat!.flushNativeChatOutboxNow();
}

/** Send already-reserved Android delivery rows through native sealing/signing, QUIC, and commit. */
export async function sendReservedDeliveryBatchNative(value: Record<string, unknown>[]): Promise<{
  processedMessageIds: string[];
  sentMessageIds: string[];
  failedPeerIds: string[];
} | null> {
  if (Platform.OS !== 'android') return null;
  return JSON.parse(await nativeChat!.sendReservedDeliveryBatch(JSON.stringify(value))) as {
    processedMessageIds: string[];
    sentMessageIds: string[];
    failedPeerIds: string[];
  };
}

export async function persistOutgoingGroupTextNative(value: {
  messageId: string;
  conversationId: string;
  selfIdentityId: string;
  groupId: string;
  groupEpoch: number;
  selfInstallationId: string;
  orderId: string;
  plaintext: string;
  ciphertext: string;
  preview: string;
  createdAt: number;
  accepted: boolean;
}): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  await nativeChat!.persistOutgoingGroupText(JSON.stringify(value));
  return true;
}

export async function sendP2pMessageAndCommitNative(value: {
  peerIdentityId: string;
  host?: string;
  port?: number;
  payload: Record<string, unknown>;
  messageId: string;
  attemptCount: number;
  commitMode?: 'p2p' | 'group';
}): Promise<string | null | undefined> {
  if (Platform.OS !== 'android') return undefined;
  return nativeChat!.sendP2pMessageAndCommit(JSON.stringify(value));
}

/**
 * Android native-session text command. Import any legacy SecureStore ratchet
 * once before native Kotlin takes over message sealing, commit, and live send.
 */
export async function sendP2pTextFromNativeSession(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  conversationId: string;
  plaintext: string;
  replyTo?: ChatReplyRef | null;
}): Promise<string | null> {
  if (Platform.OS !== 'android') return null;
  const parts = params.conversationId.startsWith('p2p:') ? params.conversationId.slice(4).split(':') : [];
  const peerIdentityId = parts.find((id) => id && id !== params.selfIdentityId);
  if (parts.length !== 2 || !peerIdentityId) return null;
  const target = await getP2pSendTargetNative(params.selfIdentityId, peerIdentityId);
  if (!target || target.blocked || target.contact?.status !== 'accepted') return null;
  if (target.contact.encPublicKey) {
    try {
      const { ensureP2pSession } = await import('@/services/p2p-session');
      await ensureP2pSession({ db: params.db, selfIdentityId: params.selfIdentityId, peerIdentityId });
    } catch {
      // Preserve the established prekey-seal fallback when a legacy/session key
      // cannot be adopted; the existing messaging service still handles it.
      return null;
    }
  }
  return nativeChat!.sendP2pTextFromNativeSession(params.conversationId, params.plaintext, params.replyTo ? JSON.stringify(params.replyTo) : null);
}

/** Seal an Android outgoing P2P file descriptor with the native ratchet/key vault. */
export async function sealP2pFileDescriptorFromNativeSession(params: {
  conversationId: string;
  messageId: string;
  orderId: string;
  createdAt: number;
  plaintext: string;
}): Promise<{ ciphertext: string; protocolVersion: number } | null> {
  if (Platform.OS !== 'android') return null;
  const raw = await nativeChat!.sealP2pFileDescriptorFromNativeSession(
    params.conversationId, params.messageId, params.orderId, params.createdAt, params.plaintext,
  );
  if (!raw) return null;
  const value = JSON.parse(raw) as { ciphertext?: unknown; protocolVersion?: unknown };
  if (typeof value.ciphertext !== 'string' || typeof value.protocolVersion !== 'number') return null;
  return { ciphertext: value.ciphertext, protocolVersion: value.protocolVersion };
}

/** Android native-session group text command; membership, commit and live fan-out stay native. */
export async function sendGroupTextFromNativeSession(params: {
  conversationId: string;
  plaintext: string;
  replyTo?: ChatReplyRef | null;
}): Promise<string | null> {
  if (Platform.OS !== 'android') return null;
  return nativeChat!.sendGroupTextFromNativeSession(params.conversationId, params.plaintext, params.replyTo ? JSON.stringify(params.replyTo) : null);
}

/** Dispatch a committed Android group-file descriptor to live members natively. */
export async function dispatchGroupFileFromNativeSession(messageId: string): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  try {
    return await nativeChat!.dispatchGroupFileFromNativeSession(messageId);
  } catch {
    return false;
  }
}

/** Dispatch a committed Android P2P file descriptor natively when the peer is live. */
export async function dispatchP2pFileFromNativeSession(messageId: string): Promise<boolean> {
  if (Platform.OS !== 'android') return false;
  try {
    return await nativeChat!.dispatchP2pFileFromNativeSession(messageId);
  } catch {
    return false;
  }
}
