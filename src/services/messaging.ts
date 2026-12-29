import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';

import { repo } from '@/db/repository';
import { ensureIdentitySigningKeyAvailable, hasEncPrivateKey, signWithIdentityKey } from '@/db/secure-keys';
import { isPeerOnline, PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS } from '@/services/channel-online';
import { isChatTargetBlocked } from '@/services/chat-blocks';
import { lanTransport } from '@/services/lan-transport';
import { receiptTokenForCiphertext, upsertDelivery } from '@/services/message-deliveries';
import { getP2pSendTargetNative, persistOutgoingP2pTextNative, sendP2pMessageAndCommitNative } from '@/services/native-chat-commit';
import {
  enqueuePendingLanAction,
  flushPendingLanActions,
} from '@/services/pending-lan';
import { clearP2pSession, clearP2pSessionAfterNativeReset } from '@/services/p2p-session';
import { clearRelationStub, saveRelationStub } from '@/services/relation-stubs';
import { canonicalFriendDelete } from '@/services/friend-control';
import {
  PROTOCOL_VERSION_ENCRYPTED,
  sealP2pBody,
} from '@/services/p2p-envelope';
import {
  p2pRatchetLaneKey,
  runRatchetDeliveryLane,
} from '@/services/ratchet-delivery-lane';
import type { Contact, DiscoveredPeer, Message } from '@/types/models';
import { diag, shortId } from '@/utils/diag';
import {
  buildP2pOrderId,
  createConversationId,
  createMessageId,
} from '@/utils/ids';

let localSeq = 0;
let lamport = Date.now();

function nextOrderId(): string {
  lamport = Math.max(lamport + 1, Date.now());
  localSeq += 1;
  return buildP2pOrderId(lamport, localSeq);
}

export async function upsertDiscoveredContact(
  db: SQLiteDatabase,
  peer: {
    identityId: string;
    publicKey: string;
    nickname: string;
    installationId: string;
    encPublicKey?: string;
  },
  existingOverride?: Contact | null,
): Promise<Contact> {
  const existing = existingOverride === undefined
    ? await repo.getContact(db, peer.identityId)
    : existingOverride;
  const now = Date.now();
  // Never downgrade accepted/incoming/requested to discovered.
  let status = existing?.status ?? 'discovered';
  if (!existing) status = 'discovered';
  const contact: Contact = {
    identityId: peer.identityId,
    publicKey: peer.publicKey || existing?.publicKey || '',
    encPublicKey: peer.encPublicKey || existing?.encPublicKey || '',
    nickname: peer.nickname,
    remark: existing?.remark ?? null,
    status,
    installationId: peer.installationId || existing?.installationId || null,
    lastSeenAt: now,
    createdAt: existing?.createdAt ?? now,
    // FEAT-02: discovery is a liveness signal, not a status/content change —
    // only bump `lastSeenAt`, never `updatedAt`. Refreshing `updatedAt` on every
    // rediscovery reset the friend-request expiry clock so a pending request
    // never became "expired" (Resend never appeared) while both peers were online.
    updatedAt: existing?.updatedAt ?? now,
  };
  await repo.upsertContact(db, contact);
  return contact;
}

/** Android route helper: upsert a shared identity card without opening Expo SQLite. */
export async function upsertDiscoveredContactNative(peer: {
  identityId: string;
  publicKey: string;
  nickname: string;
  installationId: string;
  encPublicKey?: string;
}): Promise<boolean> {
  const existing = await repo.getContactNative(peer.identityId);
  if (existing === undefined) return false;
  const now = Date.now();
  const contact: Contact = {
    identityId: peer.identityId,
    publicKey: peer.publicKey || existing?.publicKey || '',
    encPublicKey: peer.encPublicKey || existing?.encPublicKey || '',
    nickname: peer.nickname,
    remark: existing?.remark ?? null,
    status: existing?.status ?? 'discovered',
    installationId: peer.installationId || existing?.installationId || null,
    lastSeenAt: now,
    createdAt: existing?.createdAt ?? now,
    updatedAt: existing?.updatedAt ?? now,
  };
  return repo.upsertContactNative(contact);
}

/** Android joins contact presence and existing roster metadata in a single SQLite transaction. */
export async function syncDiscoveredPeerMetadata(
  db: SQLiteDatabase,
  peer: {
    identityId: string;
    publicKey: string;
    nickname: string;
    installationId: string;
    encPublicKey?: string;
  },
): Promise<{ contact: Contact; rosterReconciliationHandled: boolean; rosterReconciled: boolean }> {
  const now = Date.now();
  const nativeContact = await repo.syncDiscoveredPeerMetadata(db, { ...peer, now });
  if (nativeContact) return nativeContact;

  const existing = await repo.getContact(db, peer.identityId);
  const stubNickname = peer.identityId.slice(0, 8);
  const isStubNickname = (candidate: string | null | undefined) => {
    const value = (candidate ?? '').trim();
    return !value || value === stubNickname || value === peer.identityId;
  };
  const nickname = !isStubNickname(peer.nickname)
    ? peer.nickname
    : !isStubNickname(existing?.nickname)
      ? existing!.nickname
      : peer.nickname || existing?.nickname || stubNickname;
  const publicKey = peer.publicKey?.trim() || existing?.publicKey || '';
  const contact = await upsertDiscoveredContact(db, {
    ...peer,
    nickname,
    publicKey,
  }, existing);
  await repo.refreshGroupMemberPeerMetadata(db, {
    identityId: peer.identityId,
    nickname: nickname || null,
    stubNickname,
    publicKey: publicKey || null,
  }).catch(() => undefined);
  return { contact, rosterReconciliationHandled: false, rosterReconciled: false };
}

/** Outgoing friend request — stays `requested` until accept/reject. */
export async function sendFriendRequest(
  db: SQLiteDatabase,
  params: {
    identityId: string;
    selfIdentityId: string;
    selfPublicKey: string;
    selfEncPublicKey?: string;
    selfNickname: string;
    selfInstallationId: string;
    discoveredPeers?: DiscoveredPeer[];
    discoveredContact?: {
      identityId: string;
      publicKey: string;
      encPublicKey?: string;
      nickname: string;
      installationId: string;
    };
  }
): Promise<boolean> {
  // Current Android resolves the peer from its own contact/discovery/group
  // roster state and commits the relation/action atomically. Do not let a
  // possibly stale JS contact projection preflight or veto that operation.
  const nativeRequestDispatched = await repo.sendFriendRequestFromLocalIdentityAndFlushNative({
    selfIdentityId: params.selfIdentityId,
    peerIdentityId: params.identityId,
    ...(params.discoveredContact ?? {}),
  });
  if (nativeRequestDispatched !== null) {
    if (!nativeRequestDispatched) return false;
    await clearP2pSessionAfterNativeReset(params.identityId, params.selfIdentityId);
    diag('friend_request/send', 'reinit-clean', { to: shortId(params.identityId), native: true });
    return true;
  }

  const nativeIdentityStarted = await repo.beginFriendRequestFromLocalIdentityNative({
    selfIdentityId: params.selfIdentityId,
    peerIdentityId: params.identityId,
    ...(params.discoveredContact ?? {}),
  });
  if (nativeIdentityStarted !== null) {
    if (!nativeIdentityStarted) return false;
    await clearP2pSessionAfterNativeReset(params.identityId, params.selfIdentityId);
    diag('friend_request/send', 'reinit-clean', { to: shortId(params.identityId), native: true });
    await flushPendingLanActions({
      db,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      discoveredPeers: params.discoveredPeers ?? [],
    });
    return true;
  }

  const existing = await repo.getContact(db, params.identityId);
  if (!existing && !params.discoveredContact) return false;
  const now = Date.now();
  const contact: Contact = existing ?? {
    identityId: params.identityId,
    publicKey: params.discoveredContact?.publicKey ?? '',
    encPublicKey: params.discoveredContact?.encPublicKey ?? '',
    nickname: params.discoveredContact?.nickname ?? params.identityId.slice(0, 8),
    remark: null,
    status: 'discovered',
    installationId: params.discoveredContact?.installationId ?? null,
    lastSeenAt: now,
    createdAt: now,
    updatedAt: now,
  };
  const updated: Contact = {
    ...contact,
    publicKey: params.discoveredContact?.publicKey || contact.publicKey,
    encPublicKey: params.discoveredContact?.encPublicKey || contact.encPublicKey,
    nickname: params.discoveredContact?.nickname || contact.nickname,
    installationId: params.discoveredContact?.installationId || contact.installationId,
    lastSeenAt: params.discoveredContact ? now : contact.lastSeenAt,
    status: 'requested',
    updatedAt: now,
  };
  // BUG-10: re-adding after a prior delete must start from a clean slate.
  // A stale relation stub / ratchet session / leftover pending action from the
  // old relationship otherwise suppresses or misroutes the new handshake, so
  // both sides end up "accepted" yet every P2P message stays queued.
  // Older native modules/non-Android lack the atomic identity-based request
  // transaction, so preserve the legacy pre-request ratchet cleanup here.
  await clearP2pSession(params.identityId, params.selfIdentityId, db);
  await clearRelationStub({
    db,
    selfIdentityId: params.selfIdentityId,
    peerOrGroupId: params.identityId,
    relationType: 'friend',
  });
  const body = {
    identityId: params.selfIdentityId,
    publicKey: params.selfPublicKey,
    encPublicKey: params.selfEncPublicKey ?? '',
    nickname: params.selfNickname,
    installationId: params.selfInstallationId,
  };
  const peer = params.discoveredPeers?.find((p) => p.identityId === params.identityId);
  const actionBody = { ...body, peerHost: peer?.host, peerPort: peer?.port };
  const createdAt = updated.updatedAt;
  const nativeStarted = await repo.beginFriendRequestNative({
    peerIdentityId: params.identityId,
    actionId: `friend_request:${params.identityId}`,
    payloadJson: JSON.stringify(actionBody),
    createdAt,
    contact: params.discoveredContact,
  });
  if (nativeStarted === false) return false;
  if (nativeStarted === null) {
    await repo.upsertContact(db, updated);
    // FEAT-02 Resend: reset every old friend-control action and enqueue this
    // request using the pre-native fallback path.
    await repo.clearPeerRelationshipMetadata(db, params.identityId, [
      'friend_request', 'friend_accept', 'friend_reject', 'friend_delete',
    ]);
    await enqueuePendingLanAction({
      db,
      kind: 'friend_request',
      peerIdentityId: params.identityId,
      body: actionBody,
      resetCreatedAt: true,
    });
  }
  diag('friend_request/send', 'reinit-clean', { to: shortId(params.identityId), native: nativeStarted });
  await flushPendingLanActions({
    db,
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    discoveredPeers: params.discoveredPeers ?? [],
  });
  return true;
}

/**
 * Discover → Add: send friend request (does NOT auto-accept).
 * UI shows Pending until the peer accepts.
 */
export async function addDiscoveredPeer(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  selfEncPublicKey?: string;
  selfNickname: string;
  selfInstallationId: string;
  peer: {
    identityId: string;
    publicKey: string;
    nickname: string;
    installationId: string;
    host: string;
    port: number;
    encPublicKey?: string;
  };
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  const { db, peer } = params;
  if (!lanTransport.canSendSystemMessageNative()) {
    try {
      await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
    } catch {
      // Peer may already be in the native map from NSD.
    }
  }
  const requested = await sendFriendRequest(db, {
    identityId: peer.identityId,
    selfIdentityId: params.selfIdentityId,
    selfPublicKey: params.selfPublicKey,
    selfEncPublicKey: params.selfEncPublicKey,
    selfNickname: params.selfNickname,
    selfInstallationId: params.selfInstallationId,
    discoveredContact: { ...peer, encPublicKey: peer.encPublicKey ?? '' },
    discoveredPeers: params.discoveredPeers ?? [
      {
        ...peer,
        capabilities: [],
        discoveredAt: Date.now(),
      },
    ],
  });
  if (!requested) {
    throw new Error('Could not send friend request');
  }
}

/** Locally accept + open conversation (no LAN). */
export async function acceptFriendLocal(
  db: SQLiteDatabase,
  identityId: string,
  options?: { resetExisting?: boolean; selfIdentityId?: string; queueAction?: { body: Record<string, unknown> } }
): Promise<Contact | null> {
  const updatedAt = Date.now();
  const nativeSelfId = options?.selfIdentityId ?? '';
  const queuePayloadJson = options?.queueAction ? JSON.stringify(options.queueAction.body) : undefined;
  const nativeAccepted = await repo.acceptFriendRequestNative({
    peerIdentityId: identityId,
    ...(nativeSelfId ? { selfIdentityId: nativeSelfId } : {}),
    updatedAt,
    resetExisting: options?.resetExisting === true,
    ...(queuePayloadJson ? { queueAction: { actionId: `friend_accept:${identityId}`, payloadJson: queuePayloadJson } } : {}),
  });
  if (nativeAccepted !== null) {
    if (!nativeAccepted.contact) return null;
    if (nativeAccepted.sessionReset) {
      try { await clearP2pSessionAfterNativeReset(identityId, nativeAccepted.ownerIdentityId); } catch { /* best-effort legacy copy cleanup */ }
    }
    return nativeAccepted.contact;
  }

  if (Platform.OS === 'android') {
    throw new Error('Native friend acceptance is unavailable. Update the app to continue.');
  }
  // Non-Android uses the repository implementation.
  const contact = await repo.getContact(db, identityId);
  if (!contact) return null;
  const relationshipChanged = contact.status !== 'accepted' || options?.resetExisting === true;
  const selfId = options?.selfIdentityId ?? await repo.getSetting(db, 'activeIdentityId');
  const updated: Contact = {
    ...contact,
    status: 'accepted',
    updatedAt,
  };
  await repo.upsertContact(db, updated);

  if (selfId) {
    if (relationshipChanged) {
      // Non-Android clears the legacy session and relationship records.
      await clearP2pSession(identityId, selfId);
      await clearRelationStub({
        db,
        selfIdentityId: selfId,
        peerOrGroupId: identityId,
        relationType: 'friend',
      });
      await repo.clearPeerRelationshipMetadata(db, identityId, [
        'friend_request', 'friend_accept', 'friend_reject', 'friend_delete',
      ]);
    }
    const conversationId = await createConversationId(selfId, identityId);
    const prev = await repo.getConversation(db, conversationId);
    await repo.upsertConversation(db, {
      conversationId,
      kind: 'p2p',
      peerIdentityId: identityId,
      groupId: null,
      updatedAt: Date.now(),
      lastMessagePreview: prev?.lastMessagePreview ?? null,
      unreadCount: prev?.unreadCount ?? 0,
    });
  }
  if (options?.queueAction) {
    await enqueuePendingLanAction({
      db,
      kind: 'friend_accept',
      peerIdentityId: identityId,
      body: options.queueAction.body,
    });
  }
  return updated;
}

/** Approve an incoming request; queue accept (with public key) until peer ACKs. */
export async function acceptFriend(
  db: SQLiteDatabase,
  params: {
    identityId: string;
    selfIdentityId: string;
    selfPublicKey: string;
    selfEncPublicKey?: string;
    selfNickname: string;
    selfInstallationId: string;
    discoveredPeers?: DiscoveredPeer[];
  }
): Promise<Contact | null> {
  const body = {
    identityId: params.selfIdentityId,
    publicKey: params.selfPublicKey,
    encPublicKey: params.selfEncPublicKey ?? '',
    nickname: params.selfNickname,
    installationId: params.selfInstallationId,
  };
  const actionBody = {
    ...body,
    peerHost: params.discoveredPeers?.find((p) => p.identityId === params.identityId)?.host,
    peerPort: params.discoveredPeers?.find((p) => p.identityId === params.identityId)?.port,
  };
  const accepted = await acceptFriendLocal(db, params.identityId, {
    resetExisting: true,
    selfIdentityId: params.selfIdentityId,
    queueAction: { body: actionBody },
  });
  if (!accepted) return null;
  if (!repo.hasNativeFriendAcceptDispatch()) {
    await flushPendingLanActions({
      db,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      discoveredPeers: params.discoveredPeers ?? [],
    });
  }
  return accepted;
}

export async function rejectFriend(
  db: SQLiteDatabase,
  params: {
    identityId: string;
    selfIdentityId: string;
    selfInstallationId: string;
    discoveredPeers?: DiscoveredPeer[];
  }
): Promise<boolean> {
  const updatedAt = Date.now();
  const body = { identityId: params.selfIdentityId };
  const nativeRejected = await repo.rejectFriendRequestNative({
    peerIdentityId: params.identityId,
    actionId: `friend_reject:${params.identityId}`,
    payloadJson: JSON.stringify(body),
    createdAt: updatedAt,
  });
  if (nativeRejected === false) return false;
  if (nativeRejected === null) {
    const contact = await repo.getContact(db, params.identityId);
    if (!contact) return false;
    const updated: Contact = { ...contact, status: 'rejected', updatedAt };
    await repo.upsertContact(db, updated);
    await enqueuePendingLanAction({
      db,
      kind: 'friend_reject',
      peerIdentityId: params.identityId,
      body,
    });
  }
  await flushPendingLanActions({
    db,
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    discoveredPeers: params.discoveredPeers ?? [],
  });
  return true;
}

/** Remove a contact locally (and their P2P conversation thread). */
export async function deleteContact(
  db: SQLiteDatabase,
  identityId: string,
  params?: {
    selfInstallationId: string;
    discoveredPeers?: DiscoveredPeer[];
    selfIdentityId?: string;
  }
): Promise<void> {
  const nativeOwner = await repo.deleteContactAndQueueFriendDeleteNative(identityId, params?.selfIdentityId);
  if (nativeOwner !== null) {
    await clearP2pSessionAfterNativeReset(identityId, nativeOwner);
    return;
  }
  const selfId = await repo.getSetting(db, 'activeIdentityId');
  if (selfId) {
    await saveRelationStub({
      db,
      selfIdentityId: selfId,
      peerOrGroupId: identityId,
      relationType: 'friend',
    });
  }
  await repo.deleteContact(db, identityId);
  if (selfId) {
    await clearP2pSession(identityId, selfId);
    // SEC-01: sign the friend_delete so the recipient can verify it really
    // came from us (identity key) before acting on it — otherwise anyone on
    // the LAN could forge a delete and tamper with a stranger's relationship.
    const deletedAt = Date.now();
    const selfIdentity = await repo.getIdentity(db, selfId);
    let signature = '';
    try {
      signature = await signWithIdentityKey(selfId, canonicalFriendDelete(selfId, deletedAt));
    } catch {
      // Keep the existing unsigned fallback when this legacy identity has no signing key.
    }
    diag('friend_delete/send', 'enqueue', {
      to: shortId(identityId),
      signed: signature.length > 0,
    });
    await enqueuePendingLanAction({
      db,
      kind: 'friend_delete',
      peerIdentityId: identityId,
      body: {
        identityId: selfId,
        deletedAt,
        publicKey: selfIdentity?.publicKey ?? '',
        signature,
      },
    });
    if (params) {
      await flushPendingLanActions({
        db,
        selfIdentityId: selfId,
        selfInstallationId: params.selfInstallationId,
        discoveredPeers: params.discoveredPeers ?? [],
      });
    }
  }
}

export async function sendTextMessage(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  text: string;
  discoveredPeers?: DiscoveredPeer[];
  /** Public-key fallback used by discovery when identity ids have not converged yet. */
  peerPublicKey?: string | null;
  /** UI-only transport update after the persisted pending row is returned. */
  onTransportStatus?: (messageId: string, status: 'pending' | 'sent' | 'delivered') => void;
}): Promise<Message> {
  const {
    db,
    selfIdentityId,
    selfInstallationId,
    peerIdentityId,
    text,
    discoveredPeers = [],
    peerPublicKey,
    onTransportStatus,
  } = params;
  const nativeSendTarget = await getP2pSendTargetNative(selfIdentityId, peerIdentityId);
  const blocked = nativeSendTarget
    ? nativeSendTarget.blocked
    : await isChatTargetBlocked(db, selfIdentityId, 'peer', peerIdentityId);
  if (blocked) {
    throw new Error('This person is blocked. Unblock them before sending messages.');
  }
  const contact = nativeSendTarget
    ? nativeSendTarget.contact
    : await repo.getContact(db, peerIdentityId);
  if (!contact || contact.status !== 'accepted') {
    throw new Error('Formal P2P messages require an accepted contact');
  }

  const conversationId = await createConversationId(selfIdentityId, peerIdentityId);
  const messageId = await createMessageId();
  const orderId = nextOrderId();
  const createdAt = Date.now();
  let wireCiphertext = text;
  let protocolVersion = 1;
  if (contact.encPublicKey) {
    const { ensureP2pSession, sessionSeal, sessionSealP2pContentWire } = await import('@/services/p2p-session');
    if (await hasEncPrivateKey(selfIdentityId)) {
      try {
        let ratchetN: number | undefined;
        let ratchetPn: number | undefined;
        let sealedLength: number | undefined;
        const session = await ensureP2pSession({
          db,
          selfIdentityId,
          peerIdentityId,
          peerEncPublicKey: contact.encPublicKey,
        });
        const nativeWire = await sessionSealP2pContentWire({ db, session, messageId, conversationId, plaintext: text });
        if (nativeWire) {
          wireCiphertext = nativeWire.ciphertext;
          protocolVersion = nativeWire.protocolVersion;
          ratchetN = nativeWire.n;
          ratchetPn = nativeWire.pn;
          sealedLength = nativeWire.sealedLength;
        } else {
          const sealedInner = JSON.stringify({
            innerType: 'p2p_content',
            body: text,
            messageId,
            conversationId,
          });
          const { sealed, dhPub, n, pn } = await sessionSeal({
            db,
            session,
            plaintext: sealedInner,
            aad: selfIdentityId,
          });
          ratchetN = n;
          ratchetPn = pn;
          sealedLength = sealed.length;
          wireCiphertext = JSON.stringify({
            h: {
              magic: 'qc1',
              protocolVersion: 2,
              outerType: 'session',
              fromIdentityId: selfIdentityId,
              ratchetDhPub: dhPub,
              ratchetN: n,
              ratchetPn: pn,
            },
            b: sealed,
          });
          protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
        }
        diag('crypto/p2p', 'seal', {
          mode: 'session',
          to: shortId(peerIdentityId),
          msg: shortId(messageId),
          ...(ratchetN != null ? { n: ratchetN } : {}),
          ...(ratchetPn != null ? { pn: ratchetPn } : {}),
          ...(sealedLength != null ? { sealedLen: sealedLength } : {}),
        });
      } catch {
        wireCiphertext = await sealP2pBody({
          fromIdentityId: selfIdentityId,
          recipientEncPublicKey: contact.encPublicKey,
          inner: {
            innerType: 'p2p_content',
            body: text,
            messageId,
            conversationId,
          },
        });
        protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
        diag('crypto/p2p', 'seal', {
          mode: 'prekey_sealed',
          to: shortId(peerIdentityId),
          msg: shortId(messageId),
          fallback: true,
        });
      }
    } else {
      wireCiphertext = await sealP2pBody({
        fromIdentityId: selfIdentityId,
        recipientEncPublicKey: contact.encPublicKey,
        inner: {
          innerType: 'p2p_content',
          body: text,
          messageId,
          conversationId,
        },
      });
      protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
      diag('crypto/p2p', 'seal', {
        mode: 'prekey_sealed',
        to: shortId(peerIdentityId),
        msg: shortId(messageId),
        noEncPriv: true,
      });
    }
  } else {
    diag('crypto/p2p', 'seal', {
      mode: 'plaintext_legacy',
      to: shortId(peerIdentityId),
      msg: shortId(messageId),
      noPeerEnc: true,
    });
  }

  const digest = `${messageId}|${conversationId}|${wireCiphertext}|${createdAt}`;

  const message: Message = {
    messageId,
    conversationId,
    groupId: null,
    groupEpoch: null,
    orderId,
    messageType: 'text',
    messageFrom: selfIdentityId,
    messageTo: peerIdentityId,
    senderIdentityId: selfIdentityId,
    senderInstallationId: selfInstallationId,
    plaintext: text,
    ciphertext: wireCiphertext,
    createdAt,
    deliveryStatus: 'pending',
    isOutgoing: true,
  };
  const preview = (await import('@/services/chat-reply')).displayTextFromPlaintext(text);
  const nativelyCommitted = await persistOutgoingP2pTextNative({
    messageId,
    conversationId,
    selfIdentityId,
    peerIdentityId,
    selfInstallationId,
    orderId,
    plaintext: text,
    ciphertext: wireCiphertext,
    preview,
    receiptToken: receiptTokenForCiphertext(wireCiphertext),
    createdAt,
  });
  if (!nativelyCommitted) {
    await repo.insertMessage(db, message);
    await upsertDelivery(db, {
      messageId,
      recipientIdentityId: peerIdentityId,
      status: 'pending',
      reasonCode: null,
      attemptCount: 0,
      lastAttemptAt: null,
      nextAttemptAt: null,
      backfill: false,
      receiptToken: receiptTokenForCiphertext(wireCiphertext),
      createdAt,
    });
    await repo.upsertConversation(db, {
      conversationId,
      kind: 'p2p',
      peerIdentityId,
      groupId: null,
      updatedAt: createdAt,
      lastMessagePreview: preview,
      unreadCount: 0,
    });
  }

  const peerOnline = isPeerOnline(peerIdentityId, discoveredPeers, peerPublicKey);
  // Persistence is authoritative, but expose the in-flight state to the caller
  // while the serialized ratchet lane attempts the actual transport.
  if (peerOnline) message.deliveryStatus = 'delivering';
  diag('p2p/send', 'persisted', {
    to: shortId(peerIdentityId),
    status: contact.status,
    hasEnc: Boolean(contact.encPublicKey),
    online: peerOnline,
    pv: protocolVersion,
    msg: shortId(messageId),
  });
  if (peerOnline) {
    const normalizedPeerId = peerIdentityId.trim().toLowerCase();
    const normalizedPublicKey = peerPublicKey?.trim().toLowerCase();
    const nativeLivePeers = lanTransport.getLiveOutboxPeers<DiscoveredPeer>(
      Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
    );
    const peerDirectory = nativeLivePeers ?? discoveredPeers;
    const peer = peerDirectory.find(
      (candidate) =>
        candidate.identityId.trim().toLowerCase() === normalizedPeerId ||
        (normalizedPublicKey && candidate.publicKey.trim().toLowerCase() === normalizedPublicKey)
    );
    void runRatchetDeliveryLane(p2pRatchetLaneKey(selfIdentityId, peerIdentityId), async () => {
      try {
        if (!await ensureIdentitySigningKeyAvailable(selfIdentityId)) {
          throw new Error('Missing private key for active identity');
        }
        const nativePayload = await lanTransport.prepareP2pDeliveryEnvelope({
          selfIdentityId,
          peerIdentityId,
          conversationId,
          messageId,
          orderId,
          messageType: 'text',
          messageFrom: selfIdentityId,
          senderInstallationId: selfInstallationId,
          createdAt,
          ciphertext: wireCiphertext,
          protocolVersion,
        });
        const payload = nativePayload ?? {
          protocolVersion,
          messageId,
          conversationId,
          orderId,
          messageType: 'text' as const,
          messageFrom: selfIdentityId,
          messageTo: peerIdentityId,
          senderIdentityId: selfIdentityId,
          senderInstallationId: selfInstallationId,
          createdAt,
          nonce: messageId,
          ciphertext: wireCiphertext,
          messageDigest: digest,
          sendSignature: await signWithIdentityKey(selfIdentityId, digest),
        };
        const nativeStatus = await sendP2pMessageAndCommitNative({
          peerIdentityId, host: peer?.host, port: peer?.port, payload,
          messageId, attemptCount: 1,
        });
        const committedStatus = nativeStatus === undefined
          ? await (async () => {
              if (peer?.host && peer.port > 0) await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
              await lanTransport.sendP2pMessage({ peerIdentityId, host: peer?.host, port: peer?.port, payload });
              return repo.commitP2pSendSuccess({ db, messageId, recipientIdentityId: peerIdentityId, attemptCount: 1, now: Date.now() });
            })()
          : nativeStatus;
        if (committedStatus === null) {
          await upsertDelivery(db, {
            messageId,
            recipientIdentityId: peerIdentityId,
            status: 'sent',
            reasonCode: null,
            attemptCount: 1,
            lastAttemptAt: Date.now(),
            nextAttemptAt: null,
            backfill: false,
            createdAt,
          });
          await repo.updateMessageStatus(db, messageId, 'sent');
        }
        const finalSendStatus = committedStatus === 'delivered' ? 'delivered' : 'sent';
        message.deliveryStatus = finalSendStatus;
        onTransportStatus?.(messageId, finalSendStatus);
        diag('p2p/send', 'sent', { to: shortId(peerIdentityId), msg: shortId(messageId) });
      } catch (e) {
        const { markPeerTransportDead } = await import('@/services/channel-online');
        markPeerTransportDead(peerIdentityId);
        diag('p2p/send', 'send-failed', {
          to: shortId(peerIdentityId),
          err: e instanceof Error ? e.message : String(e),
        });
        // The outbox still owns retries, so a transport miss returns to Queued
        // instead of claiming success or permanently failing the message.
        message.deliveryStatus = 'pending';
        onTransportStatus?.(messageId, 'pending');
      }
    });
  } else {
    diag('p2p/send', 'queued-offline', { to: shortId(peerIdentityId) });
  }
  return message;
}
