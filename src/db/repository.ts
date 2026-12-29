import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import type {
  AppInstance,
  Contact,
  ContactStatus,
  ChatFileDescriptor,
  Conversation,
  FileAnnouncement,
  FileTransfer,
  FileTransferStatus,
  Group,
  GroupMember,
  Identity,
  Message,
} from '@/types/models';
import type { ChatLayoutMeta } from '@/utils/chat-layout-meta';
import { mergeLayoutMeta, parseLayoutMeta, serializeLayoutMeta } from '@/utils/chat-layout-meta';
import { diag, shortId } from '@/utils/diag';

type NativeFileTransferReads = {
  getMigrationMetaSummary?: () => Promise<string>;
  getMigrationBundleSnapshot?: () => Promise<string>;
  createMigrationExportDraft: (sourceInstallationId: string) => Promise<string>;
  createMigrationExportDraftForSession: (sourceInstallationId: string, sessionId: string) => Promise<string>;
  sendMigrationExport: (token: string, optionsJson: string) => Promise<void>;
  discardMigrationExportDraft: (token: string) => Promise<void>;
  getAppProviderDirectorySnapshot?: (expectedIdentityId: string | null) => Promise<string>;
  getAppProviderBootstrapSnapshotV4: (appVersion: string, includeStartupRecovery?: boolean) => Promise<string>;
  getActiveIdentityWithEncKey: () => Promise<string | null>;
  persistInboundChatMessage: (raw: string) => Promise<boolean>;
  persistVerifiedInboundAck: (raw: string) => Promise<boolean>;
  processInboundAck: (raw: string, selfIdentityId: string) => Promise<void>;
  markDeliveryStatus?: (raw: string) => Promise<void>;
  upsertDelivery?: (raw: string) => Promise<void>;
  setDeliverySealedCiphertext?: (raw: string) => Promise<void>;
  persistSealedDelivery?: (raw: string) => Promise<void>;
  deferFileCompletionProbe?: (messageId: string, recipientIdentityId: string) => Promise<void>;
  expireStaleDeliveries?: (textCutoff: number, fileCutoff: number) => Promise<void>;
  getDelivery?: (messageId: string, recipientIdentityId: string) => Promise<string | null>;
  listOpenDeliveries?: (messageId: string | null) => Promise<string>;
  listDueDeliveriesForPeer?: (recipientIdentityId: string, now: number) => Promise<string>;
  listSentAwaitingAckForPeer?: (recipientIdentityId: string, cutoff: number) => Promise<string>;
  listFileCompletionsAwaitingAckForPeer?: (recipientIdentityId: string, now: number) => Promise<string>;
  forceDueDeliveriesForPeer?: (recipientIdentityId: string) => Promise<number>;
  demoteStuckSentDeliveriesForPeer?: (recipientIdentityId: string, cutoff: number, limit: number) => Promise<number>;
  backfillOwnGroupMessagesToMember?: (groupId: string, memberIdentityId: string, limit: number) => Promise<number>;
  backfillOwnGroupMessagesToMembers?: (ownerIdentityId: string, groupId: string, memberIdsJson: string, limit: number) => Promise<number>;
  upsertRelationStub?: (raw: string) => Promise<void>;
  hasRelationStub?: (stubHash: string) => Promise<boolean>;
  deleteRelationStub?: (stubHash: string) => Promise<void>;
  operateRelationStub?: (raw: string) => Promise<string>;
  leaveGroupLocallyV2: (raw: string) => Promise<string>;
  deleteP2pSessionMeta?: (peerIdentityId: string) => Promise<void>;
  clearPeerRelationshipMetadata?: (peerIdentityId: string, actionKinds: string[]) => Promise<void>;
  beginFriendRequest?: (raw: string) => Promise<boolean>;
  beginFriendRequestFromLocalIdentity?: (raw: string) => Promise<boolean>;
  sendFriendRequestFromLocalIdentityAndFlush?: (raw: string) => Promise<boolean>;
  claimPendingLanActions?: (raw: string, now: number, cooldownMs: number) => Promise<string>;
  completePendingLanActions?: (raw: string, now: number) => Promise<void>;
  queueGroupJoinRequest?: (raw: string) => Promise<void>;
  rejectFriendRequest?: (raw: string) => Promise<boolean>;
  acceptFriendRequest?: (raw: string) => Promise<boolean>;
  acceptFriendRequestWithSnapshot?: (raw: string) => Promise<string>;
  deleteContactAndNotifyWithOwnerNative?: (peerIdentityId: string, expectedOwnerIdentityId: string | null) => Promise<string | null>;
  updateMessageStatus?: (messageId: string, status: string) => Promise<void>;
  commitP2pSendSuccess?: (messageId: string, recipientIdentityId: string, attemptCount: number, now: number) => Promise<string>;
  deleteMessage?: (messageId: string) => Promise<void>;
  listIdentities?: () => Promise<string>;
  getIdentity?: (identityId: string) => Promise<string | null>;
  getInboundSenderContext?: (ownerId: string, senderId: string, groupId: string | null, digest: string, signature: string) => Promise<string>;
  listContacts?: () => Promise<string>;
  getContact?: (identityId: string) => Promise<string | null>;
  upsertContact?: (raw: string) => Promise<void>;
  syncDiscoveredPeerMetadata?: (raw: string) => Promise<string>;
  deleteContact?: (identityId: string) => Promise<void>;
  demoteContactToStranger?: (identityId: string) => Promise<void>;
  listGroupsForIdentity?: (identityId: string) => Promise<string>;
  listGroups?: () => Promise<string>;
  getGroup?: (groupId: string) => Promise<string | null>;
  listGroupMembers?: (groupId: string) => Promise<string>;
  getGroupMemberPublicKey?: (groupId: string, identityId: string) => Promise<string | null>;
  getGroupMemberGrantPublicKey?: (groupId: string, identityId: string) => Promise<string | null>;
  setGroupMemberGrantPublicKey?: (groupId: string, identityId: string, grantPublicKey: string) => Promise<void>;
  listGroupViewRecords?: (groupId: string) => Promise<string>;
  listSharedGroupIds?: (identityId: string, peerIdentityId: string) => Promise<string>;
  listGroupPeerIdentityIds?: (groupId: string, identityId: string) => Promise<string>;
  hasGroupMember?: (groupId: string, identityId: string) => Promise<boolean>;
  mergeSyncedGroupMembers?: (raw: string) => Promise<string>;
  applyGroupSync?: (raw: string) => Promise<string>;
  broadcastGroupSyncFromDatabase?: (ownerIdentityId: string, groupId: string, reason: string, leaveIdentityId: string | null) => Promise<void>;
  listGroupJoinRequests?: (groupId: string) => Promise<string>;
  upsertGroupJoinRequest?: (raw: string) => Promise<void>;
  deleteGroupJoinRequest?: (groupId: string, requesterIdentityId: string) => Promise<void>;
  upsertGroup?: (raw: string) => Promise<void>;
  commitJoinedGroupSnapshot?: (raw: string) => Promise<void>;
  joinGroupFromInviteNative: (raw: string) => Promise<string>;
  completeJoinedGroupInviteNative?: (raw: string) => Promise<void>;
  upsertGroupMember?: (raw: string) => Promise<void>;
  insertGroupMemberIfMissing?: (raw: string) => Promise<void>;
  setGroupMemberNickname?: (groupId: string, identityId: string, nickname: string) => Promise<void>;
  setDefaultGroupMemberNicknames?: (identityId: string, nickname: string) => Promise<void>;
  refreshGroupMemberPeerMetadata?: (identityId: string, nickname: string | null, stubNickname: string, publicKey: string | null) => Promise<void>;
  reconcileGroupMembersForPeer?: (identityId: string, nickname: string | null, stubNickname: string, publicKey: string | null) => Promise<boolean>;
  deleteGroupMember?: (groupId: string, identityId: string) => Promise<void>;
  replaceGroupMembers?: (raw: string) => Promise<void>;
  deleteGroup?: (groupId: string) => Promise<void>;
  listOpenPendingLanActions?: () => Promise<string>;
  listFlushablePendingLanActions?: (now: number, cooldownMs: number, friendTtlMs: number, groupJoinTtlMs: number) => Promise<string>;
  claimRoutablePendingLanActions?: (raw: string) => Promise<string>;
  getPendingLanActionCreatedAt?: (kind: string, targetId: string, group: boolean, newest: boolean) => Promise<number | null>;
  hasAnyGroupJoinRequest?: (groupId: string) => Promise<boolean>;
  expirePendingGroupJoinRequests?: (groupId: string) => Promise<void>;
  deletePendingGroupJoinRequestsExcept?: (groupId: string, actionId: string) => Promise<void>;
  ackPendingGroupJoinRequests?: (groupId: string, now: number) => Promise<void>;
  upsertPendingLanAction?: (raw: string) => Promise<void>;
  completePendingLanAction?: (id: string, now: number, acknowledge: boolean) => Promise<void>;
  claimPendingLanAction?: (id: string, expectedLastAttemptAt: number | null, now: number, cooldownMs: number) => Promise<boolean>;
  ackPendingLanAction?: (id: string, now: number) => Promise<void>;
  ackPendingLanByKindPeer?: (kind: string, peerIdentityId: string, now: number) => Promise<void>;
  listConversations?: () => Promise<string>;
  getConversation?: (id: string) => Promise<string | null>;
  getMessage?: (id: string) => Promise<string | null>;
  getInboundDuplicateState?: (id: string) => Promise<string | null>;
  recoverDuplicateInboundMessage?: (ownerId: string, messageId: string, senderId: string, messageType: string) => Promise<'handled' | 'missing'>;
  respondToInboundAckProbe?: (ownerId: string, messageId: string, senderId: string) => Promise<boolean>;
  processIncomingFriendRequestNative?: (raw: string) => Promise<string | null>;
  processInboundFriendAcceptNative?: (raw: string) => Promise<string | null>;
  processInboundFriendRejectNative?: (raw: string) => Promise<boolean>;
  processInboundNicknameUpdateNative?: (raw: string) => Promise<boolean>;
  processInboundGroupJoinPendingNative?: (raw: string) => Promise<string>;
  evaluateInboundGroupInviteNative?: (raw: string) => Promise<string | null>;
  processInboundGroupInviteNative?: (raw: string) => Promise<string | null>;
  processInboundGroupJoinResolvedNative?: (raw: string) => Promise<string>;
  processInboundGroupSyncRequestNative?: (raw: string) => Promise<string>;
  processVerifiedFriendDeleteNative?: (raw: string) => Promise<string>;
  insertMessage?: (raw: string) => Promise<void>;
  listPendingOutgoing?: () => Promise<string>;
  listAllMessages?: () => Promise<string>;
  migrationHistoryConflicts?: (messageIds: string, groupIds: string, plazaSubscriptions: string, plazaMessages: string) => Promise<string>;
  listMigrationGroupCryptoMeta?: () => Promise<string>;
  listMigrationGroupViewRecords?: () => Promise<string>;
  listMigrationMessageDeliveries?: () => Promise<string>;
  listMigrationPlazaSubscriptions?: () => Promise<string>;
  listMigrationPlazaMessages?: () => Promise<string>;
  listMigrationPlazaLikes?: () => Promise<string>;
  getMigrationPlazaSnapshot?: () => Promise<string>;
  listMigrationPlazaMediaUris?: () => Promise<string>;
  getMigrationPlazaSummary?: () => Promise<string>;
  importPlazaMigration?: (raw: string) => Promise<void>;
  importGroupCryptoMeta?: (raw: string) => Promise<void>;
  importGroupViewRecord?: (raw: string) => Promise<void>;
  importMessageDelivery?: (raw: string) => Promise<void>;
  importMigrationMessageBatch?: (raw: string) => Promise<void>;
  importMigrationCoreBatch?: (raw: string) => Promise<void>;
  inspectMigrationBundleFromNativeFile?: (fileUri: string) => Promise<string>;
  importMigrationBundleFromNativeFile?: (fileUri: string, localUrisJson: string, sessionId: string) => Promise<string | null>;
  addListener?: (event: string, listener: (payload: { sessionId?: string; done?: number; total?: number }) => void) => { remove: () => void };
  searchMessages?: (query: string, limit: number) => Promise<string>;
  searchConversationMessages?: (conversationId: string, query: string, limit: number, offset: number) => Promise<string>;
  listMessages?: (scope: string, scopeId: string) => Promise<string>;
  listRecentMessages?: (scope: string, scopeId: string, limit: number) => Promise<string>;
  getRecentMessageSyncToken?: (scope: string, scopeId: string, limit: number) => Promise<string>;
  listMessagesBefore?: (scope: string, scopeId: string, beforeOrderId: string, limit: number) => Promise<string>;
  listMessagesAfter?: (scope: string, scopeId: string, afterOrderId: string, limit: number) => Promise<string>;
  upsertConversation?: (raw: string) => Promise<void>;
  clearConversationUnread?: (conversationId: string) => Promise<void>;
  bumpConversationUnread?: (raw: string) => Promise<void>;
  deleteConversation?: (conversationId: string, groupId: string | null) => Promise<void>;
  clearConversationHistory?: (conversationId: string, groupId: string | null) => Promise<void>;
  getDraft?: (key: string) => Promise<string | null>;
  setDraft?: (key: string, body: string, now: number) => Promise<void>;
  clearDraft?: (key: string) => Promise<void>;
  listAllGroupMembers?: () => Promise<string>;
  totalUnreadConversations?: () => Promise<number>;
  ensureAppInstance: (appVersion: string) => Promise<string>;
  mergeMessageLayoutMeta?: (messageId: string, patch: string) => Promise<void>;
  getAppInstance?: () => Promise<string | null>;
  getAppSetting?: (key: string) => Promise<string | null>;
  insertIdentity?: (raw: string) => Promise<void>;
  createAndActivateIdentity?: (raw: string) => Promise<void>;
  createIdentityAndActivateNative: (nickname: string, avatarId: number, createdAt: number) => Promise<string>;
  createInactiveIdentityNative: (nickname: string, avatarId: number, createdAt: number) => Promise<string>;
  createMigrationBootstrapIdentityNative: (nickname: string, avatarId: number, createdAt: number) => Promise<string>;
  activateIdentity: (identityId: string) => Promise<string>;
  updateIdentity?: (identityId: string, field: string, value: string) => Promise<void>;
  updateIdentityProfile: (identityId: string, field: 'nickname' | 'avatar', value: string) => Promise<string>;
  renameIdentityAndGroupMembers?: (identityId: string, nickname: string) => Promise<void>;
  archiveIdentity: (identityId: string) => Promise<string>;
  completeMigrationTakeover: (raw: string) => Promise<void>;
  retireMigratedSource?: (identityIdsJson: string) => Promise<void>;
  setAppSetting?: (key: string, value: string) => Promise<void>;
  setActiveIdentityAsMigrationBootstrap?: () => Promise<string>;
  upsertAppInstance?: (raw: string) => Promise<void>;
  getFileTransfer?: (fileId: string) => Promise<string | null>;
  getFileTransferByMessage?: (messageId: string) => Promise<string | null>;
  listFileTransfers?: () => Promise<string>;
  listPendingFileTransfers?: () => Promise<string>;
  listOutgoingChatFilesToAnnounce?: () => Promise<string>;
  listFileTransfersByMessages?: (ids: string) => Promise<string>;
  upsertFileTransfer?: (raw: string) => Promise<void>;
  listFileAnnouncements?: () => Promise<string>;
  upsertFileAnnouncement?: (raw: string) => Promise<void>;
  rememberRemoteFileTicket?: (raw: string) => Promise<void>;
  deleteFileAnnouncement?: (fileId: string) => Promise<void>;
};
const nativeFileTransferReads = Platform.OS === 'android'
  ? requireNativeModule<NativeFileTransferReads>('ChatThread')
  : null;

function mapIdentity(row: Record<string, unknown>): Identity {
  const rawAvatar = row.avatar_id;
  const avatarId =
    typeof rawAvatar === 'number'
      ? rawAvatar
      : typeof rawAvatar === 'string'
        ? Number(rawAvatar)
        : 1;
  return {
    identityId: row.identity_id as string,
    publicKey: row.public_key as string,
    encPublicKey: (row.enc_public_key as string | undefined) ?? '',
    nickname: row.nickname as string,
    avatarId: avatarId === 2 || avatarId === 3 ? avatarId : 1,
    createdAt: row.created_at as number,
    status: row.status as Identity['status'],
  };
}

function mapContact(row: Record<string, unknown>): Contact {
  return {
    identityId: row.identity_id as string,
    publicKey: row.public_key as string,
    encPublicKey: (row.enc_public_key as string | undefined) ?? '',
    nickname: row.nickname as string,
    remark: (row.remark as string | null) ?? null,
    status: row.status as ContactStatus,
    installationId: (row.installation_id as string | null) ?? null,
    lastSeenAt: (row.last_seen_at as number | null) ?? null,
    createdAt: row.created_at as number,
    updatedAt: row.updated_at as number,
  };
}

/** Parse one owner-committed contact row emitted by the Android native inbox. */
export function parseNativeContactSnapshot(raw: string): Contact {
  const row = JSON.parse(raw) as Record<string, unknown>;
  return mapContact(row);
}

/** Parse the native discovery commit event into the UI projection shape. */
export function parseDiscoveredPeerMetadataResult(raw: string): {
  contact: Contact;
  rosterReconciliationHandled: boolean;
  rosterReconciled: boolean;
} {
  const result = JSON.parse(raw) as Record<string, unknown>;
  return {
    contact: mapContact(result),
    rosterReconciliationHandled: result.roster_reconciliation_handled === true,
    rosterReconciled: result.roster_reconciled === true,
  };
}

function mapGroup(row: Record<string, unknown>): Group {
  return {
    groupId: row.group_id as string,
    groupName: row.group_name as string,
    groupType: row.group_type as Group['groupType'],
    groupEpoch: row.group_epoch as number,
    groupRootPublicKey: (row.group_root_public_key as string | undefined) ?? '',
    boundLanHint: (row.bound_lan_hint as string | null) ?? null,
    createdAt: row.created_at as number,
    joinedAt: row.joined_at as number,
  };
}

function mapGroupMember(row: Record<string, unknown>): GroupMember {
  return {
    groupId: row.group_id as string,
    identityId: row.identity_id as string,
    publicKey: row.public_key as string,
    grantPublicKey: (row.grant_public_key as string | undefined) ?? '',
    encPublicKey: (row.enc_public_key as string | undefined) ?? '',
    nickname: row.nickname as string,
    joinedAt: row.joined_at as number,
  };
}

function mapConversation(row: Record<string, unknown>): Conversation {
  const kind = (row.kind as Conversation['kind'] | undefined) ?? 'p2p';
  return {
    conversationId: row.conversation_id as string,
    kind,
    peerIdentityId: (row.peer_identity_id as string | null) ?? null,
    groupId: (row.group_id as string | null) ?? null,
    updatedAt: row.updated_at as number,
    lastMessagePreview: (row.last_message_preview as string | null) ?? null,
    unreadCount: row.unread_count as number,
  };
}

/**
 * Columns for chat-window list paints. Omit `ciphertext` — wire blobs are large
 * and only needed for outbox retry (`getMessage` / SELECT * by id).
 */
const MESSAGE_LIST_COLUMNS = `message_id, conversation_id, group_id, group_epoch,
  order_id, message_type, message_from, message_to, sender_identity_id,
  sender_installation_id, plaintext, created_at, delivery_status, is_outgoing, received_count,
  layout_meta`;

export function mapMessage(row: Record<string, unknown>): Message {
  return {
    messageId: row.message_id as string,
    conversationId: (row.conversation_id as string | null) ?? null,
    groupId: (row.group_id as string | null) ?? null,
    groupEpoch: (row.group_epoch as number | null) ?? null,
    orderId: row.order_id as string,
    messageType: row.message_type as Message['messageType'],
    messageFrom: row.message_from as string,
    messageTo: (row.message_to as string | null) ?? null,
    senderIdentityId: row.sender_identity_id as string,
    senderInstallationId: row.sender_installation_id as string,
    plaintext: (row.plaintext as string | null) ?? null,
    ciphertext: (row.ciphertext as string | null) ?? null,
    createdAt: row.created_at as number,
    deliveryStatus: row.delivery_status as Message['deliveryStatus'],
    isOutgoing: Boolean(row.is_outgoing),
    receivedCount: Number(row.received_count) || 0,
    layoutMeta: parseLayoutMeta(
      typeof row.layout_meta === 'string' ? row.layout_meta : null
    ),
  };
}

function mapFileTransfer(row: Record<string, unknown>): FileTransfer {
  return {
    fileId: row.file_id as string,
    messageId: row.message_id as string,
    fileName: row.file_name as string,
    fileSize: row.file_size as number,
    fileHash: row.file_hash as string,
    mime: (row.mime as string) || 'application/octet-stream',
    localUri: (row.local_uri as string | null) ?? null,
    bytesTransferred: (row.bytes_transferred as number) ?? 0,
    status: row.status as FileTransferStatus,
    direction: row.direction as FileTransfer['direction'],
    peerIdentityId: (row.peer_identity_id as string | null) ?? null,
    groupId: (row.group_id as string | null) ?? null,
    createdAt: row.created_at as number,
    updatedAt: row.updated_at as number,
  };
}

function mapFile(row: Record<string, unknown>): FileAnnouncement {
  return {
    fileId: row.file_id as string,
    fileName: row.file_name as string,
    fileSize: row.file_size as number,
    fileHash: row.file_hash as string,
    expiredAt: row.expired_at as number,
    senderIdentityId: row.sender_identity_id as string,
    fileTicket: row.file_ticket as string,
    localUri: (row.local_uri as string | null) ?? null,
    conversationId: (row.conversation_id as string | null) ?? null,
    groupId: (row.group_id as string | null) ?? null,
    status: row.status as FileAnnouncement['status'],
    createdAt: row.created_at as number,
    pullHost: (row.pull_host as string | null | undefined) ?? null,
    pullPort: (row.pull_port as number | null | undefined) ?? null,
    pullQuicPort: (row.pull_quic_port as number | null | undefined) ?? null,
    pullQuicCertFp: (row.pull_quic_cert_fp as string | null | undefined) ?? null,
  };
}

export const repo = {
  async createNativeMigrationExportDraft(sourceInstallationId: string, sessionId: string): Promise<{ token: string; identityIds?: string[] }> {
    if (Platform.OS !== 'android') throw new Error('Native migration export is available only on Android.');
    return JSON.parse(await nativeFileTransferReads!.createMigrationExportDraftForSession(sourceInstallationId, sessionId)) as { token: string };
  },
  async sendNativeMigrationExport(token: string, options: {
    sessionId: string; selfIdentityId: string; peerIdentityId: string;
    host: string; port: number; prefix: string;
  }): Promise<boolean> {
    if (Platform.OS !== 'android') return false;
    await nativeFileTransferReads!.sendMigrationExport(token, JSON.stringify(options));
    return true;
  },
  async discardNativeMigrationExportDraft(token: string): Promise<void> {
    if (Platform.OS === 'android') await nativeFileTransferReads!.discardMigrationExportDraft(token);
  },
  hasNativeInboundMessageCommit(): boolean {
    return Platform.OS === 'android';
  },

  async getAppProviderDirectorySnapshot(expectedIdentityId: string | null): Promise<{
    identities: Identity[]; identityCount?: number; contacts: Contact[]; groups: Group[]; groupMembers: GroupMember[];
  } | null> {
    if (Platform.OS !== 'android' || !nativeFileTransferReads?.getAppProviderDirectorySnapshot) return null;
    const raw = JSON.parse(await nativeFileTransferReads.getAppProviderDirectorySnapshot(expectedIdentityId)) as {
      identities: Record<string, unknown>[]; contacts: Record<string, unknown>[];
      groups: Record<string, unknown>[]; groupMembers: Record<string, unknown>[];
    };
    return {
      identities: raw.identities.map(mapIdentity), contacts: raw.contacts.map(mapContact),
      groups: raw.groups.map(mapGroup), groupMembers: raw.groupMembers.map(mapGroupMember),
    };
  },
  async getAppProviderBootstrapSnapshot(appVersion: string, includeStartupRecovery = true): Promise<{
    activeIdentity: Identity | null; identities: Identity[]; identityCount: number; contacts: Contact[]; groups: Group[]; groupMembers: GroupMember[];
    directoryOmitted?: boolean;
    instance: AppInstance | null;
    activity: { notices: Record<string, unknown>[]; counts: { contacts: number; groups: number }; chatsUnread: number; plazaUnread?: number };
  } | null> {
    if (Platform.OS !== 'android') return null;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread bootstrap storage is unavailable.');
    const raw = JSON.parse(await nativeFileTransferReads.getAppProviderBootstrapSnapshotV4(appVersion, includeStartupRecovery)) as {
      activeIdentity: Record<string, unknown> | null; identities?: Record<string, unknown>[]; identityCount?: number; contacts: Record<string, unknown>[];
      groups: Record<string, unknown>[]; groupMembers: Record<string, unknown>[];
      directoryOmitted?: boolean;
      instance?: Record<string, unknown>;
      activity: { notices: Record<string, unknown>[]; counts: { contacts: number; groups: number }; chatsUnread: number; plazaUnread?: number };
    };
    return {
      activeIdentity: raw.activeIdentity ? mapIdentity(raw.activeIdentity) : null,
      identities: (raw.identities ?? []).map(mapIdentity), identityCount: raw.identityCount ?? raw.identities?.length ?? 0,
      contacts: raw.contacts.map(mapContact),
      groups: raw.groups.map(mapGroup), groupMembers: raw.groupMembers.map(mapGroupMember),
      directoryOmitted: raw.directoryOmitted === true,
      instance: raw.instance ? { installationId: raw.instance.installation_id as string, instanceName: raw.instance.instance_name as string,
        currentLanSessionId: (raw.instance.current_lan_session_id as string | null) ?? null,
        currentIp: (raw.instance.current_ip as string | null) ?? null, appVersion: raw.instance.app_version as string } : null,
      activity: raw.activity,
    };
  },
  async getActiveIdentityWithEncKey(): Promise<Identity | null | undefined> {
    if (Platform.OS !== 'android') return undefined;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread identity storage is unavailable.');
    const raw = await nativeFileTransferReads.getActiveIdentityWithEncKey();
    return raw ? mapIdentity(JSON.parse(raw) as Record<string, unknown>) : null;
  },
  async getInboundSenderContext(db: SQLiteDatabase, params: { ownerId: string; senderId: string; groupId: string | null; digest: string; signature: string }): Promise<string | null> {
    if (Platform.OS !== 'android' || !nativeFileTransferReads?.getInboundSenderContext) return null;
    return nativeFileTransferReads.getInboundSenderContext(params.ownerId, params.senderId, params.groupId, params.digest, params.signature);
  },
  async importMigrationCoreBatch(db: SQLiteDatabase, rows: { identities: Identity[]; contacts: Contact[]; groups: Group[]; groupMembers: GroupMember[]; conversations: Conversation[]; groupCryptoMeta: Array<{ group_id: string; committed_generation_id: string; group_mergle_root: string | null }>; groupViewRecords: Array<{ group_id: string; member_id: string; status: string; grant_chain_digest: string; grant_chain_json: string; leave_tombstone_fp: string | null; event_time: number; signature: string; signer_identity: string }>; files: FileAnnouncement[]; fileTransfers: FileTransfer[] }): Promise<boolean> {
    if (Platform.OS === 'android' && nativeFileTransferReads?.importMigrationCoreBatch) {
      await nativeFileTransferReads.importMigrationCoreBatch(JSON.stringify(rows));
      return true;
    }
    return false;
  },
  async importMigrationBundleFromNativeFile(fileUri: string, localUris: Map<string, string>, sessionId: string, onProgress?: (done: number, total: number) => void): Promise<{ outcome: Record<string, unknown> | null } | null> {
    const nativeImport = nativeFileTransferReads?.importMigrationBundleFromNativeFile;
    if (Platform.OS !== 'android' || typeof nativeImport !== 'function') return null;
    const subscription = nativeFileTransferReads?.addListener?.('onMigrationImportProgress', (event) => {
      if (event.sessionId !== sessionId || typeof event.done !== 'number' || typeof event.total !== 'number') return;
      onProgress?.(event.done, event.total);
    });
    try {
      const raw = await nativeImport(fileUri, JSON.stringify(Object.fromEntries(localUris)), sessionId);
      return { outcome: typeof raw === 'string' && raw.length > 0 ? JSON.parse(raw) as Record<string, unknown> : null };
    } finally {
      subscription?.remove();
    }
  },
  async inspectMigrationBundleFromNativeFile(fileUri: string): Promise<Record<string, unknown> | null> {
    const inspect = nativeFileTransferReads?.inspectMigrationBundleFromNativeFile;
    if (Platform.OS !== 'android' || typeof inspect !== 'function') return null;
    return JSON.parse(await inspect(fileUri)) as Record<string, unknown>;
  },
  async getMigrationMetaSummaryNative(): Promise<{
    identityCount: number;
    contactCount: number;
    groupCount: number;
    messageCount: number;
    attachmentCount: number;
    unavailableAttachmentCount: number;
    nicknameSample: string[];
  } | null> {
    if (typeof nativeFileTransferReads?.getMigrationMetaSummary !== 'function') return null;
    return JSON.parse(await nativeFileTransferReads.getMigrationMetaSummary()) as {
      identityCount: number;
      contactCount: number;
      groupCount: number;
      messageCount: number;
      attachmentCount: number;
      unavailableAttachmentCount: number;
      nicknameSample: string[];
    };
  },

  async getMigrationBundleSnapshot(db: SQLiteDatabase): Promise<{
    identities: Identity[]; contacts: Contact[]; groups: Group[]; groupMembers: GroupMember[];
    conversations: Conversation[]; messages: Message[]; files: FileAnnouncement[]; fileTransfers: FileTransfer[];
    groupCryptoMeta: Array<{ group_id: string; committed_generation_id: string; group_mergle_root: string | null }>;
    groupViewRecords: Array<{ group_id: string; member_id: string; status: string; grant_chain_digest: string; grant_chain_json: string; leave_tombstone_fp: string | null; event_time: number; signature: string; signer_identity: string }>;
    messageDeliveries: Array<{ message_id: string; recipient_identity_id: string; status: string; reason_code: string | null; attempt_count: number; last_attempt_at: number | null; created_at: number }>;
    plazaSubscriptions: Record<string, unknown>[]; plazaMessages: Record<string, unknown>[]; plazaLikes: Record<string, unknown>[];
    plazaMediaUris: Array<{ owner_id: string; plaza_id: string; message_id: string; local_uri: string | null }>;
    secrets: Record<string, string>;
    activeIdentityId: string | null;
  } | null> {
    if (typeof nativeFileTransferReads?.getMigrationBundleSnapshot !== 'function') return null;
    const snapshot = JSON.parse(await nativeFileTransferReads.getMigrationBundleSnapshot()) as Record<string, unknown>;
    const rows = (key: string) => snapshot[key] as Record<string, unknown>[];
    return {
      identities: rows('identities').map(mapIdentity), contacts: rows('contacts').map(mapContact),
      groups: rows('groups').map(mapGroup), groupMembers: rows('groupMembers').map(mapGroupMember),
      conversations: rows('conversations').map(mapConversation), messages: rows('messages').map(mapMessage),
      files: rows('files').map(mapFile), fileTransfers: rows('fileTransfers').map(mapFileTransfer),
      groupCryptoMeta: rows('groupCryptoMeta') as Array<{ group_id: string; committed_generation_id: string; group_mergle_root: string | null }>,
      groupViewRecords: rows('groupViewRecords') as Array<{ group_id: string; member_id: string; status: string; grant_chain_digest: string; grant_chain_json: string; leave_tombstone_fp: string | null; event_time: number; signature: string; signer_identity: string }>,
      messageDeliveries: rows('messageDeliveries') as Array<{ message_id: string; recipient_identity_id: string; status: string; reason_code: string | null; attempt_count: number; last_attempt_at: number | null; created_at: number }>,
      plazaSubscriptions: rows('plazaSubscriptions'), plazaMessages: rows('plazaMessages'), plazaLikes: rows('plazaLikes'),
      plazaMediaUris: rows('plazaMediaUris') as Array<{ owner_id: string; plaza_id: string; message_id: string; local_uri: string | null }>,
      secrets: (snapshot.secrets as Record<string, string> | undefined) ?? {},
      activeIdentityId: (snapshot.activeIdentityId as string | null) ?? null,
    };
  },

  async listIdentities(db: SQLiteDatabase): Promise<Identity[]> {
    if (typeof nativeFileTransferReads?.listIdentities === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listIdentities()) as Record<string, unknown>[]).map(mapIdentity);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM identities WHERE status = 'active' ORDER BY created_at ASC`
    );
    return rows.map(mapIdentity);
  },

  async getIdentity(db: SQLiteDatabase, identityId: string): Promise<Identity | null> {
    if (typeof nativeFileTransferReads?.getIdentity === 'function') {
      const row = await nativeFileTransferReads.getIdentity(identityId);
      return row ? mapIdentity(JSON.parse(row) as Record<string, unknown>) : null;
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM identities WHERE identity_id = ?`,
      identityId
    );
    return row ? mapIdentity(row) : null;
  },

  async insertIdentity(
    db: SQLiteDatabase,
    identity: Identity
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.insertIdentity === 'function') {
      await nativeFileTransferReads.insertIdentity(JSON.stringify(identity));
      return;
    }
    await db.runAsync(
      `INSERT INTO identities (identity_id, public_key, enc_public_key, nickname, avatar_id, created_at, status)
       VALUES (?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(identity_id) DO UPDATE SET
         public_key = excluded.public_key,
         enc_public_key = excluded.enc_public_key,
         nickname = excluded.nickname,
         avatar_id = excluded.avatar_id,
         status = excluded.status`,
      identity.identityId,
      identity.publicKey,
      identity.encPublicKey,
      identity.nickname,
      identity.avatarId === 2 || identity.avatarId === 3 ? identity.avatarId : 1,
      identity.createdAt,
      identity.status
    );
  },

  async createAndActivateIdentity(_db: SQLiteDatabase, identity: Identity): Promise<boolean> {
    if (typeof nativeFileTransferReads?.createAndActivateIdentity !== 'function') return false;
    await nativeFileTransferReads.createAndActivateIdentity(JSON.stringify(identity));
    return true;
  },

  async createIdentityAndActivateNative(nickname: string, avatarId: number, createdAt: number): Promise<{ identity: Identity; previousIdentityId: string | null } | null> {
    if (Platform.OS !== 'android') return null;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread identity storage is unavailable.');
    const result = JSON.parse(await nativeFileTransferReads.createIdentityAndActivateNative(nickname, avatarId, createdAt)) as {
      identity: Identity;
      previousIdentityId: string | null;
    };
    return { identity: result.identity, previousIdentityId: result.previousIdentityId ?? null };
  },

  async createInactiveIdentityNative(nickname: string, avatarId: number, createdAt: number): Promise<Identity> {
    if (!nativeFileTransferReads) throw new Error('Android ChatThread identity storage is unavailable.');
    const result = JSON.parse(await nativeFileTransferReads.createInactiveIdentityNative(nickname, avatarId, createdAt)) as { identity: Identity };
    return result.identity;
  },

  async createMigrationBootstrapIdentityNative(nickname: string, avatarId: number, createdAt: number): Promise<{ identity: Identity; previousIdentityId: string | null } | null> {
    if (Platform.OS !== 'android') return null;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread identity storage is unavailable.');
    const result = JSON.parse(await nativeFileTransferReads.createMigrationBootstrapIdentityNative(nickname, avatarId, createdAt)) as {
      identity: Identity;
      previousIdentityId: string | null;
    };
    return { identity: result.identity, previousIdentityId: result.previousIdentityId ?? null };
  },

  async activateIdentityNative(_db: SQLiteDatabase, identityId: string): Promise<{ previousIdentityId: string | null } | null> {
    if (Platform.OS !== 'android') return null;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread identity storage is unavailable.');
    const result = JSON.parse(await nativeFileTransferReads.activateIdentity(identityId)) as { previousIdentityId: string | null };
    return { previousIdentityId: result.previousIdentityId ?? null };
  },

  async getAppInstance(db: SQLiteDatabase): Promise<AppInstance | null> {
    if (typeof nativeFileTransferReads?.getAppInstance === 'function') {
      const raw = await nativeFileTransferReads.getAppInstance();
      if (!raw) return null;
      const row = JSON.parse(raw) as Record<string, unknown>;
      return { installationId: row.installation_id as string, instanceName: row.instance_name as string,
        currentLanSessionId: (row.current_lan_session_id as string | null) ?? null, currentIp: (row.current_ip as string | null) ?? null,
        appVersion: row.app_version as string };
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM app_instance LIMIT 1`
    );
    if (!row) return null;
    return {
      installationId: row.installation_id as string,
      instanceName: row.instance_name as string,
      currentLanSessionId: (row.current_lan_session_id as string | null) ?? null,
      currentIp: (row.current_ip as string | null) ?? null,
      appVersion: row.app_version as string,
    };
  },

  async ensureAppInstanceNative(appVersion: string): Promise<AppInstance | null> {
    if (Platform.OS !== 'android') return null;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread app-instance storage is unavailable.');
    const row = JSON.parse(await nativeFileTransferReads.ensureAppInstance(appVersion)) as Record<string, unknown>;
    return { installationId: row.installation_id as string, instanceName: row.instance_name as string,
      currentLanSessionId: (row.current_lan_session_id as string | null) ?? null, currentIp: (row.current_ip as string | null) ?? null,
      appVersion: row.app_version as string };
  },

  async upsertAppInstance(db: SQLiteDatabase, instance: AppInstance): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertAppInstance === 'function') {
      await nativeFileTransferReads.upsertAppInstance(JSON.stringify(instance));
      return;
    }
    await db.runAsync(
      `INSERT INTO app_instance
        (installation_id, instance_name, current_lan_session_id, current_ip, app_version)
       VALUES (?, ?, ?, ?, ?)
       ON CONFLICT(installation_id) DO UPDATE SET
         instance_name = excluded.instance_name,
         current_lan_session_id = excluded.current_lan_session_id,
         current_ip = excluded.current_ip,
         app_version = excluded.app_version`,
      instance.installationId,
      instance.instanceName,
      instance.currentLanSessionId,
      instance.currentIp,
      instance.appVersion
    );
  },

  async getSetting(db: SQLiteDatabase | null, key: string): Promise<string | null> {
    if (typeof nativeFileTransferReads?.getAppSetting === 'function') return nativeFileTransferReads.getAppSetting(key);
    if (!db) throw new Error('App settings storage is unavailable.');
    const row = await db.getFirstAsync<{ value: string }>(
      `SELECT value FROM settings WHERE key = ?`,
      key
    );
    return row?.value ?? null;
  },

  async setSetting(db: SQLiteDatabase | null, key: string, value: string): Promise<void> {
    if (typeof nativeFileTransferReads?.setAppSetting === 'function') {
      await nativeFileTransferReads.setAppSetting(key, value);
      return;
    }
    if (!db) throw new Error('App settings storage is unavailable.');
    await db.runAsync(
      `INSERT INTO settings (key, value) VALUES (?, ?)
       ON CONFLICT(key) DO UPDATE SET value = excluded.value`,
      key,
      value
    );
  },

  async setActiveIdentityAsMigrationBootstrap(db: SQLiteDatabase): Promise<string | null> {
    if (typeof nativeFileTransferReads?.setActiveIdentityAsMigrationBootstrap === 'function') {
      return nativeFileTransferReads.setActiveIdentityAsMigrationBootstrap();
    }
    const activeIdentityId = await this.getSetting(db, 'activeIdentityId');
    if (!activeIdentityId) return null;
    await this.setSetting(db, 'migrationBootstrapIdentityId', activeIdentityId);
    return activeIdentityId;
  },

  async listContacts(db: SQLiteDatabase): Promise<Contact[]> {
    if (typeof nativeFileTransferReads?.listContacts === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listContacts()) as Record<string, unknown>[]).map(mapContact);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM contacts ORDER BY updated_at DESC`
    );
    return rows.map(mapContact);
  },

  async getContact(db: SQLiteDatabase, identityId: string): Promise<Contact | null> {
    if (typeof nativeFileTransferReads?.getContact === 'function') {
      const row = await nativeFileTransferReads.getContact(identityId);
      return row ? mapContact(JSON.parse(row) as Record<string, unknown>) : null;
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM contacts WHERE identity_id = ?`,
      identityId
    );
    return row ? mapContact(row) : null;
  },

  async getContactNative(identityId: string): Promise<Contact | null | undefined> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.getContact !== 'function') return undefined;
    const row = await nativeFileTransferReads.getContact(identityId);
    return row ? mapContact(JSON.parse(row) as Record<string, unknown>) : null;
  },

  async upsertContact(db: SQLiteDatabase, contact: Contact): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertContact === 'function') {
      await nativeFileTransferReads.upsertContact(JSON.stringify(contact));
      return;
    }
    await db.runAsync(
      `INSERT INTO contacts
        (identity_id, public_key, enc_public_key, nickname, remark, status, installation_id, last_seen_at, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(identity_id) DO UPDATE SET
         public_key = excluded.public_key,
         enc_public_key = CASE
           WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key
           ELSE contacts.enc_public_key
         END,
         nickname = excluded.nickname,
         remark = excluded.remark,
         status = excluded.status,
         installation_id = excluded.installation_id,
         last_seen_at = excluded.last_seen_at,
         updated_at = excluded.updated_at`,
      contact.identityId,
      contact.publicKey,
      contact.encPublicKey,
      contact.nickname,
      contact.remark,
      contact.status,
      contact.installationId,
      contact.lastSeenAt,
      contact.createdAt,
      contact.updatedAt
    );
  },

  async upsertContactNative(contact: Contact): Promise<boolean> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.upsertContact !== 'function') return false;
    await nativeFileTransferReads.upsertContact(JSON.stringify(contact));
    return true;
  },

  /** Android atomically resolves contact presence metadata and fills known group-roster labels/keys. */
  async syncDiscoveredPeerMetadata(
    db: SQLiteDatabase,
    peer: { identityId: string; publicKey: string; encPublicKey?: string; nickname: string; installationId: string; now: number }
  ): Promise<{ contact: Contact; rosterReconciliationHandled: boolean; rosterReconciled: boolean } | null> {
    if (!nativeFileTransferReads?.syncDiscoveredPeerMetadata) return null;
    return parseDiscoveredPeerMetadataResult(await nativeFileTransferReads.syncDiscoveredPeerMetadata(JSON.stringify(peer)));
  },

  async beginFriendRequestNative(value: {
    peerIdentityId: string;
    actionId: string;
    payloadJson: string;
    createdAt: number;
    contact?: { identityId: string; publicKey: string; encPublicKey?: string; nickname: string; installationId: string };
  }): Promise<boolean | null> {
    if (typeof nativeFileTransferReads?.beginFriendRequest !== 'function') return null;
    return nativeFileTransferReads.beginFriendRequest(JSON.stringify(value));
  },

  async beginFriendRequestFromLocalIdentityNative(value: {
    selfIdentityId: string;
    peerIdentityId: string;
    publicKey?: string;
    encPublicKey?: string;
    nickname?: string;
    installationId?: string;
  }): Promise<boolean | null> {
    if (typeof nativeFileTransferReads?.beginFriendRequestFromLocalIdentity !== 'function') return null;
    return nativeFileTransferReads.beginFriendRequestFromLocalIdentity(JSON.stringify(value));
  },

  async sendFriendRequestFromLocalIdentityAndFlushNative(value: {
    selfIdentityId: string;
    peerIdentityId: string;
    publicKey?: string;
    encPublicKey?: string;
    nickname?: string;
    installationId?: string;
  }): Promise<boolean | null> {
    if (typeof nativeFileTransferReads?.sendFriendRequestFromLocalIdentityAndFlush !== 'function') return null;
    return nativeFileTransferReads.sendFriendRequestFromLocalIdentityAndFlush(JSON.stringify(value));
  },

  async queueGroupJoinRequestNative(value: {
    groupId: string;
    peerIdentityId: string;
    actionId: string;
    payloadJson: string;
    createdAt: number;
  }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.queueGroupJoinRequest !== 'function') return false;
    await nativeFileTransferReads.queueGroupJoinRequest(JSON.stringify(value));
    return true;
  },

  async rejectFriendRequestNative(value: {
    peerIdentityId: string;
    actionId: string;
    payloadJson: string;
    createdAt: number;
  }): Promise<boolean | null> {
    if (typeof nativeFileTransferReads?.rejectFriendRequest !== 'function') return null;
    return nativeFileTransferReads.rejectFriendRequest(JSON.stringify(value));
  },

  async acceptFriendRequestNative(value: {
    peerIdentityId: string;
    selfIdentityId?: string;
    updatedAt: number;
    resetExisting: boolean;
    queueAction?: { actionId: string; payloadJson: string };
  }): Promise<{ ownerIdentityId: string; contact: Contact | null; sessionReset: boolean } | null> {
    if (typeof nativeFileTransferReads?.acceptFriendRequestWithSnapshot !== 'function') return null;
    const raw = await nativeFileTransferReads.acceptFriendRequestWithSnapshot(JSON.stringify(value));
    const result = JSON.parse(raw) as { ownerIdentityId: string; contact: Record<string, unknown> | null; sessionReset: boolean };
    return {
      ownerIdentityId: result.ownerIdentityId,
      contact: result.contact ? mapContact(result.contact) : null,
      sessionReset: result.sessionReset === true,
    };
  },

  hasNativeFriendAcceptDispatch(): boolean {
    return Platform.OS === 'android' && typeof nativeFileTransferReads?.acceptFriendRequestWithSnapshot === 'function';
  },

  async deleteContactAndQueueFriendDeleteNative(
    peerIdentityId: string,
    expectedOwnerIdentityId?: string,
  ): Promise<string | null> {
    if (typeof nativeFileTransferReads?.deleteContactAndNotifyWithOwnerNative !== 'function') return null;
    return nativeFileTransferReads.deleteContactAndNotifyWithOwnerNative(peerIdentityId, expectedOwnerIdentityId ?? null);
  },

  /**
   * BUG-17 (data sovereignty): a `friend_delete` received FROM a peer must not
   * erase our own local chat history with them. Instead of the full
   * `deleteContact` wipe (which is only correct for a *self*-initiated delete),
   * downgrade the relationship to a plain discovered stranger and clear only
   * transport-hygiene state (stale ratchet session + pending actions). Messages
   * and the conversation thread are preserved — they belong to this device.
   */
  async demoteContactToStranger(db: SQLiteDatabase, identityId: string): Promise<void> {
    if (typeof nativeFileTransferReads?.demoteContactToStranger === 'function') {
      await nativeFileTransferReads.demoteContactToStranger(identityId);
      return;
    }
    const existing = await this.getContact(db, identityId);
    if (!existing) return;
    await db.withTransactionAsync(async () => {
      await db.runAsync(
        `UPDATE contacts SET status = 'discovered', updated_at = ? WHERE identity_id = ?`,
        Date.now(),
        identityId
      );
      await db.runAsync(`DELETE FROM p2p_session_meta WHERE peer_identity_id = ?`, identityId);
      await db.runAsync(`DELETE FROM pending_lan_actions WHERE peer_identity_id = ?`, identityId);
    });
  },

  async deleteContact(db: SQLiteDatabase, identityId: string): Promise<void> {
    if (typeof nativeFileTransferReads?.deleteContact === 'function') {
      await nativeFileTransferReads.deleteContact(identityId);
      return;
    }
    await db.withTransactionAsync(async () => {
      const conversations = await db.getAllAsync<{ conversation_id: string }>(
        `SELECT conversation_id FROM conversations
         WHERE kind = 'p2p' AND peer_identity_id = ?`,
        identityId
      );
      for (const { conversation_id: conversationId } of conversations) {
        await db.runAsync(
          `DELETE FROM message_deliveries
           WHERE message_id IN (SELECT message_id FROM messages WHERE conversation_id = ?)`,
          conversationId
        );
        await db.runAsync(
          `DELETE FROM message_acks
           WHERE target_message_id IN (SELECT message_id FROM messages WHERE conversation_id = ?)`,
          conversationId
        );
        await db.runAsync(`DELETE FROM messages WHERE conversation_id = ?`, conversationId);
        await db.runAsync(`DELETE FROM file_announcements WHERE conversation_id = ?`, conversationId);
        await db.runAsync(`DELETE FROM drafts WHERE draft_key = ?`, conversationId);
      }
      // Older builds could delete the conversation row but leave its private
      // messages behind. Remove those orphan rows by participant as well.
      const privateMessageWhere = `group_id IS NULL
        AND (message_from = ? OR message_to = ? OR sender_identity_id = ?)`;
      await db.runAsync(
        `DELETE FROM message_deliveries
         WHERE message_id IN (SELECT message_id FROM messages WHERE ${privateMessageWhere})`,
        identityId,
        identityId,
        identityId
      );
      await db.runAsync(
        `DELETE FROM message_acks
         WHERE target_message_id IN (
           SELECT message_id FROM messages WHERE ${privateMessageWhere}
         )`,
        identityId,
        identityId,
        identityId
      );
      await db.runAsync(
        `DELETE FROM messages WHERE ${privateMessageWhere}`,
        identityId,
        identityId,
        identityId
      );
      await db.runAsync(
        `DELETE FROM file_announcements
         WHERE group_id IS NULL AND sender_identity_id = ?`,
        identityId
      );
      await db.runAsync(`DELETE FROM contacts WHERE identity_id = ?`, identityId);
      await db.runAsync(
        `DELETE FROM conversations WHERE kind = 'p2p' AND peer_identity_id = ?`,
        identityId
      );
      await db.runAsync(`DELETE FROM p2p_session_meta WHERE peer_identity_id = ?`, identityId);
      await db.runAsync(`DELETE FROM pending_lan_actions WHERE peer_identity_id = ?`, identityId);
    });
  },

  async listConversations(db: SQLiteDatabase): Promise<Conversation[]> {
    if (typeof nativeFileTransferReads?.listConversations === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listConversations()) as Record<string, unknown>[]).map(mapConversation);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM conversations ORDER BY updated_at DESC`
    );
    return rows.map(mapConversation);
  },

  /**
   * One-shot backfill for legacy group threads missing a conversations row.
   * Replaces per-group loops on the Chats tab.
   */
  async ensureGroupConversationBackfill(
    db: SQLiteDatabase,
    groups: Array<{ groupId: string; joinedAt: number }>
  ): Promise<void> {
    if (groups.length === 0) return;
    const liveIds = new Set(groups.map((g) => g.groupId));
    const missing = await db.getAllAsync<{ group_id: string; latest: number }>(
      `SELECT m.group_id AS group_id, MAX(m.created_at) AS latest
       FROM messages m
       WHERE m.group_id IS NOT NULL
         AND NOT EXISTS (
           SELECT 1 FROM conversations c
           WHERE c.kind = 'group' AND c.group_id = m.group_id
         )
       GROUP BY m.group_id`
    );
    for (const row of missing) {
      if (!liveIds.has(row.group_id)) continue;
      const group = groups.find((g) => g.groupId === row.group_id);
      if (!group) continue;
      await db.runAsync(
        `INSERT INTO conversations
          (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count)
         VALUES (?, NULL, ?, 'group', ?, NULL, 0)
         ON CONFLICT(conversation_id) DO NOTHING`,
        `group:${row.group_id}`,
        row.group_id,
        row.latest || group.joinedAt
      );
    }
  },

  async sumUnreadMessages(db: SQLiteDatabase): Promise<number> {
    if (typeof nativeFileTransferReads?.totalUnreadConversations === 'function') {
      return nativeFileTransferReads.totalUnreadConversations();
    }
    const row = await db.getFirstAsync<{ total: number | null }>(
      `SELECT COALESCE(SUM(unread_count), 0) AS total FROM conversations`
    );
    return Number(row?.total ?? 0);
  },

  async upsertConversation(db: SQLiteDatabase, conversation: Conversation): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertConversation === 'function') {
      await nativeFileTransferReads.upsertConversation(JSON.stringify(conversation));
      return;
    }
    await db.runAsync(
      `INSERT INTO conversations
        (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count)
       VALUES (?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(conversation_id) DO UPDATE SET
         peer_identity_id = excluded.peer_identity_id,
         group_id = excluded.group_id,
         kind = excluded.kind,
         updated_at = excluded.updated_at,
         last_message_preview = excluded.last_message_preview,
         unread_count = MAX(conversations.unread_count, excluded.unread_count)`,
      conversation.conversationId,
      conversation.peerIdentityId,
      conversation.groupId,
      conversation.kind,
      conversation.updatedAt,
      conversation.lastMessagePreview,
      conversation.unreadCount
    );
  },

  async clearUnread(db: SQLiteDatabase, conversationId: string): Promise<void> {
    if (typeof nativeFileTransferReads?.clearConversationUnread === 'function') {
      await nativeFileTransferReads.clearConversationUnread(conversationId);
      return;
    }
    await db.runAsync(
      `UPDATE conversations SET unread_count = 0 WHERE conversation_id = ?`,
      conversationId
    );
  },

  /** Remove a chat thread locally (messages + draft + conversation row). Does not leave a group. */
  async deleteConversation(
    db: SQLiteDatabase,
    conversationId: string,
    opts?: { groupId?: string | null }
  ): Promise<void> {
    const groupId = opts?.groupId ?? null;
    if (typeof nativeFileTransferReads?.deleteConversation === 'function') {
      await nativeFileTransferReads.deleteConversation(conversationId, groupId);
      return;
    }
    await db.withTransactionAsync(async () => {
      if (groupId) {
        // Group messages are keyed by group_id (listMessagesForGroup), not conversation_id.
        await db.runAsync(
          `DELETE FROM message_deliveries
           WHERE message_id IN (SELECT message_id FROM messages WHERE group_id = ?)`,
          groupId
        );
        await db.runAsync(
          `DELETE FROM message_acks
           WHERE target_message_id IN (SELECT message_id FROM messages WHERE group_id = ?)`,
          groupId
        );
        await db.runAsync(`DELETE FROM messages WHERE group_id = ?`, groupId);
        await db.runAsync(`DELETE FROM file_announcements WHERE group_id = ?`, groupId);
        await db.runAsync(`DELETE FROM drafts WHERE draft_key = ?`, `group:${groupId}`);
        await db.runAsync(`DELETE FROM drafts WHERE draft_key = ?`, conversationId);
        await db.runAsync(`DELETE FROM conversations WHERE group_id = ?`, groupId);
      } else {
        await db.runAsync(
          `DELETE FROM message_deliveries
           WHERE message_id IN (SELECT message_id FROM messages WHERE conversation_id = ?)`,
          conversationId
        );
        await db.runAsync(
          `DELETE FROM message_acks
           WHERE target_message_id IN (SELECT message_id FROM messages WHERE conversation_id = ?)`,
          conversationId
        );
        await db.runAsync(`DELETE FROM messages WHERE conversation_id = ?`, conversationId);
        await db.runAsync(`DELETE FROM file_announcements WHERE conversation_id = ?`, conversationId);
        await db.runAsync(`DELETE FROM drafts WHERE draft_key = ?`, conversationId);
        await db.runAsync(`DELETE FROM conversations WHERE conversation_id = ?`, conversationId);
      }
    });
  },

  /** Clear a thread's local history while keeping its conversation entry available. */
  async clearConversationHistory(
    db: SQLiteDatabase,
    conversationId: string,
    opts?: { groupId?: string | null }
  ): Promise<void> {
    const groupId = opts?.groupId ?? null;
    if (typeof nativeFileTransferReads?.clearConversationHistory === 'function') {
      await nativeFileTransferReads.clearConversationHistory(conversationId, groupId);
      return;
    }
    const scope = groupId ? 'group_id = ?' : 'conversation_id = ?';
    const value = groupId ?? conversationId;
    await db.withTransactionAsync(async () => {
      await db.runAsync(`DELETE FROM message_deliveries WHERE message_id IN (SELECT message_id FROM messages WHERE ${scope})`, value);
      await db.runAsync(`DELETE FROM message_acks WHERE target_message_id IN (SELECT message_id FROM messages WHERE ${scope})`, value);
      await db.runAsync(`DELETE FROM messages WHERE ${scope}`, value);
      await db.runAsync(`DELETE FROM file_announcements WHERE ${scope}`, value);
      await db.runAsync(`UPDATE conversations SET last_message_preview = NULL, unread_count = 0 WHERE conversation_id = ?`, conversationId);
    });
  },

  /**
   * BUG-21: bump a conversation for an INCOMING message with an ATOMIC unread
   * increment. The previous code did read-modify-write (`getConversation` then
   * `upsert` with `prev.unreadCount + 1`); when several messages arrived nearly
   * simultaneously (e.g. offline backfill), concurrent handlers read the same
   * `prev` and each wrote `prev + 1`, losing updates (3 messages → badge 2).
   * A single INSERT ... ON CONFLICT DO UPDATE with `unread_count + 1` is atomic
   * on one SQLite connection, so no increment is ever dropped.
   */
  async bumpConversationUnread(
    db: SQLiteDatabase,
    conversation: {
      conversationId: string;
      kind: Conversation['kind'];
      peerIdentityId: string | null;
      groupId: string | null;
      updatedAt: number;
      lastMessagePreview: string | null;
      incrementUnread?: boolean;
    }
  ): Promise<void> {
    const unreadIncrement = conversation.incrementUnread === false ? 0 : 1;
    if (typeof nativeFileTransferReads?.bumpConversationUnread === 'function') {
      await nativeFileTransferReads.bumpConversationUnread(JSON.stringify({ ...conversation, incrementUnread: unreadIncrement > 0 }));
      return;
    }
    await db.runAsync(
      `INSERT INTO conversations
        (conversation_id, peer_identity_id, group_id, kind, updated_at, last_message_preview, unread_count)
       VALUES (?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(conversation_id) DO UPDATE SET
         peer_identity_id = excluded.peer_identity_id,
         group_id = excluded.group_id,
         kind = excluded.kind,
         updated_at = excluded.updated_at,
         last_message_preview = excluded.last_message_preview,
         unread_count = conversations.unread_count + excluded.unread_count`,
      conversation.conversationId,
      conversation.peerIdentityId,
      conversation.groupId,
      conversation.kind,
      conversation.updatedAt,
      conversation.lastMessagePreview,
      unreadIncrement
    );
  },

  async persistInboundMessage(
    db: SQLiteDatabase,
    message: Message,
    conversation: {
      conversationId: string;
      kind: Conversation['kind'];
      peerIdentityId: string | null;
      groupId: string | null;
      updatedAt: number;
      lastMessagePreview: string | null;
      incrementUnread: boolean;
      inboundFileDescriptor?: ChatFileDescriptor | null;
      inboundGroupMember?: { groupId: string; identityId: string; publicKey: string; nickname: string; joinedAt: number } | null;
    },
    ownerIdentityId?: string,
  ): Promise<boolean> {
    if (Platform.OS === 'android') {
      return nativeFileTransferReads!.persistInboundChatMessage(JSON.stringify({ message, conversation, ownerIdentityId }));
    }
    await this.insertMessage(db, message);
    await this.bumpConversationUnread(db, conversation);
    return true;
  },

  async persistVerifiedInboundAck(params: {
    db: SQLiteDatabase;
    messageId: string;
    selfIdentityId: string;
    recipientIdentityId: string;
    ackId: string;
    ackType: 'descriptor_received' | 'delivered' | 'received';
    ackTo: string;
    deliveryStatus: 'descriptor_received' | 'delivered' | 'received';
    group: boolean;
    createdAt: number;
  }): Promise<boolean | null> {
    if (Platform.OS !== 'android') return null;
    const { db: _db, ...payload } = params;
    return nativeFileTransferReads!.persistVerifiedInboundAck(JSON.stringify(payload));
  },

  async processInboundAckNative(params: {
    ack: import('lan-transport').LanAckPayload;
    selfIdentityId: string;
  }): Promise<boolean | null> {
    if (Platform.OS !== 'android') return null;
    await nativeFileTransferReads!.processInboundAck(JSON.stringify(params.ack), params.selfIdentityId);
    return true;
  },

  async markDeliveryStatus(params: {
    db: SQLiteDatabase;
    messageId: string;
    recipientIdentityId: string;
    status: 'pending' | 'sent' | 'descriptor_received' | 'received' | 'delivered' | 'rejected' | 'paused' | 'failed_give_up_for_now';
    reasonCode?: string | null;
  }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.markDeliveryStatus !== 'function') return false;
    const { db: _db, ...payload } = params;
    await nativeFileTransferReads.markDeliveryStatus(JSON.stringify(payload));
    return true;
  },

  async upsertDelivery(params: { db: SQLiteDatabase; delivery: object }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.upsertDelivery !== 'function') return false;
    await nativeFileTransferReads.upsertDelivery(JSON.stringify(params.delivery));
    return true;
  },

  async setDeliverySealedCiphertext(params: {
    db: SQLiteDatabase;
    messageId: string;
    recipientIdentityId: string;
    sealedCiphertext: string;
    receiptToken: string;
  }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.setDeliverySealedCiphertext !== 'function') return false;
    const { db: _db, ...payload } = params;
    await nativeFileTransferReads.setDeliverySealedCiphertext(JSON.stringify(payload));
    return true;
  },

  async persistSealedDelivery(params: {
    db: SQLiteDatabase;
    messageId: string;
    recipientIdentityId: string;
    sealedCiphertext: string;
    receiptToken: string;
  }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.persistSealedDelivery !== 'function') return false;
    const { db: _db, ...payload } = params;
    await nativeFileTransferReads.persistSealedDelivery(JSON.stringify(payload));
    return true;
  },

  async deferFileCompletionProbe(params: { db: SQLiteDatabase; messageId: string; recipientIdentityId: string }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.deferFileCompletionProbe !== 'function') return false;
    await nativeFileTransferReads.deferFileCompletionProbe(params.messageId, params.recipientIdentityId);
    return true;
  },

  async expireStaleDeliveries(params: { db: SQLiteDatabase; textCutoff: number; fileCutoff: number }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.expireStaleDeliveries !== 'function') return false;
    await nativeFileTransferReads.expireStaleDeliveries(params.textCutoff, params.fileCutoff);
    return true;
  },

  async getDelivery(messageId: string, recipientIdentityId: string): Promise<string | null | undefined> {
    return nativeFileTransferReads?.getDelivery?.(messageId, recipientIdentityId);
  },

  async listOpenDeliveries(messageId?: string): Promise<string | undefined> {
    return nativeFileTransferReads?.listOpenDeliveries?.(messageId ?? null);
  },

  async listDueDeliveriesForPeer(recipientIdentityId: string, now: number): Promise<string | undefined> {
    return nativeFileTransferReads?.listDueDeliveriesForPeer?.(recipientIdentityId, now);
  },

  async listSentAwaitingAckForPeer(recipientIdentityId: string, cutoff: number): Promise<string | undefined> {
    return nativeFileTransferReads?.listSentAwaitingAckForPeer?.(recipientIdentityId, cutoff);
  },

  async listFileCompletionsAwaitingAckForPeer(recipientIdentityId: string, now: number): Promise<string | undefined> {
    return nativeFileTransferReads?.listFileCompletionsAwaitingAckForPeer?.(recipientIdentityId, now);
  },

  async forceDueDeliveriesForPeer(recipientIdentityId: string): Promise<number | null> {
    if (typeof nativeFileTransferReads?.forceDueDeliveriesForPeer !== 'function') return null;
    return nativeFileTransferReads.forceDueDeliveriesForPeer(recipientIdentityId);
  },

  async demoteStuckSentDeliveriesForPeer(recipientIdentityId: string, cutoff: number, limit: number): Promise<number | null> {
    if (typeof nativeFileTransferReads?.demoteStuckSentDeliveriesForPeer !== 'function') return null;
    return nativeFileTransferReads.demoteStuckSentDeliveriesForPeer(recipientIdentityId, cutoff, limit);
  },

  async backfillOwnGroupMessagesToMember(groupId: string, memberIdentityId: string, limit: number): Promise<number | null> {
    if (typeof nativeFileTransferReads?.backfillOwnGroupMessagesToMember !== 'function') return null;
    return nativeFileTransferReads.backfillOwnGroupMessagesToMember(groupId, memberIdentityId, limit);
  },

  async backfillOwnGroupMessagesToMembers(ownerIdentityId: string, groupId: string, memberIdentityIds: string[], limit: number): Promise<number | null> {
    if (typeof nativeFileTransferReads?.backfillOwnGroupMessagesToMembers !== 'function') return null;
    return nativeFileTransferReads.backfillOwnGroupMessagesToMembers(ownerIdentityId, groupId, JSON.stringify(memberIdentityIds), limit);
  },

  async upsertRelationStub(value: { stubHash: string; relationType: 'friend' | 'group'; peerOrGroupId: string; createdAt: number }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.upsertRelationStub !== 'function') return false;
    await nativeFileTransferReads.upsertRelationStub(JSON.stringify(value));
    return true;
  },

  async hasRelationStub(stubHash: string): Promise<boolean | null> {
    if (typeof nativeFileTransferReads?.hasRelationStub !== 'function') return null;
    return nativeFileTransferReads.hasRelationStub(stubHash);
  },

  async deleteRelationStub(stubHash: string): Promise<boolean> {
    if (typeof nativeFileTransferReads?.deleteRelationStub !== 'function') return false;
    await nativeFileTransferReads.deleteRelationStub(stubHash);
    return true;
  },

  async operateRelationStub(input: {
    operation: 'compute' | 'upsert' | 'has' | 'delete';
    ownerIdentityId: string;
    peerOrGroupId: string;
    relationType: 'friend' | 'group';
    createdAt?: number;
  }): Promise<{ hash: string; exists?: boolean; changed?: boolean } | null> {
    if (typeof nativeFileTransferReads?.operateRelationStub !== 'function') return null;
    return JSON.parse(await nativeFileTransferReads.operateRelationStub(JSON.stringify(input))) as {
      hash: string; exists?: boolean; changed?: boolean;
    };
  },

  async deleteP2pSessionMeta(db: SQLiteDatabase, peerIdentityId: string): Promise<boolean> {
    if (typeof nativeFileTransferReads?.deleteP2pSessionMeta === 'function') {
      await nativeFileTransferReads.deleteP2pSessionMeta(peerIdentityId);
      return true;
    }
    await db.runAsync('DELETE FROM p2p_session_meta WHERE peer_identity_id = ?', peerIdentityId);
    return false;
  },

  async clearPeerRelationshipMetadata(db: SQLiteDatabase, peerIdentityId: string, actionKinds: string[]): Promise<boolean> {
    if (typeof nativeFileTransferReads?.clearPeerRelationshipMetadata === 'function') {
      await nativeFileTransferReads.clearPeerRelationshipMetadata(peerIdentityId, actionKinds);
      return true;
    }
    await db.withTransactionAsync(async () => {
      await db.runAsync('DELETE FROM p2p_session_meta WHERE peer_identity_id = ?', peerIdentityId);
      if (actionKinds.length > 0) {
        const marks = actionKinds.map(() => '?').join(', ');
        await db.runAsync(`DELETE FROM pending_lan_actions WHERE peer_identity_id = ? AND kind IN (${marks})`, peerIdentityId, ...actionKinds);
      }
    });
    return false;
  },

  async getConversation(
    db: SQLiteDatabase,
    conversationId: string
  ): Promise<Conversation | null> {
    if (typeof nativeFileTransferReads?.getConversation === 'function') {
      const raw = await nativeFileTransferReads.getConversation(conversationId);
      return raw ? mapConversation(JSON.parse(raw) as Record<string, unknown>) : null;
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM conversations WHERE conversation_id = ?`,
      conversationId
    );
    return row ? mapConversation(row) : null;
  },

  async getMessage(db: SQLiteDatabase, messageId: string): Promise<Message | null> {
    if (typeof nativeFileTransferReads?.getMessage === 'function') {
      const raw = await nativeFileTransferReads.getMessage(messageId);
      return raw ? mapMessage(JSON.parse(raw) as Record<string, unknown>) : null;
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM messages WHERE message_id = ?`,
      messageId
    );
    return row ? mapMessage(row) : null;
  },

  async getMessageNative(messageId: string): Promise<Message | null | undefined> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.getMessage !== 'function') return undefined;
    const raw = await nativeFileTransferReads.getMessage(messageId);
    return raw ? mapMessage(JSON.parse(raw) as Record<string, unknown>) : null;
  },

  async getFileTransferByMessageNative(messageId: string): Promise<FileTransfer | null | undefined> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.getFileTransferByMessage !== 'function') return undefined;
    const raw = await nativeFileTransferReads.getFileTransferByMessage(messageId);
    return raw ? mapFileTransfer(JSON.parse(raw) as Record<string, unknown>) : null;
  },

  async getInboundDuplicateState(db: SQLiteDatabase, messageId: string): Promise<{ message: Message | null; fileTransferStatus: string | null }> {
    if (typeof nativeFileTransferReads?.getInboundDuplicateState === 'function') {
      const raw = await nativeFileTransferReads.getInboundDuplicateState(messageId);
      if (!raw) return { message: null, fileTransferStatus: null };
      const parsed = JSON.parse(raw) as { message?: Record<string, unknown> | null; fileTransferStatus?: string | null };
      return {
        message: parsed.message ? mapMessage(parsed.message) : null,
        fileTransferStatus: parsed.fileTransferStatus ?? null,
      };
    }
    const message = await this.getMessage(db, messageId);
    if (!message) return { message: null, fileTransferStatus: null };
    const transfer = message.messageType === 'file' ? await this.getFileTransferByMessage(db, message.messageId) : null;
    return { message, fileTransferStatus: transfer?.status ?? null };
  },

  async recoverDuplicateInboundMessage(ownerId: string, messageId: string, senderId: string, messageType: string): Promise<'handled' | 'missing' | null> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.recoverDuplicateInboundMessage !== 'function') return null;
    return nativeFileTransferReads.recoverDuplicateInboundMessage(ownerId, messageId, senderId, messageType);
  },

  async respondToInboundAckProbe(ownerId: string, messageId: string, senderId: string): Promise<boolean | null> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.respondToInboundAckProbe !== 'function') return null;
    return nativeFileTransferReads.respondToInboundAckProbe(ownerId, messageId, senderId);
  },

  async processIncomingFriendRequestNative(input: { ownerIdentityId: string; peerIdentityId: string; expectedSenderIdentityId: string; publicKey: string; encPublicKey?: string; nickname: string; installationId?: string; now: number }): Promise<'blocked' | 'accepted' | 'expired' | 'incoming' | null> {
    if (typeof nativeFileTransferReads?.processIncomingFriendRequestNative !== 'function') return null;
    const state = await nativeFileTransferReads.processIncomingFriendRequestNative(JSON.stringify(input));
    return state === 'blocked' || state === 'accepted' || state === 'expired' || state === 'incoming' ? state : null;
  },

  async processInboundFriendAcceptNative(input: { ownerIdentityId: string; peerIdentityId: string; expectedSenderIdentityId: string; publicKey: string; encPublicKey?: string; nickname: string; installationId?: string; now: number }): Promise<'blocked' | 'accepted_changed' | 'accepted_existing' | null> {
    if (typeof nativeFileTransferReads?.processInboundFriendAcceptNative !== 'function') return null;
    const state = await nativeFileTransferReads.processInboundFriendAcceptNative(JSON.stringify(input));
    return state === 'blocked' || state === 'accepted_changed' || state === 'accepted_existing' ? state : null;
  },

  async processInboundFriendRejectNative(input: { ownerIdentityId: string; peerIdentityId: string; expectedSenderIdentityId: string; now: number }): Promise<boolean | null> {
    if (typeof nativeFileTransferReads?.processInboundFriendRejectNative !== 'function') return null;
    return nativeFileTransferReads.processInboundFriendRejectNative(JSON.stringify(input));
  },

  async processInboundNicknameUpdateNative(input: { ownerIdentityId: string; peerIdentityId: string; expectedSenderIdentityId: string; nickname: string; publicKey?: string; groupId?: string; now: number }): Promise<boolean | null> {
    if (typeof nativeFileTransferReads?.processInboundNicknameUpdateNative !== 'function') return null;
    return nativeFileTransferReads.processInboundNicknameUpdateNative(JSON.stringify(input));
  },

  async processInboundGroupJoinPendingNative(input: {
    ownerIdentityId: string; groupId: string; requesterIdentityId: string; publicKey: string;
    encPublicKey: string; grantPublicKey: string; nickname: string; installationId: string;
    createdAt: number; replyHost: string | null; replyPort: number | null;
  }): Promise<'stored' | 'ignored' | null> {
    if (typeof nativeFileTransferReads?.processInboundGroupJoinPendingNative !== 'function') return null;
    const raw = await nativeFileTransferReads.processInboundGroupJoinPendingNative(JSON.stringify(input));
    const result = JSON.parse(raw) as { status?: string };
    return result.status === 'stored' || result.status === 'ignored' ? result.status : null;
  },

  async processInboundGroupJoinResolvedNative(input: {
    ownerIdentityId: string; groupId: string; requesterIdentityId: string;
    decision: 'approved' | 'denied'; now: number;
  }): Promise<{ status: 'processed'; acked: boolean } | null> {
    if (typeof nativeFileTransferReads?.processInboundGroupJoinResolvedNative !== 'function') return null;
    const result = JSON.parse(await nativeFileTransferReads.processInboundGroupJoinResolvedNative(JSON.stringify(input))) as { status?: string; acked?: boolean };
    return result.status === 'processed' ? { status: 'processed', acked: result.acked === true } : null;
  },

  async processInboundGroupSyncRequestNative(input: {
    ownerIdentityId: string; groupId: string; senderIdentityId: string; now: number;
  }): Promise<'sent' | 'ignored' | null> {
    if (typeof nativeFileTransferReads?.processInboundGroupSyncRequestNative !== 'function') return null;
    const result = JSON.parse(await nativeFileTransferReads.processInboundGroupSyncRequestNative(JSON.stringify(input))) as { status?: string };
    return result.status === 'sent' || result.status === 'ignored' ? result.status : null;
  },

  async processVerifiedFriendDeleteNative(input: {
    ownerIdentityId: string; peerIdentityId: string; deletedAt: number;
    publicKey?: string; signature?: string; now: number;
  }): Promise<'applied' | 'applied_session_pending' | 'stale' | 'invalid' | null> {
    if (typeof nativeFileTransferReads?.processVerifiedFriendDeleteNative !== 'function') return null;
    const result = await nativeFileTransferReads.processVerifiedFriendDeleteNative(JSON.stringify(input));
    return result === 'applied' || result === 'applied_session_pending' || result === 'stale' || result === 'invalid' ? result : null;
  },

  async listPendingOutgoing(db: SQLiteDatabase): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listPendingOutgoing === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listPendingOutgoing()) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM messages
       WHERE is_outgoing = 1 AND delivery_status = 'pending' AND COALESCE(ciphertext, '') != ''
       ORDER BY created_at ASC`
    );
    return rows.map(mapMessage);
  },

  async searchMessages(
    db: SQLiteDatabase,
    query: string,
    limit = 80
  ): Promise<Message[]> {
    const term = query.trim();
    if (term.length === 0) return [];
    if (typeof nativeFileTransferReads?.searchMessages === 'function') {
      const rows = JSON.parse(await nativeFileTransferReads.searchMessages(term, limit)) as Record<string, unknown>[];
      return rows.map(mapMessage);
    }
    const pattern = `%${term.replace(/[\\%_]/g, '\\$&')}%`;
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM (
         SELECT *, CASE
           WHEN message_type = 'file' THEN
             CASE WHEN json_valid(plaintext) THEN json_extract(plaintext, '$.fileName') ELSE '' END
           WHEN substr(plaintext, 1, length('qc:chat_reply:')) = 'qc:chat_reply:' THEN
             CASE WHEN json_valid(substr(plaintext, length('qc:chat_reply:') + 1))
               THEN json_extract(substr(plaintext, length('qc:chat_reply:') + 1), '$.text')
               ELSE plaintext END
           ELSE plaintext
         END AS search_text
         FROM messages WHERE message_type IN ('text', 'file')
       ) WHERE search_text LIKE ? ESCAPE '\\'
       ORDER BY created_at DESC LIMIT ?`,
      [pattern, limit]
    );
    return rows.map(mapMessage);
  },

  /** Search visible text/file names in this conversation's entire local history. */
  async searchConversationMessages(
    db: SQLiteDatabase,
    conversationId: string,
    query: string,
    limit = 40,
    offset = 0
  ): Promise<Message[]> {
    const term = query.trim();
    if (!term) return [];
    if (typeof nativeFileTransferReads?.searchConversationMessages === 'function') {
      const rows = JSON.parse(await nativeFileTransferReads.searchConversationMessages(
        conversationId,
        term,
        Math.max(1, Math.min(limit, 101)),
        Math.max(0, offset)
      )) as Record<string, unknown>[];
      return rows.map(mapMessage);
    }
    const conversation = await repo.getConversation(db, conversationId);
    if (!conversation) return [];
    const group = conversation.kind === 'group';
    if (group && !conversation.groupId) return [];
    const scope = group ? 'group_id' : 'conversation_id';
    const scopeId = group ? conversation.groupId! : conversationId;
    const pattern = `%${term.replace(/[\\%_]/g, '\\$&')}%`;
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM (
         SELECT *, CASE
           WHEN message_type = 'file' THEN
             CASE WHEN json_valid(plaintext) THEN json_extract(plaintext, '$.fileName') ELSE '' END
           WHEN substr(plaintext, 1, length('qc:chat_reply:')) = 'qc:chat_reply:' THEN
             CASE WHEN json_valid(substr(plaintext, length('qc:chat_reply:') + 1))
               THEN json_extract(substr(plaintext, length('qc:chat_reply:') + 1), '$.text')
               ELSE plaintext END
           ELSE plaintext
         END AS search_text
         FROM messages WHERE ${scope} = ? AND message_type IN ('text', 'file')
       ) WHERE search_text LIKE ? ESCAPE '\\'
       ORDER BY order_id DESC, message_id DESC LIMIT ? OFFSET ?`,
      [scopeId, pattern, Math.max(1, Math.min(limit, 101)), Math.max(0, offset)]
    );
    return rows.map(mapMessage);
  },

  async updateIdentityNickname(
    db: SQLiteDatabase,
    identityId: string,
    nickname: string
  ): Promise<void> {
    if (nativeFileTransferReads?.renameIdentityAndGroupMembers) {
      await nativeFileTransferReads.renameIdentityAndGroupMembers(identityId, nickname);
      return;
    }
    if (typeof nativeFileTransferReads?.updateIdentity === 'function') {
      await nativeFileTransferReads.updateIdentity(identityId, 'nickname', nickname);
      await db.runAsync(`UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0`, nickname, identityId);
      return;
    }
    await db.runAsync(
      `UPDATE identities SET nickname = ? WHERE identity_id = ?`,
      nickname,
      identityId
    );
    await db.runAsync(`UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0`, nickname, identityId);
  },

  async updateIdentityProfileNative(
    identityId: string,
    field: 'nickname' | 'avatar',
    value: string,
  ): Promise<Identity | null> {
    if (Platform.OS !== 'android') return null;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread identity storage is unavailable.');
    const raw = await nativeFileTransferReads.updateIdentityProfile(identityId, field, value);
    return raw ? mapIdentity(JSON.parse(raw) as Record<string, unknown>) : null;
  },

  async updateIdentityAvatar(
    db: SQLiteDatabase,
    identityId: string,
    avatarId: number
  ): Promise<void> {
    const id = avatarId === 2 || avatarId === 3 ? avatarId : 1;
    if (typeof nativeFileTransferReads?.updateIdentity === 'function') {
      await nativeFileTransferReads.updateIdentity(identityId, 'avatar', String(id));
      return;
    }
    await db.runAsync(
      `UPDATE identities SET avatar_id = ? WHERE identity_id = ?`,
      id,
      identityId
    );
  },

  async setIdentityStatus(
    db: SQLiteDatabase,
    identityId: string,
    status: Identity['status']
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.updateIdentity === 'function') {
      await nativeFileTransferReads.updateIdentity(identityId, 'status', status);
      return;
    }
    await db.runAsync(
      `UPDATE identities SET status = ? WHERE identity_id = ?`,
      status,
      identityId
    );
  },

  async archiveIdentity(_db: SQLiteDatabase, identityId: string): Promise<string | null> {
    if (Platform.OS !== 'android') return null;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread identity storage is unavailable.');
    return nativeFileTransferReads.archiveIdentity(identityId);
  },

  async completeMigrationTakeoverNative(params: { targetIdentityId: string; bootstrapIdentityId?: string | null; importedIdentityIds: string[] }): Promise<boolean> {
    if (Platform.OS !== 'android') return false;
    if (!nativeFileTransferReads) throw new Error('Android ChatThread migration storage is unavailable.');
    await nativeFileTransferReads.completeMigrationTakeover(JSON.stringify(params));
    return true;
  },

  async retireMigratedSourceNative(_db: SQLiteDatabase, exportedIdentityIds: string[]): Promise<boolean> {
    if (typeof nativeFileTransferReads?.retireMigratedSource !== 'function') return false;
    await nativeFileTransferReads.retireMigratedSource(JSON.stringify(exportedIdentityIds));
    return true;
  },

  async listMessagesForConversation(
    db: SQLiteDatabase,
    conversationId: string
  ): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listMessages === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listMessages('conversation_id', conversationId)) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE conversation_id = ? ORDER BY order_id ASC`,
      conversationId
    );
    return rows.map(mapMessage);
  },

  async listRecentMessagesForConversation(
    db: SQLiteDatabase,
    conversationId: string,
    limit: number
  ): Promise<Message[]> {
    const t0 = Date.now();
    if (typeof nativeFileTransferReads?.listRecentMessages === 'function') {
      const mapped = (JSON.parse(await nativeFileTransferReads.listRecentMessages('conversation_id', conversationId, limit)) as Record<string, unknown>[]).map(mapMessage);
      diag('db/messages', 'recent-p2p', { ms: Date.now() - t0, n: mapped.length, limit, conv: shortId(conversationId) });
      return mapped;
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE conversation_id = ? ORDER BY order_id DESC LIMIT ?`,
      [conversationId, limit]
    );
    const mapped = rows.map(mapMessage).reverse();
    diag('db/messages', 'recent-p2p', {
      ms: Date.now() - t0,
      n: mapped.length,
      limit,
      conv: shortId(conversationId),
    });
    return mapped;
  },

  /**
   * Small per-thread freshness probe for an open chat. `inboxRevision` is
   * app-wide (ACKs, file progress and other conversations also bump it), so
   * callers use this before scheduling the much heavier message-window read.
   */
  async getRecentMessageSyncTokenForConversation(
    db: SQLiteDatabase,
    conversationId: string,
    limit: number
  ): Promise<string> {
    if (typeof nativeFileTransferReads?.getRecentMessageSyncToken === 'function') {
      return nativeFileTransferReads.getRecentMessageSyncToken('conversation_id', conversationId, limit);
    }
    const rows = await db.getAllAsync<{
      message_id: string;
      order_id: string;
      delivery_status: string;
      received_count: number | null;
    }>(
      `SELECT message_id, order_id, delivery_status, received_count
       FROM messages WHERE conversation_id = ?
       ORDER BY order_id DESC LIMIT ?`,
      [conversationId, limit]
    );
    return rows
      .map((row) => `${row.message_id}:${row.order_id}:${row.delivery_status}:${row.received_count ?? 0}`)
      .join('|');
  },

  /**
   * Telegram-style pagination: fetch the page of messages immediately
   * BEFORE `beforeOrderId`, newest-first internally then re-chronologized.
   * Used when the user scrolls near the top of an already-open thread —
   * we never eagerly pull full history on open (see chat-open-perf notes).
   */
  async listMessagesBeforeForConversation(
    db: SQLiteDatabase,
    conversationId: string,
    beforeOrderId: string,
    limit: number
  ): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listMessagesBefore === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listMessagesBefore('conversation_id', conversationId, beforeOrderId, limit)) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE conversation_id = ? AND order_id < ?
       ORDER BY order_id DESC LIMIT ?`,
      [conversationId, beforeOrderId, limit]
    );
    return rows.map(mapMessage).reverse();
  },

  async listMessagesAfterForConversation(
    db: SQLiteDatabase,
    conversationId: string,
    afterOrderId: string,
    limit: number
  ): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listMessagesAfter === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listMessagesAfter('conversation_id', conversationId, afterOrderId, limit)) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE conversation_id = ? AND order_id > ?
       ORDER BY order_id ASC LIMIT ?`,
      [conversationId, afterOrderId, limit]
    );
    return rows.map(mapMessage);
  },

  async listMessagesForGroup(db: SQLiteDatabase, groupId: string): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listMessages === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listMessages('group_id', groupId)) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE group_id = ? ORDER BY order_id ASC`,
      groupId
    );
    return rows.map(mapMessage);
  },

  async listRecentMessagesForGroup(
    db: SQLiteDatabase,
    groupId: string,
    limit: number
  ): Promise<Message[]> {
    const t0 = Date.now();
    if (typeof nativeFileTransferReads?.listRecentMessages === 'function') {
      const mapped = (JSON.parse(await nativeFileTransferReads.listRecentMessages('group_id', groupId, limit)) as Record<string, unknown>[]).map(mapMessage);
      diag('db/messages', 'recent-group', { ms: Date.now() - t0, n: mapped.length, limit, g: shortId(groupId) });
      return mapped;
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE group_id = ? ORDER BY order_id DESC LIMIT ?`,
      [groupId, limit]
    );
    const mapped = rows.map(mapMessage).reverse();
    diag('db/messages', 'recent-group', {
      ms: Date.now() - t0,
      n: mapped.length,
      limit,
      g: shortId(groupId),
    });
    return mapped;
  },

  /** Lightweight open-thread probe; avoids full group-window reads for unrelated inbox events. */
  async getRecentMessageSyncTokenForGroup(
    db: SQLiteDatabase,
    groupId: string,
    limit: number
  ): Promise<string> {
    if (typeof nativeFileTransferReads?.getRecentMessageSyncToken === 'function') {
      return nativeFileTransferReads.getRecentMessageSyncToken('group_id', groupId, limit);
    }
    const rows = await db.getAllAsync<{
      message_id: string;
      order_id: string;
      delivery_status: string;
      received_count: number;
    }>(
      `SELECT message_id, order_id, delivery_status, received_count
       FROM messages WHERE group_id = ?
       ORDER BY order_id DESC LIMIT ?`,
      [groupId, limit]
    );
    return rows
      .map(
        (row) =>
          `${row.message_id}:${row.order_id}:${row.delivery_status}:${row.received_count}`
      )
      .join('|');
  },

  /** Pagination page for group threads — see listMessagesBeforeForConversation. */
  async listMessagesBeforeForGroup(
    db: SQLiteDatabase,
    groupId: string,
    beforeOrderId: string,
    limit: number
  ): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listMessagesBefore === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listMessagesBefore('group_id', groupId, beforeOrderId, limit)) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE group_id = ? AND order_id < ?
       ORDER BY order_id DESC LIMIT ?`,
      [groupId, beforeOrderId, limit]
    );
    return rows.map(mapMessage).reverse();
  },

  async listMessagesAfterForGroup(
    db: SQLiteDatabase,
    groupId: string,
    afterOrderId: string,
    limit: number
  ): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listMessagesAfter === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listMessagesAfter('group_id', groupId, afterOrderId, limit)) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT ${MESSAGE_LIST_COLUMNS} FROM messages WHERE group_id = ? AND order_id > ?
       ORDER BY order_id ASC LIMIT ?`,
      [groupId, afterOrderId, limit]
    );
    return rows.map(mapMessage);
  },

  async listAllMessages(db: SQLiteDatabase): Promise<Message[]> {
    if (typeof nativeFileTransferReads?.listAllMessages === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listAllMessages()) as Record<string, unknown>[]).map(mapMessage);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM messages ORDER BY created_at ASC`
    );
    return rows.map(mapMessage);
  },

  async migrationHistoryConflicts(db: SQLiteDatabase, input: {
    messageIds: string[];
    groupIds: string[];
    plazaSubscriptions: [string, string][];
    plazaMessages: [string, string, string][];
  }): Promise<{ messages: boolean; groups: boolean; plazaSubscriptions: boolean; plazaMessages: boolean } | null> {
    if (typeof nativeFileTransferReads?.migrationHistoryConflicts === 'function') {
      const raw = await nativeFileTransferReads.migrationHistoryConflicts(
        JSON.stringify(input.messageIds), JSON.stringify(input.groupIds),
        JSON.stringify(input.plazaSubscriptions), JSON.stringify(input.plazaMessages)
      );
      return JSON.parse(raw) as { messages: boolean; groups: boolean; plazaSubscriptions: boolean; plazaMessages: boolean };
    }
    return null;
  },

  async listMigrationGroupCryptoMeta(db: SQLiteDatabase): Promise<Array<{ group_id: string; committed_generation_id: string; group_mergle_root: string | null }>> {
    if (typeof nativeFileTransferReads?.listMigrationGroupCryptoMeta === 'function') {
      return JSON.parse(await nativeFileTransferReads.listMigrationGroupCryptoMeta()) as Array<{ group_id: string; committed_generation_id: string; group_mergle_root: string | null }>;
    }
    return db.getAllAsync(`SELECT group_id, committed_generation_id, group_mergle_root FROM group_crypto_meta ORDER BY group_id ASC`);
  },

  async listMigrationGroupViewRecords(db: SQLiteDatabase): Promise<Array<{ group_id: string; member_id: string; status: string; grant_chain_digest: string; grant_chain_json: string; leave_tombstone_fp: string | null; event_time: number; signature: string; signer_identity: string }>> {
    if (typeof nativeFileTransferReads?.listMigrationGroupViewRecords === 'function') {
      return JSON.parse(await nativeFileTransferReads.listMigrationGroupViewRecords()) as Array<{ group_id: string; member_id: string; status: string; grant_chain_digest: string; grant_chain_json: string; leave_tombstone_fp: string | null; event_time: number; signature: string; signer_identity: string }>;
    }
    return db.getAllAsync(`SELECT group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity FROM group_view_records ORDER BY group_id ASC, member_id ASC`);
  },

  async listMigrationMessageDeliveries(db: SQLiteDatabase): Promise<Array<{ message_id: string; recipient_identity_id: string; status: string; reason_code: string | null; attempt_count: number; last_attempt_at: number | null; created_at: number }>> {
    if (typeof nativeFileTransferReads?.listMigrationMessageDeliveries === 'function') {
      return JSON.parse(await nativeFileTransferReads.listMigrationMessageDeliveries()) as Array<{ message_id: string; recipient_identity_id: string; status: string; reason_code: string | null; attempt_count: number; last_attempt_at: number | null; created_at: number }>;
    }
    return db.getAllAsync(`SELECT message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, created_at FROM message_deliveries ORDER BY created_at ASC`);
  },

  async listMigrationPlazaSubscriptions(db: SQLiteDatabase): Promise<Record<string, unknown>[]> {
    if (typeof nativeFileTransferReads?.listMigrationPlazaSubscriptions === 'function') return JSON.parse(await nativeFileTransferReads.listMigrationPlazaSubscriptions());
    return db.getAllAsync('SELECT owner_id, plaza_id, name, nickname, joined_at, joined, unread, updated_at FROM plaza_subscriptions ORDER BY owner_id, plaza_id');
  },

  async getMigrationPlazaSnapshot(db: SQLiteDatabase): Promise<{
    subscriptions: Record<string, unknown>[];
    messages: Record<string, unknown>[];
    likes: Record<string, unknown>[];
  } | null> {
    if (typeof nativeFileTransferReads?.getMigrationPlazaSnapshot !== 'function') return null;
    return JSON.parse(await nativeFileTransferReads.getMigrationPlazaSnapshot()) as {
      subscriptions: Record<string, unknown>[];
      messages: Record<string, unknown>[];
      likes: Record<string, unknown>[];
    };
  },

  async listMigrationPlazaMessages(db: SQLiteDatabase): Promise<Record<string, unknown>[]> {
    if (typeof nativeFileTransferReads?.listMigrationPlazaMessages === 'function') return JSON.parse(await nativeFileTransferReads.listMigrationPlazaMessages());
    return db.getAllAsync('SELECT owner_id, plaza_id, message_id, envelope, local_uri, mine, status, received_at FROM plaza_messages ORDER BY owner_id, plaza_id, received_at, message_id');
  },

  async listMigrationPlazaLikes(db: SQLiteDatabase): Promise<Record<string, unknown>[]> {
    if (typeof nativeFileTransferReads?.listMigrationPlazaLikes === 'function') return JSON.parse(await nativeFileTransferReads.listMigrationPlazaLikes());
    return db.getAllAsync('SELECT owner_id, plaza_id, target_message_id, like_id, nickname, created_at, mine FROM plaza_likes ORDER BY owner_id, plaza_id, created_at, like_id');
  },

  async listMigrationPlazaMediaUris(db: SQLiteDatabase | null): Promise<Record<string, unknown>[]> {
    if (typeof nativeFileTransferReads?.listMigrationPlazaMediaUris === 'function') return JSON.parse(await nativeFileTransferReads.listMigrationPlazaMediaUris());
    if (!db) throw new Error('Plaza media storage is unavailable.');
    return db.getAllAsync('SELECT owner_id, plaza_id, message_id, local_uri FROM plaza_messages WHERE local_uri IS NOT NULL');
  },

  async getMigrationPlazaSummary(db: SQLiteDatabase): Promise<{ plazaCount: number; messageCount: number; attachmentCount: number }> {
    if (nativeFileTransferReads?.getMigrationPlazaSummary) {
      return JSON.parse(await nativeFileTransferReads.getMigrationPlazaSummary()) as { plazaCount: number; messageCount: number; attachmentCount: number };
    }
    const [plazas, messages] = await Promise.all([
      db.getFirstAsync<{ count: number }>('SELECT COUNT(DISTINCT plaza_id) AS count FROM plaza_subscriptions'),
      db.getFirstAsync<{ count: number; attachments: number | null }>(`SELECT COUNT(*) AS count,
        SUM(CASE WHEN json_extract(envelope, '$.file') IS NOT NULL THEN 1 ELSE 0 END) AS attachments FROM plaza_messages`),
    ]);
    return { plazaCount: plazas?.count ?? 0, messageCount: messages?.count ?? 0, attachmentCount: messages?.attachments ?? 0 };
  },

  async importPlazaMigration(db: SQLiteDatabase, payload: { owners: string[]; plazaSubscriptions: unknown[]; plazaMessages: unknown[]; plazaLikes: unknown[] }): Promise<void> {
    if (typeof nativeFileTransferReads?.importPlazaMigration === 'function') {
      await nativeFileTransferReads.importPlazaMigration(JSON.stringify(payload));
      return;
    }
    throw new Error('Native Plaza import is unavailable');
  },

  async importGroupCryptoMeta(db: SQLiteDatabase, row: { group_id: string; committed_generation_id: string; group_mergle_root: string | null }): Promise<void> {
    if (typeof nativeFileTransferReads?.importGroupCryptoMeta === 'function') {
      await nativeFileTransferReads.importGroupCryptoMeta(JSON.stringify(row));
      return;
    }
    await db.runAsync(`INSERT INTO group_crypto_meta (group_id, committed_generation_id, held_generation_id, group_mergle_root)
      VALUES (?, ?, NULL, ?) ON CONFLICT(group_id) DO UPDATE SET committed_generation_id = excluded.committed_generation_id,
      held_generation_id = NULL, group_mergle_root = excluded.group_mergle_root`, row.group_id, row.committed_generation_id, row.group_mergle_root);
  },

  async importGroupViewRecord(db: SQLiteDatabase, row: { group_id: string; member_id: string; status: string; grant_chain_digest: string; grant_chain_json: string; leave_tombstone_fp: string | null; event_time: number; signature: string; signer_identity: string }): Promise<void> {
    if (typeof nativeFileTransferReads?.importGroupViewRecord === 'function') {
      await nativeFileTransferReads.importGroupViewRecord(JSON.stringify(row));
      return;
    }
    await db.runAsync(`INSERT INTO group_view_records (group_id, member_id, status, grant_chain_digest, grant_chain_json, leave_tombstone_fp, event_time, signature, signer_identity)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(group_id, member_id) DO UPDATE SET status = excluded.status,
      grant_chain_digest = excluded.grant_chain_digest, grant_chain_json = excluded.grant_chain_json,
      leave_tombstone_fp = excluded.leave_tombstone_fp, event_time = excluded.event_time, signature = excluded.signature,
      signer_identity = excluded.signer_identity`, row.group_id, row.member_id, row.status, row.grant_chain_digest, row.grant_chain_json,
      row.leave_tombstone_fp, row.event_time, row.signature, row.signer_identity);
  },

  async importMessageDelivery(db: SQLiteDatabase, row: { message_id: string; recipient_identity_id: string; status: string; reason_code: string | null; attempt_count: number; last_attempt_at: number | null; created_at: number }): Promise<void> {
    if (typeof nativeFileTransferReads?.importMessageDelivery === 'function') {
      await nativeFileTransferReads.importMessageDelivery(JSON.stringify(row));
      return;
    }
    await db.runAsync(`INSERT INTO message_deliveries
      (message_id, recipient_identity_id, status, reason_code, attempt_count, last_attempt_at, sealed_ciphertext, receipt_token, created_at, next_attempt_at, backfill)
      VALUES (?, ?, ?, ?, ?, ?, NULL, NULL, ?, NULL, 0) ON CONFLICT(message_id, recipient_identity_id) DO NOTHING`,
      row.message_id, row.recipient_identity_id, row.status === 'received' || row.status === 'delivered' ? row.status : 'pending',
      row.reason_code, row.attempt_count, row.last_attempt_at, row.created_at);
  },

  async importMigrationMessageBatch(
    db: SQLiteDatabase,
    messages: Message[],
    deliveries: Array<{ message_id: string; recipient_identity_id: string; status: string; reason_code: string | null; attempt_count: number; last_attempt_at: number | null; created_at: number }>
  ): Promise<void> {
    if (nativeFileTransferReads?.importMigrationMessageBatch) {
      await nativeFileTransferReads.importMigrationMessageBatch(JSON.stringify({ messages, deliveries }));
      return;
    }
    for (const message of messages) await this.insertMessage(db, message);
    for (const delivery of deliveries) await this.importMessageDelivery(db, delivery);
  },

  async listAllGroupMembers(db: SQLiteDatabase): Promise<GroupMember[]> {
    if (typeof nativeFileTransferReads?.listAllGroupMembers === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listAllGroupMembers()) as Record<string, unknown>[]).map(mapGroupMember);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM group_members ORDER BY joined_at ASC`
    );
    return rows.map(mapGroupMember);
  },

  async insertMessage(db: SQLiteDatabase, message: Message): Promise<void> {
    if (typeof nativeFileTransferReads?.insertMessage === 'function') {
      await nativeFileTransferReads.insertMessage(JSON.stringify(message));
      return;
    }
    await db.runAsync(
      `INSERT OR REPLACE INTO messages
        (message_id, conversation_id, group_id, group_epoch, order_id, message_type,
         message_from, message_to, sender_identity_id, sender_installation_id,
         plaintext, ciphertext, created_at, delivery_status, is_outgoing, layout_meta)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      [
        message.messageId,
        message.conversationId,
        message.groupId,
        message.groupEpoch,
        message.orderId,
        message.messageType,
        message.messageFrom,
        message.messageTo,
        message.senderIdentityId,
        message.senderInstallationId,
        message.plaintext,
        message.ciphertext,
        message.createdAt,
        message.deliveryStatus,
        message.isOutgoing ? 1 : 0,
        message.layoutMeta ? serializeLayoutMeta(message.layoutMeta) : null,
      ]
    );
  },

  async updateMessageLayoutMeta(
    db: SQLiteDatabase,
    messageId: string,
    meta: ChatLayoutMeta
  ): Promise<void> {
    await db.runAsync(
      `UPDATE messages SET layout_meta = ? WHERE message_id = ?`,
      serializeLayoutMeta(meta),
      messageId
    );
  },

  async mergeMessageLayoutMeta(
    db: SQLiteDatabase,
    messageId: string,
    patch: ChatLayoutMeta
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.mergeMessageLayoutMeta === 'function') {
      await nativeFileTransferReads.mergeMessageLayoutMeta(messageId, JSON.stringify(patch));
      return;
    }
    const existing = await this.getMessage(db, messageId);
    if (!existing) return;
    await this.updateMessageLayoutMeta(db, messageId, mergeLayoutMeta(existing.layoutMeta, patch));
  },

  async updateMessageStatus(
    db: SQLiteDatabase,
    messageId: string,
    status: Message['deliveryStatus']
  ): Promise<void> {
    if (nativeFileTransferReads?.updateMessageStatus) {
      await nativeFileTransferReads.updateMessageStatus(messageId, status);
      return;
    }
    await db.runAsync(
      `UPDATE messages SET delivery_status = ? WHERE message_id = ?`,
      status,
      messageId
    );
  },

  async commitP2pSendSuccess(params: {
    db: SQLiteDatabase;
    messageId: string;
    recipientIdentityId: string;
    attemptCount: number;
    now: number;
  }): Promise<string | null> {
    if (!nativeFileTransferReads?.commitP2pSendSuccess) return null;
    return nativeFileTransferReads.commitP2pSendSuccess(params.messageId, params.recipientIdentityId, params.attemptCount, params.now);
  },

  /** Local-only delete for a single message (UI-71 long-press). */
  async deleteMessage(db: SQLiteDatabase, messageId: string): Promise<void> {
    if (nativeFileTransferReads?.deleteMessage) {
      await nativeFileTransferReads.deleteMessage(messageId);
      return;
    }
    await db.withTransactionAsync(async () => {
      await db.runAsync(`DELETE FROM message_deliveries WHERE message_id = ?`, messageId);
      await db.runAsync(`DELETE FROM message_acks WHERE target_message_id = ?`, messageId);
      await db.runAsync(`DELETE FROM messages WHERE message_id = ?`, messageId);
    });
  },

  async listGroups(db: SQLiteDatabase): Promise<Group[]> {
    if (typeof nativeFileTransferReads?.listGroups === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listGroups()) as Record<string, unknown>[]).map(mapGroup);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM groups ORDER BY joined_at DESC`
    );
    return rows.map(mapGroup);
  },

  /** Groups where this identity is a member (per-account tab scoping). */
  async listGroupsForIdentity(
    db: SQLiteDatabase,
    identityId: string
  ): Promise<Group[]> {
    if (typeof nativeFileTransferReads?.listGroupsForIdentity === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listGroupsForIdentity(identityId)) as Record<string, unknown>[]).map(mapGroup);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT g.* FROM groups g
       INNER JOIN group_members m ON m.group_id = g.group_id
       WHERE m.identity_id = ?
       ORDER BY g.joined_at DESC`,
      identityId
    );
    return rows.map(mapGroup);
  },

  async getGroup(db: SQLiteDatabase, groupId: string): Promise<Group | null> {
    if (typeof nativeFileTransferReads?.getGroup === 'function') {
      const raw = await nativeFileTransferReads.getGroup(groupId);
      return raw ? mapGroup(JSON.parse(raw) as Record<string, unknown>) : null;
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM groups WHERE group_id = ?`,
      groupId
    );
    return row ? mapGroup(row) : null;
  },

  async getGroupNative(groupId: string): Promise<Group | null | undefined> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.getGroup !== 'function') return undefined;
    const raw = await nativeFileTransferReads.getGroup(groupId);
    return raw ? mapGroup(JSON.parse(raw) as Record<string, unknown>) : null;
  },

  async upsertGroup(db: SQLiteDatabase, group: Group): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertGroup === 'function') {
      await nativeFileTransferReads.upsertGroup(JSON.stringify(group));
      return;
    }
    await db.runAsync(
      `INSERT INTO groups
        (group_id, group_name, group_type, group_epoch, group_key, group_root_public_key, bound_lan_hint, created_at, joined_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(group_id) DO UPDATE SET
         group_name = excluded.group_name,
         group_type = excluded.group_type,
         group_epoch = excluded.group_epoch,
         group_key = excluded.group_key,
         group_root_public_key = CASE
           WHEN excluded.group_root_public_key != '' THEN excluded.group_root_public_key
           ELSE groups.group_root_public_key
         END,
         bound_lan_hint = excluded.bound_lan_hint`,
      group.groupId,
      group.groupName,
      group.groupType,
      group.groupEpoch,
      '', // unused column; message keys live in SecureStore (BD init)
      group.groupRootPublicKey ?? '',
      group.boundLanHint,
      group.createdAt,
      group.joinedAt
    );
  },

  async commitJoinedGroupSnapshot(input: {
    selfIdentityId: string;
    group: Group;
    members: GroupMember[];
    conversationId: string;
    now: number;
    relationStubHash?: string | null;
    grantChain?: unknown[];
    inviterIdentityId?: string;
    inviteExpiredAt?: number;
  }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.commitJoinedGroupSnapshot !== 'function') return false;
    await nativeFileTransferReads.commitJoinedGroupSnapshot(JSON.stringify(input));
    return true;
  },

  async joinGroupFromInviteNative(raw: string): Promise<string | null> {
    if (Platform.OS !== 'android') return null;
    return nativeFileTransferReads!.joinGroupFromInviteNative(raw);
  },

  async completeJoinedGroupInviteNative(input: {
    ownerIdentityId: string;
    groupId: string;
    inviterIdentityId?: string;
    selfGrantPublicKey?: string;
    requestRoster: boolean;
    requestGrantExtension: boolean;
  }): Promise<boolean> {
    if (typeof nativeFileTransferReads?.completeJoinedGroupInviteNative !== 'function') return false;
    await nativeFileTransferReads.completeJoinedGroupInviteNative(JSON.stringify(input));
    return true;
  },

  async listGroupMembers(db: SQLiteDatabase, groupId: string): Promise<GroupMember[]> {
    if (typeof nativeFileTransferReads?.listGroupMembers === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listGroupMembers(groupId)) as Record<string, unknown>[]).map(mapGroupMember);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM group_members WHERE group_id = ? ORDER BY joined_at ASC`,
      groupId
    );
    return rows.map(mapGroupMember);
  },

  async getGroupMemberPublicKey(db: SQLiteDatabase, groupId: string, identityId: string): Promise<string | null> {
    if (typeof nativeFileTransferReads?.getGroupMemberPublicKey === 'function') {
      return nativeFileTransferReads.getGroupMemberPublicKey(groupId, identityId);
    }
    const member = (await this.listGroupMembers(db, groupId)).find((row) => row.identityId === identityId);
    return member?.publicKey ?? null;
  },

  async getGroupMemberGrantPublicKey(db: SQLiteDatabase, groupId: string, identityId: string): Promise<string | null> {
    if (typeof nativeFileTransferReads?.getGroupMemberGrantPublicKey === 'function') {
      return nativeFileTransferReads.getGroupMemberGrantPublicKey(groupId, identityId);
    }
    const row = await db.getFirstAsync<{ grant_public_key: string | null }>(
      `SELECT grant_public_key FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1`, groupId, identityId,
    );
    return row?.grant_public_key ?? null;
  },

  async setGroupMemberGrantPublicKey(db: SQLiteDatabase, groupId: string, identityId: string, grantPublicKey: string): Promise<void> {
    if (typeof nativeFileTransferReads?.setGroupMemberGrantPublicKey === 'function') {
      await nativeFileTransferReads.setGroupMemberGrantPublicKey(groupId, identityId, grantPublicKey);
      return;
    }
    await db.runAsync(`UPDATE group_members SET grant_public_key = ? WHERE group_id = ? AND identity_id = ?`, grantPublicKey, groupId, identityId);
  },

  async listGroupViewRecords(db: SQLiteDatabase, groupId: string): Promise<Array<{ member_id: string; status: string }>> {
    if (nativeFileTransferReads?.listGroupViewRecords) {
      return JSON.parse(await nativeFileTransferReads.listGroupViewRecords(groupId)) as Array<{ member_id: string; status: string }>;
    }
    return db.getAllAsync<{ member_id: string; status: string }>(
      `SELECT member_id, status FROM group_view_records WHERE group_id = ? ORDER BY member_id ASC`,
      groupId
    );
  },

  async listSharedGroupIds(db: SQLiteDatabase, identityId: string, peerIdentityId: string): Promise<string[]> {
    if (nativeFileTransferReads?.listSharedGroupIds) return JSON.parse(await nativeFileTransferReads.listSharedGroupIds(identityId, peerIdentityId)) as string[];
    const rows = await db.getAllAsync<{ group_id: string }>(`SELECT DISTINCT a.group_id FROM group_members a JOIN group_members b ON a.group_id = b.group_id WHERE a.identity_id = ? AND b.identity_id = ?`, identityId, peerIdentityId);
    return rows.map((row) => row.group_id);
  },

  async listGroupPeerIdentityIds(db: SQLiteDatabase, groupId: string, identityId: string): Promise<string[]> {
    if (nativeFileTransferReads?.listGroupPeerIdentityIds) return JSON.parse(await nativeFileTransferReads.listGroupPeerIdentityIds(groupId, identityId)) as string[];
    const rows = await db.getAllAsync<{ identity_id: string }>(`SELECT identity_id FROM group_members WHERE group_id = ? AND identity_id != ?`, groupId, identityId);
    return rows.map((row) => row.identity_id);
  },

  async hasGroupMember(db: SQLiteDatabase, groupId: string, identityId: string): Promise<boolean> {
    if (nativeFileTransferReads?.hasGroupMember) return nativeFileTransferReads.hasGroupMember(groupId, identityId);
    return !!(await db.getFirstAsync<{ present: number }>(`SELECT 1 AS present FROM group_members WHERE group_id = ? AND identity_id = ? LIMIT 1`, groupId, identityId));
  },

  async mergeSyncedGroupMembers(
    db: SQLiteDatabase,
    groupId: string,
    members: Array<{ identityId: string; publicKey: string; grantPublicKey: string; encPublicKey: string; nickname: string }>,
    joinedAt: number
  ): Promise<string[]> {
    if (nativeFileTransferReads?.mergeSyncedGroupMembers) {
      return JSON.parse(await nativeFileTransferReads.mergeSyncedGroupMembers(JSON.stringify({ groupId, joinedAt, members }))) as string[];
    }
    const views = await this.listGroupViewRecords(db, groupId);
    const left = new Set(views.filter((row) => row.status === 'left').map((row) => row.member_id));
    const added: string[] = [];
    for (const member of members) {
      if (!member.identityId || left.has(member.identityId)) continue;
      const existed = await this.hasGroupMember(db, groupId, member.identityId);
      await this.upsertGroupMember(db, { groupId, ...member, joinedAt });
      if (!existed) added.push(member.identityId);
    }
    return added;
  },

  async applyGroupSyncNative(selfIdentityId: string, sync: import('lan-transport').LanGroupSyncPayload): Promise<{
    action: 'ignored' | 'merge' | 'adopt'; localExisted: boolean; previousEpoch: number; selfInMembers: boolean; rosterHasExtras: boolean;
  } | null> {
    if (typeof nativeFileTransferReads?.applyGroupSync !== 'function') return null;
    return JSON.parse(await nativeFileTransferReads.applyGroupSync(JSON.stringify({ selfIdentityId, sync }))) as {
      action: 'ignored' | 'merge' | 'adopt'; localExisted: boolean; previousEpoch: number; selfInMembers: boolean; rosterHasExtras: boolean;
    };
  },

  async broadcastGroupSyncNative(ownerIdentityId: string, groupId: string, reason: string, leaveIdentityId?: string): Promise<boolean> {
    if (typeof nativeFileTransferReads?.broadcastGroupSyncFromDatabase !== 'function') return false;
    await nativeFileTransferReads.broadcastGroupSyncFromDatabase(ownerIdentityId, groupId, reason, leaveIdentityId ?? null);
    return true;
  },

  async upsertGroupMember(db: SQLiteDatabase, member: GroupMember): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertGroupMember === 'function') {
      await nativeFileTransferReads.upsertGroupMember(JSON.stringify(member));
      return;
    }
    await db.runAsync(
      `INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
       VALUES (?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(group_id, identity_id) DO UPDATE SET
         public_key = excluded.public_key,
         grant_public_key = CASE
           WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key
           ELSE group_members.grant_public_key
         END,
         enc_public_key = CASE
           WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key
           ELSE group_members.enc_public_key
         END,
         nickname = CASE WHEN group_members.nickname_is_custom = 1 THEN group_members.nickname ELSE excluded.nickname END`,
      member.groupId,
      member.identityId,
      member.publicKey,
      member.grantPublicKey ?? '',
      member.encPublicKey ?? '',
      member.nickname,
      member.joinedAt
    );
  },

  async insertGroupMemberIfMissing(db: SQLiteDatabase, member: GroupMember): Promise<void> {
    if (typeof nativeFileTransferReads?.insertGroupMemberIfMissing === 'function') {
      await nativeFileTransferReads.insertGroupMemberIfMissing(JSON.stringify(member));
      return;
    }
    await db.runAsync(
      `INSERT OR IGNORE INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at)
       VALUES (?, ?, ?, ?, ?, ?, ?)`,
      member.groupId,
      member.identityId,
      member.publicKey,
      member.grantPublicKey ?? '',
      member.encPublicKey ?? '',
      member.nickname,
      member.joinedAt
    );
  },

  async setGroupMemberNickname(db: SQLiteDatabase, groupId: string, identityId: string, nickname: string): Promise<void> {
    if (typeof nativeFileTransferReads?.setGroupMemberNickname === 'function') {
      await nativeFileTransferReads.setGroupMemberNickname(groupId, identityId, nickname);
      return;
    }
    await db.runAsync(
      `UPDATE group_members SET nickname = ?, nickname_is_custom = 1 WHERE group_id = ? AND identity_id = ?`,
      nickname, groupId, identityId
    );
  },

  async setDefaultGroupMemberNicknames(db: SQLiteDatabase, identityId: string, nickname: string): Promise<void> {
    if (nativeFileTransferReads?.setDefaultGroupMemberNicknames) return nativeFileTransferReads.setDefaultGroupMemberNicknames(identityId, nickname);
    await db.runAsync(`UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0`, nickname, identityId);
  },

  async refreshGroupMemberPeerMetadata(db: SQLiteDatabase, params: { identityId: string; nickname: string | null; stubNickname: string; publicKey: string | null }): Promise<void> {
    if (nativeFileTransferReads?.refreshGroupMemberPeerMetadata) {
      await nativeFileTransferReads.refreshGroupMemberPeerMetadata(params.identityId, params.nickname, params.stubNickname, params.publicKey);
      return;
    }
    if (params.nickname) {
      if (params.nickname === params.stubNickname || params.nickname === params.identityId) {
        await db.runAsync(`UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0 AND (nickname IS NULL OR nickname = '' OR nickname = ? OR nickname = ?)`, params.nickname, params.identityId, params.stubNickname, params.identityId);
      } else {
        await db.runAsync(`UPDATE group_members SET nickname = ? WHERE identity_id = ? AND nickname_is_custom = 0`, params.nickname, params.identityId);
      }
    }
    if (params.publicKey) await db.runAsync(`UPDATE group_members SET public_key = ? WHERE identity_id = ? AND (public_key IS NULL OR public_key = '')`, params.publicKey, params.identityId);
  },

  async reconcileGroupMembersForPeer(db: SQLiteDatabase, params: { identityId: string; nickname: string; publicKey: string }): Promise<boolean> {
    const identityId = params.identityId.trim();
    const nickname = params.nickname.trim();
    const publicKey = params.publicKey.trim();
    const stubNickname = identityId.slice(0, 8);
    if (nativeFileTransferReads?.reconcileGroupMembersForPeer) {
      return nativeFileTransferReads.reconcileGroupMembersForPeer(identityId, nickname || null, stubNickname, publicKey || null);
    }
    let changed = false;
    type Row = { group_id: string; identity_id: string; public_key: string; nickname: string; joined_at: number };
    const migrate = async (row: Row) => {
      if (row.identity_id === identityId) return;
      await repo.upsertGroupMember(db, {
        groupId: row.group_id,
        identityId,
        publicKey: publicKey || row.public_key,
        grantPublicKey: '',
        nickname: nickname || row.nickname,
        joinedAt: row.joined_at,
      });
      await repo.deleteGroupMember(db, row.group_id, row.identity_id);
      changed = true;
    };
    if (publicKey) {
      const rows = await db.getAllAsync<Row>(`SELECT group_id, identity_id, public_key, nickname, joined_at FROM group_members WHERE public_key = ? AND identity_id != ?`, publicKey, identityId);
      for (const row of rows) await migrate(row);
    }
    if (nickname && nickname !== stubNickname) {
      const rows = await db.getAllAsync<Row>(`SELECT group_id, identity_id, public_key, nickname, joined_at FROM group_members WHERE lower(nickname) = lower(?) AND identity_id != ?`, nickname, identityId);
      for (const row of rows) {
        const count = await db.getFirstAsync<{ c: number }>(`SELECT COUNT(*) AS c FROM group_members WHERE group_id = ? AND lower(nickname) = lower(?)`, row.group_id, nickname);
        if ((count?.c ?? 0) !== 1) continue;
        const stalePublicKey = row.public_key?.trim() ?? '';
        if (stalePublicKey && publicKey && stalePublicKey !== publicKey) continue;
        await migrate(row);
      }
    }
    return changed;
  },

  async deleteGroupMember(
    db: SQLiteDatabase,
    groupId: string,
    identityId: string
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.deleteGroupMember === 'function') {
      await nativeFileTransferReads.deleteGroupMember(groupId, identityId);
      return;
    }
    await db.runAsync(
      `DELETE FROM group_members WHERE group_id = ? AND identity_id = ?`,
      groupId,
      identityId
    );
  },

  async replaceGroupMembers(
    db: SQLiteDatabase,
    groupId: string,
    members: GroupMember[]
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.replaceGroupMembers === 'function') {
      await nativeFileTransferReads.replaceGroupMembers(JSON.stringify({ groupId, members }));
      return;
    }
    await db.withTransactionAsync(async () => {
      const customRows = await db.getAllAsync<{ identity_id: string; nickname: string }>(
        `SELECT identity_id, nickname FROM group_members WHERE group_id = ? AND nickname_is_custom = 1`, groupId
      );
      const customNicknames = new Map(customRows.map((row) => [row.identity_id, row.nickname]));
      await db.runAsync(`DELETE FROM group_members WHERE group_id = ?`, groupId);
      for (const member of members) {
        await db.runAsync(
          `INSERT INTO group_members (group_id, identity_id, public_key, grant_public_key, enc_public_key, nickname, joined_at, nickname_is_custom)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
          member.groupId,
          member.identityId,
          member.publicKey,
          member.grantPublicKey ?? '',
          member.encPublicKey ?? '',
          customNicknames.get(member.identityId) ?? member.nickname,
          member.joinedAt,
          customNicknames.has(member.identityId) ? 1 : 0
        );
      }
    });
  },

  async deleteGroup(db: SQLiteDatabase, groupId: string): Promise<void> {
    if (typeof nativeFileTransferReads?.deleteGroup === 'function') {
      await nativeFileTransferReads.deleteGroup(groupId);
      return;
    }
    await db.withTransactionAsync(async () => {
      await db.runAsync(
        `DELETE FROM message_deliveries
         WHERE message_id IN (SELECT message_id FROM messages WHERE group_id = ?)`,
        groupId
      );
      await db.runAsync(
        `DELETE FROM message_acks
         WHERE target_message_id IN (SELECT message_id FROM messages WHERE group_id = ?)`,
        groupId
      );
      await db.runAsync(`DELETE FROM messages WHERE group_id = ?`, groupId);
      await db.runAsync(`DELETE FROM file_announcements WHERE group_id = ?`, groupId);
      await db.runAsync(`DELETE FROM drafts WHERE draft_key = ?`, `group:${groupId}`);
      await db.runAsync(`DELETE FROM group_members WHERE group_id = ?`, groupId);
      await db.runAsync(`DELETE FROM conversations WHERE group_id = ?`, groupId);
      await db.runAsync(`DELETE FROM conversations WHERE conversation_id = ?`, `group:${groupId}`);
      await db.runAsync(`DELETE FROM groups WHERE group_id = ?`, groupId);
    });
  },

  async leaveGroupLocally(db: SQLiteDatabase, payload: {
    ownerIdentityId: string; groupId: string; now: number;
  }): Promise<({ nativeCommitted: true } | {
    nativeCommitted: false; group: Group | null; members: GroupMember[];
    leaveTombstoneFp: string; signature: string; grantPublicKey: string;
  }) | null> {
    if (Platform.OS !== 'android') return null;
    const raw = await nativeFileTransferReads!.leaveGroupLocallyV2(JSON.stringify(payload));
    const result = JSON.parse(raw) as { group: Record<string, unknown> | null; members: Record<string, unknown>[];
      leaveTombstoneFp?: string; signature?: string; grantPublicKey?: string; nativeCommitted?: boolean };
    if (result.nativeCommitted !== true) throw new Error('Native group leave did not commit.');
    return { nativeCommitted: true };
  },

  async leaveGroupLocallyNative(payload: { ownerIdentityId: string; groupId: string; now: number }): Promise<boolean | null> {
    if (Platform.OS !== 'android') return null;
    const raw = await nativeFileTransferReads!.leaveGroupLocallyV2(JSON.stringify(payload));
    return (JSON.parse(raw) as { nativeCommitted?: boolean }).nativeCommitted === true;
  },

  async listFiles(db: SQLiteDatabase | null): Promise<FileAnnouncement[]> {
    if (typeof nativeFileTransferReads?.listFileAnnouncements === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listFileAnnouncements()) as Record<string, unknown>[]).map(mapFile);
    }
    if (!db) throw new Error('File database is unavailable.');
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM file_announcements ORDER BY created_at DESC`
    );
    return rows.map(mapFile);
  },

  async upsertFile(db: SQLiteDatabase, file: FileAnnouncement): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertFileAnnouncement === 'function') {
      await nativeFileTransferReads.upsertFileAnnouncement(JSON.stringify(file));
      return;
    }
    await db.runAsync(
      `INSERT INTO file_announcements
        (file_id, file_name, file_size, file_hash, expired_at, sender_identity_id,
         file_ticket, local_uri, conversation_id, group_id, status, created_at,
         pull_host, pull_port, pull_quic_port, pull_quic_cert_fp)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(file_id) DO UPDATE SET
         status = excluded.status,
         local_uri = excluded.local_uri,
         file_ticket = excluded.file_ticket,
         expired_at = excluded.expired_at,
         pull_host = COALESCE(excluded.pull_host, pull_host),
         pull_port = COALESCE(excluded.pull_port, pull_port),
         pull_quic_port = COALESCE(excluded.pull_quic_port, pull_quic_port),
         pull_quic_cert_fp = COALESCE(excluded.pull_quic_cert_fp, pull_quic_cert_fp)`,
      file.fileId,
      file.fileName,
      file.fileSize,
      file.fileHash,
      file.expiredAt,
      file.senderIdentityId,
      file.fileTicket,
      file.localUri,
      file.conversationId,
      file.groupId,
      file.status,
      file.createdAt,
      file.pullHost ?? null,
      file.pullPort ?? null,
      file.pullQuicPort ?? null,
      file.pullQuicCertFp ?? null
    );
  },

  async rememberRemoteFileTicketNative(file: FileAnnouncement, contentKey?: string): Promise<boolean> {
    if (typeof nativeFileTransferReads?.rememberRemoteFileTicket !== 'function') return false;
    await nativeFileTransferReads.rememberRemoteFileTicket(JSON.stringify({ announcement: file, contentKey: contentKey ?? null }));
    return true;
  },

  async deleteFile(db: SQLiteDatabase, fileId: string): Promise<void> {
    if (typeof nativeFileTransferReads?.deleteFileAnnouncement === 'function') {
      await nativeFileTransferReads.deleteFileAnnouncement(fileId);
      return;
    }
    await db.runAsync(`DELETE FROM file_announcements WHERE file_id = ?`, fileId);
  },

  async upsertFileTransfer(db: SQLiteDatabase, row: FileTransfer): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertFileTransfer === 'function') {
      await nativeFileTransferReads.upsertFileTransfer(JSON.stringify(row));
      return;
    }
    await db.runAsync(
      `INSERT INTO file_transfers
        (file_id, message_id, file_name, file_size, file_hash, mime, local_uri,
         bytes_transferred, status, direction, peer_identity_id, group_id, created_at, updated_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(file_id) DO UPDATE SET
         local_uri = excluded.local_uri,
         bytes_transferred = excluded.bytes_transferred,
         status = excluded.status,
         updated_at = excluded.updated_at`,
      row.fileId,
      row.messageId,
      row.fileName,
      row.fileSize,
      row.fileHash,
      row.mime,
      row.localUri,
      row.bytesTransferred,
      row.status,
      row.direction,
      row.peerIdentityId,
      row.groupId,
      row.createdAt,
      row.updatedAt
    );
  },

  async getFileTransfer(db: SQLiteDatabase, fileId: string): Promise<FileTransfer | null> {
    if (typeof nativeFileTransferReads?.getFileTransfer === 'function') {
      const row = await nativeFileTransferReads.getFileTransfer(fileId);
      return row ? mapFileTransfer(JSON.parse(row) as Record<string, unknown>) : null;
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM file_transfers WHERE file_id = ?`,
      fileId
    );
    return row ? mapFileTransfer(row) : null;
  },

  async listAllFileTransfers(db: SQLiteDatabase): Promise<FileTransfer[]> {
    if (typeof nativeFileTransferReads?.listFileTransfers === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listFileTransfers()) as Record<string, unknown>[]).map(mapFileTransfer);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM file_transfers ORDER BY created_at ASC`
    );
    return rows.map(mapFileTransfer);
  },

  async getFileTransferByMessage(
    db: SQLiteDatabase,
    messageId: string
  ): Promise<FileTransfer | null> {
    if (typeof nativeFileTransferReads?.getFileTransferByMessage === 'function') {
      const row = await nativeFileTransferReads.getFileTransferByMessage(messageId);
      return row ? mapFileTransfer(JSON.parse(row) as Record<string, unknown>) : null;
    }
    const row = await db.getFirstAsync<Record<string, unknown>>(
      `SELECT * FROM file_transfers WHERE message_id = ?`,
      messageId
    );
    return row ? mapFileTransfer(row) : null;
  },

  async listFileTransfersByMessages(db: SQLiteDatabase, messageIds: string[]): Promise<FileTransfer[]> {
    if (!messageIds.length) return [];
    if (typeof nativeFileTransferReads?.listFileTransfersByMessages === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listFileTransfersByMessages(JSON.stringify(messageIds))) as Record<string, unknown>[]).map(mapFileTransfer);
    }
    const placeholders = messageIds.map(() => '?').join(',');
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM file_transfers WHERE message_id IN (${placeholders})`,
      messageIds
    );
    return rows.map(mapFileTransfer);
  },

  async listPendingFileTransfers(db: SQLiteDatabase): Promise<FileTransfer[]> {
    if (typeof nativeFileTransferReads?.listPendingFileTransfers === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listPendingFileTransfers()) as Record<string, unknown>[]).map(mapFileTransfer);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM file_transfers
       WHERE status IN ('descriptor_sent', 'transferring', 'descriptor_pending', 'failed')
         AND direction = 'incoming'
       ORDER BY updated_at ASC`
    );
    return rows.map(mapFileTransfer);
  },

  async listPendingFilePullJobs(db: SQLiteDatabase, ownerIdentityId: string): Promise<Array<{ transfer: FileTransfer; plaintext: string | null; descriptor?: ChatFileDescriptor | null }>> {
    if (Platform.OS === 'android') {
      throw new Error('Android pending chat-file pulls are recovered by the native scheduler.');
    }
    const owner = ownerIdentityId.trim();
    if (!owner) return [];
    const transfers = await repo.listPendingFileTransfers(db);
    const rows = await Promise.all(transfers.map(async (transfer) => {
      const message = await repo.getMessage(db, transfer.messageId);
      if (!message) return null;
      const belongsToOwner = message.groupId
        ? await repo.hasGroupMember(db, message.groupId, owner)
        : message.messageTo === owner;
      return belongsToOwner ? { transfer, plaintext: message.plaintext ?? null } : null;
    }));
    return rows.filter((row): row is { transfer: FileTransfer; plaintext: string | null } => row !== null);
  },

  async listOutgoingChatFilesToAnnounce(db: SQLiteDatabase): Promise<FileTransfer[]> {
    if (typeof nativeFileTransferReads?.listOutgoingChatFilesToAnnounce === 'function') {
      return (JSON.parse(await nativeFileTransferReads.listOutgoingChatFilesToAnnounce()) as Record<string, unknown>[]).map(mapFileTransfer);
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM file_transfers
       WHERE direction = 'outgoing'
         AND local_uri IS NOT NULL
         AND (
           EXISTS (
             SELECT 1 FROM message_deliveries d
              WHERE d.message_id = file_transfers.message_id
                AND d.status NOT IN ('delivered', 'received')
           )
           OR file_id IN (
             SELECT recent.file_id FROM file_transfers recent
              WHERE recent.direction = 'outgoing' AND recent.local_uri IS NOT NULL
              ORDER BY recent.updated_at DESC
              LIMIT 40
           )
         )
       ORDER BY updated_at DESC`
    );
    return rows.map(mapFileTransfer);
  },

  async getDraft(db: SQLiteDatabase, draftKey: string): Promise<string | null> {
    if (typeof nativeFileTransferReads?.getDraft === 'function') return nativeFileTransferReads.getDraft(draftKey);
    const row = await db.getFirstAsync<{ body: string }>(
      `SELECT body FROM drafts WHERE draft_key = ?`,
      draftKey
    );
    return row?.body ?? null;
  },

  async setDraft(db: SQLiteDatabase, draftKey: string, body: string): Promise<void> {
    if (typeof nativeFileTransferReads?.setDraft === 'function') {
      await nativeFileTransferReads.setDraft(draftKey, body, Date.now());
      return;
    }
    await db.runAsync(
      `INSERT INTO drafts (draft_key, body, updated_at) VALUES (?, ?, ?)
       ON CONFLICT(draft_key) DO UPDATE SET body = excluded.body, updated_at = excluded.updated_at`,
      draftKey,
      body,
      Date.now()
    );
  },

  async clearDraft(db: SQLiteDatabase, draftKey: string): Promise<void> {
    if (typeof nativeFileTransferReads?.clearDraft === 'function') {
      await nativeFileTransferReads.clearDraft(draftKey);
      return;
    }
    await db.runAsync(`DELETE FROM drafts WHERE draft_key = ?`, draftKey);
  },

  async upsertPendingLanAction(
    db: SQLiteDatabase,
    row: {
      id: string;
      kind: string;
      peerIdentityId: string;
      groupId?: string | null;
      payloadJson: string;
      createdAt: number;
      lastAttemptAt?: number | null;
      ackedAt?: number | null;
      resetCreatedAt?: boolean;
    }
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertPendingLanAction === 'function') {
      await nativeFileTransferReads.upsertPendingLanAction(JSON.stringify(row));
      return;
    }
    await db.withTransactionAsync(async () => {
      if (row.resetCreatedAt) await db.runAsync('DELETE FROM pending_lan_actions WHERE id = ?', row.id);
      await db.runAsync(
      `INSERT INTO pending_lan_actions
        (id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at, acked_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(id) DO UPDATE SET
         payload_json = excluded.payload_json,
         -- FEAT-02: never refresh created_at on retry/re-enqueue — expiry clocks
         -- (friend request Resend, join Resend) key off the original enqueue time.
         created_at = pending_lan_actions.created_at,
         last_attempt_at = excluded.last_attempt_at,
         acked_at = excluded.acked_at`,
      row.id,
      row.kind,
      row.peerIdentityId,
      row.groupId ?? null,
      row.payloadJson,
      row.createdAt,
      row.lastAttemptAt ?? null,
      row.ackedAt ?? null
      );
    });
  },

  async listOpenPendingLanActions(db: SQLiteDatabase): Promise<
    {
      id: string;
      kind: string;
      peerIdentityId: string;
      groupId: string | null;
      payloadJson: string;
      createdAt: number;
      lastAttemptAt: number | null;
    }[]
  > {
    if (typeof nativeFileTransferReads?.listOpenPendingLanActions === 'function') {
      const rows = JSON.parse(await nativeFileTransferReads.listOpenPendingLanActions()) as Record<string, unknown>[];
      return rows.map((row) => ({
        id: row.id as string,
        kind: row.kind as string,
        peerIdentityId: row.peer_identity_id as string,
        groupId: (row.group_id as string | null) ?? null,
        payloadJson: row.payload_json as string,
        createdAt: row.created_at as number,
        lastAttemptAt: (row.last_attempt_at as number | null) ?? null,
      }));
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM pending_lan_actions WHERE acked_at IS NULL ORDER BY created_at ASC`
    );
    return rows.map((row) => ({
      id: row.id as string,
      kind: row.kind as string,
      peerIdentityId: row.peer_identity_id as string,
      groupId: (row.group_id as string | null) ?? null,
      payloadJson: row.payload_json as string,
      createdAt: row.created_at as number,
      lastAttemptAt: (row.last_attempt_at as number | null) ?? null,
    }));
  },

  async listFlushablePendingLanActions(db: SQLiteDatabase, params: { now: number; cooldownMs: number; friendTtlMs: number; groupJoinTtlMs: number }) {
    const native = nativeFileTransferReads?.listFlushablePendingLanActions;
    if (native) {
      const rows = JSON.parse(await native(params.now, params.cooldownMs, params.friendTtlMs, params.groupJoinTtlMs)) as Record<string, unknown>[];
      return rows.map((row) => ({ id: row.id as string, kind: row.kind as string, peerIdentityId: row.peer_identity_id as string,
        groupId: (row.group_id as string | null) ?? null, payloadJson: row.payload_json as string, createdAt: row.created_at as number,
        lastAttemptAt: (row.last_attempt_at as number | null) ?? null }));
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT id, kind, peer_identity_id, group_id, payload_json, created_at, last_attempt_at FROM pending_lan_actions
       WHERE acked_at IS NULL AND (last_attempt_at IS NULL OR last_attempt_at <= ?)
         AND (kind != 'friend_request' OR created_at >= ?) AND (kind != 'group_join_request' OR created_at >= ?)
       ORDER BY created_at ASC`, params.now - params.cooldownMs, params.now - params.friendTtlMs, params.now - params.groupJoinTtlMs);
    return rows.map((row) => ({ id: row.id as string, kind: row.kind as string, peerIdentityId: row.peer_identity_id as string,
      groupId: (row.group_id as string | null) ?? null, payloadJson: row.payload_json as string, createdAt: row.created_at as number,
      lastAttemptAt: (row.last_attempt_at as number | null) ?? null }));
  },

  async claimRoutablePendingLanActions(db: SQLiteDatabase, params: {
    ownerIdentityId: string; now: number; cooldownMs: number; friendTtlMs: number; groupJoinTtlMs: number;
    discoveryWindowMs: number; inboundWindowMs: number; excludedIds: string[];
  }): Promise<Array<{
    id: string; kind: string; peerIdentityId: string; groupId: string | null; payloadJson: string;
    createdAt: number; lastAttemptAt: number | null; prefix: string; host?: string; port?: number; claimedAt: number;
  }> | null> {
    const native = nativeFileTransferReads?.claimRoutablePendingLanActions;
    if (!native) return null;
    const rows = JSON.parse(await native(JSON.stringify({ ...params, excludedIdsJson: JSON.stringify(params.excludedIds) }))) as Array<Record<string, unknown>>;
    return rows.map((row) => ({
      id: row.id as string, kind: row.kind as string, peerIdentityId: row.peerIdentityId as string,
      groupId: (row.groupId as string | null) ?? null, payloadJson: row.payloadJson as string,
      createdAt: row.createdAt as number, lastAttemptAt: (row.lastAttemptAt as number | null) ?? null,
      prefix: row.prefix as string, host: typeof row.host === 'string' ? row.host : undefined,
      port: typeof row.port === 'number' ? row.port : undefined, claimedAt: row.claimedAt as number,
    }));
  },

  async getPendingLanActionCreatedAt(db: SQLiteDatabase, kind: string, targetId: string, group: boolean, newest = false): Promise<number | null> {
    if (nativeFileTransferReads?.getPendingLanActionCreatedAt) return nativeFileTransferReads.getPendingLanActionCreatedAt(kind, targetId, group, newest);
    const column = group ? 'group_id' : 'peer_identity_id';
    const order = newest ? 'DESC' : 'ASC';
    const row = await db.getFirstAsync<{ created_at: number }>(`SELECT created_at FROM pending_lan_actions WHERE kind = ? AND ${column} = ? AND acked_at IS NULL ORDER BY created_at ${order} LIMIT 1`, kind, targetId);
    return row?.created_at ?? null;
  },

  async hasAnyGroupJoinRequest(db: SQLiteDatabase, groupId: string): Promise<boolean> {
    if (nativeFileTransferReads?.hasAnyGroupJoinRequest) return nativeFileTransferReads.hasAnyGroupJoinRequest(groupId);
    return !!(await db.getFirstAsync<{ present: number }>(`SELECT 1 AS present FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? LIMIT 1`, groupId));
  },

  async evaluateInboundGroupInviteNative(input: {
    ownerIdentityId: string;
    groupId: string;
    senderIdentityId: string;
    inviterIdentityId: string;
    inviterPublicKey?: string;
    expiredAt: number;
    grantChain?: unknown[];
  }): Promise<'accept' | 'already_member' | 'ignored' | null> {
    if (typeof nativeFileTransferReads?.evaluateInboundGroupInviteNative !== 'function') return null;
    const result = await nativeFileTransferReads.evaluateInboundGroupInviteNative(JSON.stringify(input));
    return result === 'accept' || result === 'already_member' || result === 'ignored' ? result : null;
  },

  async processInboundGroupInviteNative(input: {
    ownerIdentityId: string;
    senderIdentityId: string;
    invite: unknown;
    now: number;
  }): Promise<{ kind: 'ignored' | 'group_joined' | 'join_after_lan_bound_check'; groupId?: string } | null> {
    if (Platform.OS !== 'android' || typeof nativeFileTransferReads?.processInboundGroupInviteNative !== 'function') return null;
    const result = await nativeFileTransferReads.processInboundGroupInviteNative(JSON.stringify(input));
    if (!result) return null;
    const parsed = JSON.parse(result) as { kind?: string; groupId?: string };
    if (parsed.kind === 'ignored') return { kind: 'ignored' };
    if (parsed.kind === 'group_joined' && typeof parsed.groupId === 'string' && parsed.groupId.trim()) {
      return { kind: 'group_joined', groupId: parsed.groupId.trim() };
    }
    if (parsed.kind === 'join_after_lan_bound_check') return { kind: 'join_after_lan_bound_check' };
    return null;
  },

  async expirePendingGroupJoinRequests(db: SQLiteDatabase, groupId: string): Promise<void> {
    if (nativeFileTransferReads?.expirePendingGroupJoinRequests) return nativeFileTransferReads.expirePendingGroupJoinRequests(groupId);
    await db.runAsync(`DELETE FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? AND acked_at IS NULL`, groupId);
  },

  async deletePendingGroupJoinRequestsExcept(db: SQLiteDatabase, groupId: string, actionId: string): Promise<void> {
    if (nativeFileTransferReads?.deletePendingGroupJoinRequestsExcept) {
      return nativeFileTransferReads.deletePendingGroupJoinRequestsExcept(groupId, actionId);
    }
    await db.runAsync(
      `DELETE FROM pending_lan_actions WHERE kind = 'group_join_request' AND group_id = ? AND id != ?`,
      groupId,
      actionId
    );
  },

  async ackPendingGroupJoinRequests(db: SQLiteDatabase, groupId: string, now = Date.now()): Promise<void> {
    if (nativeFileTransferReads?.ackPendingGroupJoinRequests) return nativeFileTransferReads.ackPendingGroupJoinRequests(groupId, now);
    await db.runAsync(`UPDATE pending_lan_actions SET acked_at = ? WHERE kind = 'group_join_request' AND group_id = ? AND acked_at IS NULL`, now, groupId);
  },

  async completePendingLanAction(db: SQLiteDatabase, id: string, acknowledge: boolean, now = Date.now()): Promise<void> {
    if (typeof nativeFileTransferReads?.completePendingLanAction === 'function') {
      await nativeFileTransferReads.completePendingLanAction(id, now, acknowledge);
      return;
    }
    await db.runAsync(
      `UPDATE pending_lan_actions SET last_attempt_at = ?, acked_at = CASE WHEN ? = 1 THEN ? ELSE acked_at END WHERE id = ?`,
      now, acknowledge ? 1 : 0, now, id
    );
  },

  async completePendingLanActions(db: SQLiteDatabase, actions: Array<{ id: string; acknowledge: boolean }>, now = Date.now()): Promise<boolean> {
    const native = nativeFileTransferReads?.completePendingLanActions;
    if (native) {
      await native(JSON.stringify(actions), now);
      return true;
    }
    await db.withTransactionAsync(async () => {
      for (const action of actions) {
        await db.runAsync(
          `UPDATE pending_lan_actions SET last_attempt_at = ?, acked_at = CASE WHEN ? = 1 THEN ? ELSE acked_at END WHERE id = ? AND last_attempt_at = ? AND acked_at IS NULL`,
          now, action.acknowledge ? 1 : 0, now, action.id, now
        );
      }
    });
    return false;
  },

  async claimPendingLanAction(db: SQLiteDatabase, id: string, expectedLastAttemptAt: number | null, now: number, cooldownMs: number): Promise<boolean> {
    if (nativeFileTransferReads?.claimPendingLanAction) return nativeFileTransferReads.claimPendingLanAction(id, expectedLastAttemptAt, now, cooldownMs);
    const result = await db.runAsync(
      `UPDATE pending_lan_actions SET last_attempt_at = ? WHERE id = ? AND acked_at IS NULL
       AND ((? IS NULL AND last_attempt_at IS NULL) OR (? IS NOT NULL AND last_attempt_at = ?))
       AND (last_attempt_at IS NULL OR last_attempt_at <= ?)`,
      now, id, expectedLastAttemptAt, expectedLastAttemptAt, expectedLastAttemptAt, now - cooldownMs);
    return (result.changes ?? 0) > 0;
  },

  async claimPendingLanActions(db: SQLiteDatabase, actions: Array<{ id: string; lastAttemptAt: number | null }>, now: number, cooldownMs: number): Promise<string[] | null> {
    const native = nativeFileTransferReads?.claimPendingLanActions;
    if (native) return JSON.parse(await native(JSON.stringify(actions), now, cooldownMs)) as string[];
    const claimed: string[] = [];
    for (const action of actions) {
      if (await this.claimPendingLanAction(db, action.id, action.lastAttemptAt, now, cooldownMs)) claimed.push(action.id);
    }
    return claimed;
  },

  async ackPendingLanAction(db: SQLiteDatabase, id: string): Promise<void> {
    if (typeof nativeFileTransferReads?.ackPendingLanAction === 'function') {
      await nativeFileTransferReads.ackPendingLanAction(id, Date.now());
      return;
    }
    await db.runAsync(
      `UPDATE pending_lan_actions SET acked_at = ? WHERE id = ?`,
      Date.now(),
      id
    );
  },

  async ackPendingLanByKindPeer(
    db: SQLiteDatabase,
    kind: string,
    peerIdentityId: string
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.ackPendingLanByKindPeer === 'function') {
      await nativeFileTransferReads.ackPendingLanByKindPeer(kind, peerIdentityId, Date.now());
      return;
    }
    await db.runAsync(
      `UPDATE pending_lan_actions SET acked_at = ?
       WHERE kind = ? AND peer_identity_id = ? AND acked_at IS NULL`,
      Date.now(),
      kind,
      peerIdentityId
    );
  },

  async upsertGroupJoinRequest(
    db: SQLiteDatabase,
    row: {
      groupId: string;
      requesterIdentityId: string;
      publicKey: string;
      grantPublicKey?: string;
      encPublicKey?: string;
      nickname: string;
      installationId: string;
      createdAt: number;
      replyHost?: string | null;
      replyPort?: number | null;
    }
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.upsertGroupJoinRequest === 'function') {
      await nativeFileTransferReads.upsertGroupJoinRequest(JSON.stringify(row));
      return;
    }
    await db.runAsync(
      `INSERT INTO group_join_requests
        (group_id, requester_identity_id, public_key, grant_public_key, enc_public_key, nickname, installation_id, created_at,
         reply_host, reply_port)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
       ON CONFLICT(group_id, requester_identity_id) DO UPDATE SET
         public_key = excluded.public_key,
         grant_public_key = CASE
           WHEN excluded.grant_public_key != '' THEN excluded.grant_public_key
           ELSE group_join_requests.grant_public_key
         END,
         enc_public_key = CASE
           WHEN excluded.enc_public_key != '' THEN excluded.enc_public_key
           ELSE group_join_requests.enc_public_key
         END,
         nickname = excluded.nickname,
         installation_id = excluded.installation_id,
         reply_host = COALESCE(excluded.reply_host, group_join_requests.reply_host),
         reply_port = COALESCE(excluded.reply_port, group_join_requests.reply_port)`,
      row.groupId,
      row.requesterIdentityId,
      row.publicKey,
      row.grantPublicKey ?? '',
      row.encPublicKey ?? '',
      row.nickname,
      row.installationId,
      row.createdAt,
      row.replyHost ?? null,
      row.replyPort && row.replyPort > 0 ? row.replyPort : null
    );
  },

  async listGroupJoinRequests(
    db: SQLiteDatabase,
    groupId: string
  ): Promise<
    {
      groupId: string;
      requesterIdentityId: string;
      publicKey: string;
      grantPublicKey: string;
      encPublicKey: string;
      nickname: string;
      installationId: string;
      createdAt: number;
      replyHost: string | null;
      replyPort: number | null;
    }[]
  > {
    if (typeof nativeFileTransferReads?.listGroupJoinRequests === 'function') {
      const rows = JSON.parse(await nativeFileTransferReads.listGroupJoinRequests(groupId)) as Record<string, unknown>[];
      return rows.map((row) => ({
        groupId: row.group_id as string,
        requesterIdentityId: row.requester_identity_id as string,
        publicKey: row.public_key as string,
        grantPublicKey: (row.grant_public_key as string | undefined) ?? '',
        encPublicKey: (row.enc_public_key as string | undefined) ?? '',
        nickname: row.nickname as string,
        installationId: row.installation_id as string,
        createdAt: row.created_at as number,
        replyHost: (row.reply_host as string | null) ?? null,
        replyPort: typeof row.reply_port === 'number' && row.reply_port > 0 ? row.reply_port : null,
      }));
    }
    const rows = await db.getAllAsync<Record<string, unknown>>(
      `SELECT * FROM group_join_requests WHERE group_id = ? ORDER BY created_at ASC`,
      groupId
    );
    return rows.map((row) => ({
      groupId: row.group_id as string,
      requesterIdentityId: row.requester_identity_id as string,
      publicKey: row.public_key as string,
      grantPublicKey: (row.grant_public_key as string | undefined) ?? '',
      encPublicKey: (row.enc_public_key as string | undefined) ?? '',
      nickname: row.nickname as string,
      installationId: row.installation_id as string,
      createdAt: row.created_at as number,
      replyHost: (row.reply_host as string | null) ?? null,
      replyPort:
        typeof row.reply_port === 'number' && row.reply_port > 0
          ? row.reply_port
          : null,
    }));
  },

  async deleteGroupJoinRequest(
    db: SQLiteDatabase,
    groupId: string,
    requesterIdentityId: string
  ): Promise<void> {
    if (typeof nativeFileTransferReads?.deleteGroupJoinRequest === 'function') {
      await nativeFileTransferReads.deleteGroupJoinRequest(groupId, requesterIdentityId);
      return;
    }
    await db.runAsync(
      `DELETE FROM group_join_requests WHERE group_id = ? AND requester_identity_id = ?`,
      groupId,
      requesterIdentityId
    );
  },
};
