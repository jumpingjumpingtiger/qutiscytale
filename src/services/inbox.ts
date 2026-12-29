import type { SQLiteDatabase } from 'expo-sqlite';
import { LanTransportNative, type LanAckPayload, type LanInboundMessage } from 'lan-transport';
import { Platform } from 'react-native';

import { repo } from '@/db/repository';
import { ensureIdentitySigningKeyAvailable, signWithIdentityKey } from '@/db/secure-keys';
import { joinGroupFromInvite } from '@/services/groups';
import { getGroupViewRecordStatus } from '@/services/group-view-sync';
import { sendSystemToPeer } from '@/services/lan-system';
import { lanTransport } from '@/services/lan-transport';
import { acceptFriendLocal, upsertDiscoveredContact } from '@/services/messaging';
import { recordInboundTraffic } from '@/services/channel-online';
import { sendStoredMessageReceiptNative } from '@/services/native-chat-commit';
import { isChatTargetBlocked } from '@/services/chat-blocks';
import {
  isWireEnvelopeV2,
  openP2pBody,
} from '@/services/p2p-envelope';
import { parseSystemPayload, SYS } from '@/services/system-protocol';
import type {
  Contact,
  DiscoveredGroup,
  DiscoveredPeer,
  GroupInvitePayload,
  GroupType,
} from '@/types/models';
import type { RejectReasonCode } from '@/types/protocol';
import { deriveIdentityId, sha256Hex, verifySignature } from '@/utils/crypto';
import { createConversationId, createGroupConversationId } from '@/utils/ids';
import { diag, shortId } from '@/utils/diag';

/**
 * agent.14 §1.4: decode/auth failure on receive → reply with a reject so the
 * sender's outbox stops hammering us, but do NOT delete the friendship /
 * membership just because decrypt failed — only escalate to an eligibility
 * reason (`not_friend` / `left_group`, non-retryable) when we ourselves
 * already hold a relation stub proving the relation is gone. Otherwise this
 * stays a generic decode_failed/auth_failed, retryable, paused delivery.
 */
async function sendDecryptFailureReject(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  envelope: LanInboundMessage;
  defaultReasonCode: 'decode_failed' | 'auth_failed';
}): Promise<void> {
  const { db, envelope } = params;
  let reasonCode: RejectReasonCode = params.defaultReasonCode;
  let retryable = true;
  try {
    const { matchRelationStub, reasonCodeForStub } = await import('@/services/relation-stubs');
    if (envelope.groupId) {
      const groupStub = await matchRelationStub({
        db,
        selfIdentityId: params.selfIdentityId,
        peerOrGroupId: envelope.groupId,
        relationType: 'group',
      });
      if (groupStub) {
        reasonCode = reasonCodeForStub('group');
        retryable = false;
      }
    }
    if (reasonCode === params.defaultReasonCode) {
      const friendStub = await matchRelationStub({
        db,
        selfIdentityId: params.selfIdentityId,
        peerOrGroupId: envelope.senderIdentityId,
        relationType: 'friend',
      });
      if (friendStub) {
        reasonCode = reasonCodeForStub('friend');
        retryable = false;
      }
    }
  } catch {
    // best-effort stub lookup — fall back to the generic reason.
  }
  try {
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: envelope.senderIdentityId,
      prefix: SYS.reject,
      body: {
        targetMessageId: envelope.messageId,
        reasonCode,
        retryable,
      },
    });
  } catch {
    // best-effort
  }
}

export type InboundHandleResult =
  | { kind: 'message' }
  | { kind: 'friend_accepted'; peerIdentityId: string; nativeCommitted?: boolean }
  | { kind: 'friend_incoming'; peerIdentityId: string; nativeCommitted?: boolean }
  | { kind: 'friend_rejected'; peerIdentityId: string; nativeCommitted?: boolean }
  | { kind: 'group_joined'; groupId: string; nativeCommitted?: boolean }
  | { kind: 'group_join_pending'; groupId: string; nativeCommitted?: boolean }
  | { kind: 'group_announce'; group: DiscoveredGroup }
  | { kind: 'nickname_updated'; peerIdentityId: string; nickname: string }
  | { kind: 'group_member_nickname_updated'; groupId: string }
  /** Roster / view changed (leave or anti-entropy) — UI must bumpInbox. */
  | { kind: 'group_roster_changed'; groupId: string }
  | { kind: 'system_projection_changed' }
  | { kind: 'ignored' };

type NativeInboundSenderContext = {
  authorized: boolean;
  contact: Record<string, unknown> | null;
  senderPublicKey: string;
  signatureInvalid: boolean;
  peerBlocked: boolean;
  groupBlocked: boolean;
};

/**
 * Persist an inbound LAN message and emit delivered ACK when applicable.
 * New group members still only receive messages from join time onward
 * (no history backfill by product boundary).
 */

/** Suppress repeat decrypt-fail logs/rejects for the same wire messageId. */
const recentDecryptFailAt = new Map<string, number>();
const DECRYPT_FAIL_DEDUP_MS = 120_000;

export async function handleInboundMessage(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  selfNickname: string;
  selfInstallationId: string;
  envelope: LanInboundMessage;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<InboundHandleResult> {
  const { db, selfIdentityId, selfInstallationId, envelope } = params;

  if (envelope.senderIdentityId === selfIdentityId) {
    return { kind: 'ignored' };
  }

  let duplicateState: Awaited<ReturnType<typeof repo.getInboundDuplicateState>> | null = null;
  if (Platform.OS === 'android') {
    if (!envelope.__nativeInbox?.duplicateChecked) {
      const duplicateResult = await repo.recoverDuplicateInboundMessage(
        selfIdentityId,
        envelope.messageId,
        envelope.senderIdentityId,
        envelope.messageType,
      );
      if (duplicateResult === 'handled') return { kind: 'ignored' };
      if (duplicateResult === null) duplicateState = await repo.getInboundDuplicateState(db, envelope.messageId);
    }
  } else {
    duplicateState = await repo.getInboundDuplicateState(db, envelope.messageId);
  }

  const existing = duplicateState?.message;
  if (existing) {
    // A duplicate completed delivery still needs another receipt — otherwise
    // the sender can sit on "sent" forever after a lost first receipt.
    if (
      envelope.messageType !== 'system' &&
      existing.senderIdentityId === envelope.senderIdentityId
    ) {
      const transferStatus = duplicateState?.fileTransferStatus ?? null;
      // Text is complete once stored. A file receipt is withheld until the
      // complete byte stream has passed its final SHA-256 check.
      if (existing.messageType !== 'file' || transferStatus === 'completed') {
        await sendMessageReceipt({
          db,
          selfIdentityId,
          targetMessageId: existing.messageId,
          ackTo: existing.senderIdentityId,
          ackType: existing.groupId ? 'received' : 'delivered',
        });
      } else {
        if (Platform.OS === 'android' && repo.hasNativeInboundMessageCommit()) {
          // Android re-reads descriptors from the durable message row and
          // starts the native pull queue; no plaintext descriptor crosses RN.
          void sendMessageReceipt({
            db,
            selfIdentityId,
            targetMessageId: existing.messageId,
            ackTo: existing.senderIdentityId,
            ackType: 'descriptor_received',
          });
          const { flushPendingChatFilePulls } = await import('@/services/chat-files');
          await flushPendingChatFilePulls({ db, selfIdentityId, discoveredPeers: [] });
        } else {
          const { handleInboundChatFileMessage } = await import('@/services/chat-files');
          await handleInboundChatFileMessage({
            db,
            selfIdentityId,
            message: existing,
            senderIdentityId: existing.senderIdentityId,
            discoveredPeers: params.discoveredPeers,
          });
        }
      }
    }
    return { kind: 'ignored' };
  }

  if (envelope.messageType === 'system') {
    return handleSystemEnvelope(params);
  }

  const isGroup = Boolean(envelope.groupId);
  const nativeSenderContextRaw = envelope.__nativeInbox?.senderContext
    ? JSON.stringify(envelope.__nativeInbox.senderContext)
    : await repo.getInboundSenderContext(db, {
      ownerId: selfIdentityId,
      senderId: envelope.senderIdentityId,
      groupId: envelope.groupId ?? null,
      digest: envelope.messageDigest,
      signature: envelope.sendSignature,
    });
  const nativeSenderContext: NativeInboundSenderContext | null = nativeSenderContextRaw
    ? JSON.parse(nativeSenderContextRaw) as NativeInboundSenderContext
    : null;
  const rawContact = nativeSenderContext?.contact;
  const peerBlocked = nativeSenderContext
    ? nativeSenderContext.peerBlocked
    : await isChatTargetBlocked(db, selfIdentityId, 'peer', envelope.senderIdentityId);
  const groupBlocked = envelope.groupId
    ? nativeSenderContext
      ? nativeSenderContext.groupBlocked
      : await isChatTargetBlocked(db, selfIdentityId, 'group', envelope.groupId)
    : false;
  if (peerBlocked || groupBlocked) {
    // Stop business-layer retries while keeping the blocked chat's stored
    // history intact. Android reads both block flags with sender authorization;
    // other platforms retain the repository fallback.
    await sendSystemToPeer({
      db,
      selfIdentityId,
      selfInstallationId,
      peerIdentityId: envelope.senderIdentityId,
      prefix: SYS.reject,
      body: {
        targetMessageId: envelope.messageId,
        reasonCode: peerBlocked ? 'blocked' : 'left_group',
        retryable: false,
      },
    }).catch(() => undefined);
    return { kind: 'ignored' };
  }
  const contact: Contact | null = rawContact ? {
    identityId: String(rawContact.identity_id ?? ''),
    publicKey: String(rawContact.public_key ?? ''),
    encPublicKey: String(rawContact.enc_public_key ?? ''),
    nickname: String(rawContact.nickname ?? ''),
    remark: rawContact.remark == null ? null : String(rawContact.remark),
    status: String(rawContact.status ?? 'discovered') as Contact['status'],
    installationId: rawContact.installation_id == null ? null : String(rawContact.installation_id),
    lastSeenAt: rawContact.last_seen_at == null ? null : Number(rawContact.last_seen_at),
    createdAt: Number(rawContact.created_at ?? 0),
    updatedAt: Number(rawContact.updated_at ?? 0),
  } : nativeSenderContext ? null : await repo.getContact(db, envelope.senderIdentityId);

  if (nativeSenderContext && !nativeSenderContext.authorized) {
    if (!isGroup) {
      console.warn('[inbox] drop p2p: contact not accepted', envelope.senderIdentityId, contact?.status ?? 'missing');
    }
    return { kind: 'ignored' };
  }
  if (!nativeSenderContext && !isGroup) {
    if (!contact || contact.status !== 'accepted') {
      console.warn(
        '[inbox] drop p2p: contact not accepted',
        envelope.senderIdentityId,
        contact?.status ?? 'missing'
      );
      return { kind: 'ignored' };
    }
  } else if (!nativeSenderContext && envelope.groupId) {
    const group = await repo.getGroup(db, envelope.groupId);
    if (!group) {
      return { kind: 'ignored' };
    }
    // Join/leave rotate can leave peers on divergent epochs when sync broadcast
    // misses a device. Ciphertext is still plaintext in v1 — do not drop chat.
    if (
      envelope.groupEpoch != null &&
      Number(envelope.groupEpoch) !== Number(group.groupEpoch)
    ) {
      console.warn(
        '[inbox] group epoch mismatch; accepting authenticated message',
        envelope.groupId,
        envelope.groupEpoch,
        group.groupEpoch
      );
    }
  }

  let senderPublicKey = nativeSenderContext?.senderPublicKey || contact?.publicKey || null;
  if (!nativeSenderContext && !senderPublicKey && envelope.groupId) {
    senderPublicKey = await repo.getGroupMemberPublicKey(db, envelope.groupId, envelope.senderIdentityId);
  }

  const signatureInvalid = nativeSenderContext?.signatureInvalid ?? false;
  if (signatureInvalid) {
    console.warn('[inbox] signature verify failed', envelope.messageId, envelope.senderIdentityId);
    await sendDecryptFailureReject({ db, selfIdentityId, selfInstallationId: params.selfInstallationId, envelope, defaultReasonCode: 'auth_failed' });
    return { kind: 'ignored' };
  }
  if (!nativeSenderContext && senderPublicKey && envelope.messageDigest && envelope.sendSignature) {
    const ok = await verifySignature(
      envelope.messageDigest,
      envelope.sendSignature,
      senderPublicKey
    );
    if (!ok) {
      console.warn(
        '[inbox] signature verify failed',
        envelope.messageId,
        envelope.senderIdentityId
      );
      // agent.14 §1.4: auth_failed → paused (not eligibility) unless a
      // relation stub says we already know this peer/group is gone.
      await sendDecryptFailureReject({
        db,
        selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        envelope,
        defaultReasonCode: 'auth_failed',
      });
      return { kind: 'ignored' };
    }
  }

  let plaintext = envelope.ciphertext;
  let inboundMismatchGen: string | undefined;
  try {
    // agent.27 pairwise group wire: keyId|seq|ciphertext
    if (
      envelope.groupId &&
      typeof envelope.ciphertext === 'string' &&
      /^[0-9a-f]{16}\|\d+\|/i.test(envelope.ciphertext)
    ) {
      const { openGroupPeerBody } = await import('@/services/group-peer-session');
      plaintext = await openGroupPeerBody({
        db,
        selfIdentityId,
        selfPublicKey: params.selfPublicKey,
        peerIdentityId: envelope.senderIdentityId,
        groupId: envelope.groupId,
        messageId: envelope.messageId,
        wire: envelope.ciphertext,
      });
    } else if (isWireEnvelopeV2(envelope.ciphertext)) {
      const parsedHeader = JSON.parse(envelope.ciphertext) as {
        h?: { outerType?: string; fromIdentityId?: string };
      };
      const { diag, shortId } = await import('@/utils/diag');
      diag('crypto/p2p', 'open-begin', {
        mode: parsedHeader.h?.outerType ?? '?',
        from: shortId(envelope.senderIdentityId),
        msg: shortId(envelope.messageId),
      });
      let openSession:
        | ((args: {
            sealed: string;
            fromIdentityId: string;
            ratchetDhPub?: string;
            ratchetN?: number;
            ratchetPn?: number;
            aad?: string;
          }) => Promise<string>)
        | undefined;
      if (parsedHeader.h?.outerType === 'session' &&
        !(Platform.OS === 'android' && LanTransportNative?.openP2pEnvelopeNative)) {
        const { ensureP2pSession, sessionOpen } = await import('@/services/p2p-session');
        const session = await ensureP2pSession({
          db,
          selfIdentityId,
          peerIdentityId: envelope.senderIdentityId,
        });
        openSession = (args) =>
          sessionOpen({
            db,
            session,
            sealed: args.sealed,
            theirDhPub: args.ratchetDhPub,
            n: args.ratchetN ?? 0,
            pn: args.ratchetPn,
            aad: args.aad,
          });
      }
      const inner = envelope.__nativeInbox?.openedInner ?? await openP2pBody({
        wire: envelope.ciphertext,
        recipientIdentityId: selfIdentityId,
        openSession,
      });
      if (inner.innerType === 'group_content' && envelope.groupId) {
        const group = await repo.getGroup(db, envelope.groupId);
        if (!group) return { kind: 'ignored' };
        if (!inner.groupLayerCiphertext) return { kind: 'ignored' };
        const {
          ensureBdInitLoaded,
          getMemoryGroupKey,
          deriveMessageKeyFromInit,
          openCommittedGroupMessage,
        } = await import('@/services/group-crypto');
        const genId = inner.generationId;
        const msgId = inner.messageId || envelope.messageId;
        if (!genId || typeof inner.groupSeq !== 'number') throw new Error('group message metadata missing');
        const nativePlaintext = await openCommittedGroupMessage({
          groupId: envelope.groupId,
          senderIdentityId: envelope.senderIdentityId,
          messageId: msgId,
          generationId: genId,
          sequence: inner.groupSeq,
          wire: inner.groupLayerCiphertext,
        });
        if (nativePlaintext?.kind === 'opened') {
          plaintext = nativePlaintext.plaintext;
        } else if (nativePlaintext?.kind === 'generation-mismatch') {
          inboundMismatchGen = genId;
          throw new Error('group generation mismatch');
        } else if (nativePlaintext?.kind === 'missing-key') {
          throw new Error('group init key missing');
        } else {
          await ensureBdInitLoaded(db, envelope.groupId);
          const mem = getMemoryGroupKey(envelope.groupId);
          if (!mem || mem.generationId !== genId) {
            if (mem && mem.generationId !== genId) inboundMismatchGen = genId;
            throw new Error('group init key missing or generation mismatch');
          }
          const { aeadDecryptUtf8 } = await import('@/utils/aead');
          const { toHex } = await import('@/utils/crypto');
          const mk = deriveMessageKeyFromInit(toHex(mem.groupInitKey), genId, envelope.senderIdentityId, inner.groupSeq);
          plaintext = aeadDecryptUtf8(mk, inner.groupLayerCiphertext, `${genId}|${msgId}|${inner.groupSeq}`);
        }
      } else if (inner.innerType === 'p2p_content' || inner.innerType === 'system') {
        plaintext = inner.body;
      } else if (inner.groupLayerCiphertext && envelope.groupId) {
        // Old packed shape without generationId — unsupported after legacy removal.
        throw new Error('unsupported group ciphertext (no generation)');
      } else {
        plaintext = inner.body;
      }
    } else if (envelope.groupId && envelope.protocolVersion >= 2) {
      // Group-layer wire (no P2P outer): packed v2 JSON with BD generation.
      const group = await repo.getGroup(db, envelope.groupId);
      if (!group) return { kind: 'ignored' };
      const { parseStoredGroupCipher } = await import('@/services/group-wire');
      const {
        ensureBdInitLoaded,
        getMemoryGroupKey,
        deriveMessageKeyFromInit,
        openCommittedGroupMessage,
      } = await import('@/services/group-crypto');
      const stored = parseStoredGroupCipher(envelope.ciphertext);
      const genId = stored.generationId;
      if (!genId || typeof stored.groupSeq !== 'number') throw new Error('group message metadata missing');
      const nativePlaintext = await openCommittedGroupMessage({
        groupId: envelope.groupId,
        senderIdentityId: envelope.senderIdentityId,
        messageId: envelope.messageId,
        generationId: genId,
        sequence: stored.groupSeq,
        wire: stored.layer,
      });
      if (nativePlaintext?.kind === 'opened') {
        plaintext = nativePlaintext.plaintext;
      } else if (nativePlaintext?.kind === 'generation-mismatch') {
        inboundMismatchGen = genId;
        throw new Error('group generation mismatch');
      } else if (nativePlaintext?.kind === 'missing-key') {
        throw new Error('group init key missing');
      } else {
        await ensureBdInitLoaded(db, envelope.groupId);
        const mem = getMemoryGroupKey(envelope.groupId);
        if (!mem || mem.generationId !== genId) {
          if (mem && mem.generationId !== genId) inboundMismatchGen = genId;
          throw new Error('group init key missing or generation mismatch');
        }
        const { aeadDecryptUtf8 } = await import('@/utils/aead');
        const { toHex } = await import('@/utils/crypto');
        const mk = deriveMessageKeyFromInit(toHex(mem.groupInitKey), genId, envelope.senderIdentityId, stored.groupSeq);
        plaintext = aeadDecryptUtf8(mk, stored.layer, `${genId}|${envelope.messageId}|${stored.groupSeq}`);
      }
    }
  } catch (e) {
    const last = recentDecryptFailAt.get(envelope.messageId) ?? 0;
    const now = Date.now();
    if (now - last < DECRYPT_FAIL_DEDUP_MS) {
      return { kind: 'ignored' };
    }
    recentDecryptFailAt.set(envelope.messageId, now);
    console.warn('[inbox] decrypt failed', envelope.messageId, e);
    if (inboundMismatchGen && envelope.groupId) {
      // agent.27: BD heal retired; drop mismatched legacy BD ciphertext.
      return { kind: 'ignored' };
    }
    const errMsg = e instanceof Error ? e.message : String(e);
    const gpeerHelloPending =
      Boolean(envelope.groupId) &&
      (errMsg.includes('Group peer hello not completed') ||
        errMsg.includes('group-peer hello timeout'));
    if (gpeerHelloPending) {
      // Hello still racing — do not pause sender outbox / clear P2P; peer will
      // retransmit after session installs (or next seal wait succeeds).
      return { kind: 'ignored' };
    }
    try {
      const { clearP2pSession } = await import('@/services/p2p-session');
      await clearP2pSession(envelope.senderIdentityId, selfIdentityId, db);
    } catch {
      // ignore
    }
    // agent.14 §1.4: decode_failed → paused reject (not auto unfriend/unmember)
    // unless a relation stub proves we already know the relation is gone.
    await sendDecryptFailureReject({
      db,
      selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      envelope,
      defaultReasonCode: 'decode_failed',
    });
    return { kind: 'ignored' };
  }

  const conversationId =
    envelope.conversationId ??
    (isGroup && envelope.groupId
      ? createGroupConversationId(envelope.groupId)
      : await createConversationId(selfIdentityId, envelope.senderIdentityId));
  const nativeAndroidInbound = Platform.OS === 'android' && repo.hasNativeInboundMessageCommit();

  // BUG-19: a successfully-decoded inbound message is proof the sender is
  // reachable right now — feed the liveness tracker so their online dot stays
  // lit even if NSD discovery hasn't refreshed their entry yet.
  // Current Android binaries record authenticated inbound liveness together
  // with the native message commit. Keep the bridge-based fallback for iOS
  // and older Android modules.
  if (!repo.hasNativeInboundMessageCommit()) {
    recordInboundTraffic(envelope.senderIdentityId, envelope.createdAt || Date.now());
  }

  let inboundFileDesc: import('@/types/models').ChatFileDescriptor | null = null;
  let filePreview: string | null = null;
  let layoutMeta: import('@/utils/chat-layout-meta').ChatLayoutMeta | null = null;
  if (envelope.messageType === 'file') {
    if (!nativeAndroidInbound) {
      const {
        parseChatFileDescriptor,
        formatChatFilePreview,
        layoutMetaFromFileDescriptor,
      } = await import('@/services/chat-files');
      inboundFileDesc = parseChatFileDescriptor(plaintext);
      filePreview = formatChatFilePreview(
        inboundFileDesc ?? {
          v: 1,
          fileId: '',
          fileName: 'File',
          fileSize: 0,
          fileHash: '',
          mime: 'application/octet-stream',
        }
      );
      layoutMeta = inboundFileDesc ? layoutMetaFromFileDescriptor(inboundFileDesc) : null;
    }
  }

  const insertedMessage = {
    messageId: envelope.messageId,
    conversationId,
    groupId: envelope.groupId ?? null,
    groupEpoch: envelope.groupEpoch ?? null,
    orderId: envelope.orderId,
    messageType: envelope.messageType,
    messageFrom: envelope.messageFrom,
    messageTo: envelope.messageTo ?? null,
    senderIdentityId: envelope.senderIdentityId,
    senderInstallationId: envelope.senderInstallationId,
    plaintext,
    ciphertext: envelope.ciphertext,
    createdAt: envelope.createdAt,
    deliveryStatus: 'delivered' as const,
    isOutgoing: false,
    ...(layoutMeta ? { layoutMeta } : {}),
  };
  let conversationIsActive = false;
  let sessionCacheKey: string | null = null;
  if (Platform.OS !== 'android') {
    try {
      const { chatCacheKeyForConversation, chatCacheKeyForGroup, isChatSessionActive } = await import('@/utils/chat-session-cache');
      sessionCacheKey = isGroup && envelope.groupId
        ? chatCacheKeyForGroup(envelope.groupId)
        : chatCacheKeyForConversation(conversationId);
      conversationIsActive = isChatSessionActive(sessionCacheKey);
    } catch {
      // Session state is an optimization; unread defaults to incrementing.
    }
  }
  const lastMessagePreview = envelope.messageType === 'file'
    ? filePreview
    : (await import('@/services/chat-reply')).displayTextFromPlaintext(plaintext);
  const persisted = await repo.persistInboundMessage(db, insertedMessage, {
    conversationId,
    kind: isGroup ? 'group' : 'p2p',
    peerIdentityId: isGroup ? null : envelope.senderIdentityId,
    groupId: isGroup ? (envelope.groupId ?? null) : null,
    updatedAt: Date.now(),
    lastMessagePreview,
    incrementUnread: !conversationIsActive,
    inboundFileDescriptor: inboundFileDesc,
    inboundGroupMember: isGroup && envelope.groupId ? {
      groupId: envelope.groupId,
      identityId: envelope.senderIdentityId,
      publicKey: senderPublicKey ?? contact?.publicKey ?? '',
      nickname: contact?.nickname ?? envelope.senderIdentityId.slice(0, 8),
      joinedAt: Date.now(),
    } : null,
  }, selfIdentityId);
  if (!persisted) return { kind: 'ignored' };

  // A message is delivered once it is durably stored. Send its receipt now,
  // before chat cache/unread/roster work can delay the peer's Sent → Delivered
  // update. Keep receipt I/O off the inbound event handler as it uses the
  // same QUIC control stream as other chat traffic.
  if (envelope.messageType !== 'file' && !nativeAndroidInbound) {
    void sendMessageReceipt({
      db,
      selfIdentityId,
      targetMessageId: envelope.messageId,
      ackTo: envelope.senderIdentityId,
      ackType: envelope.groupId ? 'received' : 'delivered',
    });
  }

  if (!(Platform.OS === 'android' && repo.hasNativeInboundMessageCommit())) {
    try {
      const {
        appendChatSessionInboundMessage,
      } = await import('@/utils/chat-session-cache');
      if (sessionCacheKey) appendChatSessionInboundMessage(sessionCacheKey, insertedMessage, !conversationIsActive);
    } catch {
      // open-cache sync is best-effort
    }
  }

  // Learn senders into the roster so Members lists offline + online peers.
  if (isGroup && envelope.groupId && !repo.hasNativeInboundMessageCommit()) {
    if (!(await repo.hasGroupMember(db, envelope.groupId, envelope.senderIdentityId))) {
      await repo.upsertGroupMember(db, {
        groupId: envelope.groupId,
        identityId: envelope.senderIdentityId,
        publicKey: senderPublicKey ?? contact?.publicKey ?? '',
        grantPublicKey: '',
        nickname: contact?.nickname ?? envelope.senderIdentityId.slice(0, 8),
        joinedAt: Date.now(),
      });
    }
  }

  if (envelope.messageType === 'file' && !nativeAndroidInbound) {
    const { handleInboundChatFileMessage } = await import('@/services/chat-files');
    await handleInboundChatFileMessage({
      db,
      selfIdentityId,
      message: {
        messageId: envelope.messageId,
        conversationId,
        groupId: envelope.groupId ?? null,
        groupEpoch: envelope.groupEpoch ?? null,
        orderId: envelope.orderId,
        messageType: 'file',
        messageFrom: envelope.messageFrom,
        messageTo: envelope.messageTo ?? null,
        senderIdentityId: envelope.senderIdentityId,
        senderInstallationId: envelope.senderInstallationId,
        plaintext,
        ciphertext: envelope.ciphertext,
        createdAt: envelope.createdAt,
        deliveryStatus: 'delivered',
        isOutgoing: false,
      },
      senderIdentityId: envelope.senderIdentityId,
      discoveredPeers: params.discoveredPeers,
      transferAlreadyCommitted: repo.hasNativeInboundMessageCommit() && !!inboundFileDesc,
    });
  }

  return { kind: 'message' };
}

async function handleSystemEnvelope(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  selfNickname: string;
  selfInstallationId: string;
  envelope: LanInboundMessage;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<InboundHandleResult> {
  const { db, envelope } = params;
  const nativeControlResult = envelope.__nativeInbox?.nativeControlResult;
  if (nativeControlResult?.kind === 'ignored') return { kind: 'ignored' };
  if (nativeControlResult?.kind === 'projection_changed') return { kind: 'system_projection_changed' };
  if (nativeControlResult?.kind === 'group_join_pending') {
    return { kind: 'group_join_pending', groupId: nativeControlResult.groupId, nativeCommitted: true };
  }
  if (nativeControlResult?.kind === 'group_joined' && typeof nativeControlResult.groupId === 'string' && nativeControlResult.groupId.trim()) {
    return { kind: 'group_joined', groupId: nativeControlResult.groupId.trim(), nativeCommitted: true };
  }
  if (nativeControlResult?.kind === 'group_roster_changed' && typeof nativeControlResult.groupId === 'string' && nativeControlResult.groupId.trim()) {
    return { kind: 'group_roster_changed', groupId: nativeControlResult.groupId.trim() };
  }
  if (nativeControlResult?.kind === 'friend_rejected') return { ...nativeControlResult, nativeCommitted: true };
  if (nativeControlResult?.kind === 'friend_accepted') return { ...nativeControlResult, nativeCommitted: true };
  if (nativeControlResult?.kind === 'friend_incoming') return { ...nativeControlResult, nativeCommitted: true };
  if (nativeControlResult?.kind === 'nickname_updated') return nativeControlResult;
  if (nativeControlResult?.kind === 'group_member_nickname_updated') return nativeControlResult;
  let text = envelope.ciphertext;

  // Native Android ingress may already have opened this ratchet envelope.
  // Reuse its result so a compatibility control message does not consume the
  // same ratchet packet twice while crossing the native/RN boundary.
  const nativeOpenedInner = envelope.__nativeInbox?.openedInner;
  if (nativeOpenedInner) {
    if (nativeOpenedInner.innerType === 'system') text = nativeOpenedInner.body;
  } else {
    // Open P2P envelope if system was sealed (agent.14).
    try {
      const { isWireEnvelopeV2, openP2pBody } = await import('@/services/p2p-envelope');
      if (isWireEnvelopeV2(text)) {
        const inner = await openP2pBody({ wire: text, recipientIdentityId: params.selfIdentityId });
        if (inner.innerType === 'system') text = inner.body;
      }
    } catch {
      // fall through to plaintext system parse
    }
  }

  const { handleControlSystemMessage } = await import('@/services/protocol-control');
  const control = await handleControlSystemMessage({
    db,
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    text,
    senderIdentityId: envelope.senderIdentityId,
    discoveredPeers: params.discoveredPeers,
  });
  if (control.kind === 'friend_rejected') {
    return { kind: 'friend_rejected', peerIdentityId: control.peerIdentityId };
  }
  // UI-13: leave + view-merge used to collapse to `ignored`, so app-provider
  // returned before bumpInbox and open group chats kept a stale member count
  // until the screen regained focus.
  if (control.kind === 'group_left' || control.kind === 'group_view_updated') {
    return { kind: 'group_roster_changed', groupId: control.groupId };
  }
  if (control.kind === 'handled') {
    return { kind: 'ignored' };
  }

  // agent.14 §2.1c: peer asks us to re-confirm a message we may already have.
  const ackReq = parseSystemPayload<{
    targetMessageId: string;
    fromIdentityId: string;
  }>(text, SYS.ackRequest);
  if (ackReq?.targetMessageId) {
    if (Platform.OS === 'android') {
      const handled = await repo.respondToInboundAckProbe(
        params.selfIdentityId,
        ackReq.targetMessageId,
        envelope.senderIdentityId,
      );
      if (handled !== null) return { kind: 'ignored' };
    }
    const duplicateState = await repo.getInboundDuplicateState(db, ackReq.targetMessageId);
    const have = duplicateState.message;
    if (have) {
      const transferStatus = duplicateState.fileTransferStatus;
      if (have.messageType !== 'file' || transferStatus === 'completed') {
        await sendMessageReceipt({
          db,
          selfIdentityId: params.selfIdentityId,
          targetMessageId: ackReq.targetMessageId,
          ackTo: envelope.senderIdentityId,
          ackType: have.groupId ? 'received' : 'delivered',
        });
      } else if (transferStatus) {
        await sendMessageReceipt({
          db,
          selfIdentityId: params.selfIdentityId,
          targetMessageId: ackReq.targetMessageId,
          ackTo: envelope.senderIdentityId,
          ackType: 'descriptor_received',
        });
      }
    }
    return { kind: 'ignored' };
  }

  const friend = parseSystemPayload<{
    identityId: string;
    publicKey: string;
    encPublicKey?: string;
    nickname: string;
    installationId: string;
  }>(text, SYS.friendRequest);
  if (friend?.identityId) {
    // The signed envelope sender is authoritative. Never let a compatibility
    // handler create or refresh a different identity from the payload.
    if (friend.identityId !== envelope.senderIdentityId) return { kind: 'ignored' };
    const nativeState = await repo.processIncomingFriendRequestNative({
      ownerIdentityId: params.selfIdentityId,
      peerIdentityId: friend.identityId,
      expectedSenderIdentityId: envelope.senderIdentityId,
      publicKey: friend.publicKey,
      encPublicKey: friend.encPublicKey,
      nickname: friend.nickname,
      installationId: friend.installationId,
      now: Date.now(),
    });
    if (nativeState === 'incoming') {
      return { kind: 'friend_incoming', peerIdentityId: friend.identityId };
    }
    if (nativeState === 'accepted' || nativeState === 'expired') return { kind: 'ignored' };
    if (nativeState === 'blocked') {
      await sendSystemToPeer({
        db,
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: envelope.senderIdentityId,
        prefix: SYS.friendReject,
        body: { identityId: params.selfIdentityId },
      }).catch(() => undefined);
      return { kind: 'ignored' };
    }
    const existing = await repo.getContact(db, friend.identityId);
    if (existing?.status === 'blocked' || await isChatTargetBlocked(db, params.selfIdentityId, 'peer', friend.identityId)) {
      await sendSystemToPeer({
        db,
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: friend.identityId,
        prefix: SYS.friendReject,
        body: { identityId: params.selfIdentityId },
      }).catch(() => undefined);
      return { kind: 'ignored' };
    }
    if (existing?.status === 'accepted') {
      return { kind: 'ignored' };
    }
    // Incoming request — wait for local Approve (do not auto-accept).
    const now = Date.now();
    const { isIncomingFriendRequestExpired } = await import('@/services/friend-request-ttl');
    // FEAT-02: after TTL, ignore sender auto-retries so Accept stays gone.
    // Auto-flush stops after TTL (pending-lan); only user Resend delivers again,
    // and by then expireStaleIncoming has moved the contact to `discovered`.
    if (existing?.status === 'incoming' && isIncomingFriendRequestExpired(existing, now)) {
      return { kind: 'ignored' };
    }
    // Keep the original clock for duplicate deliveries of the *same* request.
    const keepIncomingClock =
      existing?.status === 'incoming' &&
      !isIncomingFriendRequestExpired(existing, now) &&
      (existing.updatedAt || existing.createdAt);
    await repo.upsertContact(db, {
      identityId: friend.identityId,
      publicKey: friend.publicKey || existing?.publicKey || '',
      encPublicKey: friend.encPublicKey || existing?.encPublicKey || '',
      nickname: friend.nickname || existing?.nickname || friend.identityId.slice(0, 8),
      remark: existing?.remark ?? null,
      status: 'incoming',
      installationId: friend.installationId || existing?.installationId || null,
      lastSeenAt: now,
      createdAt: existing?.createdAt ?? now,
      updatedAt: keepIncomingClock || now,
    });
    return { kind: 'friend_incoming', peerIdentityId: friend.identityId };
  }

  const friendAccept = parseSystemPayload<{
    identityId: string;
    publicKey: string;
    encPublicKey?: string;
    nickname: string;
    installationId: string;
  }>(text, SYS.friendAccept);
  if (friendAccept?.identityId) {
    if (friendAccept.identityId !== envelope.senderIdentityId) return { kind: 'ignored' };
    const nativeState = await repo.processInboundFriendAcceptNative({
      ownerIdentityId: params.selfIdentityId,
      peerIdentityId: friendAccept.identityId,
      expectedSenderIdentityId: envelope.senderIdentityId,
      publicKey: friendAccept.publicKey,
      encPublicKey: friendAccept.encPublicKey,
      nickname: friendAccept.nickname,
      installationId: friendAccept.installationId,
      now: Date.now(),
    });
    if (nativeState === 'blocked') return { kind: 'ignored' };
    if (nativeState === 'accepted_changed' || nativeState === 'accepted_existing') {
      await sendSystemToPeer({
        db,
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: friendAccept.identityId,
        prefix: SYS.friendAcceptAck,
        body: { identityId: params.selfIdentityId },
      }).catch(() => undefined);
      return { kind: 'friend_accepted', peerIdentityId: friendAccept.identityId };
    }
    await upsertDiscoveredContact(db, {
      identityId: friendAccept.identityId,
      publicKey: friendAccept.publicKey,
      encPublicKey: friendAccept.encPublicKey,
      nickname: friendAccept.nickname,
      installationId: friendAccept.installationId,
    });
    await acceptFriendLocal(db, friendAccept.identityId);
    await repo.ackPendingLanByKindPeer(db, 'friend_request', friendAccept.identityId);
    // Confirm receipt so peer can stop retrying accept.
    try {
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: friendAccept.identityId,
        prefix: SYS.friendAcceptAck,
        body: { identityId: params.selfIdentityId },
      });
    } catch {
      // best-effort
    }
    return { kind: 'friend_accepted', peerIdentityId: friendAccept.identityId };
  }

  const friendReject = parseSystemPayload<{ identityId: string }>(text, SYS.friendReject);
  if (friendReject?.identityId) {
    if (friendReject.identityId !== envelope.senderIdentityId) return { kind: 'ignored' };
    const nativeProcessed = await repo.processInboundFriendRejectNative({
      ownerIdentityId: params.selfIdentityId,
      peerIdentityId: friendReject.identityId,
      expectedSenderIdentityId: envelope.senderIdentityId,
      now: Date.now(),
    });
    if (nativeProcessed !== null) return { kind: 'friend_rejected', peerIdentityId: friendReject.identityId };
    const contact = await repo.getContact(db, friendReject.identityId);
    if (contact && contact.status === 'requested') {
      await repo.upsertContact(db, {
        ...contact,
        status: 'rejected',
        updatedAt: Date.now(),
      });
    }
    await repo.ackPendingLanByKindPeer(db, 'friend_request', friendReject.identityId);
    return { kind: 'friend_rejected', peerIdentityId: friendReject.identityId };
  }

  const friendAck = parseSystemPayload<{ identityId: string }>(text, SYS.friendAcceptAck);
  if (friendAck?.identityId) {
    if (friendAck.identityId !== envelope.senderIdentityId) return { kind: 'ignored' };
    await repo.ackPendingLanByKindPeer(db, 'friend_accept', friendAck.identityId);
    return { kind: 'ignored' };
  }

  const nickUpdate = parseSystemPayload<{
    identityId: string;
    nickname: string;
    publicKey?: string;
  }>(text, SYS.nicknameUpdate);
  if (nickUpdate?.identityId && nickUpdate.nickname?.trim()) {
    if (nickUpdate.identityId !== envelope.senderIdentityId) return { kind: 'ignored' };
    const nickname = nickUpdate.nickname.trim().slice(0, 40);
    const nativeProcessed = await repo.processInboundNicknameUpdateNative({
      ownerIdentityId: params.selfIdentityId,
      peerIdentityId: nickUpdate.identityId,
      expectedSenderIdentityId: envelope.senderIdentityId,
      nickname,
      publicKey: nickUpdate.publicKey,
      now: Date.now(),
    });
    if (nativeProcessed !== null) {
      return nativeProcessed ? { kind: 'nickname_updated', peerIdentityId: nickUpdate.identityId, nickname } : { kind: 'ignored' };
    }
    const contact = await repo.getContact(db, nickUpdate.identityId);
    const now = Date.now();
    if (contact) {
      await repo.upsertContact(db, {
        ...contact,
        nickname,
        publicKey: nickUpdate.publicKey || contact.publicKey,
        updatedAt: now,
      });
    }
    await repo.setDefaultGroupMemberNicknames(db, nickUpdate.identityId, nickname);
    return {
      kind: 'nickname_updated',
      peerIdentityId: nickUpdate.identityId,
      nickname,
    };
  }

  const groupMemberNickname = parseSystemPayload<{ groupId: string; identityId: string; nickname: string }>(text, SYS.groupMemberNicknameUpdate);
  if (groupMemberNickname?.groupId && groupMemberNickname.nickname?.trim() && groupMemberNickname.identityId === envelope.senderIdentityId) {
    const nickname = groupMemberNickname.nickname.trim().slice(0, 40);
    const nativeProcessed = await repo.processInboundNicknameUpdateNative({
      ownerIdentityId: params.selfIdentityId,
      peerIdentityId: groupMemberNickname.identityId,
      expectedSenderIdentityId: envelope.senderIdentityId,
      nickname,
      groupId: groupMemberNickname.groupId,
      now: Date.now(),
    });
    if (nativeProcessed !== null) return nativeProcessed ? { kind: 'group_member_nickname_updated', groupId: groupMemberNickname.groupId } : { kind: 'ignored' };
    const membership = await repo.hasGroupMember(db, groupMemberNickname.groupId, envelope.senderIdentityId);
    if (!membership) return { kind: 'ignored' };
    await repo.setGroupMemberNickname(db, groupMemberNickname.groupId, envelope.senderIdentityId, nickname);
    return { kind: 'group_member_nickname_updated', groupId: groupMemberNickname.groupId };
  }

  const invite = parseSystemPayload<GroupInvitePayload>(text, SYS.groupInvite);
  if (invite?.groupId) {
    if (Platform.OS === 'android') {
      const nativeInvite = await repo.processInboundGroupInviteNative({
        ownerIdentityId: params.selfIdentityId,
        senderIdentityId: envelope.senderIdentityId,
        invite,
        now: Date.now(),
      });
      if (nativeInvite?.kind === 'ignored') return { kind: 'ignored' };
      if (nativeInvite?.kind === 'group_joined' && nativeInvite.groupId) {
        return { kind: 'group_joined', groupId: nativeInvite.groupId };
      }
      if (nativeInvite?.kind === 'join_after_lan_bound_check') {
        const group = await joinGroupFromInvite({
          db,
          invite,
          selfIdentityId: params.selfIdentityId,
          authenticatedSenderIdentityId: envelope.senderIdentityId,
          selfPublicKey: params.selfPublicKey,
          selfEncPublicKey: (await repo.getIdentity(db, params.selfIdentityId))?.encPublicKey,
          selfNickname: params.selfNickname,
          selfInstallationId: params.selfInstallationId,
        });
        return { kind: 'group_joined', groupId: group.groupId };
      }
    }
    const nativeInviteDecision = Platform.OS === 'android'
      ? await repo.evaluateInboundGroupInviteNative({
          ownerIdentityId: params.selfIdentityId,
          groupId: invite.groupId,
          senderIdentityId: envelope.senderIdentityId,
          inviterIdentityId: invite.inviterIdentityId,
          inviterPublicKey: invite.inviterPublicKey,
          expiredAt: invite.expiredAt,
          grantChain: invite.grantChain,
        })
      : null;
    if (nativeInviteDecision === 'ignored') return { kind: 'ignored' };
    if (nativeInviteDecision === 'already_member') return { kind: 'group_joined', groupId: invite.groupId };
    if (Platform.OS === 'android' && nativeInviteDecision === null) {
      throw new Error('Native group invitation verification is unavailable.');
    }
    // iOS retains the repository verification policy.
    // Android evaluates all trust and membership gates against the native DB
    // and key vault before JS proceeds to the join orchestration.
    if (nativeInviteDecision === null) {
      // The invite payload must bind its inviter to the authenticated envelope;
      // otherwise a valid group-chain packet could seed a forged inviter row.
      if (invite.inviterIdentityId !== envelope.senderIdentityId) return { kind: 'ignored' };
      if (invite.inviterPublicKey && deriveIdentityId(invite.inviterPublicKey) !== envelope.senderIdentityId) {
        return { kind: 'ignored' };
      }
    // After an intentional leave, a late approval/invite must not silently
    // re-join and resurrect a "You joined" banner (crash/confusing tap target).
      const { matchRelationStub } = await import('@/services/relation-stubs');
      const leftStub = await matchRelationStub({ db, selfIdentityId: params.selfIdentityId, peerOrGroupId: invite.groupId, relationType: 'group' });
      if (leftStub) {
        await repo.ackPendingGroupJoinRequests(db, invite.groupId);
        return { kind: 'ignored' };
      }
      const alreadyMember = await repo.hasGroupMember(db, invite.groupId, params.selfIdentityId);
      if (alreadyMember) {
        await repo.ackPendingGroupJoinRequests(db, invite.groupId);
        return { kind: 'group_joined', groupId: invite.groupId };
      }

      const { loadGroupGrantPublicKey } = await import('@/db/secure-keys');
      const { grantChainHolder } = await import('@/services/grant-chain');
      const selfGrantPub = (await loadGroupGrantPublicKey(invite.groupId))?.trim() || '';
      const chainHolder = grantChainHolder(invite.grantChain ?? [])?.trim() || '';
      const grantMatchesInvite = !!selfGrantPub && chainHolder === selfGrantPub;

      const pendingRow = await repo.hasAnyGroupJoinRequest(db, invite.groupId);

    // Plan B: accept certified invites when we asked to join (pending row and/or
    // matching grant pubkey). Do NOT require pending un-acked — resolved may arrive first.
    // Unsolicited legacy contact-invite must not auto-join.
      if (!grantMatchesInvite && !pendingRow) {
        try {
          const { diag } = await import('@/utils/diag');
          diag('group_join/invite ignored', 'no pending or grant match', { g: invite.groupId.slice(0, 8) });
        } catch {
          // best-effort
        }
        return { kind: 'ignored' };
      }
    }
    const group = await joinGroupFromInvite({
      db,
      invite,
      selfIdentityId: params.selfIdentityId,
      authenticatedSenderIdentityId: envelope.senderIdentityId,
      selfPublicKey: params.selfPublicKey,
      selfEncPublicKey: (
        await repo.getIdentity(db, params.selfIdentityId)
      )?.encPublicKey,
      selfNickname: params.selfNickname,
      selfInstallationId: params.selfInstallationId,
    });
    return { kind: 'group_joined', groupId: group.groupId };
  }

  const announce = parseSystemPayload<{
    groupId: string;
    groupName: string;
    groupType: GroupType;
    groupEpoch: number;
    host: string;
    port: number;
    hostIdentityId?: string;
  }>(text, SYS.groupAnnounce);
  if (announce?.groupId) {
    return {
      kind: 'group_announce',
      group: {
        groupId: announce.groupId,
        groupName: announce.groupName,
        groupType: announce.groupType,
        groupEpoch: announce.groupEpoch,
        host: announce.host,
        port: announce.port,
        hostIdentityId: announce.hostIdentityId ?? envelope.senderIdentityId,
        discoveredAt: Date.now(),
      },
    };
  }

  const joinReq = parseSystemPayload<{
    groupId: string;
    publicKey?: string;
    encPublicKey?: string;
    grantPublicKey?: string;
    nickname?: string;
    installationId?: string;
    replyHost?: string;
    replyPort?: number;
  }>(text, SYS.groupJoinRequest);
  if (joinReq?.groupId) {
    const group = await repo.getGroup(db, joinReq.groupId);
    if (!group) return { kind: 'ignored' };
    const me = await repo.hasGroupMember(db, joinReq.groupId, params.selfIdentityId);
    if (!me) return { kind: 'ignored' };

    const incomingGrantPub =
      typeof joinReq.grantPublicKey === 'string' ? joinReq.grantPublicKey.trim() : '';
    const existingGrantPublicKey = await repo.getGroupMemberGrantPublicKey(db, joinReq.groupId, envelope.senderIdentityId);
    const viewStatus = await getGroupViewRecordStatus(db, joinReq.groupId, envelope.senderIdentityId);
    // Same personal identity is NOT enough after leave: group membership is the
    // grant pubkey. Only auto-restore when the applicant still presents the
    // same grant pubkey we already have on an active roster row.
    const sameGroupIdentity =
      !!existingGrantPublicKey &&
      viewStatus !== 'left' &&
      !!incomingGrantPub &&
      existingGrantPublicKey === incomingGrantPub;

    if (sameGroupIdentity) {
      try {
        const { createGroupInvite } = await import('@/services/groups');
        const invite = await createGroupInvite({
          db,
          group,
          inviterIdentityId: params.selfIdentityId,
          inviterPublicKey: params.selfPublicKey,
          inviterNickname: params.selfNickname,
          inviteeGrantPub: incomingGrantPub,
        });
        const replyHost =
          typeof joinReq.replyHost === 'string' && joinReq.replyHost.length > 0
            ? joinReq.replyHost
            : null;
        const replyPort =
          typeof joinReq.replyPort === 'number' && joinReq.replyPort > 0
            ? joinReq.replyPort
            : null;
        if (replyHost && replyPort && !lanTransport.canSendSystemMessageNative()) {
          try {
            await lanTransport.connectPeer(
              envelope.senderIdentityId,
              replyHost,
              replyPort
            );
          } catch {
            // best-effort
          }
        }
        await sendSystemToPeer({
          selfIdentityId: params.selfIdentityId,
          selfInstallationId: params.selfInstallationId,
          peerIdentityId: envelope.senderIdentityId,
          prefix: SYS.groupInvite,
          body: invite,
          host: replyHost ?? undefined,
          port: replyPort ?? undefined,
        });
        await sendSystemToPeer({
          selfIdentityId: params.selfIdentityId,
          selfInstallationId: params.selfInstallationId,
          peerIdentityId: envelope.senderIdentityId,
          prefix: SYS.groupJoinResolved,
          body: {
            groupId: joinReq.groupId,
            requesterIdentityId: envelope.senderIdentityId,
            decision: 'approved',
          },
        });
      } catch {
        // best-effort — fall through to still clear stale request row
      }
      await repo.deleteGroupJoinRequest(db, joinReq.groupId, envelope.senderIdentityId);
      const { dismissActivityNoticesByKindKey } = await import('@/services/activity-notices');
      await dismissActivityNoticesByKindKey(
        db,
        'group_join_incoming',
        `${joinReq.groupId}:${envelope.senderIdentityId}`
      );
      return { kind: 'ignored' };
    }

    const contact = await repo.getContact(db, envelope.senderIdentityId);
    const nickname =
      joinReq.nickname ||
      contact?.remark ||
      contact?.nickname ||
      envelope.senderIdentityId.slice(0, 8);
    const publicKey = joinReq.publicKey || contact?.publicKey || '';
    const installationId = joinReq.installationId || contact?.installationId || '';
    const replyHost =
      typeof joinReq.replyHost === 'string' && joinReq.replyHost.length > 0
        ? joinReq.replyHost
        : null;
    const replyPort =
      typeof joinReq.replyPort === 'number' && joinReq.replyPort > 0
        ? joinReq.replyPort
        : null;

    await repo.upsertGroupJoinRequest(db, {
      groupId: joinReq.groupId,
      requesterIdentityId: envelope.senderIdentityId,
      publicKey,
      encPublicKey:
        typeof joinReq.encPublicKey === 'string' ? joinReq.encPublicKey.trim() : '',
      grantPublicKey: incomingGrantPub,
      nickname,
      installationId,
      createdAt: Date.now(),
      replyHost,
      replyPort,
    });

    // Fan-out so any online member can approve (not only the announce host).
    const members = await repo.listGroupMembers(db, joinReq.groupId);
    for (const member of members) {
      if (member.identityId === params.selfIdentityId) continue;
      if (member.identityId === envelope.senderIdentityId) continue;
      try {
        await sendSystemToPeer({
          selfIdentityId: params.selfIdentityId,
          selfInstallationId: params.selfInstallationId,
          peerIdentityId: member.identityId,
          prefix: SYS.groupJoinPending,
          body: {
            groupId: joinReq.groupId,
            requesterIdentityId: envelope.senderIdentityId,
            publicKey,
            encPublicKey:
              typeof joinReq.encPublicKey === 'string' ? joinReq.encPublicKey.trim() : '',
            grantPublicKey: incomingGrantPub,
            nickname,
            installationId,
            ...(replyHost && replyPort ? { replyHost, replyPort } : {}),
          },
        });
      } catch {
        // best-effort
      }
    }
    return { kind: 'group_join_pending', groupId: joinReq.groupId };
  }

  const joinPending = parseSystemPayload<{
    groupId: string;
    requesterIdentityId: string;
    publicKey: string;
    encPublicKey?: string;
    grantPublicKey?: string;
    nickname: string;
    installationId: string;
    replyHost?: string;
    replyPort?: number;
  }>(text, SYS.groupJoinPending);
  if (joinPending?.groupId && joinPending.requesterIdentityId) {
    const nativePending = await repo.processInboundGroupJoinPendingNative({
      ownerIdentityId: params.selfIdentityId,
      groupId: joinPending.groupId,
      requesterIdentityId: joinPending.requesterIdentityId,
      publicKey: joinPending.publicKey || '',
      encPublicKey: typeof joinPending.encPublicKey === 'string' ? joinPending.encPublicKey.trim() : '',
      grantPublicKey: joinPending.grantPublicKey || '',
      nickname: joinPending.nickname || joinPending.requesterIdentityId.slice(0, 8),
      installationId: joinPending.installationId || '',
      createdAt: Date.now(),
      replyHost: typeof joinPending.replyHost === 'string' && joinPending.replyHost.length > 0
        ? joinPending.replyHost : null,
      replyPort: typeof joinPending.replyPort === 'number' && joinPending.replyPort > 0
        ? joinPending.replyPort : null,
    });
    if (nativePending === 'stored') return { kind: 'group_join_pending', groupId: joinPending.groupId, nativeCommitted: true };
    if (nativePending === 'ignored') return { kind: 'ignored' };

    const group = await repo.getGroup(db, joinPending.groupId);
    if (!group) return { kind: 'ignored' };
    const me = await repo.hasGroupMember(db, joinPending.groupId, params.selfIdentityId);
    if (!me) return { kind: 'ignored' };
    await repo.upsertGroupJoinRequest(db, {
      groupId: joinPending.groupId,
      requesterIdentityId: joinPending.requesterIdentityId,
      publicKey: joinPending.publicKey || '',
      encPublicKey:
        typeof joinPending.encPublicKey === 'string' ? joinPending.encPublicKey.trim() : '',
      grantPublicKey: joinPending.grantPublicKey || '',
      nickname: joinPending.nickname || joinPending.requesterIdentityId.slice(0, 8),
      installationId: joinPending.installationId || '',
      createdAt: Date.now(),
      replyHost:
        typeof joinPending.replyHost === 'string' && joinPending.replyHost.length > 0
          ? joinPending.replyHost
          : null,
      replyPort:
        typeof joinPending.replyPort === 'number' && joinPending.replyPort > 0
          ? joinPending.replyPort
          : null,
    });
    return { kind: 'group_join_pending', groupId: joinPending.groupId };
  }

  const joinResolved = parseSystemPayload<{
    groupId: string;
    requesterIdentityId: string;
    decision?: 'approved' | 'denied';
  }>(text, SYS.groupJoinResolved);
  if (joinResolved?.groupId && joinResolved.requesterIdentityId) {
    const decision = joinResolved.decision ?? 'approved';
    const nativeResolved = await repo.processInboundGroupJoinResolvedNative({
      ownerIdentityId: params.selfIdentityId,
      groupId: joinResolved.groupId,
      requesterIdentityId: joinResolved.requesterIdentityId,
      decision,
      now: Date.now(),
    });
    if (!nativeResolved) {
      await repo.deleteGroupJoinRequest(db, joinResolved.groupId, joinResolved.requesterIdentityId);
    }
    // dup-badge: any other member that recorded an approval banner for this
    // requester should clear it now that the request is resolved.
    {
      const { dismissActivityNoticesByKindKey } = await import(
        '@/services/activity-notices'
      );
      await dismissActivityNoticesByKindKey(
        db,
        'group_join_incoming',
        `${joinResolved.groupId}:${joinResolved.requesterIdentityId}`
      );
    }
    // Requester clears local pending join when membership is confirmed or denied.
    if (joinResolved.requesterIdentityId === params.selfIdentityId) {
      if (nativeResolved?.acked || (!nativeResolved && decision === 'denied')) {
        if (!nativeResolved) await repo.ackPendingGroupJoinRequests(db, joinResolved.groupId);
      } else if (!nativeResolved && decision === 'approved') {
        const joined = await repo.hasGroupMember(db, joinResolved.groupId, params.selfIdentityId);
        if (joined) await repo.ackPendingGroupJoinRequests(db, joinResolved.groupId);
        else {
          try {
            const { diag } = await import('@/utils/diag');
            diag('group_join/resolved ack deferred', 'awaiting invite', { g: joinResolved.groupId.slice(0, 8) });
          } catch { /* best-effort */ }
        }
      } else if (decision === 'approved') {
        try {
          const { diag } = await import('@/utils/diag');
          diag('group_join/resolved ack deferred', 'awaiting invite', { g: joinResolved.groupId.slice(0, 8) });
        } catch { /* best-effort */ }
      }
    }
    return { kind: 'group_join_pending', groupId: joinResolved.groupId };
  }

  const syncReq = parseSystemPayload<{ groupId: string }>(text, SYS.groupSyncRequest);
  if (syncReq?.groupId) {
    const nativeSync = await repo.processInboundGroupSyncRequestNative({
      ownerIdentityId: params.selfIdentityId,
      groupId: syncReq.groupId,
      senderIdentityId: envelope.senderIdentityId,
      now: Date.now(),
    });
    if (nativeSync) return { kind: 'ignored' };
    const group = await repo.getGroup(db, syncReq.groupId);
    if (!group) return { kind: 'ignored' };
    const me = await repo.hasGroupMember(db, syncReq.groupId, params.selfIdentityId);
    if (!me) {
      return { kind: 'ignored' };
    }
    const { broadcastGroupSync } = await import('@/services/groups');
    const contact = await repo.getContact(db, envelope.senderIdentityId);
    if (contact || envelope.senderIdentityId) {
      await repo.upsertGroupMember(db, {
        groupId: group.groupId,
        identityId: envelope.senderIdentityId,
        publicKey: contact?.publicKey ?? '',
        grantPublicKey: '',
        nickname: contact
          ? contact.remark || contact.nickname
          : envelope.senderIdentityId.slice(0, 8),
        joinedAt: Date.now(),
      });
    }
    await broadcastGroupSync({
      db,
      groupId: group.groupId,
      reason: 'bootstrap',
      initiatedBy: params.selfIdentityId,
    });
    return { kind: 'ignored' };
  }

  return { kind: 'ignored' };
}

export async function handleInboundAck(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  ack: LanAckPayload;
}): Promise<void> {
  const { ack, db, selfIdentityId } = params;
  // Android validates routing, signature, delivery binding and commits the
  // receipt in one native SQLite transaction. Other platforms retain the
  // established TypeScript path below.
  const nativeHandled = await repo.processInboundAckNative({ ack, selfIdentityId });
  if (nativeHandled !== null) return;
  if (!ack.ackSignature) return;
  if (
    ack.ackType !== 'descriptor_received' &&
    ack.ackType !== 'delivered' &&
    ack.ackType !== 'received'
  ) return;

  let targetMessageId = '';
  let ackFrom = '';
  let ackId = '';
  let createdAt = Date.now();
  let signatureDigest = '';

  if (ack.ackVersion === 3) {
    const token = ack.receiptToken?.trim().toLowerCase() ?? '';
    if (!/^[0-9a-f]{64}$/.test(token)) return;
    const delivery = await db.getFirstAsync<{
      message_id: string;
      recipient_identity_id: string;
    }>(
      `SELECT message_id, recipient_identity_id
         FROM message_deliveries WHERE receipt_token = ?`,
      token
    );
    if (!delivery) return;
    targetMessageId = delivery.message_id;
    ackFrom = delivery.recipient_identity_id;
    ackId = sha256Hex(`qc-ack-record-v3|${token}|${ack.ackType}`);
    signatureDigest = `qc-ack-v3|${token}|${ack.ackType}`;
  } else {
    if (
      !ack.ackId ||
      !ack.targetMessageId ||
      !ack.ackFrom ||
      ack.ackTo !== selfIdentityId ||
      !Number.isFinite(ack.createdAt)
    ) return;
    targetMessageId = ack.targetMessageId;
    ackFrom = ack.ackFrom;
    ackId = ack.ackId;
    createdAt = ack.createdAt!;
    signatureDigest =
      ack.ackVersion === 2
        ? [
            'qc-ack-v2',
            ack.ackId,
            ack.targetMessageId,
            ack.ackType,
            ack.ackFrom,
            ack.ackTo,
            String(ack.createdAt),
          ].join('|')
        : `${ack.ackId}|${ack.targetMessageId}|delivered|${ack.createdAt}`;
  }

  // Never let a receipt mutate somebody else's/local-incoming message. The
  // delivery-vector lookup binds v3 to its exact recipient without wire IDs.
  const message = await repo.getMessage(db, targetMessageId);
  if (!message || !message.isOutgoing || message.senderIdentityId !== selfIdentityId) return;
  if (!message.groupId && message.messageTo !== ackFrom) return;
  // Legacy v1 receipts were P2P-delivered only. Do not let an authenticated
  // peer downgrade a group/file receipt to the weaker legacy digest format.
  if (ack.ackVersion !== 2 && ack.ackVersion !== 3) {
    if (message.groupId || ack.ackType !== 'delivered') return;
  }
  const expectedAckType = message.groupId ? 'received' : 'delivered';
  if (
    (ack.ackVersion === 2 || ack.ackVersion === 3) &&
    ack.ackType !== expectedAckType &&
    !(message.messageType === 'file' && ack.ackType === 'descriptor_received')
  ) {
    return;
  }
  if (ack.ackType === 'descriptor_received' && message.messageType !== 'file') return;
  const delivery = await db.getFirstAsync<{ status: string }>(
    `SELECT status FROM message_deliveries
     WHERE message_id = ? AND recipient_identity_id = ?`,
    targetMessageId,
    ackFrom
  );
  if (!delivery) return;

  const contact = await repo.getContact(db, ackFrom);
  let ackPublicKey = contact?.publicKey?.trim() ?? '';
  if (!ackPublicKey && message.groupId) {
    ackPublicKey = (await repo.listGroupMembers(db, message.groupId)).find((member) => member.identityId === ackFrom)?.publicKey?.trim() ?? '';
  }
  if (!ackPublicKey || deriveIdentityId(ackPublicKey) !== ackFrom) return;
  if (!(await verifySignature(signatureDigest, ack.ackSignature, ackPublicKey))) return;

  const duplicate = await db.getFirstAsync<{ ack_id: string }>(
    `SELECT ack_id FROM message_acks WHERE ack_id = ?`,
    ackId
  );
  if (duplicate) return;

  const deliveryStatus = ack.ackType === 'descriptor_received'
    ? 'descriptor_received'
    : message.groupId ? 'received' : 'delivered';
  const nativeCommit = await repo.persistVerifiedInboundAck({
    db,
    messageId: targetMessageId,
    selfIdentityId,
    recipientIdentityId: ackFrom,
    ackId,
    ackType: ack.ackType,
    ackTo: selfIdentityId,
    deliveryStatus,
    group: !!message.groupId,
    createdAt,
  });
  if (nativeCommit !== null) return;

  const { markDeliveryStatus } = await import('@/services/message-deliveries');
  await markDeliveryStatus({
    db,
    messageId: targetMessageId,
    recipientIdentityId: ackFrom,
    status:
      deliveryStatus,
  });
  // A group row is already "Delivered" when accepted into the sender's local
  // view/outbox. Per-member ACKs only drive its Received count.
  if (!message.groupId && ack.ackType === 'delivered') {
    await repo.updateMessageStatus(db, targetMessageId, 'delivered');
  }
  await db.runAsync(
    `INSERT OR REPLACE INTO message_acks
      (ack_id, target_message_id, ack_type, ack_from, ack_to, created_at)
     VALUES (?, ?, ?, ?, ?, ?)`,
    ackId,
    targetMessageId,
    ack.ackType,
    ackFrom,
    selfIdentityId,
    createdAt
  );
}

export async function sendMessageReceipt(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  targetMessageId: string;
  ackTo: string;
  ackType: LanAckPayload['ackType'];
}): Promise<void> {
  const startedAt = Date.now();
  const logReceipt = (outcome: string, detail?: string) => {
    diag('message/receipt', outcome, {
      message: shortId(params.targetMessageId),
      peer: shortId(params.ackTo),
      ack: params.ackType,
      elapsedMs: Date.now() - startedAt,
      ...(detail ? { detail: detail.slice(0, 140) } : {}),
    });
  };
  if (!lanTransport.isNativeAvailable() || !lanTransport.isForegroundCapable()) {
    logReceipt('skipped', 'native transport unavailable or backgrounded');
    return;
  }
  try {
    // Android can resolve the already committed inbound ciphertext and send
    // its receipt in one native operation; never bridge that row back through
    // Expo SQLite/RN on the current native path.
    if (Platform.OS === 'android') {
      const sentFromNativeStore = await sendStoredMessageReceiptNative({
        selfIdentityId: params.selfIdentityId,
        messageId: params.targetMessageId,
        peerIdentityId: params.ackTo,
        ackType: params.ackType,
      });
      if (sentFromNativeStore) {
        logReceipt('sent');
        return;
      }
    }
    const message = await repo.getMessage(params.db, params.targetMessageId);
    if (!message?.ciphertext) {
      logReceipt('skipped', 'stored ciphertext unavailable');
      return;
    }
    const sentNatively = await lanTransport.sendReceiptAck(
      params.selfIdentityId,
      message.ciphertext,
      params.ackType,
      params.ackTo
    );
    if (!sentNatively) {
      // Current Android transport signs and dispatches in one native operation.
      // Only the compatibility path needs JS to preflight/access the signer.
      const signingKeyAvailable = await ensureIdentitySigningKeyAvailable(params.selfIdentityId);
      if (!signingKeyAvailable) throw new Error('Missing private key for active identity');
      const { receiptTokenForCiphertext } = await import('@/services/message-deliveries');
      const receiptToken = receiptTokenForCiphertext(message.ciphertext);
      const digest = `qc-ack-v3|${receiptToken}|${params.ackType}`;
      const nativeAck = await lanTransport.createReceiptAck(params.selfIdentityId, message.ciphertext, params.ackType);
      const ack: LanAckPayload = nativeAck ?? {
        ackVersion: 3,
        ackType: params.ackType,
        receiptToken,
        ackSignature: await signWithIdentityKey(params.selfIdentityId, digest),
      };
      await lanTransport.sendAck(ack, params.ackTo);
    }
    logReceipt('sent');
  } catch (error) {
    logReceipt('failed', error instanceof Error ? error.message : String(error));
    // Soft-fail: a duplicate delivery or encrypted ACK probe will retry it.
  }
}
