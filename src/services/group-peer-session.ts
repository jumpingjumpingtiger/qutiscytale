/**
 * agent.27 Phase 4 — pairwise group message sessions (peer × groupId).
 *
 * Session root comes from QUIC group_peer_hello (NOT personal identity.enc).
 * Directional chain = HKDF(root, "dir|from|to") so A→B send matches B←A recv.
 */

import { requireNativeModule } from 'expo';
import { Platform } from 'react-native';

import type { SQLiteDatabase } from 'expo-sqlite';
import type { LanInboundMessage } from 'lan-transport';

import {
  aeadDecryptUtf8,
  aeadEncryptUtf8,
  hkdfSha256,
} from '@/utils/aead';
import { sha256Hex, toHex } from '@/utils/crypto';

type NativeGroupChains = {
  installGroupPeerRoot(self: string, peer: string, group: string, root: string): string;
  hasGroupPeerSession(self: string, peer: string, group: string): boolean;
  clearGroupPeerSessions(group: string | null): void;
  clearGroupPeerSession(self: string, peer: string, group: string): void;
  sealGroupPeerBody(self: string, peer: string, group: string, message: string, plain: string): Promise<{ wire: string; keyIdHex: string; seq: number }>;
  prepareGroupDeliveryEnvelope(raw: string): Promise<{ wire: string; payload: LanInboundMessage }>;
  openGroupPeerBody(self: string, peer: string, group: string, message: string, wire: string): Promise<string>;
};
const nativeChains = Platform.OS === 'android'
  ? requireNativeModule<NativeGroupChains>('LanTransport') : null;

type DirState = {
  chain: Uint8Array;
  n: number;
  cache: Map<number, Uint8Array>;
};

export type GroupPeerSession = {
  groupId: string;
  peerId: string;
  selfId: string;
  rootKey: Uint8Array;
  keyIdHex: string;
  /** Outbound self→peer */
  send: DirState;
};

const sessions = new Map<string, GroupPeerSession>();
const recvDirs = new Map<string, DirState>();
const sessionWaiters = new Map<string, ((s: GroupPeerSession) => void)[]>();
const RECV_WINDOW = 32;

function memKey(selfId: string, peerId: string, groupId: string): string {
  return `${selfId}|${peerId}|${groupId}`;
}

function dirKey(from: string, to: string, groupId: string): string {
  return `${groupId}|${from}|${to}`;
}

function deriveKeyId(root: Uint8Array, groupId: string, a: string, b: string): string {
  const [x, y] = a < b ? [a, b] : [b, a];
  return sha256Hex(`${toHex(root)}|${groupId}|${x}|${y}|qc-gpeer-keyid-v1`).slice(0, 16);
}

function makeDir(root: Uint8Array, from: string, to: string): DirState {
  return {
    chain: hkdfSha256(root, `qc-gpeer-dir-v1|${from}|${to}`),
    n: 0,
    cache: new Map(),
  };
}

function takeSend(dir: DirState): { messageKey: Uint8Array; seq: number } {
  const messageKey = hkdfSha256(dir.chain, `qc-gpeer-mk-v1|${dir.n}`);
  dir.chain = hkdfSha256(dir.chain, 'qc-gpeer-chain-v1');
  const seq = dir.n;
  dir.n += 1;
  return { messageKey, seq };
}

function takeRecv(dir: DirState, seq: number): Uint8Array {
  if (!Number.isSafeInteger(seq) || seq < 0) {
    throw new Error('group-peer invalid recv sequence');
  }
  if (seq - dir.n > RECV_WINDOW) {
    throw new Error(
      `group-peer recv gap too large (seq=${seq} recvN=${dir.n} gap=${seq - dir.n})`
    );
  }
  while (dir.n < seq) {
    const skipped = hkdfSha256(dir.chain, `qc-gpeer-mk-v1|${dir.n}`);
    dir.cache.set(dir.n, skipped);
    dir.chain = hkdfSha256(dir.chain, 'qc-gpeer-chain-v1');
    dir.n += 1;
    if (dir.cache.size > RECV_WINDOW) {
      const oldest = Math.min(...dir.cache.keys());
      dir.cache.delete(oldest);
    }
  }
  let mk = dir.cache.get(seq);
  if (!mk && dir.n === seq) {
    mk = hkdfSha256(dir.chain, `qc-gpeer-mk-v1|${seq}`);
    dir.chain = hkdfSha256(dir.chain, 'qc-gpeer-chain-v1');
    dir.n = seq + 1;
  }
  if (!mk) throw new Error('group-peer missing recv key');
  dir.cache.delete(seq);
  return mk;
}

function notifySessionReady(key: string, session: GroupPeerSession): void {
  const waiters = sessionWaiters.get(key);
  if (!waiters?.length) return;
  sessionWaiters.delete(key);
  for (const fn of waiters) fn(session);
}

export function hasGroupPeerSession(
  selfIdentityId: string,
  peerIdentityId: string,
  groupId: string
): boolean {
  return nativeChains?.hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId)
    ?? sessions.has(memKey(selfIdentityId, peerIdentityId, groupId));
}

export function getGroupPeerSession(
  selfIdentityId: string,
  peerIdentityId: string,
  groupId: string
): GroupPeerSession | undefined {
  const cached = sessions.get(memKey(selfIdentityId, peerIdentityId, groupId));
  if (cached || !nativeChains?.hasGroupPeerSession(selfIdentityId, peerIdentityId, groupId)) return cached;
  // Native owns the root and both ratchet directions. This value is only a
  // readiness token for the shared JS API; it never carries key material.
  return {
    selfId: selfIdentityId,
    peerId: peerIdentityId,
    groupId,
    rootKey: new Uint8Array(),
    keyIdHex: '',
    send: { chain: new Uint8Array(), n: 0, cache: new Map() },
  };
}

export function installGroupPeerRoot(params: {
  selfIdentityId: string;
  peerIdentityId: string;
  groupId: string;
  rootKey: Uint8Array;
  nativeKeyIdHex?: string;
}): GroupPeerSession {
  const key = memKey(params.selfIdentityId, params.peerIdentityId, params.groupId);
  const existing = sessions.get(key);
  if (params.nativeKeyIdHex && !nativeChains) throw new Error('Native group owner unavailable');
  const keyIdHex = params.nativeKeyIdHex ?? (nativeChains
    ? nativeChains.installGroupPeerRoot(params.selfIdentityId, params.peerIdentityId, params.groupId, toHex(params.rootKey))
    : deriveKeyId(params.rootKey, params.groupId, params.selfIdentityId, params.peerIdentityId));
  // Repeated hellos must preserve counters; a restarted peer supplies a new
  // ephemeral key and requires replacing this pair's old in-memory session.
  if (existing?.keyIdHex === keyIdHex) return existing;

  const session: GroupPeerSession = {
    groupId: params.groupId,
    peerId: params.peerIdentityId,
    selfId: params.selfIdentityId,
    rootKey: nativeChains ? new Uint8Array() : params.rootKey,
    keyIdHex,
    send: nativeChains ? { chain: new Uint8Array(), n: 0, cache: new Map() } : makeDir(params.rootKey, params.selfIdentityId, params.peerIdentityId),
  };
  sessions.set(key, session);
  recvDirs.delete(dirKey(params.peerIdentityId, params.selfIdentityId, params.groupId));
  notifySessionReady(key, session);
  return session;
}

export function waitForGroupPeerSession(
  selfIdentityId: string,
  peerIdentityId: string,
  groupId: string,
  timeoutMs = 12_000
): Promise<GroupPeerSession> {
  const key = memKey(selfIdentityId, peerIdentityId, groupId);
  const existing = getGroupPeerSession(selfIdentityId, peerIdentityId, groupId);
  if (existing) return Promise.resolve(existing);

  if (nativeChains) {
    return new Promise((resolve, reject) => {
      const startedAt = Date.now();
      const poll = () => {
        const session = getGroupPeerSession(selfIdentityId, peerIdentityId, groupId);
        if (session) { resolve(session); return; }
        if (Date.now() - startedAt >= timeoutMs) { reject(new Error('group-peer hello timeout')); return; }
        setTimeout(poll, 100);
      };
      setTimeout(poll, 0);
    });
  }

  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      const list = sessionWaiters.get(key);
      if (list) {
        sessionWaiters.set(
          key,
          list.filter((fn) => fn !== resolveWrapper)
        );
      }
      reject(new Error('group-peer hello timeout'));
    }, timeoutMs);

    const resolveWrapper = (session: GroupPeerSession) => {
      clearTimeout(timer);
      resolve(session);
    };

    const list = sessionWaiters.get(key) ?? [];
    list.push(resolveWrapper);
    sessionWaiters.set(key, list);
  });
}

async function ensureGroupPeerSession(params: {
  selfIdentityId: string;
  peerIdentityId: string;
  groupId: string;
}): Promise<GroupPeerSession> {
  // Native Android owns the ratchet root and reports readiness through its
  // session query. Do not require a JS readiness event or an empty-key mirror
  // to have been installed in the process-local compatibility map.
  const existing = getGroupPeerSession(params.selfIdentityId, params.peerIdentityId, params.groupId);
  if (existing) return existing;
  throw new Error(
    `Group peer hello not completed for ${params.peerIdentityId.slice(0, 8)} in ${params.groupId.slice(0, 8)}`
  );
}

export async function sealGroupPeerBody(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey?: string;
  peerIdentityId: string;
  groupId: string;
  messageId: string;
  plaintext: string;
}): Promise<{ wire: string; keyIdHex: string; seq: number }> {
  if (params.selfPublicKey) {
    const { ensureGroupPeerSessionReady } = await import('@/services/group-peer-hello');
    await ensureGroupPeerSessionReady({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      selfPublicKey: params.selfPublicKey,
      peerIdentityId: params.peerIdentityId,
      groupId: params.groupId,
    });
  }

  const session = await ensureGroupPeerSession({
    selfIdentityId: params.selfIdentityId,
    peerIdentityId: params.peerIdentityId,
    groupId: params.groupId,
  });
  if (nativeChains) return nativeChains.sealGroupPeerBody(params.selfIdentityId, params.peerIdentityId, params.groupId, params.messageId, params.plaintext);
  const { messageKey, seq } = takeSend(session.send);
  const ciphertext = await aeadEncryptUtf8(
    messageKey,
    params.plaintext,
    `${params.groupId}|${params.messageId}|${seq}`
  );
  const { diag, shortId } = await import('@/utils/diag');
  diag('crypto/gpeer', 'seal', {
    group: shortId(params.groupId),
    peer: shortId(params.peerIdentityId),
    msg: shortId(params.messageId),
    keyId: session.keyIdHex,
    seq,
    sealedLen: ciphertext.length,
  });
  return { wire: `${session.keyIdHex}|${seq}|${ciphertext}`, keyIdHex: session.keyIdHex, seq };
}

/** Build a complete Android group-recipient packet without returning ratchet or signing keys to JS. */
export async function prepareNativeGroupDeliveryEnvelope(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey?: string;
  peerIdentityId: string;
  groupId: string;
  messageId: string;
  plaintext: string;
  sealedCiphertext?: string | null;
  conversationId?: string | null;
  groupEpoch: number;
  orderId: string;
  messageType: string;
  messageFrom: string;
  senderInstallationId: string;
  createdAt: number;
}): Promise<{ wire: string; payload: LanInboundMessage } | null> {
  if (!nativeChains) return null;
  if (!params.sealedCiphertext && params.selfPublicKey) {
    const { ensureGroupPeerSessionReady } = await import('@/services/group-peer-hello');
    await ensureGroupPeerSessionReady({
      db: params.db,
      selfIdentityId: params.selfIdentityId,
      selfPublicKey: params.selfPublicKey,
      peerIdentityId: params.peerIdentityId,
      groupId: params.groupId,
    });
  }
  const { db: _db, selfPublicKey: _selfPublicKey, ...nativeParams } = params;
  return nativeChains.prepareGroupDeliveryEnvelope(JSON.stringify(nativeParams));
}

export async function openGroupPeerBody(params: {
  db: SQLiteDatabase;
  selfIdentityId: string;
  selfPublicKey?: string;
  peerIdentityId: string;
  groupId: string;
  messageId: string;
  wire: string;
}): Promise<string> {
  const parts = params.wire.split('|');
  if (parts.length < 3) throw new Error('bad group-peer wire');
  const keyIdHex = parts[0]!;
  const seq = Number(parts[1]);
  const ciphertext = parts.slice(2).join('|');
  if (!Number.isFinite(seq)) throw new Error('bad group-peer seq');

  // Ciphertext can arrive before hello installs. Do NOT block the inbox for
  // 10s here — that serializes every pending group decrypt behind a timeout
  // and makes the app feel frozen. Trigger hello and fail fast; peer will
  // retransmit / next open succeeds after session installs.
  if (!hasGroupPeerSession(params.selfIdentityId, params.peerIdentityId, params.groupId)) {
    if (params.selfPublicKey) {
      void import('@/services/group-peer-hello')
        .then(({ triggerGroupPeerHello }) =>
          triggerGroupPeerHello({
            selfIdentityId: params.selfIdentityId,
            selfPublicKey: params.selfPublicKey!,
            peerIdentityId: params.peerIdentityId,
            groupId: params.groupId,
            force: true,
          })
        )
        .catch(() => undefined);
    }
    throw new Error(
      `Group peer hello not completed for ${params.peerIdentityId.slice(0, 8)} in ${params.groupId.slice(0, 8)}`
    );
  }

  const session = await ensureGroupPeerSession({
    selfIdentityId: params.selfIdentityId,
    peerIdentityId: params.peerIdentityId,
    groupId: params.groupId,
  });
  if (!nativeChains && session.keyIdHex !== keyIdHex) {
    throw new Error('group-peer keyId mismatch');
  }

  if (nativeChains) return nativeChains.openGroupPeerBody(params.selfIdentityId, params.peerIdentityId, params.groupId, params.messageId, params.wire);
  const rk = dirKey(params.peerIdentityId, params.selfIdentityId, params.groupId);
  let dir = recvDirs.get(rk);
  if (!dir) {
    dir = makeDir(session.rootKey, params.peerIdentityId, params.selfIdentityId);
    recvDirs.set(rk, dir);
  }
  // Receiving out of order advances the chain and caches skipped keys. Commit
  // that mutation only after AEAD authenticates; a damaged/forged frame must
  // not permanently consume keys needed by the following valid messages.
  const before = {
    chain: new Uint8Array(dir.chain),
    n: dir.n,
    cache: new Map(dir.cache),
  };
  let plain: string;
  try {
    const messageKey = takeRecv(dir, seq);
    plain = await aeadDecryptUtf8(
      messageKey,
      ciphertext,
      `${params.groupId}|${params.messageId}|${seq}`
    );
  } catch (error) {
    dir.chain = before.chain;
    dir.n = before.n;
    dir.cache = before.cache;
    throw error;
  }
  const { diag, shortId } = await import('@/utils/diag');
  diag('crypto/gpeer', 'open', {
    group: shortId(params.groupId),
    peer: shortId(params.peerIdentityId),
    msg: shortId(params.messageId),
    keyId: keyIdHex,
    seq,
    plainLen: plain.length,
  });
  return plain;
}

export function clearGroupPeerSessions(groupId?: string): void {
  nativeChains?.clearGroupPeerSessions(groupId ?? null);
  if (!groupId) {
    sessions.clear();
    recvDirs.clear();
    sessionWaiters.clear();
    return;
  }
  for (const k of [...sessions.keys()]) {
    if (k.split('|')[2] === groupId) sessions.delete(k);
  }
  for (const k of [...recvDirs.keys()]) {
    if (k.startsWith(`${groupId}|`)) recvDirs.delete(k);
  }
  for (const k of [...sessionWaiters.keys()]) {
    if (k.split('|')[2] === groupId) sessionWaiters.delete(k);
  }
}

/** Reset one peer×group pair after an authenticated decrypt failure. */
export function clearGroupPeerSession(
  selfIdentityId: string,
  peerIdentityId: string,
  groupId: string
): void {
  nativeChains?.clearGroupPeerSession(selfIdentityId, peerIdentityId, groupId);
  sessions.delete(memKey(selfIdentityId, peerIdentityId, groupId));
  recvDirs.delete(dirKey(peerIdentityId, selfIdentityId, groupId));
  sessionWaiters.delete(memKey(selfIdentityId, peerIdentityId, groupId));
}
