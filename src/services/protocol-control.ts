/**
 * agent.14 control-plane handlers: reject, BD, key restore, view sync.
 */

import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';

import { repo } from '@/db/repository';
import { signWithIdentityKey } from '@/db/secure-keys';
import {
  computeGrantChainDigest,
  extendGrantChain,
  grantChainHolder,
  serializeGrantChain,
  verifyCurrentGroupMembership,
  verifyGrantChain,
} from '@/services/grant-chain';
import {
  abortBdAttempt,
  canonicalBdCommit,
  canonicalBdRound1,
  canonicalBdRound2,
  commitBdRound2,
  ensureBdInitLoaded,
  freezeBdRound1,
  getBdAttempt,
  getGroupCryptoMeta,
  getMemoryGroupKey,
  ingestBdRound1,
  ingestBdRound2,
  isBdAttemptFinished,
  isBdRound2Complete,
  isBdTimedOut,
  markBdAttemptFinished,
  rememberGroupInitKey,
  setOwnRound1Signature,
  setOwnRound2Signature,
  startBdAttempt,
  type BdAttempt,
  type BdCause,
} from '@/services/group-crypto';
import {
  computeBucketRoots,
  computeGroupMergleRoot,
  getMemberGrantChain,
  isDiffEligibleNow,
  listViewRecords,
  mergeRemoteRecords,
  recordDiffOutcome,
  refreshGroupMergleRoot,
  recordsInUnequalBuckets,
  upsertViewRecord,
  BUCKETS,
} from '@/services/group-view-sync';
import { lanTransport } from '@/services/lan-transport';
import type { LanBdBroadcastPayload } from 'lan-transport';
import { markDeliveryStatus } from '@/services/message-deliveries';
import { sendSystemToPeer } from '@/services/lan-system';
import { isEligibilityReject, matchRelationStub, saveRelationStub } from '@/services/relation-stubs';
import { parseSystemPayload, SYS } from '@/services/system-protocol';
import { canonicalFriendDelete } from '@/services/friend-control';
import type { RejectReasonCode } from '@/types/protocol';
import { deriveIdentityId, randomHex, toHex, verifySignature } from '@/utils/crypto';
import { diag } from '@/utils/diag';

export type ControlHandleResult =
  | { kind: 'handled' }
  | { kind: 'ignored' }
  | { kind: 'friend_rejected'; peerIdentityId: string }
  | { kind: 'group_left'; groupId: string }
  | { kind: 'group_view_updated'; groupId: string };

/**
 * Hold-key / identity challenge pending a key_restore_response (agent.14
 * §7.4 step 1): keyed by `${groupId}|${requesterIdentityId}`. Short-lived,
 * in-memory only — never persisted, never carries key material.
 */
type PendingKeyChallenge = {
  nonce: string;
  generationId: string;
  expiresAt: number;
};
const pendingKeyChallenges = new Map<string, PendingKeyChallenge>();
const KEY_CHALLENGE_TTL_MS = 2 * 60_000;

function keyChallengeKey(groupId: string, requesterIdentityId: string): string {
  return `${groupId}|${requesterIdentityId}`;
}

async function getKnownGroupMemberPublicKey(
  db: SQLiteDatabase,
  groupId: string,
  identityId: string
): Promise<string | null> {
  const member = (await repo.listGroupMembers(db, groupId)).find((row) => row.identityId === identityId);
  if (member?.publicKey) return member.publicKey;
  const contact = await repo.getContact(db, identityId);
  return contact?.publicKey ?? null;
}

/** agent.14 §7.4 step 2: grant chain valid + no leave tombstone + on current roster. */
async function isEligibleGroupMember(params: {
  db: SQLiteDatabase;
  groupId: string;
  memberId: string;
}): Promise<boolean> {
  const group = await repo.getGroup(params.db, params.groupId);
  if (!group) return false;
  const viewOk = await verifyCurrentGroupMembership({
    db: params.db,
    groupId: params.groupId,
    memberId: params.memberId,
    groupRootPublicKey: group.groupRootPublicKey,
  });
  if (!viewOk) return false;
  const members = await repo.listGroupMembers(params.db, params.groupId);
  return members.some((m) => m.identityId === params.memberId);
}

export async function handleControlSystemMessage(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  text: string;
  senderIdentityId: string;
  discoveredPeerIds?: string[];
  /** Optional endpoints for reply routing (migration helloAck, etc.). */
  discoveredPeers?: { identityId: string; host: string; port: number }[];
}): Promise<ControlHandleResult> {
  const { db, text } = params;
  const replyPeer = params.discoveredPeers?.find((p) => p.identityId === params.senderIdentityId);
  const replyHost = replyPeer?.host;
  const replyPort = replyPeer && replyPeer.port > 0 ? replyPeer.port : undefined;

  const reject = parseSystemPayload<{
    targetMessageId: string;
    reasonCode: RejectReasonCode;
    retryable?: boolean;
    generationId?: string;
  }>(text, SYS.reject);
  if (reject?.targetMessageId && reject.reasonCode) {
    // Rejector is the recipient of our outbound copy.
    await markDeliveryStatus({
      db,
      messageId: reject.targetMessageId,
      recipientIdentityId: params.senderIdentityId,
      status: isEligibilityReject(reject.reasonCode) ? 'rejected' : 'paused',
      reasonCode: reject.reasonCode,
    });
    const targetMessage = await repo.getMessage(db, reject.targetMessageId);
    // decode_failed/auth_failed stay paused so outbox can reseal from plaintext.
    // Reset our send-side ratchet so reseal does not reuse a stale high n.
    if (reject.reasonCode === 'decode_failed' || reject.reasonCode === 'auth_failed') {
      if (targetMessage?.groupId) {
        const { clearGroupPeerSession } = await import('@/services/group-peer-session');
        clearGroupPeerSession(
          params.selfIdentityId,
          params.senderIdentityId,
          targetMessage.groupId
        );
        const self = await repo.getIdentity(db, params.selfIdentityId);
        if (self?.publicKey) {
          const { triggerGroupPeerHello } = await import('@/services/group-peer-hello');
          await triggerGroupPeerHello({
            selfIdentityId: params.selfIdentityId,
            selfPublicKey: self.publicKey,
            peerIdentityId: params.senderIdentityId,
            groupId: targetMessage.groupId,
            force: true,
          });
        }
      } else {
        const { clearP2pSession } = await import('@/services/p2p-session');
        await clearP2pSession(params.senderIdentityId, params.selfIdentityId, db);
      }
    }
    if (reject.reasonCode === 'not_friend' || reject.reasonCode === 'blocked') {
      const contact = await repo.getContact(db, params.senderIdentityId);
      // A delayed reject for an older (or already deleted) message must not
      // tear down a friendship that was explicitly accepted afterwards.
      const staleForAcceptedRelation =
        contact?.status === 'accepted' &&
        (!targetMessage || targetMessage.createdAt < contact.updatedAt);
      if (contact && !staleForAcceptedRelation) {
        await repo.upsertContact(db, {
          ...contact,
          status: reject.reasonCode === 'blocked' ? 'blocked' : 'rejected',
          updatedAt: Date.now(),
        });
      }
      if (!staleForAcceptedRelation) {
        await saveRelationStub({
          db,
          selfIdentityId: params.selfIdentityId,
          peerOrGroupId: params.senderIdentityId,
          relationType: 'friend',
        });
      }
      return staleForAcceptedRelation
        ? { kind: 'handled' }
        : { kind: 'friend_rejected', peerIdentityId: params.senderIdentityId };
    }
    if (reject.reasonCode === 'left_group' || reject.reasonCode === 'not_member') {
      // sender is telling us we're not in group — handled via stub match elsewhere
      return { kind: 'handled' };
    }
    return { kind: 'handled' };
  }

  // —— Encrypted device migration (v2 DH + AES) ——
  const migHello = parseSystemPayload<{
    sessionId: string;
    token: string;
    transPubKeyB: string;
    replyHost?: string;
    replyPort?: number;
  }>(text, SYS.migHello);
  if (migHello?.sessionId && migHello.token && migHello.transPubKeyB) {
    const {
      handleMigrationHello,
      getMigrationOffer,
    } = await import('@/services/migration-session');
    const result = await handleMigrationHello({
      sessionId: migHello.sessionId,
      token: migHello.token,
      transPubKeyB: migHello.transPubKeyB,
      peerIdentityId: params.senderIdentityId,
      replyHost: migHello.replyHost,
      replyPort: migHello.replyPort,
    });
    const { sendSystemToPeer } = await import('@/services/lan-system');
    const ackHost =
      (typeof migHello.replyHost === 'string' && migHello.replyHost.trim().length > 0
        ? migHello.replyHost.trim()
        : undefined) ?? replyHost;
    const ackPort =
      (typeof migHello.replyPort === 'number' && migHello.replyPort > 0
        ? migHello.replyPort
        : undefined) ?? replyPort;
    if (!result.ok) {
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: params.senderIdentityId,
        prefix: SYS.migAbort,
        body: { sessionId: migHello.sessionId, reason: result.reason },
        db,
        host: ackHost,
        port: ackPort,
      });
      return { kind: 'handled' };
    }
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.senderIdentityId,
      prefix: SYS.migHelloAck,
      body: {
        sessionId: migHello.sessionId,
        sealedMeta: result.sealedMeta,
      },
      db,
      host: ackHost,
      port: ackPort,
    });
    void getMigrationOffer();
    return { kind: 'handled' };
  }

  const migHelloAck = parseSystemPayload<{
    sessionId: string;
    sealedMeta: string;
  }>(text, SYS.migHelloAck);
  if (migHelloAck?.sessionId && migHelloAck.sealedMeta) {
    const { dispatchImportHelloAck } = await import('@/services/migration-session');
    dispatchImportHelloAck(migHelloAck.sessionId, migHelloAck.sealedMeta);
    return { kind: 'handled' };
  }

  const migConfirmReq = parseSystemPayload<{ sessionId: string }>(text, SYS.migConfirmReq);
  if (migConfirmReq?.sessionId) {
    const { noteMigrationConfirmRequest, getMigrationOffer } = await import(
      '@/services/migration-session'
    );
    const offer = getMigrationOffer();
    if (offer?.sessionId === migConfirmReq.sessionId) {
      noteMigrationConfirmRequest(params.senderIdentityId);
    }
    return { kind: 'handled' };
  }

  const migConfirmAck = parseSystemPayload<{ sessionId: string }>(text, SYS.migConfirmAck);
  if (migConfirmAck?.sessionId) {
    const { dispatchImportConfirmAck } = await import('@/services/migration-session');
    dispatchImportConfirmAck(migConfirmAck.sessionId);
    return { kind: 'handled' };
  }

  const migReady = parseSystemPayload<{
    sessionId: string;
    fileId: string;
    fileTicket: string;
    fileName: string;
    fileSize: number;
    fileHash: string;
  }>(text, SYS.migReady);
  if (migReady?.sessionId && migReady.fileTicket) {
    const { dispatchImportReady } = await import('@/services/migration-session');
    dispatchImportReady(migReady.sessionId, {
      fileId: migReady.fileId,
      fileTicket: migReady.fileTicket,
      fileName: migReady.fileName,
      fileSize: migReady.fileSize,
      fileHash: migReady.fileHash,
    });
    return { kind: 'handled' };
  }

  const migImported = parseSystemPayload<{
    sessionId: string;
    sealedProof: string;
  }>(text, SYS.migImported);
  if (migImported?.sessionId && migImported.sealedProof) {
    const {
      acceptMigrationImported,
      getOfferAesKey,
      getMigrationPeerEndpoint,
      noteMigrationSourceRetired,
      sealMigrationRetired,
    } = await import('@/services/migration-session');
    const exportedIds = await acceptMigrationImported({
      sessionId: migImported.sessionId,
      peerIdentityId: params.senderIdentityId,
      sealedProof: migImported.sealedProof,
    });
    if (!exportedIds) return { kind: 'ignored' };
    const endpoint = getMigrationPeerEndpoint();
    const aesKey = getOfferAesKey();
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.senderIdentityId,
      prefix: SYS.migRetired,
      body: {
        sessionId: migImported.sessionId,
        sealedProof: await sealMigrationRetired(aesKey, migImported.sessionId),
      },
      db,
      host: endpoint?.host,
      port: endpoint?.port,
    });
    // Native system sends require the source identity to remain active while
    // its signed completion proof is dispatched. Retire only after transport
    // accepted the proof, so a failed send leaves the source recoverable.
    const { retireMigratedSource } = await import('@/services/migration');
    await retireMigratedSource(db, exportedIds);
    await lanTransport.stopDiscovery();
    noteMigrationSourceRetired();
    return { kind: 'handled' };
  }

  const migRetired = parseSystemPayload<{ sessionId: string; sealedProof: string }>(
    text, SYS.migRetired
  );
  if (migRetired?.sessionId && migRetired.sealedProof) {
    const { dispatchImportRetired } = await import('@/services/migration-session');
    await dispatchImportRetired(migRetired.sessionId, params.senderIdentityId, migRetired.sealedProof);
    return { kind: 'handled' };
  }

  const migAbort = parseSystemPayload<{ sessionId?: string; reason?: string }>(
    text,
    SYS.migAbort
  );
  if (migAbort) {
    const { dispatchImportAbort } = await import('@/services/migration-session');
    dispatchImportAbort(migAbort.sessionId ?? '', migAbort.reason ?? 'aborted');
    return { kind: 'handled' };
  }

  const leave = parseSystemPayload<{
    groupId: string;
    leaveIdentityId: string;
    leaveTombstoneFp: string;
    signature?: string;
    grantPublicKey?: string;
  }>(text, SYS.groupLeave);
  if (leave?.groupId && leave.leaveIdentityId) {
    if (Platform.OS === 'android') {
      const nativeApplied = await (await import('@/services/group-view-sync')).applyVerifiedMemberLeave({
        db,
        groupId: leave.groupId,
        memberId: leave.leaveIdentityId,
        leaveTombstoneFp: leave.leaveTombstoneFp,
        signerIdentity: leave.leaveIdentityId,
        signature: leave.signature ?? '',
        grantPublicKey: leave.grantPublicKey,
        expectedSenderIdentityId: params.senderIdentityId,
      });
      if (nativeApplied !== null) return nativeApplied
        ? { kind: 'group_left', groupId: leave.groupId }
        : { kind: 'ignored' };
    }
    // agent.13: leave is signed with the leaver's group grant pubkey. Prefer the
    // grant pub carried on the leave message (BUG-40: peers may lack it on roster).
    const leaverGrantPublicKey = await repo.getGroupMemberGrantPublicKey(db, leave.groupId, leave.leaveIdentityId);
    const leaverGrantPub =
      (typeof leave.grantPublicKey === 'string' && leave.grantPublicKey.trim()) ||
      leaverGrantPublicKey ||
      '';
    const signatureOk =
      !!leave.signature &&
      !!leaverGrantPub &&
      (await verifySignature(leave.leaveTombstoneFp, leave.signature, leaverGrantPub));
    if (!signatureOk) {
      // Last resort: verify against grant chain holder still on local view.
      const { getMemberGrantChain } = await import('@/services/group-view-sync');
      const { grantChainHolder } = await import('@/services/grant-chain');
      const chain = await getMemberGrantChain(db, leave.groupId, leave.leaveIdentityId);
      const chainGrant = grantChainHolder(chain)?.trim() || '';
      const chainOk =
        !!leave.signature &&
        !!chainGrant &&
        (await verifySignature(leave.leaveTombstoneFp, leave.signature, chainGrant));
      if (!chainOk) {
        return { kind: 'ignored' };
      }
    }
    const { applyVerifiedMemberLeave } = await import('@/services/group-view-sync');
    await applyVerifiedMemberLeave({
      db,
      groupId: leave.groupId,
      memberId: leave.leaveIdentityId,
      leaveTombstoneFp: leave.leaveTombstoneFp,
      signerIdentity: leave.leaveIdentityId,
      signature: leave.signature ?? '',
      grantPublicKey: leave.grantPublicKey || leaverGrantPub,
    });
    // agent.27: no BD rekey on leave — pairwise sessions are per-peer and drop with membership.
    return { kind: 'group_left', groupId: leave.groupId };
  }

  const friendDelete = parseSystemPayload<{
    identityId: string;
    deletedAt?: number;
    publicKey?: string;
    signature?: string;
  }>(text, SYS.friendDelete);
  if (friendDelete?.identityId) {
    const deletedAt = friendDelete.deletedAt ?? 0;
    if (Platform.OS === 'android') {
      const nativeResult = await repo.processVerifiedFriendDeleteNative({
        ownerIdentityId: params.selfIdentityId,
        peerIdentityId: friendDelete.identityId,
        deletedAt,
        publicKey: friendDelete.publicKey,
        signature: friendDelete.signature,
        now: Date.now(),
      });
      if (nativeResult !== null) {
        if (nativeResult === 'invalid' || nativeResult === 'stale') return { kind: 'ignored' };
        if (nativeResult === 'applied_session_pending') {
          const { clearP2pSession } = await import('@/services/p2p-session');
          await clearP2pSession(friendDelete.identityId, params.selfIdentityId);
        }
        diag('friend_delete/recv', 'demoted', { from: friendDelete.identityId.slice(0, 8) });
        return { kind: 'friend_rejected', peerIdentityId: friendDelete.identityId };
      }
    }
    const contact = await repo.getContact(db, friendDelete.identityId);
    if (
      contact?.status === 'accepted' &&
      friendDelete.deletedAt != null &&
      contact.updatedAt > friendDelete.deletedAt
    ) {
      return { kind: 'ignored' };
    }
    // SEC-01: verify the delete is signed by the peer's identity key before
    // acting on it. An unsigned / forged delete is dropped so a LAN attacker
    // cannot remotely tear down someone else's relationship.
    const signerPub = friendDelete.publicKey || contact?.publicKey || '';
    const signatureOk =
      !!friendDelete.signature &&
      !!signerPub &&
      deriveIdentityId(signerPub) === friendDelete.identityId &&
      (await verifySignature(
        canonicalFriendDelete(friendDelete.identityId, deletedAt),
        friendDelete.signature,
        signerPub
      ));
    if (!signatureOk) {
      diag('friend_delete/recv', 'drop-unverified', {
        from: friendDelete.identityId.slice(0, 8),
        hasSig: !!friendDelete.signature,
      });
      return { kind: 'ignored' };
    }
    const { computeRelationStub, saveRelationStub } = await import('@/services/relation-stubs');
    const stubHash = await computeRelationStub({
      db, selfIdentityId: params.selfIdentityId,
      peerOrGroupId: friendDelete.identityId, relationType: 'friend',
    });
    await saveRelationStub({ db, selfIdentityId: params.selfIdentityId, peerOrGroupId: friendDelete.identityId, relationType: 'friend' });
    // BUG-17: keep our local chat history — only downgrade to a stranger.
    const { clearP2pSession } = await import('@/services/p2p-session');
    await clearP2pSession(friendDelete.identityId, params.selfIdentityId);
    await repo.demoteContactToStranger(db, friendDelete.identityId);
    diag('friend_delete/recv', 'demoted', { from: friendDelete.identityId.slice(0, 8) });
    return { kind: 'friend_rejected', peerIdentityId: friendDelete.identityId };
  }

  const bd1 = parseSystemPayload<{
    groupId: string;
    rekeyAttemptId: string;
    parent: string;
    cause: BdCause;
    senderIdentityId: string;
    identityPub: string;
    contributionPub: string;
    ts: number;
    sig: string;
  }>(text, SYS.bdRound1);
  if (bd1?.groupId && bd1.rekeyAttemptId) {
    const senderIdentityId = bd1.senderIdentityId || params.senderIdentityId;
    const bd1SigOk =
      !!bd1.sig &&
      !!bd1.identityPub &&
      deriveIdentityId(bd1.identityPub) === senderIdentityId &&
      (await verifySignature(
        canonicalBdRound1({
          groupId: bd1.groupId,
          rekeyAttemptId: bd1.rekeyAttemptId,
          parent: bd1.parent,
          cause: bd1.cause,
          senderIdentityId,
          contributionPub: bd1.contributionPub,
          ts: bd1.ts,
        }),
        bd1.sig,
        bd1.identityPub
      ));
    if (!bd1SigOk) return { kind: 'ignored' };
    if (bd1.cause !== 'join' && bd1.cause !== 'leave' && bd1.cause !== 'bootstrap') {
      return { kind: 'ignored' };
    }
    if (isBdAttemptFinished(bd1.groupId, bd1.rekeyAttemptId)) {
      return { kind: 'handled' };
    }
    const { notePeerDiscoveryLive } = await import('@/services/channel-online');
    notePeerDiscoveryLive(senderIdentityId);

    const selfIdentity = await repo.getIdentity(db, params.selfIdentityId);
    if (!selfIdentity) return { kind: 'handled' };

    // Join the inbound attempt_id (same parent/cause). Never mint a competing
    // attempt — that used to leave both peers waiting the full Round1 timeout.
    const joined = await ensureLocalBdAttemptMatchesInbound({
      db,
      groupId: bd1.groupId,
      rekeyAttemptId: bd1.rekeyAttemptId,
      parent: bd1.parent,
      cause: bd1.cause,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      selfIdentityPub: selfIdentity.publicKey,
    });
    if (!joined) return { kind: 'handled' };

    ingestBdRound1({
      groupId: bd1.groupId,
      rekeyAttemptId: bd1.rekeyAttemptId,
      parent: bd1.parent,
      senderIdentityId,
      senderIdentityPub: bd1.identityPub,
      contributionPub: bd1.contributionPub,
      signature: bd1.sig,
    });
    await maybeAdvanceBd({
      db,
      groupId: bd1.groupId,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
    });
    return { kind: 'handled' };
  }

  const bd2 = parseSystemPayload<{
    groupId: string;
    rekeyAttemptId: string;
    frozenViewHash: string;
    frozenGenerationId: string;
    senderIdentityId: string;
    identityPub: string;
    contribution: string;
    ts: number;
    sig: string;
  }>(text, SYS.bdRound2);
  if (bd2?.groupId && bd2.rekeyAttemptId) {
    const senderIdentityId = bd2.senderIdentityId || params.senderIdentityId;
    const bd2SigOk =
      !!bd2.sig &&
      !!bd2.identityPub &&
      deriveIdentityId(bd2.identityPub) === senderIdentityId &&
      (await verifySignature(
        canonicalBdRound2({
          groupId: bd2.groupId,
          rekeyAttemptId: bd2.rekeyAttemptId,
          frozenViewHash: bd2.frozenViewHash,
          frozenGenerationId: bd2.frozenGenerationId,
          senderIdentityId,
          contribution: bd2.contribution,
          ts: bd2.ts,
        }),
        bd2.sig,
        bd2.identityPub
      ));
    if (!bd2SigOk) return { kind: 'ignored' };

    ingestBdRound2({
      groupId: bd2.groupId,
      rekeyAttemptId: bd2.rekeyAttemptId,
      frozenViewHash: bd2.frozenViewHash,
      frozenGenerationId: bd2.frozenGenerationId,
      senderIdentityId,
      senderIdentityPub: bd2.identityPub,
      contribution: bd2.contribution,
      signature: bd2.sig,
    });
    await maybeAdvanceBd({
      db,
      groupId: bd2.groupId,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
    });
    return { kind: 'handled' };
  }

  const bdCommit = parseSystemPayload<{
    groupId: string;
    generationId: string;
    rekeyAttemptId: string;
    senderIdentityId?: string;
    identityPub?: string;
    ts?: number;
    sig?: string;
  }>(text, SYS.bdCommit);
  if (bdCommit?.groupId && bdCommit.generationId) {
    const senderIdentityId = bdCommit.senderIdentityId || params.senderIdentityId;
    if (bdCommit.sig && bdCommit.ts) {
      const members = await repo.listGroupMembers(db, bdCommit.groupId);
      const contact = await repo.getContact(db, senderIdentityId);
      const signerPub =
        bdCommit.identityPub ||
        members.find((m) => m.identityId === senderIdentityId)?.publicKey ||
        contact?.publicKey;
      const commitSigOk =
        !!signerPub &&
        (await verifySignature(
          canonicalBdCommit({
            groupId: bdCommit.groupId,
            rekeyAttemptId: bdCommit.rekeyAttemptId,
            generationId: bdCommit.generationId,
            senderIdentityId,
            ts: bdCommit.ts,
          }),
          bdCommit.sig,
          signerPub
        ));
      if (!commitSigOk) return { kind: 'ignored' };
    }
    const meta = await getGroupCryptoMeta(db, bdCommit.groupId);
    if (meta.committedGenerationId !== bdCommit.generationId) {
      // Request key restore from sender
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: senderIdentityId,
        prefix: SYS.keyRestoreRequest,
        body: {
          groupId: bdCommit.groupId,
          generationId: bdCommit.generationId,
        },
      });
    }
    return { kind: 'handled' };
  }

  const keyReq = parseSystemPayload<{ groupId: string; generationId: string }>(
    text,
    SYS.keyRestoreRequest
  );
  if (keyReq?.groupId && keyReq.generationId) {
    // agent.14 §1.4: if we ourselves already recorded leaving this group,
    // refuse explicitly (rather than silently no-op) so the requester stops
    // retrying us specifically.
    const selfLeftStub = await matchRelationStub({
      db,
      selfIdentityId: params.selfIdentityId,
      peerOrGroupId: keyReq.groupId,
      relationType: 'group',
    });
    if (selfLeftStub) {
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: params.senderIdentityId,
        prefix: SYS.reject,
        body: {
          targetMessageId: `key_restore:${keyReq.groupId}:${keyReq.generationId}`,
          reasonCode: 'left_group',
          retryable: false,
          generationId: keyReq.generationId,
        },
      });
      return { kind: 'handled' };
    }

    const mem = getMemoryGroupKey(keyReq.groupId);
    const meta = await getGroupCryptoMeta(db, keyReq.groupId);
    const haveRequestedGeneration =
      !!mem &&
      (mem.generationId === keyReq.generationId ||
        meta.heldGenerationId === keyReq.generationId ||
        meta.committedGenerationId === keyReq.generationId);
    if (!haveRequestedGeneration) {
      return { kind: 'handled' };
    }

    // agent.14 §7.4 step 2: verify requester still in group (grant chain +
    // no leave tombstone) before handing out any key material.
    const eligible = await isEligibleGroupMember({
      db,
      groupId: keyReq.groupId,
      memberId: params.senderIdentityId,
    });
    if (!eligible) {
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: params.senderIdentityId,
        prefix: SYS.reject,
        body: {
          targetMessageId: `key_restore:${keyReq.groupId}:${keyReq.generationId}`,
          reasonCode: 'not_member',
          retryable: false,
          generationId: keyReq.generationId,
        },
      });
      return { kind: 'handled' };
    }

    // agent.14 §7.4 step 1: hold-key / identity challenge — don't hand out
    // the key until the requester proves possession of their identity
    // private key by signing a fresh nonce.
    const nonce = await randomHex(16);
    pendingKeyChallenges.set(keyChallengeKey(keyReq.groupId, params.senderIdentityId), {
      nonce,
      generationId: keyReq.generationId,
      expiresAt: Date.now() + KEY_CHALLENGE_TTL_MS,
    });
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.senderIdentityId,
      prefix: SYS.holdKeyChallenge,
      body: { groupId: keyReq.groupId, generationId: keyReq.generationId, nonce },
    });
    return { kind: 'handled' };
  }

  const holdChallenge = parseSystemPayload<{
    groupId: string;
    generationId: string;
    nonce: string;
  }>(text, SYS.holdKeyChallenge);
  if (holdChallenge?.groupId && holdChallenge.nonce) {
    try {
      const signature = await signWithIdentityKey(params.selfIdentityId, holdChallenge.nonce);
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: params.senderIdentityId,
        prefix: SYS.holdKeyResponse,
        body: {
          groupId: holdChallenge.groupId,
          generationId: holdChallenge.generationId,
          nonce: holdChallenge.nonce,
          signature,
        },
      });
    } catch { /* Missing legacy key: leave challenge unanswered. */ }
    return { kind: 'handled' };
  }

  const holdResponse = parseSystemPayload<{
    groupId: string;
    generationId: string;
    nonce: string;
    signature: string;
  }>(text, SYS.holdKeyResponse);
  if (holdResponse?.groupId && holdResponse.nonce && holdResponse.signature) {
    const pendingKey = keyChallengeKey(holdResponse.groupId, params.senderIdentityId);
    const pending = pendingKeyChallenges.get(pendingKey);
    if (
      !pending ||
      pending.nonce !== holdResponse.nonce ||
      pending.generationId !== holdResponse.generationId ||
      pending.expiresAt < Date.now()
    ) {
      return { kind: 'handled' };
    }
    pendingKeyChallenges.delete(pendingKey);

    // Re-verify eligibility hasn't changed between challenge and response,
    // and that the signature really proves possession of the requester's
    // own identity private key (agent.14 §7.4 step 1).
    const stillEligible = await isEligibleGroupMember({
      db,
      groupId: holdResponse.groupId,
      memberId: params.senderIdentityId,
    });
    const requesterPublicKey = await getKnownGroupMemberPublicKey(
      db,
      holdResponse.groupId,
      params.senderIdentityId
    );
    const signatureOk =
      !!requesterPublicKey &&
      (await verifySignature(holdResponse.nonce, holdResponse.signature, requesterPublicKey));
    if (!stillEligible || !signatureOk) {
      return { kind: 'handled' };
    }

    const mem = getMemoryGroupKey(holdResponse.groupId);
    if (!mem) return { kind: 'handled' };
    const contact = await repo.getContact(db, params.senderIdentityId);
    if (!contact?.encPublicKey) return { kind: 'handled' };
    const { sealToEncPublicKey } = await import('@/utils/aead');
    const { ephPublicKey, sealed } = await sealToEncPublicKey({
      recipientEncPublicKey: contact.encPublicKey,
      plaintext: toHex(mem.groupInitKey),
      aad: `${holdResponse.groupId}|${holdResponse.generationId}`,
    });
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.senderIdentityId,
      prefix: SYS.keyRestoreResponse,
      body: {
        groupId: holdResponse.groupId,
        generationId: holdResponse.generationId,
        ephPublicKey,
        sealedInitKey: sealed,
      },
    });
    return { kind: 'handled' };
  }

  const keyRes = parseSystemPayload<{
    groupId: string;
    generationId: string;
    sealedInitKey: string;
    ephPublicKey?: string;
  }>(text, SYS.keyRestoreResponse);
  if (keyRes?.groupId && keyRes.sealedInitKey && keyRes.ephPublicKey) {
    try {
      const { openIdentityPrekey } = await import('@/db/secure-keys');
      const initHex = await openIdentityPrekey(
        params.selfIdentityId,
        keyRes.ephPublicKey,
        keyRes.sealedInitKey,
        `${keyRes.groupId}|${keyRes.generationId}`
      );
      rememberGroupInitKey({
        groupId: keyRes.groupId,
        generationId: keyRes.generationId,
        groupInitKeyHex: initHex,
      });
      const { saveGroupInitKey } = await import('@/db/secure-keys');
      await saveGroupInitKey(keyRes.groupId, keyRes.generationId, initHex);
      const { upsertGroupCryptoMeta } = await import('@/services/group-crypto');
      await upsertGroupCryptoMeta(db, {
        groupId: keyRes.groupId,
        committedGenerationId: keyRes.generationId,
        heldGenerationId: keyRes.generationId,
      });
    } catch {
      // decode_failed
    }
    return { kind: 'handled' };
  }

  const viewRoot = parseSystemPayload<{ groupId: string; root: string }>(
    text,
    SYS.viewSyncRoot
  );
  if (viewRoot?.groupId && viewRoot.root) {
    const localRoot = await computeGroupMergleRoot(db, viewRoot.groupId);
    if (localRoot !== viewRoot.root) {
      const buckets = await computeBucketRoots(db, viewRoot.groupId);
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: params.senderIdentityId,
        prefix: SYS.viewSyncBuckets,
        body: { groupId: viewRoot.groupId, buckets },
      });
    } else {
      // agent.14 §5.5: roots already equal — converged, nothing to do. Still
      // feeds the backoff tracker so repeatedly-converged pairs slow down.
      recordDiffOutcome({
        groupId: viewRoot.groupId,
        peerIdentityId: params.senderIdentityId,
        rootAfter: localRoot,
      });
    }
    return { kind: 'handled' };
  }

  const viewBuckets = parseSystemPayload<{ groupId: string; buckets: string[] }>(
    text,
    SYS.viewSyncBuckets
  );
  if (viewBuckets?.groupId && Array.isArray(viewBuckets.buckets)) {
    const local = await computeBucketRoots(db, viewBuckets.groupId);
    const unequal: number[] = [];
    for (let i = 0; i < BUCKETS; i += 1) {
      if (local[i] !== viewBuckets.buckets[i]) unequal.push(i);
    }
    if (unequal.length > 0) {
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: params.senderIdentityId,
        prefix: SYS.viewSyncPull,
        body: { groupId: viewBuckets.groupId, buckets: unequal },
      });
    } else {
      recordDiffOutcome({
        groupId: viewBuckets.groupId,
        peerIdentityId: params.senderIdentityId,
        rootAfter: await computeGroupMergleRoot(db, viewBuckets.groupId),
      });
    }
    return { kind: 'handled' };
  }

  const viewPull = parseSystemPayload<{ groupId: string; buckets: number[] }>(
    text,
    SYS.viewSyncPull
  );
  if (viewPull?.groupId && Array.isArray(viewPull.buckets)) {
    const all = await listViewRecords(db, viewPull.groupId);
    const subset = recordsInUnequalBuckets(all, viewPull.buckets);
    await sendSystemToPeer({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.senderIdentityId,
      prefix: SYS.viewSyncPush,
      body: { groupId: viewPull.groupId, records: subset },
    });
    return { kind: 'handled' };
  }

  const viewPush = parseSystemPayload<{
    groupId: string;
    records: Array<{
      groupId: string;
      memberId: string;
      status: 'active' | 'left';
      grantChainDigest: string;
      grantChainJson: string;
      leaveTombstoneFp: string | null;
      eventTime: number;
      signature: string;
      signerIdentity: string;
    }>;
  }>(text, SYS.viewSyncPush);
  if (viewPush?.groupId && Array.isArray(viewPush.records)) {
    await mergeRemoteRecords(db, viewPush.groupId, viewPush.records);
    const rootAfter = await refreshGroupMergleRoot(db, viewPush.groupId);
    // agent.14 §5.5: this is where actual convergence with senderIdentityId
    // happens — feed the backoff tracker so no-progress rounds slow down.
    recordDiffOutcome({
      groupId: viewPush.groupId,
      peerIdentityId: params.senderIdentityId,
      rootAfter,
    });
    // UI-13: roster may have changed via projected left/active — notify UI.
    return { kind: 'group_view_updated', groupId: viewPush.groupId };
  }

  // agent.14 §4.2: grantee asks an already-granted member to extend the chain
  // for them (used when an invite only carried the inviter's own chain — e.g.
  // anonymous QR/Share export couldn't know the joiner's identity in advance).
  const grantRequest = parseSystemPayload<{
    groupId: string;
    granteeIdentityId: string;
    granteeGrantPub?: string;
    /** @deprecated pre-grant-keypair wire field */
    granteeIdentityPub?: string;
  }>(text, SYS.groupGrantRequest);
  if (grantRequest?.groupId && (grantRequest.granteeGrantPub || grantRequest.granteeIdentityPub)) {
    const granteeGrantPub =
      grantRequest.granteeGrantPub || grantRequest.granteeIdentityPub || '';
    // Best-effort trust model consistent with the rest of this LAN app: only
    // extend for identities we already see as members (e.g. via group sync
    // after they announced their join).
    const isKnownMember = await repo.hasGroupMember(db, grantRequest.groupId, grantRequest.granteeIdentityId);
    const ourChain = await getMemberGrantChain(db, grantRequest.groupId, params.selfIdentityId);
    const { hasGroupGrantPrivateKey, loadGroupGrantPublicKey } = await import(
      '@/db/secure-keys'
    );
    const ourGrantKeyAvailable = await hasGroupGrantPrivateKey(grantRequest.groupId);
    const ourGrantPub =
      (await loadGroupGrantPublicKey(grantRequest.groupId)) || grantChainHolder(ourChain) || '';
    const group = await repo.getGroup(db, grantRequest.groupId);
    if (isKnownMember && ourChain.length > 0 && ourGrantKeyAvailable && ourGrantPub && group) {
      const extended = await extendGrantChain({
        chain: ourChain,
        groupId: grantRequest.groupId,
        granteeGrantPub,
        approverGrantPub: ourGrantPub,
      });
      await sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: grantRequest.granteeIdentityId,
        prefix: SYS.groupGrantResponse,
        body: { groupId: grantRequest.groupId, grantChain: extended },
      });
      // Remember the peer's grant pubkey on roster for leave verification later.
      await repo.setGroupMemberGrantPublicKey(db, grantRequest.groupId, grantRequest.granteeIdentityId, granteeGrantPub);
    }
    return { kind: 'handled' };
  }

  const grantResponse = parseSystemPayload<{
    groupId: string;
    grantChain: Awaited<ReturnType<typeof getMemberGrantChain>>;
  }>(text, SYS.groupGrantResponse);
  if (grantResponse?.groupId && Array.isArray(grantResponse.grantChain)) {
    const group = await repo.getGroup(db, grantResponse.groupId);
    if (group?.groupRootPublicKey) {
      const chainOk = await verifyGrantChain(
        grantResponse.grantChain,
        group.groupRootPublicKey,
        grantResponse.groupId
      );
      const { loadGroupGrantPublicKey } = await import('@/db/secure-keys');
      const selfGrantPub = await loadGroupGrantPublicKey(grantResponse.groupId);
      const holder = grantChainHolder(grantResponse.grantChain);
      if (chainOk && selfGrantPub && holder === selfGrantPub) {
        const last = grantResponse.grantChain[grantResponse.grantChain.length - 1]!;
        await upsertViewRecord(db, {
          groupId: grantResponse.groupId,
          memberId: params.selfIdentityId,
          status: 'active',
          grantChainDigest: computeGrantChainDigest(grantResponse.grantChain),
          grantChainJson: serializeGrantChain(grantResponse.grantChain),
          leaveTombstoneFp: null,
          eventTime: Date.now(),
          signature: last.signature,
          signerIdentity: params.selfIdentityId,
        });
        await refreshGroupMergleRoot(db, grantResponse.groupId);
      }
    }
    return { kind: 'handled' };
  }

  return { kind: 'ignored' };
}

/**
 * Align local Round1 with an inbound peer contribution.
 * Returns false when we keep a winning local attempt (peer should switch to us)
 * or when we cannot participate — caller must not ingest the foreign packet.
 */
const bdAlignInflight = new Map<string, Promise<boolean>>();
const lastBd1ReadvertiseAt = new Map<string, number>();
const BD_READVERTISE_MIN_MS = 800;

async function ensureLocalBdAttemptMatchesInbound(params: {
  db: SQLiteDatabase;
  groupId: string;
  rekeyAttemptId: string;
  parent: string;
  cause: BdCause;
  selfIdentityId: string;
  selfInstallationId: string;
  selfIdentityPub: string;
}): Promise<boolean> {
  // Serialize per group — concurrent UDP/TCP duplicates used to stampede
  // startBdAttempt(same id) with fresh X25519 keys and never freeze.
  const prev = bdAlignInflight.get(params.groupId);
  if (prev) {
    await prev;
  }
  let resolve!: (v: boolean) => void;
  const gate = new Promise<boolean>((r) => {
    resolve = r;
  });
  bdAlignInflight.set(params.groupId, gate);
  try {
    const result = await ensureLocalBdAttemptMatchesInboundLocked(params);
    resolve(result);
    return result;
  } catch (e) {
    resolve(false);
    throw e;
  } finally {
    if (bdAlignInflight.get(params.groupId) === gate) {
      bdAlignInflight.delete(params.groupId);
    }
  }
}

async function ensureLocalBdAttemptMatchesInboundLocked(params: {
  db: SQLiteDatabase;
  groupId: string;
  rekeyAttemptId: string;
  parent: string;
  cause: BdCause;
  selfIdentityId: string;
  selfInstallationId: string;
  selfIdentityPub: string;
}): Promise<boolean> {
  if (isBdAttemptFinished(params.groupId, params.rekeyAttemptId)) {
    return false;
  }

  const existing = getBdAttempt(params.groupId);

  const adoptAndAdvertise = async () => {
    // Re-check under the lock: a parallel caller may have just adopted.
    const raced = getBdAttempt(params.groupId);
    if (raced?.rekeyAttemptId === params.rekeyAttemptId && raced.phase === 'round1') {
      return raced;
    }
    const attempt = await startBdAttempt({
      db: params.db,
      groupId: params.groupId,
      cause: params.cause,
      selfIdentityId: params.selfIdentityId,
      selfIdentityPub: params.selfIdentityPub,
      rekeyAttemptId: params.rekeyAttemptId,
      parent: params.parent,
    });
    await signAndBroadcastRound1({
      db: params.db,
      attempt,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      selfIdentityPub: params.selfIdentityPub,
    });
    return attempt;
  };

  if (!existing) {
    // Join a peer-initiated rekey even if we already hold a key. Refusing here
    // is what pinned split-brain: the other member's Round1 was dropped, then
    // timeout solo-froze a second generation. Stale retries are filtered by
    // finishedBdAttempts above.
    await adoptAndAdvertise();
    return true;
  }

  if (existing.phase !== 'round1') {
    return existing.rekeyAttemptId === params.rekeyAttemptId;
  }

  if (existing.rekeyAttemptId === params.rekeyAttemptId) {
    return true;
  }

  // Competing Round1 attempts: both sides adopt the lexicographically smaller id.
  if (params.rekeyAttemptId < existing.rekeyAttemptId) {
    markBdAttemptFinished(params.groupId, existing.rekeyAttemptId);
    abortBdAttempt(params.groupId);
    await adoptAndAdvertise();
    return true;
  }

  // Ours wins — re-advertise at most once per BD_READVERTISE_MIN_MS.
  const now = Date.now();
  const last = lastBd1ReadvertiseAt.get(params.groupId) ?? 0;
  if (now - last >= BD_READVERTISE_MIN_MS) {
    lastBd1ReadvertiseAt.set(params.groupId, now);
    await signAndBroadcastRound1({
      db: params.db,
      attempt: existing,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      selfIdentityPub: params.selfIdentityPub,
    });
  }
  return false;
}

/**
 * agent.27: BD retired for group messaging. Pairwise peer×group sessions only.
 * Call sites kept for compatibility; this is a no-op.
 */
export async function beginAndBroadcastBd(_params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  selfInstallationId: string;
  cause: BdCause;
  preferPeerIds?: string[];
}): Promise<void> {
  return;
}

/** Best-effort UDP broadcast (agent.14 §7.6 "BD contributions visible to all members"); TCP unicast below is the reliable path. */
async function broadcastBdUdp(payload: LanBdBroadcastPayload): Promise<void> {
  try {
    await lanTransport.sendBdBroadcast(payload);
  } catch {
    // best-effort — UDP is a speed optimization, not the guarantee
  }
}

async function signAndBroadcastRound1(params: {
  db: SQLiteDatabase;
  attempt: BdAttempt;
  selfIdentityId: string;
  selfInstallationId: string;
  selfIdentityPub: string;
  preferPeerIds?: string[];
}): Promise<void> {
  const ts = Date.now();
  const message = canonicalBdRound1({
    groupId: params.attempt.groupId,
    rekeyAttemptId: params.attempt.rekeyAttemptId,
    parent: params.attempt.parent,
    cause: params.attempt.cause,
    senderIdentityId: params.selfIdentityId,
    contributionPub: params.attempt.ourPub,
    ts,
  });
  let sig: string;
  try { sig = await signWithIdentityKey(params.selfIdentityId, message); } catch { return; }
  setOwnRound1Signature(params.attempt.groupId, sig);

  const body = {
    groupId: params.attempt.groupId,
    rekeyAttemptId: params.attempt.rekeyAttemptId,
    parent: params.attempt.parent,
    cause: params.attempt.cause,
    senderIdentityId: params.selfIdentityId,
    identityPub: params.selfIdentityPub,
    contributionPub: params.attempt.ourPub,
    ts,
    sig,
  };

  await broadcastBdUdp({ t: 'bd1', ...body });

  const members = await repo.listGroupMembers(params.db, params.attempt.groupId);
  const prefer = new Set(params.preferPeerIds ?? []);
  const { isPeerLiveOnLan } = await import('@/services/channel-online');
  // Skip roster ghosts — TCP to offline ids used to block BD for ~10s each.
  const targets = members.filter((m) => {
    if (m.identityId === params.selfIdentityId) return false;
    if (prefer.has(m.identityId)) return true;
    return isPeerLiveOnLan(m.identityId);
  });
  // Do not await TCP fan-out: a departed/offline peer's ~10s connect timeout
  // used to block maybeAdvanceBd and leave the UI on "BD round 1 (leave)…".
  void Promise.allSettled(
    targets.map((m) =>
      sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId: m.identityId,
        prefix: SYS.bdRound1,
        body,
        db: params.db,
      }).catch(() => undefined)
    )
  );
}

async function signAndBroadcastRound2(params: {
  db: SQLiteDatabase;
  attempt: BdAttempt;
  selfIdentityId: string;
  selfInstallationId: string;
  selfIdentityPub: string;
  generationId: string;
}): Promise<void> {
  if (!params.attempt.ourRound2Value || !params.attempt.frozenViewHash) return;
  const ts = Date.now();
  const message = canonicalBdRound2({
    groupId: params.attempt.groupId,
    rekeyAttemptId: params.attempt.rekeyAttemptId,
    frozenViewHash: params.attempt.frozenViewHash,
    frozenGenerationId: params.generationId,
    senderIdentityId: params.selfIdentityId,
    contribution: params.attempt.ourRound2Value,
    ts,
  });
  let sig: string;
  try { sig = await signWithIdentityKey(params.selfIdentityId, message); } catch { return; }
  setOwnRound2Signature(params.attempt.groupId, sig);

  const body = {
    groupId: params.attempt.groupId,
    rekeyAttemptId: params.attempt.rekeyAttemptId,
    frozenViewHash: params.attempt.frozenViewHash,
    frozenGenerationId: params.generationId,
    senderIdentityId: params.selfIdentityId,
    identityPub: params.selfIdentityPub,
    contribution: params.attempt.ourRound2Value,
    ts,
    sig,
  };

  await broadcastBdUdp({ t: 'bd2', ...body });

  const { isPeerLiveOnLan } = await import('@/services/channel-online');
  const targets = (params.attempt.frozenParticipantIds ?? []).filter(
    (id) => id !== params.selfIdentityId && isPeerLiveOnLan(id)
  );
  void Promise.allSettled(
    targets.map((peerIdentityId) =>
      sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId,
        prefix: SYS.bdRound2,
        body,
        db: params.db,
      }).catch(() => undefined)
    )
  );
}

async function broadcastBdCommit(params: {
  db: SQLiteDatabase;
  attempt: BdAttempt;
  selfIdentityId: string;
  selfInstallationId: string;
  selfIdentityPub: string;
  generationId: string;
}): Promise<void> {
  const ts = Date.now();
  let sig = '';
  try {
    sig = await signWithIdentityKey(
      params.selfIdentityId,
        canonicalBdCommit({
          groupId: params.attempt.groupId,
          rekeyAttemptId: params.attempt.rekeyAttemptId,
          generationId: params.generationId,
          senderIdentityId: params.selfIdentityId,
          ts,
        })
    );
  } catch { /* Retain best-effort commit broadcast for keyless legacy state. */ }

  const body = {
    groupId: params.attempt.groupId,
    rekeyAttemptId: params.attempt.rekeyAttemptId,
    generationId: params.generationId,
    senderIdentityId: params.selfIdentityId,
    identityPub: params.selfIdentityPub,
    ts,
    sig,
  };

  await broadcastBdUdp({ t: 'bdc', ...body });

  const { isPeerLiveOnLan } = await import('@/services/channel-online');
  const targets = (params.attempt.frozenParticipantIds ?? []).filter(
    (id) => id !== params.selfIdentityId && isPeerLiveOnLan(id)
  );
  void Promise.allSettled(
    targets.map((peerIdentityId) =>
      sendSystemToPeer({
        selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        peerIdentityId,
        prefix: SYS.bdCommit,
        body,
        db: params.db,
      }).catch(() => undefined)
    )
  );
}

export type BdAdvanceResult =
  | { status: 'noop' }
  | { status: 'waiting_round1' }
  | { status: 'entered_round2'; generationId: string }
  | { status: 'waiting_round2' }
  | { status: 'committed'; generationId: string }
  | { status: 'timeout_restarted' }
  | { status: 'aborted' };

/**
 * Drives the in-progress BD attempt for one group forward one step, if it's
 * ready to move: freeze Round1 → Round2 on timeout/enough-participants,
 * commit once Round2 is complete for all of S, or restart on Round2 timeout
 * (agent.14 §7.3 steps 3–6). Safe to call after every inbound BD packet and
 * on a periodic timer — a no-op when there's nothing to advance.
 */
export async function maybeAdvanceBd(params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  selfInstallationId: string;
}): Promise<BdAdvanceResult> {
  // agent.27: BD advancement retired with beginAndBroadcastBd.
  void params;
  return { status: 'noop' };
}

/**
 * agent.27: split-brain heal via BD is retired. Pairwise sessions do not share a
 * group generation; generation mismatch on old BD wire is ignored / dropped.
 */
export async function healSplitBrainBdIfNeeded(_params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  peerGenerationId?: string;
}): Promise<void> {
  // no-op
}

/** agent.28: BD retired — UDP path is a no-op. */
export async function handleBdUdpPacket(_params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  kind: 'bd1' | 'bd2' | 'bdc';
  json: string;
}): Promise<void> {
  return;
}

export async function sendViewSyncRootToPeer(params: {
  db: SQLiteDatabase;
  groupId: string;
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
}): Promise<void> {
  // agent.14 §5.5: skip while this (group, peer) pair is in no-progress
  // backoff — static-view DIFF stays below business message priority.
  if (!isDiffEligibleNow(params.groupId, params.peerIdentityId)) {
    return;
  }
  const root = await computeGroupMergleRoot(params.db, params.groupId);
  await sendSystemToPeer({
    selfIdentityId: params.selfIdentityId,
    selfInstallationId: params.selfInstallationId,
    peerIdentityId: params.peerIdentityId,
    prefix: SYS.viewSyncRoot,
    body: { groupId: params.groupId, root },
  });
}
