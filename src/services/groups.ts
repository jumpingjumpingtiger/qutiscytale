import type { SQLiteDatabase } from 'expo-sqlite';
import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';
import type { LanGroupSyncPayload, LanInboundMessage } from 'lan-transport';

import { repo } from '@/db/repository';
import {
  loadGroupGrantPublicKey,
  hasGroupGrantPrivateKey,
  createGroupRootMaterial,
  adoptGroupRootKey,
  createNativeGroupGrantKeyPair,
  ensureIdentitySigningKeyAvailable,
  saveGroupGrantKeyPair,
  saveGroupRootPrivateKey,
  signWithIdentityKey,
} from '@/db/secure-keys';
import { isGroupChannelOnline, PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS } from '@/services/channel-online';
import { isChatTargetBlocked } from '@/services/chat-blocks';
import type { GrantChain } from '@/services/grant-chain';
import {
  computeGrantChainDigest,
  createRootGrant,
  extendGrantChain,
  grantChainHolder,
  serializeGrantChain,
  verifyGrantChain,
} from '@/services/grant-chain';
import { getLanBoundHint, lanBoundHintsCompatible } from '@/services/lan-fingerprint';
import { lanTransport } from '@/services/lan-transport';
import { sendSystemToPeer } from '@/services/lan-system';
import { PROTOCOL_VERSION_ENCRYPTED } from '@/services/p2p-envelope';
import {
  groupRatchetLaneKey,
  runRatchetDeliveryLane,
} from '@/services/ratchet-delivery-lane';
import { SYS } from '@/services/system-protocol';
import { ensureLanBoundPermissions } from '@/services/wifi-permission';
import type { DiscoveredGroup, DiscoveredPeer, Group, GroupDiscoverPayload, GroupInvitePayload, GroupMember, GroupType, Message } from '@/types/models';
import {
  generateJoinToken,
  generateKeyPair,
  randomHex,
  sha256Hex,
  signMessage,
} from '@/utils/crypto';
import {
  buildGroupOrderId,
  createGroupConversationId,
  createMessageId,
  deriveGroupIdFromRootSignature,
  hostBitsFromIp,
} from '@/utils/ids';

const nativeGroupQr = Platform.OS === 'android'
  ? requireNativeModule<{ buildGroupDiscoverQrPayload: (groupId: string, ttlMs?: number) => Promise<string> }>('ChatThread')
  : null;
const nativeGroupCreator = Platform.OS === 'android'
  ? requireNativeModule<{
      createGroupNative: (groupName: string, groupType: GroupType) => Promise<string>;
      announceCreatedGroupNative: (groupId: string) => Promise<number>;
    }>('ChatThread')
  : null;

let localSeq = 0;
let lamport = Date.now();

/** Throttle anti-entropy roster replies: groupId → peerId → lastMs */
const rosterReplyAt = new Map<string, number>();
const ROSTER_REPLY_COOLDOWN_MS = 12_000;

function rosterReplyKey(groupId: string, peerId: string): string {
  return `${groupId}:${peerId}`;
}

async function replyRosterIfWeHaveExtras(params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  toPeerId: string;
  syncMemberIds?: Set<string>;
  rosterHasExtras?: boolean;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  if (params.toPeerId === params.selfIdentityId) return;
  const weHaveExtras = params.rosterHasExtras ?? (await repo.listGroupMembers(params.db, params.groupId))
    .some((m) => !params.syncMemberIds?.has(m.identityId));
  if (!weHaveExtras) return;

  const key = rosterReplyKey(params.groupId, params.toPeerId);
  const now = Date.now();
  if (now - (rosterReplyAt.get(key) ?? 0) < ROSTER_REPLY_COOLDOWN_MS) return;
  rosterReplyAt.set(key, now);

  await broadcastGroupSync({
    db: params.db,
    groupId: params.groupId,
    reason: 'bootstrap',
    initiatedBy: params.selfIdentityId,
    discoveredPeers: params.discoveredPeers,
  });
}

/**
 * Ask a LAN peer to push their roster for a group (catch-up if we missed join).
 */
export async function requestGroupRosterFromPeer(params: {
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  groupId: string;
  host?: string;
  port?: number;
}): Promise<void> {
  if (params.host && params.port && params.port > 0 && !lanTransport.canSendSystemMessageNative()) {
    try {
      await lanTransport.connectPeer(params.peerIdentityId, params.host, params.port);
    } catch {
      // best-effort
    }
  }
  await sendSystemToPeer({
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.peerIdentityId,
    prefix: SYS.groupSyncRequest,
    body: { groupId: params.groupId },
    host: params.host,
    port: params.port,
  });
}

/**
 * agent.14 §4.1–4.2: generate an Ed25519 group_root keypair, derive groupId
 * from a root signature over the creation params (proof-of-possession, not
 * pure randomness), and self-grant the creator as the chain root.
 */
export async function createGroup(params: {
  db: SQLiteDatabase | null;
  selfIdentityId: string;
  selfPublicKey: string;
  selfEncPublicKey: string;
  selfNickname: string;
  groupName: string;
  groupType: GroupType;
  boundLanHint?: string | null;
}): Promise<Group> {
  if (Platform.OS === 'android') {
    return JSON.parse(await nativeGroupCreator!.createGroupNative(params.groupName, params.groupType)) as Group;
  }
  const db = params.db;
  if (!db) throw new Error('Local group database is unavailable.');
  const now = Date.now();
  const groupName = params.groupName.trim() || 'New group';

  const creationPayload = [groupName, params.groupType, params.selfPublicKey, String(now)].join('|');
  const nativeRoot = await createGroupRootMaterial(creationPayload);
  const rootKeyPair = nativeRoot ? null : await generateKeyPair();
  const rootPublicKey = nativeRoot?.publicKey ?? rootKeyPair!.publicKey;
  const rootSignature = nativeRoot?.signature ?? await signMessage(creationPayload, rootKeyPair!.privateKey);
  const groupId = deriveGroupIdFromRootSignature(rootPublicKey, rootSignature);
  if (nativeRoot) await adoptGroupRootKey(nativeRoot.keyHandle, groupId);
  else await saveGroupRootPrivateKey(groupId, rootKeyPair!.privateKey);

  // Creator's member grant keypair (distinct from group_root and personal identity).
  const nativeGrant = await createNativeGroupGrantKeyPair(groupId);
  const creatorGrantPair = nativeGrant ? null : await generateKeyPair();
  const creatorGrantPub = nativeGrant?.publicKey ?? creatorGrantPair!.publicKey;
  if (creatorGrantPair) await saveGroupGrantKeyPair(groupId, creatorGrantPair);

  const rootGrant = await createRootGrant({
    groupId,
    creatorGrantPub,
  });
  const grantChain: GrantChain = [rootGrant];

  const group: Group = {
    groupId,
    groupName,
    groupType: params.groupType,
    groupEpoch: 1,
    groupRootPublicKey: rootPublicKey,
    boundLanHint: params.groupType === 'lan_bound' ? (params.boundLanHint ?? null) : null,
    createdAt: now,
    joinedAt: now,
  };
  await repo.upsertGroup(db, group);
  await repo.upsertGroupMember(db, {
    groupId: group.groupId,
    identityId: params.selfIdentityId,
    publicKey: params.selfPublicKey,
    grantPublicKey: creatorGrantPub,
    encPublicKey: params.selfEncPublicKey,
    nickname: params.selfNickname,
    joinedAt: now,
  });
  await repo.upsertConversation(db, {
    conversationId: createGroupConversationId(group.groupId),
    kind: 'group',
    peerIdentityId: null,
    groupId: group.groupId,
    updatedAt: now,
    lastMessagePreview: null,
    unreadCount: 0,
  });
  // Solo creator init key (real secret). Join/leave BD replaces it for the cohort.
  const { commitGroupInitKeyLocally, upsertGroupCryptoMeta } = await import('@/services/group-crypto');
  const { upsertViewRecord, refreshGroupMergleRoot } = await import('@/services/group-view-sync');
  const soloGenerationId = await createMessageId();
  const soloInitHex = await randomHex(32);
  await commitGroupInitKeyLocally({
    groupId: group.groupId,
    generationId: soloGenerationId,
    groupInitKeyHex: soloInitHex,
  });
  await upsertGroupCryptoMeta(db, {
    groupId: group.groupId,
    committedGenerationId: soloGenerationId,
    heldGenerationId: soloGenerationId,
  });
  await upsertViewRecord(db, {
    groupId: group.groupId,
    memberId: params.selfIdentityId,
    status: 'active',
    grantChainDigest: computeGrantChainDigest(grantChain),
    grantChainJson: serializeGrantChain(grantChain),
    leaveTombstoneFp: null,
    eventTime: now,
    signature: rootGrant.signature,
    signerIdentity: params.selfIdentityId,
  });
  await refreshGroupMergleRoot(db, group.groupId);
  return group;
}

/**
 * Builds the invite payload. When `inviteeGrantPub` is known (approving a
 * join request that already carried the applicant's fresh group grant pubkey)
 * the inviter's own grant chain is extended with a fresh signed link for that
 * grantee.
 *
 * Anonymous QR / Share use `createGroupDiscoverPayload` instead — discovery
 * only; membership still requires Approve.
 *
 * The invite never carries message keys; only the public
 * `groupRootPublicKey` + signed grant chain are exposed.
 */
export async function createGroupInvite(params: {
  db: SQLiteDatabase;
  group: Group;
  inviterIdentityId: string;
  inviterPublicKey?: string;
  inviterNickname?: string;
  /** Applicant's group grant public key (not personal identity pubkey). */
  inviteeGrantPub?: string;
  ttlMs?: number;
}): Promise<GroupInvitePayload> {
  const expiredAt = Date.now() + (params.ttlMs ?? 24 * 60 * 60 * 1000);
  const members = await repo.listGroupMembers(params.db, params.group.groupId);

  const { getMemberGrantChain } = await import('@/services/group-view-sync');
  const inviterChain = await getMemberGrantChain(
    params.db,
    params.group.groupId,
    params.inviterIdentityId
  );

  let grantChain: GrantChain = inviterChain;
  if (params.inviteeGrantPub) {
    if (inviterChain.length === 0) {
      throw new Error(
        'Approver has no membership grant chain — cannot certify this join. Re-sync the group or approve from another member.'
      );
    }
    const inviterGrantKeyAvailable = await hasGroupGrantPrivateKey(params.group.groupId);
    const inviterGrantPub =
      (await loadGroupGrantPublicKey(params.group.groupId)) ||
      grantChainHolder(inviterChain) ||
      '';
    if (!inviterGrantKeyAvailable || !inviterGrantPub) {
      throw new Error('Approver group grant key unavailable — leave/rejoin or recreate the group');
    }
    grantChain = await extendGrantChain({
      chain: inviterChain,
      groupId: params.group.groupId,
      granteeGrantPub: params.inviteeGrantPub,
      approverGrantPub: inviterGrantPub,
    });
  }

  return {
    kind: 'group_invite',
    groupId: params.group.groupId,
    groupName: params.group.groupName,
    groupType: params.group.groupType,
    groupEpoch: params.group.groupEpoch,
    groupRootPublicKey: params.group.groupRootPublicKey,
    grantChain,
    joinToken: await generateJoinToken(),
    expiredAt,
    inviterIdentityId: params.inviterIdentityId,
    inviterPublicKey: params.inviterPublicKey,
    inviterNickname: params.inviterNickname,
    members: members.map((m) => ({
      identityId: m.identityId,
      publicKey: m.publicKey,
      grantPublicKey: m.grantPublicKey,
      encPublicKey: m.encPublicKey || undefined,
      nickname: m.nickname,
    })),
    boundLanHint: params.group.boundLanHint,
  };
}

/** Soft discovery payload for QR / Share (plan B — not a membership grant). */
export async function createGroupDiscoverPayload(params: {
  group: Group;
  hostIdentityId: string;
  host?: string;
  port?: number;
  ttlMs?: number;
}): Promise<GroupDiscoverPayload> {
  if (Platform.OS === 'android') {
    return JSON.parse(await nativeGroupQr!.buildGroupDiscoverQrPayload(params.group.groupId, params.ttlMs)) as GroupDiscoverPayload;
  }
  const endpoint = params.host && params.port ? null : await lanTransport.getLocalEndpoint().catch(() => null);
  return {
    kind: 'group_discover',
    groupId: params.group.groupId,
    groupName: params.group.groupName,
    groupType: params.group.groupType,
    groupEpoch: params.group.groupEpoch,
    hostIdentityId: params.hostIdentityId,
    host: params.host ?? endpoint?.host,
    port: params.port ?? endpoint?.port,
    boundLanHint: params.group.boundLanHint,
    expiredAt: Date.now() + (params.ttlMs ?? 24 * 60 * 60 * 1000),
  };
}

/** Build a group QR by id so Android can resolve group/owner state without an Expo SQLite round trip. */
export async function createGroupDiscoverPayloadForId(params: {
  db: SQLiteDatabase;
  groupId: string;
  hostIdentityId?: string;
  ttlMs?: number;
}): Promise<GroupDiscoverPayload> {
  if (Platform.OS === 'android') {
    return JSON.parse(await nativeGroupQr!.buildGroupDiscoverQrPayload(params.groupId, params.ttlMs)) as GroupDiscoverPayload;
  }
  const group = await repo.getGroup(params.db, params.groupId);
  if (!group) throw new Error('Group not found');
  if (!params.hostIdentityId) throw new Error('Active identity unavailable');
  return createGroupDiscoverPayload({
    group,
    hostIdentityId: params.hostIdentityId,
    ttlMs: params.ttlMs,
  });
}

export async function joinGroupFromInvite(params: {
  db: SQLiteDatabase;
  invite: {
    groupId: string;
    groupName: string;
    groupType?: GroupType;
    groupEpoch?: number;
    groupRootPublicKey?: string;
    grantChain?: GrantChain;
    joinToken: string;
    expiredAt: number;
    inviterIdentityId: string;
    inviterPublicKey?: string;
    inviterNickname?: string;
    members?: Array<{
      identityId: string;
      publicKey: string;
      grantPublicKey?: string;
      encPublicKey?: string;
      nickname: string;
    }>;
    boundLanHint?: string | null;
  };
  selfIdentityId: string;
  authenticatedSenderIdentityId?: string;
  selfPublicKey: string;
  selfEncPublicKey?: string;
  selfNickname: string;
  selfInstallationId?: string;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<Group> {
  if (params.invite.expiredAt < Date.now()) {
    throw new Error('Invite expired');
  }

  const groupType = params.invite.groupType ?? 'lan_unbound';
  const boundLanHint = params.invite.boundLanHint ?? null;
  if (groupType === 'lan_bound') {
    const { granted } = await ensureLanBoundPermissions();
    if (!granted) {
      throw new Error(
        'Location permission is required to join a LAN-bound group so the app can verify the Wi‑Fi BSSID.'
      );
    }
    const nativeCompatibility = Platform.OS === 'android'
      ? await lanTransport.isLanBoundHintCompatible(boundLanHint)
      : null;
    const compatible = nativeCompatibility ?? lanBoundHintsCompatible(boundLanHint, await getLanBoundHint());
    if (!compatible) {
      throw new Error(
        'This LAN-bound group requires the same physical Wi‑Fi (BSSID). Connect to the creator’s network, enable Location, and try again.'
      );
    }
  }

  if (Platform.OS === 'android') {
    // Native code validates the active owner, ensures the grant key in
    // Keystore, commits membership/view state, then dispatches group sync.
    const nativeJoin = await repo.joinGroupFromInviteNative(JSON.stringify({
      selfIdentityId: params.selfIdentityId,
      authenticatedSenderIdentityId: params.authenticatedSenderIdentityId,
      invite: params.invite,
      now: Date.now(),
    }));
    if (!nativeJoin) throw new Error('Native group invite join returned no committed group.');
    return JSON.parse(nativeJoin) as Group;
  }

  const existing = await repo.getGroup(params.db, params.invite.groupId);
  const now = Date.now();
  const groupRootPublicKey =
    params.invite.groupRootPublicKey ?? existing?.groupRootPublicKey ?? '';
  const chain = params.invite.grantChain ?? [];
  if (chain.length === 0 || !groupRootPublicKey) {
    throw new Error(
      'Invite missing grant chain / group root — membership cannot be certified'
    );
  }

  // Ensure we hold a (possibly fresh) group grant keypair for this group before
  // ingesting — leave destroyed any prior pair; re-join always mints new keys.
  let selfGrantPub = await loadGroupGrantPublicKey(params.invite.groupId);
  if (!selfGrantPub) {
    const nativePair = await createNativeGroupGrantKeyPair(params.invite.groupId);
    if (nativePair) selfGrantPub = nativePair.publicKey;
    else {
      const pair = await generateKeyPair();
      await saveGroupGrantKeyPair(params.invite.groupId, pair);
      selfGrantPub = pair.publicKey;
    }
  }

  // Membership only — message keys arrive via BD / key_restore, never from invite.
  const group: Group = {
    groupId: params.invite.groupId,
    groupName: params.invite.groupName,
    groupType,
    groupEpoch: params.invite.groupEpoch ?? existing?.groupEpoch ?? 1,
    groupRootPublicKey,
    boundLanHint: boundLanHint ?? existing?.boundLanHint ?? null,
    createdAt: existing?.createdAt ?? now,
    joinedAt: existing?.joinedAt ?? now,
  };

  // Seed full roster from invite (offline + online), then ensure self + inviter.
  const roster = params.invite.members ?? [];
  const joinedMembers: GroupMember[] = [];
  for (const m of roster) {
    if (!m.identityId) continue;
    joinedMembers.push({
      groupId: group.groupId,
      identityId: m.identityId,
      publicKey: m.publicKey,
      grantPublicKey: m.grantPublicKey ?? '',
      encPublicKey: m.encPublicKey ?? '',
      nickname: m.nickname,
      joinedAt: now,
    });
  }
  if (params.invite.inviterIdentityId) {
    const inviterFromRoster = roster.find(
      (m) => m.identityId === params.invite.inviterIdentityId
    );
    joinedMembers.push({
      groupId: group.groupId,
      identityId: params.invite.inviterIdentityId,
      publicKey:
        params.invite.inviterPublicKey ??
        inviterFromRoster?.publicKey ??
        '',
      grantPublicKey: inviterFromRoster?.grantPublicKey ?? '',
      encPublicKey: inviterFromRoster?.encPublicKey ?? '',
      nickname:
        params.invite.inviterNickname ??
        inviterFromRoster?.nickname ??
        params.invite.inviterIdentityId.slice(0, 8),
      joinedAt: now,
    });
  }
  joinedMembers.push({
    groupId: group.groupId,
    identityId: params.selfIdentityId,
    publicKey: params.selfPublicKey,
    grantPublicKey: selfGrantPub,
    encPublicKey: params.selfEncPublicKey ?? '',
    nickname: params.selfNickname,
    joinedAt: now,
  });

  const conversationId = createGroupConversationId(group.groupId);
  let relationStubHash: string | null = null;
  try {
    const { computeRelationStub } = await import('@/services/relation-stubs');
    relationStubHash = await computeRelationStub({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      peerOrGroupId: group.groupId,
      relationType: 'group',
    });
  } catch { /* preserve the existing best-effort tombstone cleanup behavior */ }
  const nativeSeeded = await repo.commitJoinedGroupSnapshot({
    selfIdentityId: params.selfIdentityId,
    group,
    members: joinedMembers,
    conversationId,
    now,
    relationStubHash,
    grantChain: chain,
    inviterIdentityId: params.invite.inviterIdentityId,
    inviteExpiredAt: params.invite.expiredAt,
  });
  if (!nativeSeeded) {
    await repo.upsertGroup(params.db, group);
    if (relationStubHash) {
      const removed = await repo.deleteRelationStub(relationStubHash);
      if (!removed) await params.db.runAsync('DELETE FROM relation_stubs WHERE stub_hash = ?', relationStubHash);
    }
    for (const member of joinedMembers) await repo.upsertGroupMember(params.db, member);
    const prev = await repo.getConversation(params.db, conversationId);
    await repo.upsertConversation(params.db, {
      conversationId,
      kind: 'group',
      peerIdentityId: null,
      groupId: group.groupId,
      updatedAt: now,
      lastMessagePreview: prev?.lastMessagePreview ?? null,
      unreadCount: prev?.unreadCount ?? 0,
    });
    await repo.ackPendingGroupJoinRequests(params.db, group.groupId);
  }

  let nativeFinished = false;
  if (nativeSeeded) {
    try {
      nativeFinished = await repo.completeJoinedGroupInviteNative({
        ownerIdentityId: params.selfIdentityId,
        groupId: group.groupId,
        inviterIdentityId: params.invite.inviterIdentityId,
        selfGrantPublicKey: selfGrantPub,
        requestRoster: Boolean(params.selfInstallationId && params.invite.inviterIdentityId),
        requestGrantExtension: Boolean(
          params.selfInstallationId && params.invite.inviterIdentityId &&
          grantChainHolder(chain) !== selfGrantPub
        ),
      });
    } catch {
      // Follow-up sends are best-effort if the foreground transport shuts down.
    }
  }

  // Verify + persist the grant chain carried by the invite (agent.14 §4.2).
  await ingestInviteGrantChain({
    db: params.db,
    groupId: group.groupId,
    groupRootPublicKey,
    grantChain: chain,
    selfIdentityId: params.selfIdentityId,
    selfGrantPub,
    selfInstallationId: params.selfInstallationId,
    inviterIdentityId: params.invite.inviterIdentityId,
    nativeRecordCommitted: nativeSeeded,
    nativeExtensionHandled: nativeFinished,
  });
  // Confirm we actually hold a verified chain for ourselves after ingest.
  const { getMemberGrantChain } = await import('@/services/group-view-sync');
  const selfChain = await getMemberGrantChain(
    params.db,
    group.groupId,
    params.selfIdentityId
  );
  if (selfChain.length === 0) {
    // Anonymous QR path may still be requesting extension — only fail when
    // the invite claimed to already grant us (terminal holder == our grant pub)
    // but verification dropped it.
    const { grantChainHolder } = await import('@/services/grant-chain');
    if (grantChainHolder(chain) === selfGrantPub) {
      throw new Error('Invite grant chain failed verification');
    }
  }

  if (!nativeFinished) {
    // Announce join so existing online members rotate epoch + sync key.
    await broadcastGroupSync({
      db: params.db,
      groupId: group.groupId,
      reason: 'join',
      initiatedBy: params.selfIdentityId,
      discoveredPeers: params.discoveredPeers,
    });
  }

  // BUG-37: pull roster from inviter with a live connect when possible.
  if (!nativeFinished && params.selfInstallationId && params.invite.inviterIdentityId) {
    const inviterPeer = params.discoveredPeers?.find(
      (p) => p.identityId === params.invite.inviterIdentityId
    );
    try {
      await requestGroupRosterFromPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: params.invite.inviterIdentityId,
        groupId: group.groupId,
        host: inviterPeer?.host,
        port: inviterPeer?.port,
      });
    } catch {
      // best-effort
    }
  }

  return (await repo.getGroup(params.db, group.groupId)) ?? group;
}

/**
 * Verify an invite's grant chain against groupRootPublicKey.
 * - If it already grants us (terminal grantee == our group grant pub), store it
 *   as our own membership proof.
 * - Otherwise it's just the inviter's own chain (anonymous QR/Share export);
 *   record it under the inviter and ask them for our own extension.
 */
async function ingestInviteGrantChain(params: {
  db: SQLiteDatabase;
  groupId: string;
  groupRootPublicKey: string;
  grantChain: GrantChain;
  selfIdentityId: string;
  selfGrantPub: string;
  selfInstallationId?: string;
  inviterIdentityId?: string;
  nativeRecordCommitted?: boolean;
  nativeExtensionHandled?: boolean;
}): Promise<void> {
  const { grantChain, groupRootPublicKey } = params;
  if (!Array.isArray(grantChain) || grantChain.length === 0 || !groupRootPublicKey) return;

  const chainOk = params.nativeRecordCommitted
    || await verifyGrantChain(grantChain, groupRootPublicKey, params.groupId);
  if (!chainOk) return;

  const { upsertViewRecord, refreshGroupMergleRoot } = await import('@/services/group-view-sync');
  const holderPub = grantChainHolder(grantChain);
  const last = grantChain[grantChain.length - 1]!;

  if (holderPub && holderPub === params.selfGrantPub) {
    if (!params.nativeRecordCommitted) {
      await upsertViewRecord(params.db, {
        groupId: params.groupId,
        memberId: params.selfIdentityId,
        status: 'active',
        grantChainDigest: computeGrantChainDigest(grantChain),
        grantChainJson: serializeGrantChain(grantChain),
        leaveTombstoneFp: null,
        eventTime: Date.now(),
        signature: last.signature,
        signerIdentity: params.selfIdentityId,
      });
      await refreshGroupMergleRoot(params.db, params.groupId);
    }
    return;
  }

  if (params.inviterIdentityId) {
    if (!params.nativeRecordCommitted) {
      await upsertViewRecord(params.db, {
        groupId: params.groupId,
        memberId: params.inviterIdentityId,
        status: 'active',
        grantChainDigest: computeGrantChainDigest(grantChain),
        grantChainJson: serializeGrantChain(grantChain),
        leaveTombstoneFp: null,
        eventTime: Date.now(),
        signature: last.signature,
        signerIdentity: params.inviterIdentityId,
      });
      await refreshGroupMergleRoot(params.db, params.groupId);
    }
    if (params.selfInstallationId && !params.nativeExtensionHandled) {
      try {
        await requestGrantExtension({
          db: params.db,
          groupId: params.groupId,
          selfIdentityId: params.selfIdentityId,
          selfGrantPub: params.selfGrantPub,
          selfInstallationId: params.selfInstallationId,
          approverIdentityId: params.inviterIdentityId,
        });
      } catch {
        // best-effort — falls back to bootstrap sync / stays unverified until retried
      }
    }
  }
}

/**
 * Ask an already-granted member to extend their chain for us (agent.14 §4.2).
 * Used when an invite only carried the inviter's own chain (anonymous QR /
 * Share export couldn't know our grant pubkey at invite-creation time).
 */
export async function requestGrantExtension(params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  selfGrantPub: string;
  selfInstallationId: string;
  approverIdentityId: string;
}): Promise<void> {
  await sendSystemToPeer({
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.approverIdentityId,
    prefix: SYS.groupGrantRequest,
    body: {
      groupId: params.groupId,
      granteeIdentityId: params.selfIdentityId,
      granteeGrantPub: params.selfGrantPub,
    },
  });
}

/** Soft-discover a group to an accepted LAN contact (plan B — they still must request + Approve). */
export async function inviteContactToGroup(params: {
  db: SQLiteDatabase;
  group: Group;
  selfIdentityId: string;
  selfPublicKey: string;
  selfNickname: string;
  selfInstallationId: string;
  peerIdentityId: string;
}): Promise<void> {
  let host: string | undefined;
  let port: number | undefined;
  try {
    const ep = await lanTransport.getLocalEndpoint();
    if (ep?.host && ep.port > 0) {
      host = ep.host;
      port = ep.port;
    }
  } catch {
    // best-effort
  }
  await announceGroupToPeer({
    group: params.group,
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.peerIdentityId,
    host: host ?? '0.0.0.0',
    port: port ?? 0,
  });
}

/** Persist a freshly-issued grant chain under the grantee's own view record. */
async function recordGrantedMemberLocally(params: {
  db: SQLiteDatabase;
  groupId: string;
  memberId: string;
  grantChain: GrantChain;
}): Promise<void> {
  if (!Array.isArray(params.grantChain) || params.grantChain.length === 0) return;
  const { upsertViewRecord, refreshGroupMergleRoot } = await import('@/services/group-view-sync');
  const last = params.grantChain[params.grantChain.length - 1]!;
  await upsertViewRecord(params.db, {
    groupId: params.groupId,
    memberId: params.memberId,
    status: 'active',
    grantChainDigest: computeGrantChainDigest(params.grantChain),
    grantChainJson: serializeGrantChain(params.grantChain),
    leaveTombstoneFp: null,
    eventTime: Date.now(),
    signature: last.signature,
    signerIdentity: params.memberId,
  });
  await refreshGroupMergleRoot(params.db, params.groupId);
}

/** Soft-discover: announce group presence (no key) to a peer. */
export async function announceGroupToPeer(params: {
  group: Group;
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  /** Our listen endpoint (embedded in the announce for Join routing). */
  host: string;
  port: number;
}): Promise<void> {
  await sendSystemToPeer({
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.peerIdentityId,
    prefix: SYS.groupAnnounce,
    body: {
      groupId: params.group.groupId,
      groupName: params.group.groupName,
      groupType: params.group.groupType,
      groupEpoch: params.group.groupEpoch,
      host: params.host,
      port: params.port,
      hostIdentityId: params.selfIdentityId,
    },
  });
}

/**
 * Push a freshly created (or updated) group to peers already online.
 * Create does not wait for the next onPeerDiscovered + cooldown cycle.
 */
export async function announceGroupToOnlinePeers(params: {
  group: Group;
  selfIdentityId: string;
  selfInstallationId: string;
  discoveredPeers: DiscoveredPeer[];
  /** Our LAN listen endpoint advertised in the announce body. */
  localHost: string;
  localPort: number;
}): Promise<number> {
  if (Platform.OS === 'android') {
    return nativeGroupCreator!.announceCreatedGroupNative(params.group.groupId);
  }
  let localHost = params.localHost;
  let localPort = params.localPort;
  if (!localHost || localPort <= 0) {
    const endpoint = await lanTransport.getLocalEndpoint().catch(() => null);
    localHost = endpoint?.host ?? localHost;
    localPort = endpoint?.port ?? localPort;
  }
  if (!localHost || localPort <= 0) return 0;
  let sent = 0;
  const nativeLivePeers = lanTransport.getLiveOutboxPeers<DiscoveredPeer>(
    Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
  );
  for (const peer of nativeLivePeers ?? params.discoveredPeers) {
    if (!peer.identityId || peer.identityId === params.selfIdentityId) continue;
    if (!peer.host || peer.port <= 0) continue;
    try {
      if (!lanTransport.canSendSystemMessageNative()) {
        try {
          await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
        } catch {
          // best-effort
        }
      }
      await announceGroupToPeer({
        group: params.group,
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: peer.identityId,
        host: localHost,
        port: localPort,
      });
      sent += 1;
    } catch {
      // best-effort per peer
    }
  }
  return sent;
}

/**
 * Pick a random online member who announced the group (any member may handle
 * the join request — not only the creator). Falls back to the latest announcer.
 */
export function pickRandomJoinMember(params: {
  group: DiscoveredGroup;
  discoveredPeers?: DiscoveredPeer[];
}): { identityId: string; host: string; port: number } | null {
  const nativeLivePeers = lanTransport.getLiveOutboxPeers<DiscoveredPeer>(
    Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
  );
  const peers = nativeLivePeers ?? params.discoveredPeers ?? [];
  const liveById = new Map(peers.map((p) => [p.identityId, p]));
  const fromAnnouncers = (params.group.announcers ?? [])
    .map((a) => liveById.get(a.identityId))
    .filter((p): p is DiscoveredPeer => !!p && !!p.host && p.host !== '0.0.0.0' && p.port > 0)
    .map((p) => ({ identityId: p.identityId, host: p.host, port: p.port }));
  const fallbackPeer = params.group.hostIdentityId
    ? liveById.get(params.group.hostIdentityId)
    : undefined;
  const candidates =
    fromAnnouncers.length > 0
      ? fromAnnouncers
      : fallbackPeer && fallbackPeer.host && fallbackPeer.host !== '0.0.0.0' && fallbackPeer.port > 0
        ? [
            {
              identityId: fallbackPeer.identityId,
              host: fallbackPeer.host,
              port: fallbackPeer.port,
            },
          ]
        : [];
  if (candidates.length === 0) return null;
  return candidates[Math.floor(Math.random() * candidates.length)]!;
}

/** Ask any online group member to queue a join request (Discover — needs approval). */
export async function requestGroupJoin(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  selfPublicKey: string;
  selfEncPublicKey: string;
  selfNickname: string;
  /** Any current member — not necessarily the group creator. */
  memberIdentityId: string;
  groupId: string;
  host?: string;
  port?: number;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  if (params.host && params.port && params.port > 0 && !lanTransport.canSendSystemMessageNative()) {
    try {
      await lanTransport.connectPeer(params.memberIdentityId, params.host, params.port);
    } catch {
      // best-effort
    }
  }
  const { enqueuePendingLanAction, flushPendingLanActions } = await import(
    '@/services/pending-lan'
  );
  // peerHost/peerPort: routing to the chosen member (local only, stripped before wire).
  // replyHost/replyPort: applicant listen endpoint so the approver can reply invite/deny
  // even when the applicant is not (yet) in NSD discovery.
  let replyHost: string | undefined;
  let replyPort: number | undefined;
  try {
    const ep = await lanTransport.getLocalEndpoint();
    if (ep?.host && ep.port > 0) {
      replyHost = ep.host;
      replyPort = ep.port;
    }
  } catch {
    // best-effort
  }
  // Mint a group grant keypair once per join attempt. Leave destroys prior keys;
  // while Pending, reuse the same pubkey so Approve's chain still matches.
  let grantPublicKey = await loadGroupGrantPublicKey(params.groupId);
  if (!grantPublicKey) {
    const nativePair = await createNativeGroupGrantKeyPair(params.groupId);
    if (nativePair) grantPublicKey = nativePair.publicKey;
    else {
      const pair = await generateKeyPair();
      await saveGroupGrantKeyPair(params.groupId, pair);
      grantPublicKey = pair.publicKey;
    }
  }
  const body = {
    groupId: params.groupId,
    publicKey: params.selfPublicKey,
    encPublicKey: params.selfEncPublicKey,
    grantPublicKey,
    nickname: params.selfNickname,
    installationId: params.selfInstallationId,
    ...(replyHost && replyPort ? { replyHost, replyPort } : {}),
    ...(params.host && params.port && params.port > 0
      ? { peerHost: params.host, peerPort: params.port }
      : {}),
  };
  // BUG-35: enqueue first (fresh created_at), then drop any OTHER stale join
  // rows for this group. Deleting *before* enqueue raced with loadPendingJoins
  // and could leave Discover on Join with nothing to show.
  const actionId = `group_join_request:${params.memberIdentityId}:${params.groupId}`;
  const nativeQueued = await repo.queueGroupJoinRequestNative({
    groupId: params.groupId,
    peerIdentityId: params.memberIdentityId,
    actionId,
    payloadJson: JSON.stringify(body),
    createdAt: Date.now(),
  });
  if (!nativeQueued) {
    await enqueuePendingLanAction({
      db: params.db,
      kind: 'group_join_request',
      peerIdentityId: params.memberIdentityId,
      groupId: params.groupId,
      body,
      resetCreatedAt: true,
    });
    await repo.deletePendingGroupJoinRequestsExcept(params.db, params.groupId, actionId);
  }
  try {
    const { diag } = await import('@/utils/diag');
    diag('group_join/send', 'enqueued', {
      g: params.groupId.slice(0, 8),
      to: params.memberIdentityId.slice(0, 8),
      id: actionId.slice(0, 24),
    });
  } catch {
    // ignore
  }
  await flushPendingLanActions({
    db: params.db,
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    discoveredPeers: params.discoveredPeers ?? [],
  });
}

async function connectRequesterForJoinReply(params: {
  requesterIdentityId: string;
  replyHost?: string | null;
  replyPort?: number | null;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  const nativeLivePeers = lanTransport.getLiveOutboxPeers<DiscoveredPeer>(
    Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
  );
  const peer = (nativeLivePeers ?? params.discoveredPeers ?? []).find(
    (p) => p.identityId === params.requesterIdentityId,
  );
  const host =
    (peer?.host && peer.host !== '0.0.0.0' ? peer.host : undefined) ||
    (nativeLivePeers === null && params.replyHost && params.replyHost.length > 0 ? params.replyHost : undefined);
  const port =
    peer?.port && peer.port > 0
      ? peer.port
      : nativeLivePeers === null && params.replyPort && params.replyPort > 0
        ? params.replyPort
        : undefined;
  if (!host || !port) {
    throw new Error(
      'Applicant not reachable — keep Discover on and try Approve again while both phones are online.'
    );
  }
  await lanTransport.connectPeer(params.requesterIdentityId, host, port);
}

/** Any member may approve a Discover join request → send invite + clear pending. */
export async function approveGroupJoinRequest(params: {
  db: SQLiteDatabase;
  groupId: string;
  requesterIdentityId: string;
  selfIdentityId: string;
  selfPublicKey: string;
  selfNickname: string;
  selfInstallationId: string;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  const group = await repo.getGroup(params.db, params.groupId);
  if (!group) throw new Error('Group not found');
  const pending = (await repo.listGroupJoinRequests(params.db, params.groupId)).find(
    (r) => r.requesterIdentityId === params.requesterIdentityId
  );
  if (!pending) throw new Error('Join request not found');
  if (!pending.publicKey?.trim()) {
    throw new Error('Join request missing applicant public key — ask them to Join again');
  }
  if (!pending.grantPublicKey?.trim()) {
    throw new Error(
      'Join request missing applicant group grant key — ask them to Join again on the latest build'
    );
  }

  const peers = params.discoveredPeers ?? [];
  await connectRequesterForJoinReply({
    requesterIdentityId: params.requesterIdentityId,
    replyHost: pending.replyHost,
    replyPort: pending.replyPort,
    discoveredPeers: peers,
  });

  const invitePayload = await createGroupInvite({
    db: params.db,
    group,
    inviterIdentityId: params.selfIdentityId,
    inviterPublicKey: params.selfPublicKey,
    inviterNickname: params.selfNickname,
    inviteeGrantPub: pending.grantPublicKey,
  });
  if (
    !invitePayload.grantChain?.length ||
    grantChainHolder(invitePayload.grantChain) !== pending.grantPublicKey
  ) {
    throw new Error('Failed to build membership grant chain for applicant');
  }
  await recordGrantedMemberLocally({
    db: params.db,
    groupId: params.groupId,
    memberId: params.requesterIdentityId,
    grantChain: invitePayload.grantChain,
  });

  // Deliver invite (approval + identity chain) first — only then commit local membership.
  await sendSystemToPeer({
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.requesterIdentityId,
    prefix: SYS.groupInvite,
    body: invitePayload,
  });
  // Explicit resolve so the applicant clears Pending even if invite UI is slow.
  try {
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.requesterIdentityId,
      prefix: SYS.groupJoinResolved,
      body: {
        groupId: params.groupId,
        requesterIdentityId: params.requesterIdentityId,
        decision: 'approved',
      },
    });
  } catch {
    // invite already delivered
  }

  await repo.upsertGroupMember(params.db, {
    groupId: params.groupId,
    identityId: params.requesterIdentityId,
    publicKey: pending.publicKey,
    grantPublicKey: pending.grantPublicKey,
    encPublicKey: pending.encPublicKey,
    nickname: pending.nickname,
    joinedAt: Date.now(),
  });

  await repo.deleteGroupJoinRequest(
    params.db,
    params.groupId,
    params.requesterIdentityId
  );

  // So join BD does not solo-freeze before the applicant is marked "live".
  try {
    const { notePeerDiscoveryLive } = await import('@/services/channel-online');
    notePeerDiscoveryLive(params.requesterIdentityId);
  } catch {
    // best-effort
  }

  // Approver side: mutual membership is local — start pairwise root over QUIC now.
  void (async () => {
    try {
      const { establishGroupPeerKeyExchange } = await import('@/services/group-peer-hello');
      await establishGroupPeerKeyExchange({
        db: params.db,
        selfIdentityId: params.selfIdentityId,
        selfPublicKey: params.selfPublicKey,
        peerIdentityId: params.requesterIdentityId,
        groupId: params.groupId,
      });
    } catch {
      // exchange logs failures; outbox/send will keep retrying
    }
  })();

  // UI returns here — fan-out / sync / hb / BD are async so sequential Approves
  // (FEAT-04 / UI-20) do not block on every peer's ACK (R5 lag).
  const db = params.db;
  const groupId = params.groupId;
  const selfIdentityId = params.selfIdentityId;
  const selfInstallationId = params.selfInstallationId;
  void (async () => {
    const members = await repo.listGroupMembers(db, groupId);
    for (const member of members) {
      if (member.identityId === selfIdentityId) continue;
      if (member.identityId === params.requesterIdentityId) continue;
      try {
        await sendSystemToPeer({
          selfIdentityId,
          selfInstallationId,
          peerIdentityId: member.identityId,
          prefix: SYS.groupJoinResolved,
          body: {
            groupId,
            requesterIdentityId: params.requesterIdentityId,
            decision: 'approved',
          },
        });
      } catch {
        // best-effort
      }
    }

    try {
      await broadcastGroupSync({
        db,
        groupId,
        reason: 'join',
        initiatedBy: selfIdentityId,
        discoveredPeers: peers,
      });
    } catch {
      // best-effort
    }

    try {
      const identity = await repo.getIdentity(db, selfIdentityId);
      if (identity) {
        const { pushIdentityAndGroupHeartbeats } = await import('@/services/lan-heartbeat');
        await pushIdentityAndGroupHeartbeats({
          db,
          identity,
          installationId: selfInstallationId,
          groups: await repo.listGroupsForIdentity(db, selfIdentityId),
          discoveredPeers: peers,
        });
      }
    } catch {
      // best-effort
    }
  })();
}

export async function denyGroupJoinRequest(params: {
  db: SQLiteDatabase;
  groupId: string;
  requesterIdentityId: string;
  selfIdentityId: string;
  selfInstallationId: string;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  const pending = (await repo.listGroupJoinRequests(params.db, params.groupId)).find(
    (r) => r.requesterIdentityId === params.requesterIdentityId
  );
  await repo.deleteGroupJoinRequest(
    params.db,
    params.groupId,
    params.requesterIdentityId
  );
  const body = {
    groupId: params.groupId,
    requesterIdentityId: params.requesterIdentityId,
    decision: 'denied' as const,
  };
  try {
    if (pending) {
      await connectRequesterForJoinReply({
        requesterIdentityId: params.requesterIdentityId,
        replyHost: pending.replyHost,
        replyPort: pending.replyPort,
        discoveredPeers: params.discoveredPeers,
      });
    }
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.requesterIdentityId,
      prefix: SYS.groupJoinResolved,
      body,
    });
  } catch {
    // best-effort — request already cleared locally
  }
  const members = await repo.listGroupMembers(params.db, params.groupId);
  for (const member of members) {
    if (member.identityId === params.selfIdentityId) continue;
    try {
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: member.identityId,
        prefix: SYS.groupJoinResolved,
        body,
      });
    } catch {
      // best-effort
    }
  }
}

export async function leaveGroup(params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  selfInstallationId?: string;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  let group: Group | null = null;
  const { saveRelationStub } = await import('@/services/relation-stubs');
  const { markMemberLeft } = await import('@/services/group-view-sync');
  const { clearMemoryGroupKey } = await import('@/services/group-crypto');
  const {
    deleteGroupRootPrivateKey,
    deleteGroupGrantKeyPair,
    loadGroupGrantPublicKey,
  } = await import('@/db/secure-keys');

  let remaining: Awaited<ReturnType<typeof repo.listGroupMembers>> = [];
  let leaveTombstoneFp = '';
  let leaveSignature = '';
  let grantPublicKey = '';
  const nativeLeave = await repo.leaveGroupLocally(params.db, {
    ownerIdentityId: params.selfIdentityId,
    groupId: params.groupId,
    now: Date.now(),
  });
  const nativeLeaveCommitted = nativeLeave?.nativeCommitted === true;
  if (nativeLeave && !nativeLeave.nativeCommitted) {
    group = nativeLeave.group;
    remaining = nativeLeave.members;
    leaveTombstoneFp = nativeLeave.leaveTombstoneFp;
    leaveSignature = nativeLeave.signature;
    grantPublicKey = nativeLeave.grantPublicKey;
  } else if (!nativeLeaveCommitted) {
    group = await repo.getGroup(params.db, params.groupId);
    if (group) {
      const members = await repo.listGroupMembers(params.db, params.groupId);
      remaining = members.filter((m) => m.identityId !== params.selfIdentityId);
      leaveTombstoneFp = sha256Hex(`leave|${params.groupId}|${params.selfIdentityId}|${Date.now()}`);
      grantPublicKey = (await loadGroupGrantPublicKey(params.groupId)) || '';
      if (!grantPublicKey) {
        const selfRow = members.find((m) => m.identityId === params.selfIdentityId);
        grantPublicKey = (selfRow?.grantPublicKey ?? '').trim();
      }
      try { leaveSignature = await (await import('@/db/secure-keys')).signWithGroupGrantKey(params.groupId, leaveTombstoneFp); } catch {}
      await markMemberLeft({ db: params.db, groupId: params.groupId, memberId: params.selfIdentityId,
        leaveTombstoneFp, signerIdentity: params.selfIdentityId, signature: leaveSignature, grantPublicKey });
    }
    await saveRelationStub({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      peerOrGroupId: params.groupId,
      relationType: 'group',
    });
    try {
      const { dismissActivityNoticesForGroup } = await import('@/services/activity-notices');
      await dismissActivityNoticesForGroup(params.db, params.groupId);
    } catch {
      // best-effort
    }
    try {
      await repo.ackPendingGroupJoinRequests(params.db, params.groupId);
    } catch {
      // best-effort
    }
    await repo.deleteGroupMember(params.db, params.groupId, params.selfIdentityId);
    await repo.deleteGroup(params.db, params.groupId);
  }
  clearMemoryGroupKey(params.groupId);
  if (!nativeLeaveCommitted) {
    // Destroy all group secrets on leave on older native modules and other platforms.
    const { deleteGroupInitKey } = await import('@/db/secure-keys');
    await deleteGroupInitKey(params.groupId);
    await deleteGroupRootPrivateKey(params.groupId);
    await deleteGroupGrantKeyPair(params.groupId);
  }
  try {
    const { clearChatSessionSnapshot, chatCacheKeyForGroup } = await import(
      '@/utils/chat-session-cache'
    );
    clearChatSessionSnapshot(chatCacheKeyForGroup(params.groupId));
  } catch {
    // best-effort
  }

  // BUG-42: return after local leave so UI can navigate immediately. Peer notify
  // + sync + heartbeat run in the background (best-effort).
  // Android's native leave transaction now fans out the captured roster sync
  // and signed leave controls itself. Keep this JS path for iOS and older
  // native modules only, so Android does not duplicate native sends.
  if (group && !nativeLeaveCommitted) {
    const peers = params.discoveredPeers ?? [];
    const selfInstallationId = params.selfInstallationId;
    const selfIdentityId = params.selfIdentityId;
    const groupId = params.groupId;
    const leaveBody = {
      groupId,
      leaveIdentityId: selfIdentityId,
      leaveTombstoneFp,
      signature: leaveSignature,
      grantPublicKey,
    };
    void (async () => {
      try {
        await broadcastGroupSyncRaw({
          group,
          members: remaining,
          reason: 'leave',
          initiatedBy: selfIdentityId,
          leaveIdentityId: selfIdentityId,
          discoveredPeers: peers,
        });
      } catch {
        // best-effort
      }
      if (selfInstallationId && leaveSignature) {
        for (const m of remaining) {
          try {
            await sendSystemToPeer({
              selfIdentityId,
              selfInstallationId,
              peerIdentityId: m.identityId,
              prefix: SYS.groupLeave,
              body: leaveBody,
            });
          } catch {
            // best-effort
          }
        }
      }
      try {
        const identity = await repo.getIdentity(params.db, selfIdentityId);
        if (identity && selfInstallationId) {
          const { pushIdentityAndGroupHeartbeats } = await import('@/services/lan-heartbeat');
          await pushIdentityAndGroupHeartbeats({
            db: params.db,
            identity,
            installationId: selfInstallationId,
            groups: await repo.listGroupsForIdentity(params.db, selfIdentityId),
            discoveredPeers: peers,
          });
        }
      } catch {
        // best-effort
      }
    })();
  }
}

/** Current Android leave path commits, purges keys and fans out entirely in native SQLite/QUIC. */
export async function leaveGroupNative(params: { groupId: string; selfIdentityId: string }): Promise<void> {
  const committed = await repo.leaveGroupLocallyNative({
    ownerIdentityId: params.selfIdentityId,
    groupId: params.groupId,
    now: Date.now(),
  });
  if (!committed) throw new Error('Native group leave is unavailable.');
  const { clearMemoryGroupKey } = await import('@/services/group-crypto');
  const { clearChatSessionSnapshot, chatCacheKeyForGroup } = await import('@/utils/chat-session-cache');
  clearMemoryGroupKey(params.groupId);
  clearChatSessionSnapshot(chatCacheKeyForGroup(params.groupId));
}

/** Manual epoch bump for ordering prefix only. Message secrecy is BD init, not this. */
export async function rotateGroupEpoch(params: {
  db: SQLiteDatabase;
  groupId: string;
  initiatedBy: string;
  reason?: 'join' | 'leave' | 'rotate';
  discoveredPeers?: DiscoveredPeer[];
}): Promise<Group | null> {
  const group = await repo.getGroup(params.db, params.groupId);
  if (!group) return null;

  const members = await repo.listGroupMembers(params.db, params.groupId);
  const next: Group = {
    ...group,
    groupEpoch: group.groupEpoch + 1,
  };
  await repo.upsertGroup(params.db, next);
  await broadcastGroupSyncRaw({
    group: next,
    members,
    reason: params.reason ?? 'rotate',
    initiatedBy: params.initiatedBy,
    discoveredPeers: params.discoveredPeers,
  });
  return next;
}

export async function applyGroupSync(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  sync: LanGroupSyncPayload;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  const { db, selfIdentityId, sync } = params;
  if (!sync.groupId || !Array.isArray(sync.members)) return;

  const selfInMembers = sync.members.some((m) => m.identityId === selfIdentityId);

  if (sync.reason === 'leave' && sync.leaveIdentityId) {
    // SEC-01: a group-sync `leave` carries no signature, so it must NOT be
    // trusted to remove a member on its own (anyone on the LAN could forge
    // one). Actual removal happens via the identity-signed `SYS.groupLeave`
    // control message (verified in protocol-control) and, if that was missed,
    // via the verified `left` tombstone projected by anti-entropy (BUG-15).
    return;
  }

  // Android resolves local group/epoch and atomically applies group metadata
  // plus the tombstone-aware roster merge in one native operation.
  const nativeSync = await repo.applyGroupSyncNative(selfIdentityId, sync);
  if (nativeSync) {
    await finishNativeGroupSync({
      db,
      selfIdentityId,
      sync: { groupId: sync.groupId, reason: sync.reason, initiatedBy: sync.initiatedBy },
      result: nativeSync,
      discoveredPeers: params.discoveredPeers,
    });
    return;
  }

  const local = await repo.getGroup(db, sync.groupId);

  if (sync.reason === 'join') {
    if (!local) {
      if (!selfInMembers) return;
      await adoptSyncState(db, sync, selfIdentityId);
      return;
    }
    const syncIds = new Set(
      sync.members.map((m) => m.identityId).filter((id): id is string => Boolean(id))
    );
    await mergeSyncMembers(db, sync, selfIdentityId);
    // Reply with full roster so every device learns every member (no epoch bump).
    await broadcastGroupSync({
      db,
      groupId: sync.groupId,
      reason: 'bootstrap',
      initiatedBy: selfIdentityId,
      discoveredPeers: params.discoveredPeers,
    });
    // Also cover the case where join snapshot was incomplete vs our extras.
    await replyRosterIfWeHaveExtras({
      db,
      groupId: sync.groupId,
      selfIdentityId,
      toPeerId: sync.initiatedBy,
      syncMemberIds: syncIds,
      discoveredPeers: params.discoveredPeers,
    });
    return;
  }

  // rotate | bootstrap
  if (!local) {
    if (!selfInMembers) return;
    await adoptSyncState(db, sync, selfIdentityId);
    // New device adopting state: push our view back so sender learns we exist
    // if we were already a member under another path.
    await replyRosterIfWeHaveExtras({
      db,
      groupId: sync.groupId,
      selfIdentityId,
      toPeerId: sync.initiatedBy,
      syncMemberIds: new Set(
        sync.members.map((m) => m.identityId).filter((id): id is string => Boolean(id))
      ),
      discoveredPeers: params.discoveredPeers,
    });
    return;
  }

  if (sync.groupEpoch > local.groupEpoch) {
    await adoptSyncState(db, sync, selfIdentityId);
    const selfWasMissing = !selfInMembers;
    if (selfWasMissing) {
      await broadcastGroupSync({
        db,
        groupId: sync.groupId,
        reason: 'bootstrap',
        initiatedBy: selfIdentityId,
        discoveredPeers: params.discoveredPeers,
      });
    }
    return;
  }

  if (sync.groupEpoch === local.groupEpoch || sync.groupEpoch < local.groupEpoch) {
    const syncIds = new Set(
      sync.members.map((m) => m.identityId).filter((id): id is string => Boolean(id))
    );
    // Always merge roster; never wipe. Lower-epoch bootstrap still teaches us members.
    await mergeSyncMembers(db, sync, selfIdentityId);
    if (
      (sync.boundLanHint && !local.boundLanHint) ||
      (sync.groupRootPublicKey && !local.groupRootPublicKey) ||
      (sync.groupName && sync.groupName !== local.groupName)
    ) {
      await repo.upsertGroup(db, {
        ...local,
        groupName: sync.groupName || local.groupName,
        boundLanHint: sync.boundLanHint ?? local.boundLanHint,
        groupRootPublicKey: sync.groupRootPublicKey ?? local.groupRootPublicKey,
      });
    }
    // Anti-entropy: if we know members the sender omitted (e.g. they missed our
    // join), push our full roster back. Without this, a missed join stays forever
    // until someone speaks.
    if (sync.reason === 'bootstrap' || sync.reason === 'rotate') {
      await replyRosterIfWeHaveExtras({
        db,
        groupId: sync.groupId,
        selfIdentityId,
        toPeerId: sync.initiatedBy,
        syncMemberIds: syncIds,
        discoveredPeers: params.discoveredPeers,
      });
    }
  }
}

export async function finishNativeGroupSync(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  sync: { groupId: string; reason: LanGroupSyncPayload['reason']; initiatedBy: string };
  result: { action: 'ignored' | 'merge' | 'adopt'; localExisted: boolean; previousEpoch: number; selfInMembers: boolean; rosterHasExtras: boolean };
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  const { db, selfIdentityId, sync, result, discoveredPeers } = params;
  if (result.action === 'ignored') return;
  if (sync.reason === 'join' && result.localExisted) {
    await broadcastGroupSync({ db, groupId: sync.groupId, reason: 'bootstrap', initiatedBy: selfIdentityId, discoveredPeers });
    await replyRosterIfWeHaveExtras({ db, groupId: sync.groupId, selfIdentityId, toPeerId: sync.initiatedBy, rosterHasExtras: result.rosterHasExtras, discoveredPeers });
    return;
  }
  if (!result.localExisted && sync.reason !== 'join') {
    await replyRosterIfWeHaveExtras({ db, groupId: sync.groupId, selfIdentityId, toPeerId: sync.initiatedBy, rosterHasExtras: result.rosterHasExtras, discoveredPeers });
    return;
  }
  if (result.action === 'adopt' && result.localExisted) {
    if (!result.selfInMembers) {
      await broadcastGroupSync({ db, groupId: sync.groupId, reason: 'bootstrap', initiatedBy: selfIdentityId, discoveredPeers });
    }
    return;
  }
  if (sync.reason === 'bootstrap' || sync.reason === 'rotate') {
    await replyRosterIfWeHaveExtras({ db, groupId: sync.groupId, selfIdentityId, toPeerId: sync.initiatedBy, rosterHasExtras: result.rosterHasExtras, discoveredPeers });
  }
}

async function mergeSyncMembers(db: SQLiteDatabase, sync: LanGroupSyncPayload, selfIdentityId: string): Promise<void> {
  const now = Date.now();
  // BUG-15: native merge applies verified leave tombstones and roster upserts
  // in one SQLite transaction, returning only truly new members.
  const newMemberIds = await repo.mergeSyncedGroupMembers(
    db,
    sync.groupId,
    sync.members.map((member) => ({
      identityId: member.identityId,
      publicKey: member.publicKey,
      grantPublicKey: member.grantPublicKey ?? '',
      encPublicKey: member.encPublicKey ?? '',
      nickname: member.nickname,
    })),
    now
  );
  // BUG-18/BUG-20: new members need our own earlier messages backfilled.
  if (newMemberIds.length > 0) {
    const { backfillOwnGroupMessagesToMembers } = await import('@/services/group-backfill');
    await backfillOwnGroupMessagesToMembers(db, selfIdentityId, sync.groupId, newMemberIds);
  }
}

async function adoptSyncState(
  db: SQLiteDatabase,
  sync: LanGroupSyncPayload,
  selfIdentityId: string
): Promise<void> {
  const now = Date.now();
  const existing = await repo.getGroup(db, sync.groupId);
  const rootPub = sync.groupRootPublicKey ?? existing?.groupRootPublicKey ?? '';
  const group: Group = {
    groupId: sync.groupId,
    groupName: sync.groupName,
    groupType: sync.groupType,
    groupEpoch: sync.groupEpoch,
    groupRootPublicKey: rootPub,
    boundLanHint: sync.boundLanHint ?? existing?.boundLanHint ?? null,
    createdAt: existing?.createdAt ?? now,
    joinedAt: existing?.joinedAt ?? now,
  };
  await repo.upsertGroup(db, group);
  await mergeSyncMembers(db, sync, selfIdentityId);

  if (!sync.members.some((m) => m.identityId === selfIdentityId) && existing) {
    const selfMember = (await repo.listGroupMembers(db, sync.groupId)).find(
      (m) => m.identityId === selfIdentityId
    );
    if (selfMember) {
      await repo.upsertGroupMember(db, selfMember);
    }
  }
}

export async function broadcastGroupSync(params: {
  db: SQLiteDatabase;
  groupId: string;
  reason: LanGroupSyncPayload['reason'];
  initiatedBy: string;
  leaveIdentityId?: string;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  if (!lanTransport.isNativeAvailable() || !lanTransport.isForegroundCapable()) return;
  try {
    if (await repo.broadcastGroupSyncNative(params.initiatedBy, params.groupId, params.reason, params.leaveIdentityId)) return;
  } catch {
    // Android native transport failures are soft-fail like the legacy broadcast.
    return;
  }
  const group = await repo.getGroup(params.db, params.groupId);
  if (!group) return;
  const members = await repo.listGroupMembers(params.db, params.groupId);
  await broadcastGroupSyncRaw({
    group,
    members,
    reason: params.reason,
    initiatedBy: params.initiatedBy,
    leaveIdentityId: params.leaveIdentityId,
    discoveredPeers: params.discoveredPeers,
  });
}

async function broadcastGroupSyncRaw(params: {
  group: Group;
  members: GroupMember[];
  reason: LanGroupSyncPayload['reason'];
  initiatedBy: string;
  leaveIdentityId?: string;
  discoveredPeers?: DiscoveredPeer[];
}): Promise<void> {
  if (!lanTransport.isNativeAvailable() || !lanTransport.isForegroundCapable()) {
    return;
  }
  try {
    if (await repo.broadcastGroupSyncNative(params.initiatedBy, params.group.groupId, params.reason, params.leaveIdentityId)) return;
  } catch {
    // Native Android broadcasts remain best-effort when a peer is unavailable.
    return;
  }
  // Android seeds current live routing hints and opens QUIC links inside the
  // native send operation; preserve the endpoint priming path on other hosts.
  if (!lanTransport.canSendSystemMessageNative()) {
    const peers = params.discoveredPeers ?? [];
    for (const peer of peers) {
      if (peer.identityId === params.initiatedBy) continue;
      if (!peer.host || !(peer.port > 0)) continue;
      try {
        await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
      } catch {
        // best-effort
      }
    }
  }
  const payload: LanGroupSyncPayload = {
    groupId: params.group.groupId,
    groupName: params.group.groupName,
    groupType: params.group.groupType,
    groupEpoch: params.group.groupEpoch,
    groupRootPublicKey: params.group.groupRootPublicKey,
    members: params.members.map((m) => ({
      identityId: m.identityId,
      publicKey: m.publicKey,
      grantPublicKey: m.grantPublicKey || undefined,
      encPublicKey: m.encPublicKey || undefined,
      nickname: m.nickname,
    })),
    reason: params.reason,
    initiatedBy: params.initiatedBy,
    leaveIdentityId: params.leaveIdentityId,
    createdAt: Date.now(),
    boundLanHint: params.group.boundLanHint,
  };
  try {
    await lanTransport.sendGroupSync({ payload });
  } catch {
    // Soft-fail: sync is best-effort while peers are online on the same LAN.
  }
}

export async function sendGroupText(params: {
  discoveryOn?: boolean;
  db: SQLiteDatabase;
  group: Group;
  selfIdentityId: string;
  selfInstallationId: string;
  currentIp: string | null;
  text: string;
  discoveredPeers?: DiscoveredPeer[];
  contacts?: import('@/types/models').Contact[];
}): Promise<Message> {
  const { upsertDelivery } = await import('@/services/message-deliveries');

  if (await isChatTargetBlocked(params.db, params.selfIdentityId, 'group', params.group.groupId)) {
    throw new Error('This group is blocked. Unblock it before sending messages.');
  }

  if (!await repo.hasGroupMember(params.db, params.group.groupId, params.selfIdentityId)) {
    throw new Error('Not a group member');
  }

  const messageId = await createMessageId();
  lamport = Math.max(lamport + 1, Date.now());
  localSeq += 1;
  const senderNodeId = params.currentIp
    ? hostBitsFromIp(params.currentIp, 24)
    : '0000';
  const orderId = buildGroupOrderId({
    groupEpoch: params.group.groupEpoch,
    lamportId: lamport,
    senderNodeId,
    localSeq,
  });
  const createdAt = Date.now();
  if (!await ensureIdentitySigningKeyAvailable(params.selfIdentityId)) {
    throw new Error('Missing private key for active identity');
  }
  const selfIdentity = await repo.getIdentity(params.db, params.selfIdentityId);
  const selfPublicKey = selfIdentity?.publicKey ?? '';

  // agent.27: pairwise (peer×group) AEAD — no BD shared init for chat bodies.
  // Local row still stores plaintext; per-peer wire is sealed at fan-out time.
  const storedCiphertext = `gpeer:pending:${messageId}`;
  const generationId = 'gpeer';
  const groupSeq = 0;

  const conversationId = createGroupConversationId(params.group.groupId);

  const online = await isGroupChannelOnline(params.group, { discoveryOn: params.discoveryOn });

  const message: Message = {
    messageId,
    conversationId,
    groupId: params.group.groupId,
    groupEpoch: params.group.groupEpoch,
    orderId,
    messageType: 'text',
    messageFrom: params.selfIdentityId,
    messageTo: null,
    senderIdentityId: params.selfIdentityId,
    senderInstallationId: params.selfInstallationId,
    plaintext: params.text,
    ciphertext: storedCiphertext,
    createdAt,
    // The channel can report online while this installation has no remote
    // group members to fan out to. Keep the local row queued until there is an
    // actual recipient and a send lane can accept it.
    deliveryStatus: 'pending',
    isOutgoing: true,
  };

  // agent.14 §1.2: outbox recipients = all active members (offline stay pending until heartbeat).
  const members = await repo.listGroupMembers(params.db, params.group.groupId);
  const nativeLivePeers = lanTransport.getLiveOutboxPeers<DiscoveredPeer>(
    Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
  );
  const peers = nativeLivePeers ?? params.discoveredPeers ?? [];
  const contacts = params.contacts ?? [];
  const others = members.filter((m) => m.identityId !== params.selfIdentityId);
  const {
    findDiscoveredPeerForMember,
    isGroupMemberOnlineForGroup,
  } = await import('@/services/channel-online');

  // Prefer "online" members, but also fan out to anyone we still have a host:port for
  // (Discover may have been stopped while peers remain in the native map / JS list).
  const sendTargets = others.filter((m) => {
    if (isGroupMemberOnlineForGroup(params.group.groupId, m, peers, contacts)) return true;
    const peer = findDiscoveredPeerForMember(m, peers);
    return Boolean(peer?.host && peer.port > 0);
  });

  const preview = (await import('@/services/chat-reply')).displayTextFromPlaintext(params.text);
  const accepted = online && sendTargets.length > 0;
  const { persistOutgoingGroupTextNative } = await import('@/services/native-chat-commit');
  const nativeCommitted = await persistOutgoingGroupTextNative({
    messageId,
    conversationId,
    selfIdentityId: params.selfIdentityId,
    groupId: params.group.groupId,
    groupEpoch: params.group.groupEpoch,
    selfInstallationId: params.selfInstallationId,
    orderId,
    plaintext: params.text,
    ciphertext: storedCiphertext,
    preview,
    createdAt,
    accepted,
  });

  if (!nativeCommitted) {
    await repo.insertMessage(params.db, message);
    await repo.upsertConversation(params.db, {
      conversationId,
      kind: 'group',
      peerIdentityId: null,
      groupId: params.group.groupId,
      updatedAt: createdAt,
      lastMessagePreview: preview,
      unreadCount: 0,
    });
  }

  // Serialize delivery inserts — Promise.all of N runAsync on the same
  // NativeDatabase races Android expo-sqlite (prepareAsync / released statement).
  if (!nativeCommitted) {
    for (const r of others) {
      await upsertDelivery(params.db, {
        messageId,
        recipientIdentityId: r.identityId,
        status: 'pending',
        reasonCode: null,
        attemptCount: 0,
        lastAttemptAt: null,
        nextAttemptAt: null,
        backfill: false,
        createdAt,
      });
    }
  }

  const { diag } = await import('@/utils/diag');
  diag('group/send', 'persisted', {
    g: params.group.groupId.slice(0, 8),
    msg: messageId.slice(0, 8),
    online,
    others: others.length,
    targets: sendTargets.length,
    peers: peers.length,
  });
  if (!online || sendTargets.length === 0) {
    // Offline channels and groups with no reachable member stay queued. Do not
    // label a local-only insert Delivered merely because a group endpoint is
    // present on the LAN.
    return message;
  }

  // A group channel being online means the group accepted the send. Do not make
  // the composer wait for individual QUIC handshakes (which can take seconds)
  // before leaving the queued state. Per-recipient delivery rows still retain
  // their pending/sent/delivered truth and drive the Received count separately.
  if (!nativeCommitted) await repo.updateMessageStatus(params.db, messageId, 'delivered');
  const acceptedMessage: Message = { ...message, deliveryStatus: 'delivered' };

  // Return to UI immediately. Hello / QUIC fan-out can block 12s+ per peer —
  // awaiting it made Send look dead (composer sendingRef + no bubble).
  void fanOutGroupText({
    db: params.db,
    group: params.group,
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    selfPublicKey,
    message: acceptedMessage,
    conversationId,
    messageId,
    createdAt,
    plaintext: params.text,
    sendTargets,
    peers,
  });
  return acceptedMessage;
}

async function fanOutGroupText(params: {
  db: SQLiteDatabase;
  group: Group;
  selfIdentityId: string;
  selfInstallationId: string;
  selfPublicKey: string;
  message: Message;
  conversationId: string;
  messageId: string;
  createdAt: number;
  plaintext: string;
  sendTargets: GroupMember[];
  peers: DiscoveredPeer[];
}): Promise<void> {
  const { getDelivery, setDeliverySealedCiphertext, upsertDelivery } =
    await import('@/services/message-deliveries');
  const { findDiscoveredPeerForMember } = await import('@/services/channel-online');
  const { diag } = await import('@/utils/diag');
  const FANOUT_CONCURRENCY = 1;
  // Concurrency>1 races Android expo-sqlite (NativeStatement.runAsync /
  // SharedObject id) when two workers upsertDelivery on the same db.
  const {
    db,
    group,
    selfIdentityId,
    selfInstallationId,
    selfPublicKey,
    message,
    conversationId,
    messageId,
    createdAt,
    plaintext,
    sendTargets,
    peers,
  } = params;
  try {
    await mapPool(sendTargets, FANOUT_CONCURRENCY, async (r) =>
      runRatchetDeliveryLane(
        groupRatchetLaneKey(selfIdentityId, r.identityId, group.groupId),
        async () => {
          const peer = findDiscoveredPeerForMember(r, peers);
          if (!peer?.host || !(peer.port > 0)) return;
          try {
        const currentDelivery = await getDelivery(db, messageId, r.identityId);
        if (!currentDelivery) return;
        if (['received', 'delivered', 'rejected', 'descriptor_received'].includes(currentDelivery.status)) {
          return;
        }
        await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
        const { sealGroupPeerBody } = await import('@/services/group-peer-session');
        // Outbox and immediate fan-out may both schedule this logical
        // delivery. The ratchet lane serializes them; re-read and replay the
        // first persisted envelope instead of advancing the ratchet twice.
        let wireCiphertext = currentDelivery.sealedCiphertext ?? null;
        let nativeEnvelope: { wire: string; payload: LanInboundMessage } | null = null;
        if (lanTransport.isNativeAvailable()) {
          try {
            const { prepareNativeGroupDeliveryEnvelope } = await import('@/services/group-peer-session');
            nativeEnvelope = await prepareNativeGroupDeliveryEnvelope({
              db,
              selfIdentityId,
              selfPublicKey,
              peerIdentityId: r.identityId,
              groupId: group.groupId,
              messageId,
              plaintext,
              sealedCiphertext: wireCiphertext,
              conversationId,
              groupEpoch: group.groupEpoch,
              orderId: message.orderId,
              messageType: message.messageType,
              messageFrom: selfIdentityId,
              senderInstallationId: selfInstallationId,
              createdAt,
            });
            if (nativeEnvelope) wireCiphertext = nativeEnvelope.wire;
          } catch (e) {
            diag('group/send', 'native-envelope-fail', {
              peer: r.identityId.slice(0, 8),
              err: e instanceof Error ? e.message : String(e),
            });
            return;
          }
        }
        if (!wireCiphertext) {
          const { sealGroupPeerBody } = await import('@/services/group-peer-session');
          const sealed = await sealGroupPeerBody({
            db,
            selfIdentityId,
            selfPublicKey,
            peerIdentityId: r.identityId,
            groupId: group.groupId,
            messageId,
            plaintext,
          });
          wireCiphertext = sealed.wire;
        }
        if (!wireCiphertext) return;
        if (wireCiphertext !== currentDelivery.sealedCiphertext) {
          await setDeliverySealedCiphertext({
            db,
            messageId,
            recipientIdentityId: r.identityId,
            sealedCiphertext: wireCiphertext,
          });
        }
        // Commit the per-recipient envelope before network I/O. If QUIC times
        // out, outbox replays this exact ratchet N/ciphertext.
        const protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
        const perDigest = `${messageId}|${group.groupId}|${group.groupEpoch}|${wireCiphertext}|${createdAt}`;
        const payload = nativeEnvelope?.payload ?? {
          protocolVersion,
          messageId,
          conversationId,
          groupId: group.groupId,
          groupEpoch: group.groupEpoch,
          orderId: message.orderId,
          messageType: message.messageType,
          messageFrom: selfIdentityId,
          messageTo: peer.identityId,
          senderIdentityId: selfIdentityId,
          senderInstallationId: selfInstallationId,
          createdAt,
          nonce: messageId,
          ciphertext: wireCiphertext,
          messageDigest: perDigest,
          sendSignature: await signWithIdentityKey(selfIdentityId, perDigest),
        };
        const nativeStatus = await (await import('@/services/native-chat-commit')).sendP2pMessageAndCommitNative({
          peerIdentityId: peer.identityId,
          host: peer.host,
          port: peer.port,
          payload,
          messageId,
          attemptCount: 1,
          commitMode: 'group',
        });
        if (nativeStatus === undefined) {
          await lanTransport.sendP2pMessage({ peerIdentityId: peer.identityId, host: peer.host, port: peer.port, payload });
          await upsertDelivery(db, {
            messageId,
            recipientIdentityId: r.identityId,
            status: 'sent',
            reasonCode: null,
            attemptCount: 1,
            lastAttemptAt: Date.now(),
            nextAttemptAt: null,
            backfill: false,
            sealedCiphertext: wireCiphertext,
            createdAt,
          });
        }
          } catch (e) {
            diag('group/send', 'fanout-fail', {
              peer: r.identityId.slice(0, 8),
              err: e instanceof Error ? e.message : String(e),
            });
          }
        }
      )
    );
    // Group-wide state follows local send acceptance. Per-recipient receipts
    // remain independent and only drive the cumulative Received count.
    await repo.updateMessageStatus(db, messageId, 'delivered');
    diag('group/send', 'fanout-done', { msg: messageId.slice(0, 8) });
    const { requestInboxTick } = await import('@/utils/inbox-tick');
    requestInboxTick();
  } catch (e) {
    diag('group/send', 'fanout-error', {
      msg: messageId.slice(0, 8),
      err: e instanceof Error ? e.message : String(e),
    });
  }
}

async function resolveMemberEncPublicKey(
  db: SQLiteDatabase,
  member: { identityId: string; publicKey: string },
  contacts: import('@/types/models').Contact[]
): Promise<string> {
  const byId = await repo.getContact(db, member.identityId);
  if (byId?.encPublicKey?.trim()) return byId.encPublicKey.trim();
  const pk = member.publicKey?.trim().toLowerCase() ?? '';
  if (pk) {
    const fromArg = contacts.find(
      (c) => c.publicKey.trim().toLowerCase() === pk && c.encPublicKey?.trim()
    );
    if (fromArg?.encPublicKey) return fromArg.encPublicKey.trim();
    const all = await repo.listContacts(db);
    const fromDb = all.find(
      (c) => c.publicKey.trim().toLowerCase() === pk && c.encPublicKey?.trim()
    );
    if (fromDb?.encPublicKey) return fromDb.encPublicKey.trim();
  }
  return '';
}

/** Bounded-concurrency map — JS is single-threaded so idx++ is race-free across awaits. */
async function mapPool<T>(
  items: readonly T[],
  concurrency: number,
  fn: (item: T) => Promise<void>
): Promise<void> {
  if (items.length === 0) return;
  const limit = Math.max(1, Math.min(concurrency, items.length));
  let next = 0;
  await Promise.all(
    Array.from({ length: limit }, async () => {
      while (next < items.length) {
        const idx = next;
        next += 1;
        await fn(items[idx]!);
      }
    })
  );
}
