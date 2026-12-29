import type { SQLiteDatabase } from 'expo-sqlite';
import type { LanInboundMessage } from 'lan-transport';
import { Platform } from 'react-native';

import { mapMessage, repo } from '@/db/repository';
import { ensureIdentitySigningKeyAvailable, hasEncPrivateKey, signWithIdentityKey } from '@/db/secure-keys';
import { isPeerOnline, markPeerTransportDead, PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS } from '@/services/channel-online';
import { lanTransport } from '@/services/lan-transport';
import { demoteStuckSentDeliveriesForPeersNative, enqueueLegacyP2pDeliveriesNative, expireStaleDeliveriesNative, failDeliveryPermanentlyNative, flushNativeOutbox, getP2pSendTargetNative, reserveDueDeliveryBatchesNative, reserveFileCompletionProbesForPeersNative, reserveFileCompletionProbesNative, sendAckRequestNative, sendAckRequestsNative, sendP2pMessageAndCommitNative, sendReservedDeliveryBatchNative } from '@/services/native-chat-commit';
import { sendSystemToPeer } from '@/services/lan-system';
import {
  ACK_REQUEST_AFTER_ATTEMPTS,
  DELIVERY_MAX_ATTEMPTS,
  FILE_DELIVERY_MAX_AGE_MS,
  TEXT_DELIVERY_MAX_AGE_MS,
  deferFileCompletionProbe,
  expireStaleDeliveries,
  getDelivery,
  listDueDeliveriesForPeer,
  listFileCompletionsAwaitingAckForPeer,
  listOpenDeliveries,
  mapDelivery,
  nextBackoffMs,
  persistSealedDelivery,
  receiptTokenForCiphertext,
  setDeliverySealedCiphertext,
  upsertDelivery,
} from '@/services/message-deliveries';
import { flushPendingLanActions } from '@/services/pending-lan';
import { prepareNativeGroupDeliveryEnvelope } from '@/services/group-peer-session';
import { PROTOCOL_VERSION_ENCRYPTED, sealP2pBody } from '@/services/p2p-envelope';
import {
  groupRatchetLaneKey,
  p2pRatchetLaneKey,
  runRatchetDeliveryLane,
} from '@/services/ratchet-delivery-lane';
import { SYS } from '@/services/system-protocol';
import type { DiscoveredPeer, Message } from '@/types/models';

/** Per-peer / global rate limits for outbox flush (agent.14 §6). */
const PEER_MAX_PER_FLUSH = 4;
const GLOBAL_MAX_PER_FLUSH = 16;

/**
 * BUG-30: single-flight flush. Concurrent flushAllPending (discovery + 10s tick
 * + network) used to all see the same due delivery while connectPeer was still
 * awaiting its 10s TCP timeout — hundreds of parallel connects froze the UI.
 */
let flushInFlight: Promise<number> | null = null;

/**
 * Flush locally queued outgoing messages once the peer / group channel is online.
 * Exponential backoff + per-peer/global caps (agent.14 §1 / §6).
 */
export async function flushPendingOutbox(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
  selfInstallationId?: string;
  /** AppProvider owns this step when it is already flushing file pulls separately. */
  deferChatFilePulls?: boolean;
}): Promise<number> {
  if (flushInFlight) return flushInFlight;
  flushInFlight = flushPendingOutboxInner(params).finally(() => {
    flushInFlight = null;
  });
  return flushInFlight;
}

async function flushPendingOutboxInner(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
  selfInstallationId?: string;
  deferChatFilePulls?: boolean;
}): Promise<number> {
  const { db, selfIdentityId, discoveredPeers } = params;
  if (!lanTransport.isNativeAvailable() || !lanTransport.isForegroundCapable()) {
    return 0;
  }
  if (!db) {
    console.warn('[outbox] missing db handle');
    return 0;
  }

  try {
    let flushed = 0;
    const now = Date.now();
    const nativeExpired = await expireStaleDeliveriesNative({
      textCutoff: now - TEXT_DELIVERY_MAX_AGE_MS,
      fileCutoff: now - FILE_DELIVERY_MAX_AGE_MS,
    });
    if (!nativeExpired) await expireStaleDeliveries(db, now);
    if (params.selfInstallationId) {
      flushed += await flushPendingLanActions({
        db,
        selfIdentityId,
        selfInstallationId: params.selfInstallationId,
        discoveredPeers,
      });
    }

    // Legacy P2P messages predate message_deliveries. Android converts them in
    // one native transaction so normal delivery selection/retry owns them.
    const migratedLegacyRows = await enqueueLegacyP2pDeliveriesNative(selfIdentityId, 200);

    let nativeDeliveryFlush: Awaited<ReturnType<typeof flushNativeOutbox>> = null;
    let nativeDeliveryFlushFailed = false;
    if (Platform.OS === 'android' && params.selfInstallationId) {
      try {
        nativeDeliveryFlush = await flushNativeOutbox({
          selfIdentityId,
          installationId: params.selfInstallationId,
          now,
          discoveryWindowMs: PEER_DISCOVERY_ONLINE_MS,
          inboundWindowMs: PEER_INBOUND_TRAFFIC_MS,
          perPeerLimit: PEER_MAX_PER_FLUSH,
          globalLimit: GLOBAL_MAX_PER_FLUSH,
        });
      } catch (error) {
        // A current native outbox failure must not restart the legacy JS retry
        // loop: some reserved sends may already have left the device. Let the
        // native foreground scheduler retry the remaining durable rows.
        nativeDeliveryFlushFailed = true;
        console.warn('[outbox] native flush failed; skipping JS retry fallback', error);
      }
    }
    if (nativeDeliveryFlush) {
      flushed += nativeDeliveryFlush.sentCount;
    } else if (!nativeDeliveryFlushFailed) {
      flushed += await flushOpenDeliveries({
        db,
        selfIdentityId,
        selfInstallationId: params.selfInstallationId ?? 'local',
        discoveredPeers,
      });
    }

    if (!params.deferChatFilePulls) {
      try {
        const { flushPendingChatFilePulls } = await import('@/services/chat-files');
        await flushPendingChatFilePulls({ db, selfIdentityId, discoveredPeers });
      } catch {
        // best-effort
      }
    }

    // Keep pre-delivery-schema installations working outside Android. Android
    // has already migrated these rows natively above.
    if (migratedLegacyRows === null) {
      const pending = await repo.listPendingOutgoing(db);
      for (const message of pending) {
        try {
          if (message.groupId) {
            const open = await listOpenDeliveries(db, message.messageId);
            if (open.length > 0) continue;
            continue;
          }
          if (message.messageTo) {
            await upsertDelivery(db, {
              messageId: message.messageId,
              recipientIdentityId: message.messageTo,
              status: 'pending',
              reasonCode: null,
              attemptCount: 0,
              lastAttemptAt: null,
              nextAttemptAt: null,
              backfill: false,
              createdAt: message.createdAt,
            });
            const ok = await flushP2pMessage({ db, message, selfIdentityId, discoveredPeers });
            if (ok) flushed += 1;
          }
        } catch {
          // Keep pending; retry on next flush.
        }
      }
    }

    return flushed;
  } catch (e) {
    console.warn('[outbox] flush failed', e);
    return 0;
  }
}

async function flushOpenDeliveries(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  discoveredPeers: DiscoveredPeer[];
}): Promise<number> {
  const { db, discoveredPeers } = params;
  let flushed = 0;
  let globalBudget = GLOBAL_MAX_PER_FLUSH;
  const nativeEligiblePeers = lanTransport.getLiveOutboxPeers<DiscoveredPeer>(
    Date.now(),
    PEER_DISCOVERY_ONLINE_MS,
    PEER_INBOUND_TRAFFIC_MS,
  );
  const eligiblePeers = nativeEligiblePeers ?? lanTransport.filterLiveOutboxPeers(
    discoveredPeers.filter((peer) => isPeerOnline(peer.identityId, discoveredPeers)),
    Date.now(), PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS,
  ) ?? discoveredPeers.filter((peer) =>
    isPeerOnline(peer.identityId, discoveredPeers) && Boolean(peer.host) && peer.port > 0
  );

  const nativeDemoted = await demoteStuckSentDeliveriesForPeersNative({
    recipientIdentityIds: eligiblePeers.map((peer) => peer.identityId),
    cutoff: Date.now() - 2_000,
    limit: PEER_MAX_PER_FLUSH,
  });
  const nativeProbeBatches = await reserveFileCompletionProbesForPeersNative({
    recipientIdentityIds: eligiblePeers.map((peer) => peer.identityId),
    now: Date.now(),
    limit: PEER_MAX_PER_FLUSH,
  });

  for (const peer of eligiblePeers) {
    // BUG-36: TCP "sent" with no delivered ACK usually means the peer never
    // got the payload (background) — ackRequest alone cannot recover. Demote
    // stuck rows back to pending so this flush re-sends; duplicate inbound
    // still ACKs (inbox).
    if (nativeDemoted === null) {
      try {
        const { demoteStuckSentDeliveriesForPeer } = await import('@/services/message-deliveries');
        await demoteStuckSentDeliveriesForPeer(db, peer.identityId, 2_000, PEER_MAX_PER_FLUSH);
      } catch {
        // best-effort
      }
    }

    // A file descriptor ACK stops metadata retransmission. While the receiver
    // resumes the bulk stream, periodically ask only for its final verified
    // receipt; this does not consume the normal message retry budget.
    try {
      const nativeProbeBatch = nativeProbeBatches
        ? (nativeProbeBatches[peer.identityId] ?? [])
        : await reserveFileCompletionProbesNative({
            recipientIdentityId: peer.identityId,
            now: Date.now(),
            limit: PEER_MAX_PER_FLUSH,
          });
      const waiting = nativeProbeBatch
        ? nativeProbeBatch.map(mapDelivery)
        : await listFileCompletionsAwaitingAckForPeer(db, peer.identityId);
      const probeRows = waiting.slice(0, PEER_MAX_PER_FLUSH);
      const nativeProbeBatchSent = nativeProbeBatch && probeRows.length > 0 && peer.host && peer.port > 0
        ? await sendAckRequestsNative({
            selfIdentityId: params.selfIdentityId,
            selfInstallationId: params.selfInstallationId,
            peerIdentityId: peer.identityId,
            host: peer.host,
            port: peer.port,
            targetMessageIds: probeRows.map((row) => row.messageId),
          })
        : false;
      if (!nativeProbeBatchSent) for (const row of probeRows) {
        await sendAckRequest({
          db,
          selfIdentityId: params.selfIdentityId,
          selfInstallationId: params.selfInstallationId,
          peerIdentityId: peer.identityId,
          targetMessageId: row.messageId,
          peer,
        });
        if (!nativeProbeBatch) {
          await deferFileCompletionProbe({
            db,
            messageId: row.messageId,
            recipientIdentityId: peer.identityId,
          });
        }
      }
    } catch {
      // Receiver will also retry the final receipt when metadata is replayed.
    }
  }

  const nativeBatches = await reserveDueDeliveryBatchesNative({
    senderIdentityId: params.selfIdentityId,
    recipientIdentityIds: eligiblePeers.map((peer) => peer.identityId),
    now: Date.now(),
    perPeerLimit: PEER_MAX_PER_FLUSH,
    globalLimit: GLOBAL_MAX_PER_FLUSH,
  });

  const nativeRetryCandidates: Array<Record<string, unknown>> = [];
  if (nativeBatches) {
    for (const peer of eligiblePeers) {
      for (const candidate of nativeBatches[peer.identityId] ?? []) {
        const message = candidate.message;
        const delivery = candidate.delivery;
        if (message.group_id != null && String(message.message_id).startsWith('pending-')) continue;
        if (!peer.host || !(peer.port > 0)) continue;
        nativeRetryCandidates.push({ ...candidate, host: peer.host, port: peer.port,
          selfInstallationId: params.selfInstallationId ?? 'local', peerIdentityId: peer.identityId });
      }
    }
  }
  const nativeRetryResult = nativeBatches !== null
    ? await sendReservedDeliveryBatchNative(nativeRetryCandidates)
    : null;
  // Older native modules do not send the ACK request from the reserved batch.
  // Keep the bridge fallback until the batch API is present.
  if (nativeRetryResult === null) {
    for (const candidate of nativeRetryCandidates) {
      if (!candidate.requestAck) continue;
      const peerIdentityId = String(candidate.peerIdentityId ?? '');
      const peer = eligiblePeers.find((item) => item.identityId === peerIdentityId);
      if (!peer) continue;
      const message = candidate.message as Record<string, unknown> | undefined;
      if (!message) continue;
      void sendAckRequest({ db, selfIdentityId: params.selfIdentityId,
        selfInstallationId: params.selfInstallationId ?? 'local', peerIdentityId,
        targetMessageId: String(message.message_id ?? ''), peer });
    }
  }
  const nativeRetryProcessed = new Set(nativeRetryResult?.processedMessageIds ?? []);
  const nativeRetryFailedPeers = new Set(nativeRetryResult?.failedPeerIds ?? []);
  flushed += nativeRetryResult?.sentMessageIds.length ?? 0;

  // Once Android's native batch reports a result, it has processed every
  // reserved candidate (including rows it rejected as stale/ineligible).
  // Re-running the per-row JS loop here can issue duplicate QUIC sends and
  // puts the old ratchet/envelope coordination back on the UI runtime.
  const androidNativeBatchOwnsRetries = Platform.OS === 'android' && nativeBatches !== null && nativeRetryResult !== null;
  for (const peer of androidNativeBatchOwnsRetries ? [] : eligiblePeers) {
    if (globalBudget <= 0) break;
    if (nativeRetryFailedPeers.has(peer.identityId)) continue;
    const nativeBatch = nativeBatches ? (nativeBatches[peer.identityId] ?? []) : null;
    const rows = nativeBatch
      ? nativeBatch.map((candidate) => mapDelivery(candidate.delivery))
      : await listDueDeliveriesForPeer(db, peer.identityId);
    const preReserved = new Map((nativeBatch ?? []).map((candidate) => [candidate.delivery.message_id as string, candidate]));
    let peerBudget = Math.min(PEER_MAX_PER_FLUSH, globalBudget);

    for (const row of rows) {
      if (peerBudget <= 0) break;
      if (nativeRetryProcessed.has(row.messageId)) continue;
      const candidate = preReserved.get(row.messageId);
      const message = candidate ? mapMessage(candidate.message) : await repo.getMessage(db, row.messageId);
      if (!message || !message.isOutgoing) continue;
      if (message.senderIdentityId !== params.selfIdentityId) continue;
      // One experimental build persisted the optimistic UI key as a real group
      // message id. Those rows were already sent under that AAD and can never be
      // safely renamed; stop their endless reseal/retry loop without deleting
      // the user's local history.
      if (message.groupId && message.messageId.startsWith('pending-')) {
        const nativelyFailed = await failDeliveryPermanentlyNative(message.messageId, row.recipientIdentityId, true);
        if (!nativelyFailed) {
          await upsertDelivery(db, {
            ...row,
            status: 'failed_give_up_for_now',
            // This is a local quarantine, not a protocol rejection from a peer.
            reasonCode: null,
            nextAttemptAt: null,
          });
        }
        continue;
      }

      let reserved: typeof row;
      let shouldRequestAck = false;
      const batchReservation = preReserved.get(row.messageId);
      if (batchReservation) {
        reserved = {
          ...row,
          attemptCount: Number(batchReservation.delivery.attempt_count),
          lastAttemptAt: Number(batchReservation.delivery.last_attempt_at),
          nextAttemptAt: Number(batchReservation.delivery.next_attempt_at),
          status: 'pending',
        };
        shouldRequestAck = batchReservation.requestAck;
      } else {
        // Non-Android fallback keeps the compare-and-set reservation path.
        const reservedAt = Date.now();
        const { reserveDeliveryAttemptNative } = await import('@/services/native-chat-commit');
        const nativeReservation = await reserveDeliveryAttemptNative({ messageId: row.messageId, recipientIdentityId: row.recipientIdentityId, expectedAttempt: row.attemptCount, now: reservedAt });
        if (nativeReservation) {
          if (nativeReservation.state !== 'reserved') continue;
          reserved = { ...row, attemptCount: nativeReservation.attemptCount, lastAttemptAt: nativeReservation.lastAttemptAt, nextAttemptAt: nativeReservation.nextAttemptAt, status: 'pending' };
          shouldRequestAck = nativeReservation.requestAck;
        } else {
        if (row.attemptCount >= DELIVERY_MAX_ATTEMPTS) {
          const nativelyFailed = await failDeliveryPermanentlyNative(message.messageId, row.recipientIdentityId);
          if (!nativelyFailed) {
            await upsertDelivery(db, {
              ...row,
              status: 'failed_give_up_for_now',
              nextAttemptAt: null,
            });
            if (!message.groupId) {
              await repo.updateMessageStatus(db, message.messageId, 'failed');
            }
          }
          continue;
        }
        const reservedAttempt = row.attemptCount + 1;
        const reservedNext = reservedAt + nextBackoffMs(reservedAttempt);
        await upsertDelivery(db, {
          ...row,
          status: 'pending',
          attemptCount: reservedAttempt,
          lastAttemptAt: reservedAt,
          nextAttemptAt: reservedNext,
        });
        reserved = { ...row, attemptCount: reservedAttempt, lastAttemptAt: reservedAt, nextAttemptAt: reservedNext, status: 'pending' };
        shouldRequestAck = reservedAttempt >= ACK_REQUEST_AFTER_ATTEMPTS;
        }
      }

      // After several silent attempts, ask peer to re-ack if they already have it.
      if (
        shouldRequestAck &&
        reserved.status === 'pending'
      ) {
        void sendAckRequest({
          db,
          selfIdentityId: params.selfIdentityId,
          selfInstallationId: params.selfInstallationId,
          peerIdentityId: peer.identityId,
          targetMessageId: reserved.messageId,
          peer,
        });
      }

      const ok = message.groupId
        ? await sendDeliveryCopy({
            db,
            message,
            recipientIdentityId: peer.identityId,
            peer,
            delivery: reserved,
            alreadyReserved: true,
          })
        : await sendP2pDeliveryCopy({
            db,
            message,
            peer,
            delivery: reserved,
            alreadyReserved: true,
          });

      if (ok) {
        flushed += 1;
        peerBudget -= 1;
        globalBudget -= 1;
      } else {
        // One failure for this peer is enough this flush — mark dead & move on.
        peerBudget = 0;
      }
    }
  }
  return flushed;
}

async function sendAckRequest(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  peerIdentityId: string;
  targetMessageId: string;
  peer: DiscoveredPeer;
}): Promise<void> {
  try {
    if (!params.peer.host || !(params.peer.port > 0)) return;
    const nativeSent = await sendAckRequestNative({
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.peerIdentityId,
      host: params.peer.host,
      port: params.peer.port,
      targetMessageId: params.targetMessageId,
    });
    if (nativeSent) return;
    if (Platform.OS !== 'android' && !lanTransport.canSendSystemMessageNative()) {
      await lanTransport.connectPeer(params.peer.identityId, params.peer.host, params.peer.port);
    }
    await sendSystemToPeer({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      selfInstallationId: params.selfInstallationId,
      peerIdentityId: params.peerIdentityId,
      host: params.peer.host,
      port: params.peer.port,
      prefix: SYS.ackRequest,
      requireEncrypted: true,
      body: {
        targetMessageId: params.targetMessageId,
      },
    });
  } catch {
    // best-effort
  }
}

async function recordAttempt(params: {
  db: SQLiteDatabase;
  delivery: import('@/types/protocol').MessageDelivery;
  status: 'sent' | 'pending' | 'paused' | 'failed_give_up_for_now';
  /** When true, attemptCount/nextAttemptAt were already reserved before connect. */
  alreadyReserved?: boolean;
}): Promise<void> {
  const attemptCount = params.alreadyReserved
    ? params.delivery.attemptCount
    : params.delivery.attemptCount + 1;
  const nextAttemptAt =
    params.status === 'sent' || params.status === 'failed_give_up_for_now'
      ? null
      : params.alreadyReserved && params.delivery.nextAttemptAt
        ? params.delivery.nextAttemptAt
        : Date.now() + nextBackoffMs(attemptCount);
  await upsertDelivery(params.db, {
    ...params.delivery,
    status: params.status,
    reasonCode: params.status === 'sent' ? null : params.delivery.reasonCode,
    attemptCount,
    lastAttemptAt: Date.now(),
    nextAttemptAt,
  });
}

function noteTransportFailure(peerIdentityId: string, err?: unknown): void {
  const msg = err instanceof Error ? err.message : String(err ?? '');
  // Any connect/send failure to a supposedly-online peer: cool them down so we
  // don't burn the UI thread on 10s TCP timeouts (BUG-30).
  markPeerTransportDead(peerIdentityId);
  if (msg) {
    // keep message for future diag; mark is enough for now
  }
}

async function sendDeliveryCopy(params: {
  db: SQLiteDatabase;
  message: Message;
  recipientIdentityId: string;
  peer: DiscoveredPeer;
  delivery: import('@/types/protocol').MessageDelivery;
  alreadyReserved?: boolean;
}): Promise<boolean> {
  return runRatchetDeliveryLane(
    groupRatchetLaneKey(
      params.message.senderIdentityId,
      params.recipientIdentityId,
      params.message.groupId ?? ''
    ),
    () => sendDeliveryCopyInLane(params)
  );
}

async function sendDeliveryCopyInLane(params: {
  db: SQLiteDatabase;
  message: Message;
  recipientIdentityId: string;
  peer: DiscoveredPeer;
  delivery: import('@/types/protocol').MessageDelivery;
  alreadyReserved?: boolean;
}): Promise<boolean> {
  const { db, message, recipientIdentityId, peer } = params;
  if (!message.groupId || message.groupEpoch == null) return false;
  if (!message.ciphertext) return false;
  if (!peer.host || !(peer.port > 0)) return false;

  // The caller enumerates due rows before this job enters the serialized
  // ratchet lane. Fan-out may have sealed and persisted the same delivery in
  // the meantime, so refresh here before choosing a ciphertext/token.
  const delivery = (await getDelivery(db, message.messageId, recipientIdentityId)) ?? params.delivery;
  if (['received', 'delivered', 'rejected', 'descriptor_received'].includes(delivery.status)) {
    return false;
  }

  if (!await ensureIdentitySigningKeyAvailable(message.senderIdentityId)) return false;
  const senderIdentity = await repo.getIdentity(db, message.senderIdentityId);
  const selfPublicKey = senderIdentity?.publicKey ?? '';

  // Android's native dispatch lane performs QUIC connect + send + commit as
  // one operation. Preserve the explicit pre-connect behavior for other
  // platforms, whose send path does not use that Android dispatch lane.
  if (Platform.OS !== 'android') {
    try {
      await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
    } catch (e) {
      noteTransportFailure(peer.identityId, e);
      await recordAttempt({ db, delivery, status: 'pending', alreadyReserved: params.alreadyReserved });
      return false;
    }
  }

  // agent.27: seal once per recipient, then replay the exact envelope on
  // ordinary transport retries. Only a peer-authenticated decrypt failure may
  // replace it after session repair.
  const plaintext = message.plaintext;
  if (!plaintext) return false;
  const healAfterDecryptFail =
    delivery.reasonCode === 'decode_failed' || delivery.reasonCode === 'auth_failed';
  let attemptDelivery = delivery;
  let wireCiphertext = healAfterDecryptFail ? null : delivery.sealedCiphertext ?? null;
  let nativeEnvelope: { wire: string; payload: LanInboundMessage } | null = null;
  if (lanTransport.isNativeAvailable()) {
    try {
      nativeEnvelope = await prepareNativeGroupDeliveryEnvelope({
        db,
        selfIdentityId: message.senderIdentityId,
        selfPublicKey,
        peerIdentityId: recipientIdentityId,
        groupId: message.groupId,
        messageId: message.messageId,
        plaintext,
        sealedCiphertext: wireCiphertext,
        conversationId: message.conversationId,
        groupEpoch: message.groupEpoch,
        orderId: message.orderId,
        messageType: message.messageType,
        messageFrom: message.messageFrom,
        senderInstallationId: message.senderInstallationId,
        createdAt: message.createdAt,
      });
      if (nativeEnvelope) wireCiphertext = nativeEnvelope.wire;
    } catch (e) {
      noteTransportFailure(peer.identityId, e);
      await recordAttempt({ db, delivery, status: 'pending', alreadyReserved: params.alreadyReserved });
      return false;
    }
  }
  if (!nativeEnvelope && !wireCiphertext) {
    try {
      const { sealGroupPeerBody } = await import('@/services/group-peer-session');
      const sealed = await sealGroupPeerBody({ db, selfIdentityId: message.senderIdentityId,
        selfPublicKey, peerIdentityId: recipientIdentityId, groupId: message.groupId,
        messageId: message.messageId, plaintext });
      wireCiphertext = sealed.wire;
    } catch (e) {
      noteTransportFailure(peer.identityId, e);
      await recordAttempt({ db, delivery, status: 'pending', alreadyReserved: params.alreadyReserved });
      return false;
    }
  }
  if (!wireCiphertext) return false;
  if (!attemptDelivery.receiptToken || wireCiphertext !== delivery.sealedCiphertext) {
    try {
      await setDeliverySealedCiphertext({
        db,
        messageId: message.messageId,
        recipientIdentityId,
        sealedCiphertext: wireCiphertext,
      });
      attemptDelivery = {
        ...delivery,
        reasonCode: null,
        sealedCiphertext: wireCiphertext,
        receiptToken: receiptTokenForCiphertext(wireCiphertext),
      };
    } catch (e) {
      noteTransportFailure(peer.identityId, e);
      await recordAttempt({ db, delivery, status: 'pending', alreadyReserved: params.alreadyReserved });
      return false;
    }
  }

  // Migration v18 cannot derive tokens for already-sealed rows in SQL. Fill
  // them lazily before sending so receipts for pre-upgrade messages resolve.
  if (!attemptDelivery.receiptToken) {
    await setDeliverySealedCiphertext({
      db,
      messageId: message.messageId,
      recipientIdentityId,
      sealedCiphertext: wireCiphertext,
    });
    attemptDelivery = {
      ...attemptDelivery,
      sealedCiphertext: wireCiphertext,
      receiptToken: receiptTokenForCiphertext(wireCiphertext),
    };
  }

  try {
    const perDigest = `${message.messageId}|${message.groupId}|${message.groupEpoch}|${wireCiphertext}|${message.createdAt}`;
    const payload: LanInboundMessage = nativeEnvelope?.payload ?? {
      protocolVersion: PROTOCOL_VERSION_ENCRYPTED,
      messageId: message.messageId,
      conversationId: message.conversationId ?? undefined,
      groupId: message.groupId ?? undefined,
      groupEpoch: message.groupEpoch ?? undefined,
      orderId: message.orderId,
      messageType: message.messageType,
      messageFrom: message.messageFrom,
      messageTo: recipientIdentityId,
      senderIdentityId: message.senderIdentityId,
      senderInstallationId: message.senderInstallationId,
      createdAt: message.createdAt,
      nonce: message.messageId,
      ciphertext: wireCiphertext,
      messageDigest: perDigest,
      sendSignature: await signWithIdentityKey(message.senderIdentityId, perDigest),
    };
    const nativeStatus = await sendP2pMessageAndCommitNative({
      peerIdentityId: peer.identityId,
      host: peer.host,
      port: peer.port,
      payload,
      messageId: message.messageId,
      attemptCount: attemptDelivery.attemptCount,
      commitMode: 'group',
    });
    if (nativeStatus === undefined) {
      await lanTransport.sendP2pMessage({ peerIdentityId: peer.identityId, host: peer.host, port: peer.port, payload });
      await recordAttempt({ db, delivery: attemptDelivery, status: 'sent', alreadyReserved: params.alreadyReserved });
    } else if (nativeStatus === null) {
      await recordAttempt({ db, delivery: attemptDelivery, status: 'sent', alreadyReserved: params.alreadyReserved });
    }
    if (nativeStatus === undefined || nativeStatus === null) {
      await repo.updateMessageStatus(db, message.messageId, 'delivered');
    }
    return true;
  } catch (e) {
    console.warn('[outbox] group delivery failed', peer.identityId.slice(0, 8), e);
    noteTransportFailure(peer.identityId, e);
    await recordAttempt({
      db,
      delivery: attemptDelivery,
      status: 'pending',
      alreadyReserved: params.alreadyReserved,
    });
    return false;
  }
}

async function sendP2pDeliveryCopy(params: {
  db: SQLiteDatabase;
  message: Message;
  peer: DiscoveredPeer;
  delivery: import('@/types/protocol').MessageDelivery;
  alreadyReserved?: boolean;
}): Promise<boolean> {
  return runRatchetDeliveryLane(
    p2pRatchetLaneKey(params.message.senderIdentityId, params.peer.identityId),
    () => sendP2pDeliveryCopyInLane(params)
  );
}

async function sendP2pDeliveryCopyInLane(params: {
  db: SQLiteDatabase;
  message: Message;
  peer: DiscoveredPeer;
  delivery: import('@/types/protocol').MessageDelivery;
  alreadyReserved?: boolean;
}): Promise<boolean> {
  const { db, message, peer, delivery } = params;
  const peerId = message.messageTo;
  if (!peerId || !message.conversationId) return false;
  if (!message.ciphertext && !message.plaintext) return false;
  if (!peer.host || !(peer.port > 0)) return false;

  if (Platform.OS !== 'android') {
    try {
      await lanTransport.connectPeer(peer.identityId, peer.host, peer.port);
    } catch (e) {
      noteTransportFailure(peer.identityId, e);
      await recordAttempt({ db, delivery, status: 'pending', alreadyReserved: params.alreadyReserved });
      return false;
    }
  }

  // Ordinary retry replays the stored ratchet envelope. Resealing the same
  // logical message consumes another N and creates avoidable receive gaps.
  let wire = message.ciphertext ?? message.plaintext!;
  let protocolVersion = message.ciphertext?.startsWith('{') ? 2 : 1;
  const healAfterDecryptFail =
    delivery.reasonCode === 'decode_failed' || delivery.reasonCode === 'auth_failed';
  let attemptDelivery = delivery;
  if (message.plaintext && (!message.ciphertext || healAfterDecryptFail)) {
    const nativeSendTarget = await getP2pSendTargetNative(message.senderIdentityId, peerId);
    const contact = nativeSendTarget
      ? nativeSendTarget.contact
      : await repo.getContact(db, peerId);
    if (contact?.encPublicKey) {
      const inner = {
        innerType: 'p2p_content' as const,
        body: message.plaintext,
        messageId: message.messageId,
        conversationId: message.conversationId,
      };
      try {
        if (healAfterDecryptFail) {
          const { clearP2pSession } = await import('@/services/p2p-session');
          await clearP2pSession(peerId, message.senderIdentityId, db);
          wire = await sealP2pBody({
            fromIdentityId: message.senderIdentityId,
            recipientEncPublicKey: contact.encPublicKey,
            inner,
          });
        } else if (await hasEncPrivateKey(message.senderIdentityId)) {
          const { ensureP2pSession, sessionSeal, sessionSealP2pContentWire } = await import('@/services/p2p-session');
          const session = await ensureP2pSession({
            db,
            selfIdentityId: message.senderIdentityId,
            peerIdentityId: peerId,
            peerEncPublicKey: contact.encPublicKey,
          });
          const nativeWire = await sessionSealP2pContentWire({
            db,
            session,
            messageId: message.messageId,
            conversationId: message.conversationId,
            plaintext: message.plaintext,
          });
          if (nativeWire) {
            wire = nativeWire.ciphertext;
          } else {
            const sealedInner = JSON.stringify(inner);
            const { sealed, dhPub, n, pn } = await sessionSeal({
              db,
              session,
              plaintext: sealedInner,
              aad: message.senderIdentityId,
            });
            wire = JSON.stringify({
              h: {
                magic: 'qc1',
                protocolVersion: 2,
                outerType: 'session',
                fromIdentityId: message.senderIdentityId,
                ratchetDhPub: dhPub,
                ratchetN: n,
                ratchetPn: pn,
              },
              b: sealed,
            });
          }
        } else {
          wire = await sealP2pBody({
            fromIdentityId: message.senderIdentityId,
            recipientEncPublicKey: contact.encPublicKey,
            inner,
          });
        }
        protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
        await persistSealedDelivery({
          db,
          messageId: message.messageId,
          recipientIdentityId: peerId,
          sealedCiphertext: wire,
        });
        attemptDelivery = {
          ...delivery,
          reasonCode: null,
          sealedCiphertext: wire,
          receiptToken: receiptTokenForCiphertext(wire),
        };
      } catch (e) {
        try {
          wire = await sealP2pBody({
            fromIdentityId: message.senderIdentityId,
            recipientEncPublicKey: contact.encPublicKey,
            inner,
          });
          protocolVersion = PROTOCOL_VERSION_ENCRYPTED;
          await persistSealedDelivery({
            db,
            messageId: message.messageId,
            recipientIdentityId: peerId,
            sealedCiphertext: wire,
          });
          attemptDelivery = {
            ...delivery,
            reasonCode: null,
            sealedCiphertext: wire,
            receiptToken: receiptTokenForCiphertext(wire),
          };
        } catch (e2) {
          console.warn('[outbox] reseal failed, sending stored wire', message.messageId, e2 ?? e);
        }
      }
    }
  }

  // Backfill v18 receipt tokens for outstanding messages created before the
  // migration. Replaying the same ciphertext preserves ratchet ordering.
  if (!attemptDelivery.receiptToken) {
    await setDeliverySealedCiphertext({
      db,
      messageId: message.messageId,
      recipientIdentityId: peerId,
      sealedCiphertext: wire,
    });
    attemptDelivery = {
      ...attemptDelivery,
      sealedCiphertext: wire,
      receiptToken: receiptTokenForCiphertext(wire),
    };
  }

  try {
    // The native envelope signer reads from the Android Keystore vault. Import
    // legacy Expo SecureStore keys before calling it, just as the JS signer does.
    if (!await ensureIdentitySigningKeyAvailable(message.senderIdentityId)) {
      throw new Error('Missing private key for active identity');
    }
    const nativePayload = await lanTransport.prepareP2pDeliveryEnvelope({
      selfIdentityId: message.senderIdentityId,
      peerIdentityId: peerId,
      conversationId: message.conversationId,
      messageId: message.messageId,
      orderId: message.orderId,
      messageType: message.messageType,
      messageFrom: message.messageFrom,
      senderInstallationId: message.senderInstallationId,
      createdAt: message.createdAt,
      ciphertext: wire,
      protocolVersion,
    });
    const digest = `${message.messageId}|${message.conversationId}|${wire}|${message.createdAt}`;
    const payload: LanInboundMessage = nativePayload ?? {
      protocolVersion,
      messageId: message.messageId,
      conversationId: message.conversationId,
      orderId: message.orderId,
      messageType: message.messageType,
      messageFrom: message.messageFrom,
      messageTo: peerId,
      senderIdentityId: message.senderIdentityId,
      senderInstallationId: message.senderInstallationId,
      createdAt: message.createdAt,
      nonce: message.messageId,
      ciphertext: wire,
      messageDigest: digest,
      sendSignature: await signWithIdentityKey(message.senderIdentityId, digest),
    };
    const nativeStatus = await sendP2pMessageAndCommitNative({
      peerIdentityId: peerId,
      host: peer.host,
      port: peer.port,
      payload,
      messageId: message.messageId,
      attemptCount: attemptDelivery.attemptCount,
    });
    if (nativeStatus === undefined) {
      await lanTransport.sendP2pMessage({ peerIdentityId: peerId, host: peer.host, port: peer.port, payload });
      await recordAttempt({ db, delivery: attemptDelivery, status: 'sent', alreadyReserved: params.alreadyReserved });
      await repo.updateMessageStatus(db, message.messageId, 'sent');
    } else if (nativeStatus === null) {
      await recordAttempt({ db, delivery: attemptDelivery, status: 'sent', alreadyReserved: params.alreadyReserved });
      await repo.updateMessageStatus(db, message.messageId, 'sent');
    }
    return true;
  } catch (e) {
    console.warn('[outbox] p2p delivery failed', peerId.slice(0, 8), e);
    noteTransportFailure(peer.identityId, e);
    await recordAttempt({
      db,
      delivery: attemptDelivery,
      status: 'pending',
      alreadyReserved: params.alreadyReserved,
    });
    return false;
  }
}

async function flushP2pMessage(params: {
  db: SQLiteDatabase;
  message: Message;
  selfIdentityId: string;
  discoveredPeers: DiscoveredPeer[];
}): Promise<boolean> {
  const { db, message, discoveredPeers } = params;
  const peerId = message.messageTo;
  if (!peerId || !message.conversationId) return false;
  if (!isPeerOnline(peerId, discoveredPeers)) return false;

  const peer = discoveredPeers.find((p) => p.identityId === peerId);
  if (!peer?.host || !(peer.port > 0)) return false;

  const delivery = {
    messageId: message.messageId,
    recipientIdentityId: peerId,
    status: 'pending' as const,
    reasonCode: null,
    attemptCount: 0,
    lastAttemptAt: null,
    nextAttemptAt: null,
    backfill: false,
    createdAt: message.createdAt,
  };
  return sendP2pDeliveryCopy({ db, message, peer, delivery });
}
