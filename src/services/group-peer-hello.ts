/**
 * agent.27 — QUIC group_peer_hello: bootstrap independent (peer × groupId) E2E roots.
 * One physical QUIC link; N shared groups ⇒ N pairwise hello exchanges.
 */

import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import type { SQLiteDatabase } from 'expo-sqlite';
import type { LanGroupPeerHelloPayload } from 'lan-transport';

import { repo } from '@/db/repository';
import { signWithIdentityKey } from '@/db/secure-keys';
import {
  hasGroupPeerSession,
  installGroupPeerRoot,
  type GroupPeerSession,
  waitForGroupPeerSession,
} from '@/services/group-peer-session';
import { lanTransport } from '@/services/lan-transport';
import { generateX25519KeyPair, hkdfSha256, x25519SharedSecret } from '@/utils/aead';

const nativeHandshake = Platform.OS === 'android' ? requireNativeModule<{
  ensureGroupPeerEphemeral(self: string, peer: string, group: string): Promise<string>;
  acceptGroupPeerEphemeral(self: string, peer: string, group: string, ephemeral: string): Promise<string>;
}>('LanTransport') : null;
const nativeHelloDispatch = Platform.OS === 'android' ? requireNativeModule<{
  requestGroupPeerHello(self: string, peer: string, group: string): Promise<boolean>;
  requestGroupPeerHellosForGroup(self: string, group: string): Promise<boolean>;
}>('ChatThread') : null;

type PendingHello = {
  ephemeralPriv: string;
  ephemeralPub: string;
  createdAt: number;
};

const pendingEphemeral = new Map<string, PendingHello>();
const ephemeralInFlight = new Map<string, Promise<PendingHello>>();
const acceptedHellos = new Map<string, { publicKey: string; ts: number }>();
const inboundInFlight = new Map<string, Promise<void>>();
const lastReplyAt = new Map<string, number>();
const lastHelloAttemptAt = new Map<string, number>();
const helloInFlight = new Set<string>();
/** Hellos that arrived before mutual membership — replay after roster catches up. */
const stashedInboundHellos = new Map<string, LanGroupPeerHelloPayload>();
const keyExchangeInFlight = new Set<string>();

const HELLO_COOLDOWN_MS = 8_000;
const HELLO_RETRY_MS = 4_000;
const KEY_EXCHANGE_MAX_MS = 90_000;
const KEY_EXCHANGE_WAIT_SLICE_MS = 4_000;

function sleep(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function helloKey(selfId: string, peerId: string, groupId: string): string {
  return `${selfId}|${peerId}|${groupId}`;
}

export function canonicalGroupPeerHello(params: {
  groupId: string;
  fromIdentityId: string;
  toIdentityId: string;
  ephemeralPub: string;
  ts: number;
}): string {
  return [
    'qc-gpeer-hello-v1',
    params.groupId,
    params.fromIdentityId,
    params.toIdentityId,
    params.ephemeralPub,
    String(params.ts),
  ].join('|');
}

function rootInfo(groupId: string, a: string, b: string): string {
  const [x, y] = a < b ? [a, b] : [b, a];
  return `qc-gpeer-root-v1|${groupId}|${x}|${y}`;
}

async function listSharedGroupIds(
  db: SQLiteDatabase,
  selfIdentityId: string,
  peerIdentityId: string
): Promise<string[]> {
  return repo.listSharedGroupIds(db, selfIdentityId, peerIdentityId);
}

async function ensurePendingEphemeral(key: string): Promise<PendingHello> {
  if (nativeHandshake) {
    const [self, peer, group] = key.split('|');
    const pub = await nativeHandshake.ensureGroupPeerEphemeral(self!, peer!, group!);
    const pending = { ephemeralPriv: '', ephemeralPub: pub, createdAt: Date.now() };
    pendingEphemeral.set(key, pending);
    return pending;
  }
  const existing = pendingEphemeral.get(key);
  if (existing) return existing;
  const generating = ephemeralInFlight.get(key);
  if (generating) return generating;
  const job = generateX25519KeyPair().then((pair) => {
    const pending = { ephemeralPriv: pair.privateKey, ephemeralPub: pair.publicKey, createdAt: Date.now() };
    pendingEphemeral.set(key, pending);
    return pending;
  }).finally(() => ephemeralInFlight.delete(key));
  ephemeralInFlight.set(key, job);
  return job;
}

function deriveRootKey(params: {
  ephemeralPriv: string;
  peerEphemeralPub: string;
  groupId: string;
  selfIdentityId: string;
  peerIdentityId: string;
}): Uint8Array {
  const shared = x25519SharedSecret(params.ephemeralPriv, params.peerEphemeralPub);
  return hkdfSha256(
    shared,
    rootInfo(params.groupId, params.selfIdentityId, params.peerIdentityId)
  );
}

async function sendSignedHello(params: {
  selfIdentityId: string;
  selfPublicKey: string;
  peerIdentityId: string;
  groupId: string;
  ephemeralPub: string;
}): Promise<void> {
  const nativeSent = await lanTransport.sendSignedGroupPeerHello({
    selfIdentityId: params.selfIdentityId,
    peerIdentityId: params.peerIdentityId,
    groupId: params.groupId,
    ephemeralPub: params.ephemeralPub,
  });
  if (nativeSent) return;

  const ts = Date.now();
  const sig = await signWithIdentityKey(
    params.selfIdentityId,
    canonicalGroupPeerHello({
      groupId: params.groupId,
      fromIdentityId: params.selfIdentityId,
      toIdentityId: params.peerIdentityId,
      ephemeralPub: params.ephemeralPub,
      ts,
    })
  );
  await lanTransport.sendGroupPeerHello({
    peerIdentityId: params.peerIdentityId,
    payload: {
      groupId: params.groupId,
      toIdentityId: params.peerIdentityId,
      identityPub: params.selfPublicKey,
      ephemeralPub: params.ephemeralPub,
      ts,
      sig,
    },
  });
}

/** Install root from peer hello; responder sends back the same ephemeral used. */
export async function handleInboundGroupPeerHello(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  hello: LanGroupPeerHelloPayload;
}): Promise<void> {
  const key = helloKey(params.selfIdentityId, params.hello.fromIdentityId, params.hello.groupId);
  const previous = inboundInFlight.get(key) ?? Promise.resolve();
  const job = previous.catch(() => undefined).then(() => acceptInboundGroupPeerHello(params));
  inboundInFlight.set(key, job);
  try { await job; } finally {
    if (inboundInFlight.get(key) === job) inboundInFlight.delete(key);
  }
}

async function acceptInboundGroupPeerHello(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  hello: LanGroupPeerHelloPayload;
}): Promise<void> {
  const { hello, selfIdentityId, selfPublicKey, db } = params;
  if (hello.toIdentityId !== selfIdentityId) return;
  if (hello.fromIdentityId === selfIdentityId) return;

  const key = helloKey(selfIdentityId, hello.fromIdentityId, hello.groupId);

  const member = await repo.hasGroupMember(db, hello.groupId, hello.fromIdentityId);
  if (!member) {
    const { diag, shortId } = await import('@/utils/diag');
    // Peer may have approved us (or we them) a moment before local roster updates.
    // Stash and replay once mutual membership is visible.
    stashedInboundHellos.set(key, hello);
    diag('crypto/gpeer-hello', 'drop-not-member', {
      group: shortId(hello.groupId),
      peer: shortId(hello.fromIdentityId),
      stashed: true,
    });
    return;
  }

  const accepted = acceptedHellos.get(key);
  // Native has authenticated the hello. Reject older epochs so delayed signed
  // packets cannot roll an active pair back to a superseded ephemeral key.
  if (accepted && hello.ephemeralPub !== accepted.publicKey && hello.ts <= accepted.ts) return;
  const sameEpoch = accepted?.publicKey === hello.ephemeralPub &&
    hasGroupPeerSession(selfIdentityId, hello.fromIdentityId, hello.groupId);

  const hadOwnPending = pendingEphemeral.has(key);
  const pending = await ensurePendingEphemeral(key);
  const ephemeralPub = pending.ephemeralPub;
  if (!sameEpoch) {
    if (nativeHandshake) {
      const keyIdHex = await nativeHandshake.acceptGroupPeerEphemeral(selfIdentityId, hello.fromIdentityId, hello.groupId, hello.ephemeralPub);
      installGroupPeerRoot({ selfIdentityId, peerIdentityId: hello.fromIdentityId,
        groupId: hello.groupId, rootKey: new Uint8Array(), nativeKeyIdHex: keyIdHex });
    } else {
      const rootKey = deriveRootKey({ ephemeralPriv: pending.ephemeralPriv,
        peerEphemeralPub: hello.ephemeralPub, groupId: hello.groupId,
        selfIdentityId, peerIdentityId: hello.fromIdentityId });
      installGroupPeerRoot({ selfIdentityId, peerIdentityId: hello.fromIdentityId, groupId: hello.groupId, rootKey });
    }
  }
  // Keep our ephemeral material in memory so a lost reply can be repeated and
  // a restarted peer can derive a fresh root with us. Never persist it to disk.
  acceptedHellos.set(key, { publicKey: hello.ephemeralPub, ts: Math.max(hello.ts, accepted?.ts ?? 0) });
  stashedInboundHellos.delete(key);

  const { diag, shortId } = await import('@/utils/diag');
  diag('crypto/gpeer-hello', 'installed', {
    group: shortId(hello.groupId),
    peer: shortId(hello.fromIdentityId),
    initiator: hadOwnPending,
  });

  if (!sameEpoch || Date.now() - (lastReplyAt.get(key) ?? 0) >= HELLO_RETRY_MS) {
    lastReplyAt.set(key, Date.now());
    try {
      await sendSignedHello({
        selfIdentityId,
        selfPublicKey,
        peerIdentityId: hello.fromIdentityId,
        groupId: hello.groupId,
        ephemeralPub,
      });
    } catch {
      // best-effort reply
    }
  }
}

/** Initiate hello for one (peer, group) if session not ready. */
export async function triggerGroupPeerHello(params: {
  selfIdentityId: string;
  selfPublicKey: string;
  peerIdentityId: string;
  groupId: string;
  /** Bypass short retry gate (inbound decrypt / seal must not wait on cooldown). */
  force?: boolean;
}): Promise<void> {
  if (!lanTransport.isNativeAvailable()) return;
  const { selfIdentityId, selfPublicKey, peerIdentityId, groupId } = params;
  if (peerIdentityId === selfIdentityId) return;
  if (hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId)) return;

  // Android's ChatThread/LanTransport owner loads mutual membership from its
  // local SQLite roster, applies the retry gate and signs/sends natively.
  if (nativeHelloDispatch) {
    await nativeHelloDispatch.requestGroupPeerHello(selfIdentityId, peerIdentityId, groupId);
    return;
  }

  const key = helloKey(selfIdentityId, peerIdentityId, groupId);
  const now = Date.now();
  const last = lastHelloAttemptAt.get(key) ?? 0;
  if (!params.force && now - last < HELLO_RETRY_MS) return;
  if (helloInFlight.has(key)) {
    return;
  }

  helloInFlight.add(key);
  lastHelloAttemptAt.set(key, now);
  try {
    const pending = await ensurePendingEphemeral(key);
    await sendSignedHello({
      selfIdentityId,
      selfPublicKey,
      peerIdentityId,
      groupId,
      ephemeralPub: pending.ephemeralPub,
    });
    const { diag, shortId } = await import('@/utils/diag');
    diag('crypto/gpeer-hello', 'sent', {
      group: shortId(groupId),
      peer: shortId(peerIdentityId),
      force: Boolean(params.force),
    });
  } catch (e) {
    const { diag, shortId } = await import('@/utils/diag');
    diag('crypto/gpeer-hello', 'send-fail', {
      group: shortId(groupId),
      peer: shortId(peerIdentityId),
      err: e instanceof Error ? e.message : String(e),
    });
  } finally {
    helloInFlight.delete(key);
  }
}

/** After ghb/session-ready: hello every shared group (verified QUIC is enough). */
export async function ensureGroupPeerHellosForPeer(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  peerIdentityId: string;
}): Promise<void> {
  if (!lanTransport.isNativeAvailable()) return;
  const shared = await listSharedGroupIds(params.db, params.selfIdentityId, params.peerIdentityId);
  for (const groupId of shared) {
    if (hasGroupPeerSession(params.selfIdentityId, params.peerIdentityId, groupId)) continue;
    // Do NOT gate on isGroupHeartbeatFresh — that deadlocked hello (both sides
    // waiting for ghb) and left group ciphertext undecryptable forever.
    const key = helloKey(params.selfIdentityId, params.peerIdentityId, groupId);
    const last = lastHelloAttemptAt.get(key) ?? 0;
    if (Date.now() - last < HELLO_COOLDOWN_MS) continue;
    await triggerGroupPeerHello({
      selfIdentityId: params.selfIdentityId,
      selfPublicKey: params.selfPublicKey,
      peerIdentityId: params.peerIdentityId,
      groupId,
    });
  }
}

/** Seal path: trigger hello then wait briefly for session install. */
export async function ensureGroupPeerSessionReady(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  peerIdentityId: string;
  groupId: string;
  waitMs?: number;
}): Promise<GroupPeerSession> {
  // Prefer the persistent exchange — send/fanout already runs off the UI thread.
  const ok = await establishGroupPeerKeyExchange({
    db: params.db,
    selfIdentityId: params.selfIdentityId,
    selfPublicKey: params.selfPublicKey,
    peerIdentityId: params.peerIdentityId,
    groupId: params.groupId,
    maxWaitMs: params.waitMs ?? KEY_EXCHANGE_MAX_MS,
  });
  if (!ok) {
    throw new Error('group-peer hello timeout');
  }
  const { getGroupPeerSession } = await import('@/services/group-peer-session');
  const session = getGroupPeerSession(
    params.selfIdentityId,
    params.peerIdentityId,
    params.groupId
  );
  if (!session) throw new Error('group-peer hello timeout');
  return session;
}

/**
 * After mutual membership: use the live QUIC link to build the pairwise
 * (peer × group) root. Retries until installed or maxWaitMs.
 */
export async function establishGroupPeerKeyExchange(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  peerIdentityId: string;
  groupId: string;
  maxWaitMs?: number;
}): Promise<boolean> {
  const { selfIdentityId, selfPublicKey, peerIdentityId, groupId } = params;
  const maxWaitMs = params.maxWaitMs ?? KEY_EXCHANGE_MAX_MS;
  const key = helloKey(selfIdentityId, peerIdentityId, groupId);
  if (hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId)) return true;

  // Android's native owner applies the active-roster fence, sends the signed
  // hello, and owns the retry deadline. JS only waits for the native ratchet
  // session to become ready; it does not run a second retry state machine.
  if (nativeHelloDispatch) {
    const startedAt = Date.now();
    try {
      const acceptedByNative = await nativeHelloDispatch.requestGroupPeerHello(
        selfIdentityId,
        peerIdentityId,
        groupId
      );
      if (!acceptedByNative) return false;
      await waitForGroupPeerSession(selfIdentityId, peerIdentityId, groupId, maxWaitMs);
      const ready = hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId);
      const { diag, shortId } = await import('@/utils/diag');
      diag('crypto/gpeer-hello', ready ? 'native-exchange-ok' : 'native-exchange-fail', {
        group: shortId(groupId),
        peer: shortId(peerIdentityId),
        ms: Date.now() - startedAt,
      });
      return ready;
    } catch {
      return hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId);
    }
  }

  if (keyExchangeInFlight.has(key)) {
    try {
      await waitForGroupPeerSession(
        selfIdentityId,
        peerIdentityId,
        groupId,
        Math.min(maxWaitMs, KEY_EXCHANGE_WAIT_SLICE_MS * 3)
      );
      return hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId);
    } catch {
      return hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId);
    }
  }

  keyExchangeInFlight.add(key);
  const { diag, shortId } = await import('@/utils/diag');
  const t0 = Date.now();
  let attempt = 0;
  try {
    // Replay any hello that arrived before we were on each other's roster.
    await replayStashedGroupPeerHello({
      db: params.db,
      selfIdentityId,
      selfPublicKey,
      peerIdentityId,
      groupId,
    });
    if (hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId)) {
      diag('crypto/gpeer-hello', 'exchange-ok', {
        group: shortId(groupId),
        peer: shortId(peerIdentityId),
        via: 'stash',
        ms: Date.now() - t0,
      });
      return true;
    }

    while (Date.now() - t0 < maxWaitMs) {
      attempt += 1;
      diag('crypto/gpeer-hello', 'exchange-try', {
        group: shortId(groupId),
        peer: shortId(peerIdentityId),
        attempt,
      });
      try {
        await triggerGroupPeerHello({
          selfIdentityId,
          selfPublicKey,
          peerIdentityId,
          groupId,
          force: true,
        });
        await waitForGroupPeerSession(
          selfIdentityId,
          peerIdentityId,
          groupId,
          KEY_EXCHANGE_WAIT_SLICE_MS
        );
      } catch {
        // keep retrying
      }
      await replayStashedGroupPeerHello({
        db: params.db,
        selfIdentityId,
        selfPublicKey,
        peerIdentityId,
        groupId,
      });
      if (hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId)) {
        diag('crypto/gpeer-hello', 'exchange-ok', {
          group: shortId(groupId),
          peer: shortId(peerIdentityId),
          attempt,
          ms: Date.now() - t0,
        });
        return true;
      }
      await sleep(Math.min(1_500 * attempt, 6_000));
    }
    diag('crypto/gpeer-hello', 'exchange-fail', {
      group: shortId(groupId),
      peer: shortId(peerIdentityId),
      attempts: attempt,
      ms: Date.now() - t0,
    });
    return false;
  } finally {
    keyExchangeInFlight.delete(key);
  }
}

/** After join/approve: exchange with every other roster member (async, persistent). */
export async function establishGroupPeerKeyExchangesForGroup(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  groupId: string;
  peerIdentityIds?: string[];
}): Promise<void> {
  const { db, selfIdentityId, selfPublicKey, groupId } = params;
  if (nativeHelloDispatch) {
    await nativeHelloDispatch.requestGroupPeerHellosForGroup(selfIdentityId, groupId);
    return;
  }
  let peers = params.peerIdentityIds;
  if (!peers) {
    peers = await repo.listGroupPeerIdentityIds(db, groupId, selfIdentityId);
  }
  for (const peerIdentityId of peers) {
    void establishGroupPeerKeyExchange({
      db,
      selfIdentityId,
      selfPublicKey,
      peerIdentityId,
      groupId,
    }).catch(() => undefined);
  }
}

async function replayStashedGroupPeerHello(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey: string;
  peerIdentityId: string;
  groupId: string;
}): Promise<void> {
  const key = helloKey(params.selfIdentityId, params.peerIdentityId, params.groupId);
  const stashed = stashedInboundHellos.get(key);
  if (!stashed) return;
  if (hasGroupPeerSession(params.selfIdentityId, params.peerIdentityId, params.groupId)) {
    stashedInboundHellos.delete(key);
    return;
  }
  stashedInboundHellos.delete(key);
  try {
    await handleInboundGroupPeerHello({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      selfPublicKey: params.selfPublicKey,
      hello: stashed,
    });
  } catch {
    // will retry via exchange loop
  }
}
