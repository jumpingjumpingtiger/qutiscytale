import type { SQLiteDatabase } from 'expo-sqlite';
import { Platform } from 'react-native';
import ChatThreadModule from 'chat-thread';

import { repo } from '@/db/repository';
import { isPeerOnline, PEER_DISCOVERY_ONLINE_MS, PEER_INBOUND_TRAFFIC_MS } from '@/services/channel-online';
import { FRIEND_REQUEST_TTL_MS } from '@/services/friend-request-ttl';
import { sendSystemToPeer } from '@/services/lan-system';
import { lanTransport } from '@/services/lan-transport';
import { SYS } from '@/services/system-protocol';
import type { DiscoveredPeer } from '@/types/models';
import { createMessageId } from '@/utils/ids';

export type PendingLanKind =
  | 'friend_request'
  | 'friend_accept'
  | 'friend_reject'
  | 'friend_delete'
  | 'group_join_request';

/** Join request Pending→Resend window (Discover FEAT-01). */
export const GROUP_JOIN_REQUEST_TTL_MS = 5 * 60 * 1000;

/** Enqueue (or refresh) a durable LAN system action; flushed when peer is online. */
export async function enqueuePendingLanAction(params: {
  db: SQLiteDatabase;
  kind: PendingLanKind;
  peerIdentityId: string;
  groupId?: string | null;
  body: unknown;
  /** Stable id so retries replace the same row (default: kind+peer[+group]). */
  id?: string;
  /**
   * BUG-35 / FEAT-02 Resend: when true, reset created_at (and clear prior ack)
   * so TTL clocks restart. Default keeps original created_at on conflict.
   */
  resetCreatedAt?: boolean;
}): Promise<string> {
  const id =
    params.id ??
    `${params.kind}:${params.peerIdentityId}${params.groupId ? `:${params.groupId}` : ''}`;
  await repo.upsertPendingLanAction(params.db, {
    id,
    kind: params.kind,
    peerIdentityId: params.peerIdentityId,
    groupId: params.groupId ?? null,
    payloadJson: JSON.stringify(params.body),
    createdAt: Date.now(),
    lastAttemptAt: null,
    ackedAt: null,
    resetCreatedAt: params.resetCreatedAt,
  });
  return id;
}

function prefixForKind(kind: string): string | null {
  switch (kind) {
    case 'friend_request':
      return SYS.friendRequest;
    case 'friend_accept':
      return SYS.friendAccept;
    case 'friend_reject':
      return SYS.friendReject;
    case 'friend_delete':
      return SYS.friendDelete;
    case 'group_join_request':
      return SYS.groupJoinRequest;
    default:
      return null;
  }
}

export const RETRY_COOLDOWN_MS = 15_000;
const actionsInFlight = new Set<string>();

/**
 * Send all unacked pending LAN system actions to currently online peers.
 * - friend_accept: open until friendAcceptAck
 * - friend_request: open until peer accept/reject (re-send while online)
 * - group_join_request: open until invite / deny resolve
 * - friend_reject / friend_delete: ack on successful send
 */
export async function flushPendingLanActions(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfInstallationId: string;
  discoveredPeers: DiscoveredPeer[];
}): Promise<number> {
  if (!lanTransport.isNativeAvailable() || !lanTransport.isForegroundCapable()) {
    return 0;
  }
  const now = Date.now();
  if (Platform.OS === 'android') {
    return ChatThreadModule.flushPendingLanActionsNative(
      params.selfIdentityId,
      now,
      RETRY_COOLDOWN_MS,
      FRIEND_REQUEST_TTL_MS,
      GROUP_JOIN_REQUEST_TTL_MS,
      PEER_DISCOVERY_ONLINE_MS,
      PEER_INBOUND_TRAFFIC_MS,
    );
  }
  type PendingAction = {
    id: string; kind: string; peerIdentityId: string; groupId: string | null;
    payloadJson: string; createdAt: number; lastAttemptAt: number | null;
  };
  const candidates: Array<{
    action: PendingAction;
    prefix: string;
    parsed: Record<string, unknown>;
    host?: string;
    port?: number;
  }> = [];
  const open = await repo.listFlushablePendingLanActions(params.db, {
    now, cooldownMs: RETRY_COOLDOWN_MS, friendTtlMs: FRIEND_REQUEST_TTL_MS,
    groupJoinTtlMs: GROUP_JOIN_REQUEST_TTL_MS,
  });
  for (const action of open) {
    if (actionsInFlight.has(action.id)) continue;
    const prefix = prefixForKind(action.kind);
    if (!prefix) continue;
    let parsed: Record<string, unknown>;
    try {
      const raw = JSON.parse(action.payloadJson) as unknown;
      if (!raw || typeof raw !== 'object' || Array.isArray(raw)) continue;
      parsed = raw as Record<string, unknown>;
    } catch { continue; }
    const peer = params.discoveredPeers.find((p) => p.identityId === action.peerIdentityId);
    const storedHost = typeof parsed.peerHost === 'string' && parsed.peerHost.length > 0 ? parsed.peerHost : undefined;
    const storedPort = typeof parsed.peerPort === 'number' && parsed.peerPort > 0 ? parsed.peerPort : undefined;
    const host = peer?.host || storedHost;
    const port = peer?.port && peer.port > 0 ? peer.port : storedPort;
    if (!isPeerOnline(action.peerIdentityId, params.discoveredPeers) && !(host && port)) continue;
    actionsInFlight.add(action.id);
    candidates.push({ action, prefix, parsed, host, port });
  }
  let claimedIds = new Set<string>();
  try {
    claimedIds = new Set(await repo.claimPendingLanActions(
      params.db,
      candidates.map(({ action }) => ({ id: action.id, lastAttemptAt: action.lastAttemptAt })),
      now,
      RETRY_COOLDOWN_MS,
    ) ?? []);
  } catch (error) {
    candidates.forEach(({ action }) => actionsInFlight.delete(action.id));
    throw error;
  }
  let sent = 0;
  const completed: Array<{ id: string; acknowledge: boolean }> = [];
  for (const candidate of candidates) {
    const { action, prefix, parsed, host, port } = candidate;
    try {
      if (!claimedIds.has(action.id)) continue;
      if (host && port && !lanTransport.canSendSystemMessageNative()) {
        try {
          await lanTransport.connectPeer(action.peerIdentityId, host, port);
        } catch {
          // best-effort
        }
      }

      // Routing hints stay local; replyHost/replyPort still go on the wire.
      const { peerHost: _h, peerPort: _p, ...wireBody } = parsed;
      try {
        await sendSystemToPeer({
          selfIdentityId: params.selfIdentityId,
          selfInstallationId: params.selfInstallationId,
          peerIdentityId: action.peerIdentityId,
          prefix,
          body: wireBody,
          db: params.db,
          host,
          port,
        });
        sent += 1;
        // Keep retrying until explicit resolution/ack.
        const acknowledge =
          action.kind !== 'friend_accept' &&
          action.kind !== 'friend_request' &&
          action.kind !== 'group_join_request';
        completed.push({ id: action.id, acknowledge });
      } catch {
        // retry later
      }
    } finally {
      actionsInFlight.delete(action.id);
    }
  }
  if (completed.length) await repo.completePendingLanActions(params.db, completed, now);
  return sent;
}

export async function newActionId(): Promise<string> {
  return createMessageId();
}
